package com.heytesla.app.proximity

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.heytesla.app.DiagnosticApp

/**
 * Tesla 공식 앱의 Phone Key 연결/해제 알림 변화를 관찰한다.
 * 자체 BLE 스캔·GATT 연결을 수행하지 않으며, 알림 원문은 기록하지 않는다.
 */
class TeslaNotificationListener : NotificationListenerService() {
    private val runtime get() = (application as DiagnosticApp).runtime

    override fun onListenerConnected() {
        super.onListenerConnected()
        val initialConnected = try {
            activeNotifications.orEmpty().any { parseSbn(it) == ProximitySignalKind.CONNECTED }
        } catch (_: Exception) {
            false
        }
        runtime.onNotificationListenerChanged(connected = true, initialPhoneKeyConnected = initialConnected)
    }

    override fun onListenerDisconnected() {
        runtime.onNotificationListenerChanged(connected = false, initialPhoneKeyConnected = false)
        try {
            requestRebind(ComponentName(this, TeslaNotificationListener::class.java))
        } catch (_: Exception) {
            // OS 제한으로 재바인드 실패 시 다음 알림/설정을 기다린다.
        }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val kind = parseSbn(sbn) ?: return
        runtime.onProximitySignal(
            ProximitySignal(
                source = ProximitySignalSource.TESLA_NOTIFICATION,
                kind = kind,
                receivedElapsedMs = SystemClock.elapsedRealtime(),
                confidence = ProximityConfidence.PRIMARY,
            ),
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (parseSbn(sbn) == ProximitySignalKind.CONNECTED) {
            runtime.onProximitySignal(
                ProximitySignal(
                    source = ProximitySignalSource.TESLA_NOTIFICATION,
                    kind = ProximitySignalKind.DISCONNECTED,
                    receivedElapsedMs = SystemClock.elapsedRealtime(),
                    confidence = ProximityConfidence.PRIMARY,
                ),
            )
        }
    }

    private fun parseSbn(sbn: StatusBarNotification): ProximitySignalKind? {
        if (sbn.packageName != TeslaNotificationParser.TESLA_PACKAGE) return null
        val notification = sbn.notification ?: return null
        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)
        val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)
        val ongoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
        return TeslaNotificationParser.parse(
            packageName = sbn.packageName,
            title = title,
            text = text,
            subText = subText,
            channelId = notification.channelId,
            ongoing = ongoing,
        )
    }

    companion object {
        fun isNotificationAccessGranted(context: Context): Boolean {
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    "enabled_notification_listeners",
                ) ?: return false
                val target = ComponentName(context, TeslaNotificationListener::class.java).flattenToString()
                val shortTarget = ComponentName(context, TeslaNotificationListener::class.java).flattenToShortString()
                enabled.split(':').any { it == target || it == shortTarget }
            } catch (_: Exception) {
                false
            }
        }
    }
}
