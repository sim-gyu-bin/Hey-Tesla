package com.heytesla.app.proximity

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.heytesla.app.DiagnosticApp
import com.heytesla.app.DiagnosticState
import com.heytesla.app.MainActivity
import com.heytesla.app.R
import com.heytesla.app.fleet.FleetConfigStatus
import com.heytesla.app.vehicle.key.VehicleVinStatus

internal const val STOP_GUARD_ACTION = "com.heytesla.app.STOP_PROXIMITY_GUARD"

internal enum class GuardCommand { USER_OFF, STOP, PROMOTE }

internal fun guardCommand(action: String?, enabled: Boolean): GuardCommand = when {
    action == STOP_GUARD_ACTION -> GuardCommand.USER_OFF
    !enabled -> GuardCommand.STOP
    else -> GuardCommand.PROMOTE
}

internal enum class GuardRestoreAction { WAIT, SUPPRESSED, START }

internal fun guardRestoreAction(
    state: DiagnosticState,
    suppressedReason: String?,
    startPending: Boolean,
): GuardRestoreAction = when {
    !state.serviceEnabled || state.serviceActive || startPending -> GuardRestoreAction.WAIT
    suppressedReason != null -> GuardRestoreAction.SUPPRESSED
    state.vehicleVin.status == VehicleVinStatus.LOADING || state.fleet.configStatus == FleetConfigStatus.CHECKING ->
        GuardRestoreAction.WAIT
    else -> GuardRestoreAction.START
}

/** 프로세스 대기 전용. 새 신호는 기존 알림 리스너·ACL 수신기만 전달한다. */
class ProximityGuardService : Service() {
    private val runtime get() = (application as DiagnosticApp).runtime

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // null(sticky) 재시작과 지연 도착한 명시 시작 모두 저장된 ON을 다시 확인한다.
        when (guardCommand(intent?.action, runtime.guardEnabled())) {
            GuardCommand.USER_OFF -> {
                runtime.stopFleetService("PROXIMITY_NOTIFICATION_STOP")
                stopSelf(startId)
                return START_NOT_STICKY
            }
            GuardCommand.STOP -> {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            GuardCommand.PROMOTE -> Unit
        }
        val promoted = allowForeground {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "폰 키 연결 대기", NotificationManager.IMPORTANCE_LOW),
            )
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            true
        }
        if (!promoted) {
            runtime.guardStartDenied()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        runtime.guardStarted(this)
        return START_STICKY
    }

    override fun onDestroy() {
        runtime.guardDestroyed(this)
        super.onDestroy()
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, ProximityGuardService::class.java)
            .setAction(STOP_GUARD_ACTION), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_vehicle_notification)
            .setContentTitle("Hey Tesla 대기 중")
            .setContentText("공식 Tesla 앱 폰 키 연결을 기다리고 있어요")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "끄기", stop).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "proximity_guard"
        private const val NOTIFICATION_ID = 105

        internal fun start(context: Context): Boolean = allowForeground {
            context.startForegroundService(Intent(context, ProximityGuardService::class.java)) != null
        }

        private inline fun allowForeground(start: () -> Boolean): Boolean = try {
            start()
        } catch (_: ForegroundServiceStartNotAllowedException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
