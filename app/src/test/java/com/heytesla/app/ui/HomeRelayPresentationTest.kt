package com.heytesla.app.ui

import com.heytesla.app.DiagnosticState
import com.heytesla.app.speech.product.ProductVoiceStage
import com.heytesla.app.speech.product.ProductVoiceState
import com.heytesla.app.vehicle.connection.TeslaConnectionStage
import com.heytesla.app.vehicle.connection.TeslaConnectionState
import com.heytesla.app.vehicle.protocol.TeslaGear
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeRelayPresentationTest {
    private val running = DiagnosticState(
        bleDetectionEnabled = true, observationServiceRunning = true, bleFieldTrialActive = true,
        bleFieldScanRunning = true, bluetoothPermission = true, bluetoothScanPermission = true,
        locationPermission = true, notificationPermission = true, productVoiceConsent = true,
        assistant = true, microphonePermission = true,
    )
    private val parked = TeslaConnectionState(TeslaConnectionStage.MONITORING, TeslaGear.P, parkFresh = true)

    @Test fun storedOnDoesNotConfirmDetectionAndAdvertisementDoesNotConfirmPark() {
        val down = homeRelayPresentation(running.copy(observationServiceRunning = false))
        assertEquals(RelaySignal.WARNING, down.signal)
        assertEquals(RelayNode.BLOCKED, down.detection)
        val starting = homeRelayPresentation(running.copy(observationStartPending = true))
        assertEquals(RelaySignal.RADAR, starting.signal)
        assertEquals(RelayNode.ACTIVE, starting.detection)
        val advertisement = homeRelayPresentation(running.copy(bleFieldCandidateCount = 7))
        assertEquals(RelaySignal.RADAR, advertisement.signal)
        assertEquals(RelayNode.ACTIVE, advertisement.detection)
        assertEquals(RelayNode.IDLE, advertisement.connection)
        assertEquals(RelayNode.IDLE, advertisement.voice)
        val present = homeRelayPresentation(running.copy(present = true, bleFieldCandidateCount = 7))
        assertEquals(RelayNode.OBSERVED, present.detection)
        assertEquals(RelayNode.IDLE, present.connection)
        assertEquals(RelayNode.IDLE, present.voice)
    }

    @Test fun connectionAndWakeIgnoreRetainedPAndVoice() {
        for (stage in listOf(TeslaConnectionStage.PREPARING, TeslaConnectionStage.CONNECTING,
            TeslaConnectionStage.CHECKING_VEHICLE, TeslaConnectionStage.WAKING_VEHICLE,
            TeslaConnectionStage.AUTHENTICATING)) {
            val relay = homeRelayPresentation(running.copy(vehicleConnection = parked.copy(stage = stage),
                productVoice = ProductVoiceState(ProductVoiceStage.LISTENING)))
            assertEquals(stage.name, RelaySignal.BRIDGE, relay.signal)
            assertEquals(stage.name, RelayNode.OBSERVED, relay.detection)
            assertEquals(stage.name, RelayNode.ACTIVE, relay.connection)
            assertEquals(stage.name, RelayNode.IDLE, relay.voice)
        }
    }

    @Test fun staleOrNonParkNeverContinuesIntoVoice() {
        for (connection in listOf(parked.copy(parkFresh = false), parked.copy(gear = TeslaGear.D))) {
            val relay = homeRelayPresentation(running.copy(vehicleConnection = connection,
                productVoice = ProductVoiceState(ProductVoiceStage.LISTENING)))
            assertEquals(RelaySignal.BRIDGE, relay.signal)
            assertEquals(RelayNode.BLOCKED, relay.connection)
            assertEquals(RelayNode.IDLE, relay.voice)
        }
    }

    @Test fun voicePreparationCaptureAndDecodeUseDifferentSignals() {
        for ((stage, signal) in listOf(ProductVoiceStage.PREPARING to RelaySignal.VOICE_PREPARING,
            ProductVoiceStage.LISTENING to RelaySignal.LISTENING,
            ProductVoiceStage.RECOGNIZING to RelaySignal.RECOGNIZING,
            ProductVoiceStage.COMMAND_READY to RelaySignal.RECOGNIZING)) {
            val relay = homeRelayPresentation(running.copy(vehicleConnection = parked,
                productVoice = ProductVoiceState(stage)))
            assertEquals(stage.name, signal, relay.signal)
            assertEquals(stage.name, RelayNode.OBSERVED, relay.connection)
            assertEquals(stage.name, if (stage == ProductVoiceStage.COMMAND_READY) RelayNode.OBSERVED
                else RelayNode.ACTIVE, relay.voice)
            assertEquals(stage.name, RelayNode.IDLE, relay.frunk)
        }
    }

    @Test fun sdkSendAckAndBodyReportNeverPromoteEachOtherOrPark() {
        val execution = parked.copy(stage = TeslaConnectionStage.EXECUTING, parkFresh = false)
        val sent = homeRelayPresentation(running.copy(vehicleConnection = execution.copy(frunkCommandSent = true)))
        assertEquals(RelaySignal.FRUNK_SENT, sent.signal)
        assertEquals(RelayNode.ACTIVE, sent.frunk)
        val ack = homeRelayPresentation(running.copy(vehicleConnection = execution.copy(frunkCommandSent = true,
            frunkCommandAcknowledged = true)))
        assertEquals(RelaySignal.FRUNK_ACK, ack.signal)
        assertEquals(ProductFrunkResult.ACKNOWLEDGED, ack.frunkResult)
        assertEquals(RelayNode.ACTIVE, ack.connection)
        assertEquals(RelayNode.IDLE, ack.voice)
        val reported = homeRelayPresentation(running.copy(vehicleConnection = execution.copy(
            stage = TeslaConnectionStage.STOPPED, frunkCommandAcknowledged = true, frunkOpenObserved = true)))
        assertEquals(RelaySignal.FRUNK_OPEN_REPORT, reported.signal)
        assertEquals(RelayNode.OBSERVED, reported.frunk)
        assertEquals(RelayNode.IDLE, reported.connection)
    }

    @Test fun offCleanupAndFreshOperationSuppressRetainedFrunkHighlight() {
        val old = parked.copy(stage = TeslaConnectionStage.STOPPED, frunkOpenObserved = true)
        assertEquals(HomeRelayPresentation(), homeRelayPresentation(running.copy(bleDetectionEnabled = false,
            vehicleConnection = old, productVoice = ProductVoiceState(ProductVoiceStage.LISTENING))))
        val cleanup = homeRelayPresentation(running.copy(vehicleConnection = old, teslaKeyCleanupFailed = true))
        assertEquals(RelaySignal.ERROR, cleanup.signal)
        assertEquals(RelayNode.IDLE, cleanup.frunk)
        val next = homeRelayPresentation(running.copy(vehicleConnection = old.copy(stage = TeslaConnectionStage.PREPARING)))
        assertEquals(RelaySignal.BRIDGE, next.signal)
        assertEquals(ProductFrunkResult.NONE, next.frunkResult)
    }

    @Test fun missingPermissionOverridesActiveSignalsWithoutConfirmingNextNode() {
        val missing = homeRelayPresentation(running.copy(vehicleConnection = parked,
            productVoice = ProductVoiceState(ProductVoiceStage.LISTENING), bluetoothScanPermission = false))
        assertEquals(RelaySignal.WARNING, missing.signal)
        assertEquals(RelayNode.BLOCKED, missing.detection)
        assertEquals(RelayNode.BLOCKED, missing.connection)
        assertEquals(RelayNode.IDLE, missing.voice)
        val mic = homeRelayPresentation(running.copy(vehicleConnection = parked, microphonePermission = false))
        assertEquals(RelaySignal.WARNING, mic.signal)
        assertEquals(RelayNode.OBSERVED, mic.connection)
        assertEquals(RelayNode.BLOCKED, mic.voice)
    }
}
