package com.heytesla.app

import com.heytesla.app.speech.SpeechCommandPhrases
import com.heytesla.app.speech.product.WakeWordState
import com.heytesla.app.vehicle.ble.FrunkState
import com.heytesla.app.vehicle.key.VehicleVinState
import com.heytesla.app.vehicle.key.VehicleVinStatus
import org.junit.Assert.*
import org.junit.Test

class DetectionWidgetTest {
    private val ready = DiagnosticState(
        bluetooth = true, bluetoothPermission = true, notificationListenerGranted = true,
        notificationPermission = true, microphonePermission = true, productVoiceConsent = true,
        assistant = true, wakeWord = WakeWordState(SpeechCommandPhrases, pending = false),
        vehicleVin = VehicleVinState(VehicleVinStatus.READY),
        frunk = FrunkState(bleKeyChecked = true, bleKeyPresent = true),
    )

    @Test fun onlyRunningServiceIsOnAndStaleStartCannotStopIt() {
        assertFalse(ready.detectionOn)
        assertEquals(WidgetAction.START, widgetAction(true, ready, false))
        val pending = ready.copy(serviceEnabled = true)
        assertFalse(pending.detectionOn)
        val running = pending.copy(serviceActive = true)
        assertTrue(running.detectionOn)
        assertEquals(WidgetAction.UNCHANGED, widgetAction(true, running, false))
        assertEquals(WidgetAction.STOP, widgetAction(false, running, true))
        assertFalse(running.copy(serviceEnabled = false).detectionOn)
    }

    @Test fun missingPrerequisiteOpensAppInsteadOfStartingAndNeverPreventsStop() {
        assertEquals(WidgetAction.SHOW_APP, widgetAction(true, ready, true))
        for (blocked in listOf(ready.copy(vehicleVin = VehicleVinState()), ready.copy(frunk = FrunkState()),
            ready.copy(productVoiceConsent = false), ready.copy(wakeWord = WakeWordState()),
            ready.copy(bluetoothPermission = false), ready.copy(microphonePermission = false),
            ready.copy(notificationListenerGranted = false), ready.copy(assistant = false))) {
            assertEquals(WidgetAction.SHOW_APP, widgetAction(true, blocked, false))
            assertEquals(WidgetAction.STOP, widgetAction(false, blocked, true))
        }
    }
}
