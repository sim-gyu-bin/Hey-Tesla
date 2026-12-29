package com.heytesla.app.ui

import com.heytesla.app.DiagnosticState
import com.heytesla.app.fleet.FleetAuthStatus
import com.heytesla.app.fleet.FleetConfigStatus
import com.heytesla.app.fleet.FleetStage
import com.heytesla.app.fleet.FleetState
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
        fleet = FleetState(configStatus = FleetConfigStatus.READY, authStatus = FleetAuthStatus.SIGNED_IN),
    )

    @Test
    fun waitingAndProximityNearAreDistinct() {
        val waiting = homeRelayPresentation(ready)
        assertEquals(RelaySignal.RADAR, waiting.signal)
        assertEquals(RelayNode.ACTIVE, waiting.proximity)
        assertEquals(RelayNode.OBSERVED, waiting.fleet)
        assertEquals(RelayNode.IDLE, waiting.voice)

        val near = homeRelayPresentation(ready.copy(proximity = ready.proximity.copy(stage = ProximityStage.NEAR)))
        assertEquals(RelaySignal.BRIDGE, near.signal)
        assertEquals(RelayNode.OBSERVED, near.proximity)
    }

    @Test
    fun voiceStagesAndFleetAckMapHonesty() {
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
                fleet = near.fleet.copy(
                    stage = FleetStage.ACKNOWLEDGED,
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
            fleet = ready.fleet.copy(
                stage = FleetStage.ACKNOWLEDGED,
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
