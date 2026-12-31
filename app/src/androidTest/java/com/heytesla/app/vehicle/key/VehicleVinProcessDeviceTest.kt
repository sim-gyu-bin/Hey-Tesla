package com.heytesla.app.vehicle.key

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.heytesla.app.DiagnosticApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class VehicleVinProcessDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val file get() = File(context.noBackupFilesDir, "vehicle-vin-tests/native-process-restart.enc")
    private fun store() = VehicleVinStore(context, file, "heytesla.vin.test.native-process-restart.v1")

    @Test
    fun prepareFixture() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("vehicleVinProcessPhase") == "prepare")
        val saved = store().save(SYNTHETIC)
        assertEquals("*************0000", saved.masked)
        assertTrue(file.isFile)
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(SYNTHETIC))
    }

    @Test
    fun restoreFixtureInANewProcess() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("vehicleVinProcessPhase") == "restore")
        val restored = store().restore()
        assertTrue(restored != null)
        assertEquals(SYNTHETIC, restored?.snapshot())
        assertFalse(restored.toString().contains(SYNTHETIC))
        val runtime = (context.applicationContext as DiagnosticApp).runtime
        val state = runtime.state.value
        assertFalse(state.serviceActive)
        assertNull(runtime.policy.current)
        assertNull(runtime.microphone)
    }

    private companion object {
        const val SYNTHETIC = "5YJ3E1EA7KF000000"
    }
}
