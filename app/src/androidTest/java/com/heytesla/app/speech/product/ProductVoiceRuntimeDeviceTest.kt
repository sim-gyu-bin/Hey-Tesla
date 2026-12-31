package com.heytesla.app.speech.product

import android.app.KeyguardManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.heytesla.app.DiagnosticApp
import com.heytesla.app.DiagnosticRuntime
import com.heytesla.app.ProductMicrophoneService
import com.heytesla.app.speech.SpeechCommandPhrases
import com.heytesla.app.vehicle.key.VehicleVinStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** 독립 runtime의 제품 음성 동의 철회·정리 경계를 검증한다. */
@RunWith(AndroidJUnit4::class)
class ProductVoiceRuntimeDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as DiagnosticApp

    @Test
    fun consentToggleAndCleanupUncertaintyBlockNewWork() {
        instrumentation.runOnMainSync {
            assertFalse(requireNotNull(app.getSystemService(KeyguardManager::class.java)).isDeviceLocked)
            val ns = UUID.randomUUID().toString()
            val runtime = DiagnosticRuntime(
                app,
                VehicleVinStore(app, File(app.noBackupFilesDir, "vehicle-vin-tests/pv-$ns.enc"), "heytesla.vin.test.pv.$ns"),
                "product_voice_runtime_test_$ns",
            )
            runtime.activityVisible = true
            runtime.setProductVoiceConsent(true)
            assertTrue(runtime.state.value.productVoiceConsent)
            runtime.setProductVoiceConsent(false)
            assertFalse(runtime.state.value.productVoiceConsent)
            assertNull(runtime.productVoiceServiceStarted(999L, ProductMicrophoneService()))
            assertEquals(SpeechCommandPhrases.displaySentence, "프렁크 열어줘")
        }
    }
}
