package com.heytesla.app

import android.app.KeyguardManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.heytesla.app.vehicle.key.VehicleVinStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal val DiagnosticState.detectionOn get() = serviceEnabled && serviceActive
internal enum class WidgetAction { START, STOP, SHOW_APP, UNCHANGED }

// 누른 시점의 목표 상태를 유지한다. 복원 중이거나 두 번 눌러도 반대로 토글하지 않는다.
internal fun widgetAction(enable: Boolean, state: DiagnosticState, startBlocked: Boolean): WidgetAction = when {
    !enable -> WidgetAction.STOP
    state.detectionOn -> WidgetAction.UNCHANGED
    startBlocked || !state.bluetooth || !state.bluetoothPermission || !state.notificationListenerGranted ||
        !state.notificationPermission || !state.microphonePermission || !state.productVoiceConsent ||
        !state.assistant || state.wakeWord.phrases == null || state.vehicleVin.status != VehicleVinStatus.READY ||
        state.frunk.bleKeyPresent != true -> WidgetAction.SHOW_APP
    else -> WidgetAction.START
}

private const val ENABLE = "enable"

class DetectionWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val state = (context.applicationContext as DiagnosticApp).runtime.state.value
        manager.updateAppWidget(ids, views(context, state.detectionOn))
    }

    companion object {
        internal fun update(context: Context, on: Boolean) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, DetectionWidget::class.java))
            if (ids.isNotEmpty()) manager.updateAppWidget(ids, views(context, on))
        }

        internal fun views(context: Context, on: Boolean): RemoteViews {
            val click = PendingIntent.getActivity(context, if (on) 1 else 0,
                Intent(context, WidgetToggleActivity::class.java).putExtra(ENABLE, !on), PendingIntent.FLAG_IMMUTABLE)
            return RemoteViews(context.packageName, R.layout.detection_widget).apply {
                // 런처가 같은 레이아웃에 reapply할 수 있으므로 OFF 속성도 명시한다.
                val color = context.getColor(if (on) R.color.widget_primary else R.color.widget_muted)
                setInt(R.id.widget_card, "setBackgroundResource", if (on) R.drawable.widget_card_on else R.drawable.widget_card_off)
                setTextColor(R.id.widget_title, color)
                setTextViewCompoundDrawablesRelative(R.id.widget_title, 0, 0,
                    if (on) R.drawable.widget_dot_on else R.drawable.widget_dot_off, 0)
                setImageViewResource(R.id.widget_power, if (on) R.drawable.widget_power_on else R.drawable.widget_power_off)
                setTextColor(R.id.widget_status, color)
                setTextViewText(R.id.widget_status, context.getText(if (on) R.string.widget_on else R.string.widget_off))
                setContentDescription(R.id.widget_card, context.getString(if (on) R.string.widget_stop else R.string.widget_start))
                setOnClickPendingIntent(R.id.widget_card, click)
            }
        }
    }
}

/** 런처가 직접 여는 비공개 Activity. 차단 시 백그라운드 Receiver에서 화면을 띄우지 않는다. */
class WidgetToggleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null || !intent.hasExtra(ENABLE)) {
            finish()
            return
        }
        val runtime = (application as DiagnosticApp).runtime
        val enable = intent.getBooleanExtra(ENABLE, false)
        lifecycleScope.launch {
            lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
            if (enable) withTimeoutOrNull(2_000L) {
                runtime.state.first { it.vehicleVin.status != VehicleVinStatus.LOADING &&
                    it.frunk.bleKeyChecked && !it.wakeWord.pending }
            }
            if (!resumed()) return@launch
            runtime.refresh()
            val blocked = enable && (getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false ||
                runtime.vehicleServiceBlockedReason(requireVisible = false) != null)
            val showApp = when (widgetAction(enable, runtime.state.value, blocked)) {
                WidgetAction.STOP -> {
                    runtime.setVehicleServiceEnabled(false)
                    runtime.state.value.serviceEnabled
                }
                WidgetAction.START -> {
                    runtime.setVehicleServiceEnabled(true, this@WidgetToggleActivity)
                    withTimeoutOrNull(3_000L) {
                        runtime.state.first { it.detectionOn || it.serviceStopReason != null || !it.serviceEnabled }
                    }?.detectionOn != true
                }
                WidgetAction.SHOW_APP -> true
                WidgetAction.UNCHANGED -> false
            }
            if (showApp && resumed()) {
                startActivity(Intent(this@WidgetToggleActivity, MainActivity::class.java)
                    .setAction(MainActivity.ACTION_SHOW_VOICE_RESULTS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            finish()
        }
    }

    internal fun resumed() = !isFinishing && lifecycle.currentState == Lifecycle.State.RESUMED

    override fun onPause() {
        super.onPause()
        finish()
    }
}
