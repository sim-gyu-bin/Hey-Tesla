package com.heytesla.app.proximity

import android.Manifest
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothHeadset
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

internal fun isCarAudioConnection(action: String, state: Int, deviceClass: Int?, name: String?): Boolean {
    if (state != BluetoothProfile.STATE_CONNECTED ||
        (action != BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED &&
            action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)) return false
    return when (deviceClass) {
        BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET, BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES,
        BluetoothClass.Device.WEARABLE_WRIST_WATCH -> false
        BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO -> true
        else -> name?.contains("Tesla", ignoreCase = true) == true
    }
}

/** 오디오 프로필은 종료 신호로만, LE ACL은 보조 근접 신호로만 사용한다. */
class BluetoothAclReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext as? DiagnosticApp ?: return
        val action = intent?.action ?: return
        if (action == BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED ||
            action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) {
            if (appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED) return
            val audio = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
            val car = try {
                isCarAudioConnection(action, intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1),
                    audio.bluetoothClass?.deviceClass, audio.name)
            } catch (_: SecurityException) { false }
            if (car) appContext.runtime.onCarAudioConnected()
            return
        }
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
