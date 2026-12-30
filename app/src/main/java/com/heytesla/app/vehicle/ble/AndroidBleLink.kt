package com.heytesla.app.vehicle.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import com.heytesla.app.fleet.BleDiscovery
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** 이름은 순서만 결정한다. 서비스 확인 후에도 VCSEC 인증은 반드시 별도로 수행한다. */
internal suspend fun <D, L : Any> selectBleLink(
    connected: List<D>,
    classic: (D) -> Boolean,
    nameMatches: (D) -> Boolean,
    probe: suspend (D) -> L?,
    scan: suspend () -> L,
): L {
    val others = mutableListOf<D>()
    for (device in connected) {
        if (classic(device)) continue
        if (nameMatches(device)) probe(device)?.let { return it } else others.add(device)
    }
    for (device in others) probe(device)?.let { return it }
    return scan()
}

internal fun matchesAdvertisement(start: Long, timestamp: Long, connectable: Boolean, name: String?, expected: String) =
    connectable && name == expected && timestamp >= start - 2_000_000_000L

/** 소유자는 연결 전에 생성한다. 스캔, 연결 도중 취소돼도 호출자의 use가 같은 객체를 닫는다. */
@SuppressLint("MissingPermission")
internal class AndroidBleLink(private val context: Context, private val attempt: BleAttempt) :
    BluetoothGattCallback(), BleLink {
    private val connected = CompletableDeferred<Unit>()
    private val discovered = CompletableDeferred<Unit>()
    private val negotiated = CompletableDeferred<Int>()
    private val subscribed = CompletableDeferred<Unit>()
    private val writes = Channel<Unit>(1)
    private val incoming = Channel<ByteArray>(8)
    private val decoder = TeslaBleFrameDecoder()
    private var gatt: BluetoothGatt? = null
    private lateinit var tx: BluetoothGattCharacteristic
    private var chunk = 20
    @Volatile private var closed = false

    private fun permitted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private suspend fun discover(device: BluetoothDevice) {
        attempt.requireCurrent()
        attempt.stage = "BLE_CONNECT_FAILED"
        val client = checkNotNull(device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE))
        gatt = client
        withTimeout(8_000) { connected.await() }
        attempt.requireCurrent()
        attempt.stage = "BLE_DISCOVERY_FAILED"
        check(client.discoverServices())
        withTimeout(5_000) { discovered.await() }
        val service = checkNotNull(client.getService(SERVICE))
        tx = checkNotNull(service.getCharacteristic(TX))
        checkNotNull(service.getCharacteristic(RX)?.getDescriptor(CCCD))
    }

    suspend fun subscribe() {
        val client = checkNotNull(gatt)
        val rx = checkNotNull(client.getService(SERVICE)?.getCharacteristic(RX))
        val descriptor = checkNotNull(rx.getDescriptor(CCCD))
        withTimeout(5_000) {
            attempt.requireCurrent()
            attempt.stage = "BLE_MTU_FAILED"
            check(client.requestMtu(517))
            chunk = minOf(512, negotiated.await() - 3)
            attempt.requireCurrent()
            attempt.stage = "BLE_SUBSCRIBE_FAILED"
            check(client.setCharacteristicNotification(rx, true))
            check(client.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS)
            subscribed.await()
        }
    }

    override suspend fun write(payload: ByteArray, actuator: Boolean) {
        val bytes = frame(payload)
        val client = checkNotNull(gatt)
        for (offset in bytes.indices step chunk) {
            val part = bytes.copyOfRange(offset, minOf(offset + chunk, bytes.size))
            check(!closed && permitted(Manifest.permission.BLUETOOTH_CONNECT))
            if (attempt.discovery == BleDiscovery.BLE_SCAN) check(permitted(Manifest.permission.BLUETOOTH_SCAN))
            attempt.beforeWrite(actuator)
            // 첫 조각부터 결과 불명으로 봉인한다. 콜백 유실·예외에도 두 경로로 보내지 않는다.
            check(client.writeCharacteristic(tx, part, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS)
            writes.receive()
        }
    }

    override suspend fun receive(): ByteArray = incoming.receive()

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) fail()
        else if (newState == BluetoothProfile.STATE_CONNECTED) connected.complete(Unit)
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (status == BluetoothGatt.GATT_SUCCESS) discovered.complete(Unit) else fail()
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) negotiated.complete(mtu) else fail()
    }

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        if (descriptor.uuid == CCCD && descriptor.characteristic.uuid == RX && status == BluetoothGatt.GATT_SUCCESS)
            subscribed.complete(Unit) else fail()
    }

    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        if (characteristic.uuid != TX || status != BluetoothGatt.GATT_SUCCESS || writes.trySend(Unit).isFailure) fail()
    }

    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        if (closed || characteristic.uuid != RX) return
        try {
            for (message in decoder.append(value)) {
                if (message.isNotEmpty() && incoming.trySend(message).isFailure) return fail()
            }
        } catch (_: TeslaBleFrameException) { fail() }
    }

    private fun fail() {
        closed = true
        val error = IllegalStateException()
        connected.completeExceptionally(error)
        discovered.completeExceptionally(error)
        negotiated.completeExceptionally(error)
        subscribed.completeExceptionally(error)
        writes.close(error)
        incoming.close(error)
    }

    override fun close() {
        closed = true
        decoder.clear()
        val client = gatt ?: return
        gatt = null
        // 공유 링크 보호: 원격 CCCD는 끄지 않는다.
        try { client.disconnect() } finally { client.close() }
    }

    companion object {
        private val SERVICE: UUID = UUID.fromString("00000211-b2d1-43f0-9b88-960cebf8b91e")
        private val TX: UUID = UUID.fromString("00000212-b2d1-43f0-9b88-960cebf8b91e")
        private val RX: UUID = UUID.fromString("00000213-b2d1-43f0-9b88-960cebf8b91e")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        suspend fun connect(context: Context, vin: String, store: TeslaBleKeyStore, attempt: BleAttempt,
            useLink: suspend (AndroidBleLink, TeslaBleCredential) -> com.heytesla.app.fleet.FleetCommandResult,
        ): com.heytesla.app.fleet.FleetCommandResult {
            attempt.requireCurrent()
            attempt.stage = "BLE_CONNECT_PERMISSION_REQUIRED"
            check(context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)
            attempt.stage = "BLE_ADAPTER_OFF"
            val manager = checkNotNull(context.getSystemService(BluetoothManager::class.java))
            val adapter = checkNotNull(manager.adapter)
            check(adapter.isEnabled)
            attempt.stage = "BLE_KEY_NOT_PAIRED"
            check(store.hasKey())
            val credential = store.getExisting()
            val name = requireNotNull(TeslaBleAdvertisement.localName(vin))
            attempt.stage = "BLE_CONNECT_FAILED"
            val link = selectBleLink(
                connected = manager.getConnectedDevices(BluetoothProfile.GATT),
                classic = { it.type == BluetoothDevice.DEVICE_TYPE_CLASSIC },
                nameMatches = { it.name == name },
                probe = { device ->
                    attempt.requireCurrent()
                    attempt.discovery = BleDiscovery.CONNECTED_GATT
                    val candidate = AndroidBleLink(context, attempt)
                    var selected = false
                    try {
                        selected = withTimeoutOrNull(3_000L) { candidate.discover(device); true } == true
                        candidate.takeIf { selected }
                    } catch (_: IllegalStateException) {
                        attempt.requireCurrent()
                        null
                    } finally {
                        if (!selected) candidate.close()
                    }
                },
                scan = {
                    attempt.requireCurrent()
                    attempt.stage = "BLE_SCAN_PERMISSION_REQUIRED"
                    check(context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED)
                    attempt.discovery = BleDiscovery.BLE_SCAN
                    attempt.stage = "BLE_SCAN_FAILED"
                    val scanner = checkNotNull(adapter.bluetoothLeScanner)
                    val found = CompletableDeferred<BluetoothDevice>()
                    val start = SystemClock.elapsedRealtimeNanos()
                    val callback = object : ScanCallback() {
                        override fun onScanResult(callbackType: Int, result: ScanResult) {
                            if (matchesAdvertisement(start, result.timestampNanos, result.isConnectable,
                                    result.scanRecord?.deviceName, name)) found.complete(result.device)
                        }
                        override fun onScanFailed(errorCode: Int) { found.completeExceptionally(IllegalStateException()) }
                    }
                    val device = try {
                        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                            .build(), callback)
                        withTimeout(4_000) { found.await() }
                    } finally { scanner.stopScan(callback) }
                    val candidate = AndroidBleLink(context, attempt)
                    var selected = false
                    try {
                        candidate.discover(device)
                        selected = true
                        candidate
                    } finally { if (!selected) candidate.close() }
                },
            )
            return link.use {
                it.subscribe()
                useLink(it, credential)
            }
        }
    }
}
