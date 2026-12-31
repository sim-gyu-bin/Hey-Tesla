package com.heytesla.app.ui

import com.heytesla.app.DiagnosticState
import com.heytesla.app.vehicle.ble.FrunkStage
import com.heytesla.app.vehicle.ble.FrunkState
import com.heytesla.app.proximity.ProximityStage
import com.heytesla.app.proximity.ProximityState
import com.heytesla.app.speech.product.ProductVoiceStage
import com.heytesla.app.speech.product.ProductVoiceState
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeRelayPresentationTest {
    private val ready = DiagnosticState(
        serviceEnabled = true,
        serviceActive = true,
        notificationListenerGranted = true,
        notificationPermission = true,
        productVoiceConsent = true,
        assistant = true,
        microphonePermission = true,
        proximity = ProximityState(stage = ProximityStage.IDLE, notificationListenerConnected = true),
        bluetoothPermission = true,
        frunk = FrunkState(bleKeyPresent = true),
    )

    @Test
    fun waitingAndProximityNearAreDistinct() {
        val waiting = homeRelayPresentation(ready)
        assertEquals(RelaySignal.RADAR, waiting.signal)
        assertEquals(RelayNode.ACTIVE, waiting.proximity)
        assertEquals(RelayNode.OBSERVED, waiting.ble)
        assertEquals(RelayNode.IDLE, waiting.voice)

        val near = homeRelayPresentation(ready.copy(proximity = ready.proximity.copy(stage = ProximityStage.NEAR)))
        assertEquals(RelaySignal.BRIDGE, near.signal)
        assertEquals(RelayNode.OBSERVED, near.proximity)
    }

    @Test
    fun voiceStagesAndBleAckMapHonesty() {
        val near = ready.copy(proximity = ready.proximity.copy(stage = ProximityStage.NEAR))
        assertEquals(
            RelaySignal.LISTENING,
            homeRelayPresentation(near.copy(productVoice = ProductVoiceState(ProductVoiceStage.LISTENING))).signal,
        )
        assertEquals(
            RelaySignal.RECOGNIZING,
            homeRelayPresentation(near.copy(productVoice = ProductVoiceState(ProductVoiceStage.RECOGNIZING))).signal,
        )
        val ack = homeRelayPresentation(
            near.copy(
                frunk = near.frunk.copy(
                    stage = FrunkStage.ACKNOWLEDGED,
                    frunkCommandSent = true,
                    frunkCommandAcknowledged = true,
                ),
            ),
        )
        assertEquals(RelaySignal.FRUNK_ACK, ack.signal)
        assertEquals(RelayNode.OBSERVED, ack.frunk)
        assertEquals(ProductFrunkResult.ACKNOWLEDGED, ack.frunkResult)
    }

    @Test
    fun offAndCleanupFailureSuppressRetainedHighlights() {
        val ackState = ready.copy(
            frunk = ready.frunk.copy(
                stage = FrunkStage.ACKNOWLEDGED,
                frunkCommandSent = true,
                frunkCommandAcknowledged = true,
            ),
        )
        assertEquals(HomeRelayPresentation(), homeRelayPresentation(ackState.copy(serviceEnabled = false)))
        val cleanup = homeRelayPresentation(
            ackState.copy(serviceStopReason = "LOCAL_CLEANUP_FAILED_RESTART_REQUIRED"),
        )
        assertEquals(RelaySignal.ERROR, cleanup.signal)
        assertEquals(RelayNode.IDLE, cleanup.frunk)
    }
}
