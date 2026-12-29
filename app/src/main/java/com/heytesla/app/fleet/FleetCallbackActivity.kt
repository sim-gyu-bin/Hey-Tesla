package com.heytesla.app.fleet

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.heytesla.app.DiagnosticApp
import com.heytesla.app.MainActivity

/**
 * Tesla OAuth 리다이렉트(`heytesla://oauth/callback`) 수신 전용 액티비티.
 * code/state 원문은 로그에 남기지 않고 runtime으로 즉시 넘긴 뒤 종료한다.
 */
class FleetCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        if (uri != null && uri.scheme == "heytesla" && uri.host == "oauth") {
            val code = uri.getQueryParameter("code")
            val state = uri.getQueryParameter("state")
            val error = uri.getQueryParameter("error")
            (application as DiagnosticApp).runtime.handleFleetOAuthCallback(code, state, error)
        }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}
