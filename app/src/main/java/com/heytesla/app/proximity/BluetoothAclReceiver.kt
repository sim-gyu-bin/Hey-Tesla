package com.heytesla.app.proximity

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import com.heytesla.app.DiagnosticApp

data class GattSnapshot(
    val connectedCount: Int = 0,
    val teslaDeviceConnected: Boolean = false,
)

/**
 * 신규 BLE 스캔이나 GATT 연결 없이 OS에 이미 연결된 GATT 장치 상태만 읽기 전용 조회한다.
 * MAC 주소와 장치명 원문은 외부로 내보내지 않는다.
 */
object GattConnectionInspector {
    private val teslaLocalNamePattern = Regex("^S[0-9a-fA-F]{16}[A-Z]$")

    fun inspect(context: Context): GattSnapshot {
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return GattSnapshot()
        }
        return try {
            val manager = context.getSystemService(BluetoothManager::class.java) ?: return GattSnapshot()
            val devices = manager.getConnectedDevices(BluetoothProfile.GATT).orEmpty()
            val hasTesla = devices.any { isLikelyTeslaBleName(safeName(it)) }
            GattSnapshot(connectedCount = devices.size, teslaDeviceConnected = hasTesla)
        } catch (_: SecurityException) {
            GattSnapshot()
        } catch (_: Exception) {
            GattSnapshot()
        }
    }

    internal fun isLikelyTeslaBleName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return teslaLocalNamePattern.matches(name) || name.contains("Tesla", ignoreCase = true)
    }

    private fun safeName(device: BluetoothDevice?): String? = try {
        device?.name
    } catch (_: SecurityException) {
        null
    }
}

/**
 * Bluetooth ACL 이벤트 보조 감지기.
 * - TRANSPORT_LE만 수신하고 차량 오디오(TRANSPORT_BREDR)는 무시한다.
 * - 자체 BLE 스캔 및 GATT 연결을 수행하지 않는다.
 */
class BluetoothAclReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext as? DiagnosticApp ?: return
        val action = intent?.action ?: return
        val kind = when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> ProximitySignalKind.CONNECTED
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> ProximitySignalKind.DISCONNECTED
            else -> return
        }
        val transport = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
        if (transport != BluetoothDevice.TRANSPORT_LE) return

        val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        val granted = appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        val deviceName = if (granted) {
            try { device?.name } catch (_: SecurityException) { null }
        } else null
        val snapshot = GattConnectionInspector.inspect(appContext)
        // 워치·이어버드 등 일반 BLE 기기 연결로 오작동하지 않도록 Tesla 이름 또는 기존 연결 근거만 전달한다.
        if (kind == ProximitySignalKind.CONNECTED &&
            !GattConnectionInspector.isLikelyTeslaBleName(deviceName) &&
            !snapshot.teslaDeviceConnected
        ) {
            return
        }

        appContext.runtime.onProximitySignal(
            ProximitySignal(
                source = ProximitySignalSource.BT_ACL_LE,
                kind = kind,
                receivedElapsedMs = SystemClock.elapsedRealtime(),
                confidence = ProximityConfidence.SECONDARY,
            ),
            gattSnapshot = snapshot,
        )
    }
}
