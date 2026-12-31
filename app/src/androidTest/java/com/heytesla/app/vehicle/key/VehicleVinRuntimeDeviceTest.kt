package com.heytesla.app.vehicle.key

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.heytesla.app.DiagnosticApp
import com.heytesla.app.DiagnosticRuntime
import com.heytesla.app.ServiceActivationPreference
import com.heytesla.app.serviceActivationRequiresExplicitStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** 실제 저장·runtime 입장 경계. 네트워크·마이크 실행은 없다. */
@RunWith(AndroidJUnit4::class)
class VehicleVinRuntimeDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as DiagnosticApp

    @Test
    fun homeServiceOnRequiresVisibleUiBeforeSavingIntentOrStartingWork() {
        val fixture = fixture("service-hidden")
        fixture.store.save(FIRST)
        val runtime = restoredRuntime(fixture)
        onMain {
            runtime.activityVisible = false
            assertEquals("VISIBLE_UI_REQUIRED", runtime.vehicleServiceBlockedReason())
            runtime.setVehicleServiceEnabled(true)
            assertEquals("VISIBLE_UI_REQUIRED", runtime.state.value.serviceStopReason)
            assertFalse(runtime.state.value.serviceEnabled)
            assertFalse(fixture.activation.enabled())
            assertNoWork(runtime)
        }
    }

    @Test
    fun explicitActivationSupersedesOldUserExit() {
        val activation = fixture("service-user-exit").activation
        val userExit = android.app.ApplicationExitInfo.REASON_USER_STOPPED
        assertFalse(serviceActivationRequiresExplicitStart(android.app.ApplicationExitInfo.REASON_USER_REQUESTED, 1L, 0L))
        assertTrue(serviceActivationRequiresExplicitStart(userExit, 1L, activation.lastUserEnabledWallMs()))
        assertTrue(activation.setEnabled(true))
        val startedAt = activation.lastUserEnabledWallMs()
        assertTrue(startedAt > 0L)
        assertFalse(serviceActivationRequiresExplicitStart(userExit, startedAt - 1, startedAt))
        assertTrue(serviceActivationRequiresExplicitStart(userExit, startedAt, startedAt))
        assertTrue(activation.setEnabled(false))
        assertFalse(activation.enabled())
    }

    @Test
    fun activeSpeechAndCleanupUncertaintyBlockVinChange() {
        val fixture = fixture("reservations")
        fixture.store.save(FIRST)
        val runtime = restoredRuntime(fixture)
        onMain {
            val session = requireNotNull(runtime.policy.startDiagnostic(runtime.now()))
            assertEquals("VIN_CHANGE_BLOCKED_ACTIVE_WORK", runtime.vehicleVinChangeBlockedReason())
            runtime.policy.finish(session.id)
            runtime.event("SPEECH_SUPPORT_DESTROY_FAILED")
            assertEquals("VIN_CHANGE_BLOCKED_CLEANUP", runtime.vehicleVinChangeBlockedReason())
            assertNoWork(runtime)
        }
    }

    private fun assertNoWork(runtime: DiagnosticRuntime) {
        val state = runtime.state.value
        assertFalse(state.serviceActive)
        assertFalse(state.speechDiagnosticActive)
        assertNull(runtime.policy.current)
        assertNull(runtime.microphone)
    }

    private fun restoredRuntime(fixture: Fixture): DiagnosticRuntime {
        lateinit var runtime: DiagnosticRuntime
        onMain { runtime = fixture.runtime() }
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            if (runtime.state.value.vehicleVin.status == VehicleVinStatus.READY) return runtime
            Thread.sleep(20)
        }
        fail("VIN_STATE_TIMEOUT")
        error("unreachable")
    }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync { block() }
    private fun fixture(name: String): Fixture = Fixture("$name-${UUID.randomUUID()}")

    private inner class Fixture(id: String) {
        val file = File(app.noBackupFilesDir, "vehicle-vin-tests/$id.enc")
        val store = VehicleVinStore(app, file, "heytesla.vin.test.$id")
        private val markerName = "vehicle_vin_runtime_test_$id"
        val activation = ServiceActivationPreference(app, "${markerName}_activation")
        fun runtime() = DiagnosticRuntime(app, store, markerName).apply { activityVisible = true }
    }

    private companion object {
        const val FIRST = "5YJ3E1EA7KF000000"
    }
}
