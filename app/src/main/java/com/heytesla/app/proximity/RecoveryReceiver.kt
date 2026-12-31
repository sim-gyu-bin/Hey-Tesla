package com.heytesla.app.proximity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.heytesla.app.DiagnosticApp

/**
 * 재부팅·업데이트 후 상태만 새로고침한다.
 * 이전 근접 후보·음성·제어 명령은 절대 재생하지 않는다.
 */
class RecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context?.applicationContext as? DiagnosticApp ?: return
        app.runtime.onSystemRecovered()
    }
}
