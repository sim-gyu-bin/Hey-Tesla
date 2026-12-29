package com.heytesla.app.ui

import com.heytesla.app.DiagnosticState
import com.heytesla.app.fleet.FleetAuthStatus
import com.heytesla.app.fleet.FleetConfigStatus
import com.heytesla.app.fleet.FleetStage
import com.heytesla.app.fleet.FleetState
import com.heytesla.app.proximity.ProximityStage
import com.heytesla.app.proximity.ProximityState
import com.heytesla.app.speech.product.ProductVoiceGuardReason
import com.heytesla.app.speech.product.ProductVoiceStage
import com.heytesla.app.speech.product.ProductVoiceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleServicePresentationTest {
    private fun listening() = DiagnosticState(
        serviceEnabled = true,
        serviceActive = true,
        notificationListenerGranted = true,
        notificationPermission = true,
        productVoiceConsent = true,
        assistant = true,
        microphonePermission = true,
        proximity = ProximityState(stage = ProximityStage.NEAR, notificationListenerConnected = true, phoneKeyConnected = true),
        fleet = FleetState(configStatus = FleetConfigStatus.READY, authStatus = FleetAuthStatus.SIGNED_IN),
        productVoice = ProductVoiceState(stage = ProductVoiceStage.LISTENING),
    )

    @Test
    fun completedNoMatchOrEmptyIsVisibleOnlyInCurrentListeningNotification() {
        for ((outcome, expected) in listOf(
            "GRAMMAR_NO_MATCH" to "명령 불일치 · 음성 대기",
            "EMPTY" to "음성 확인 안 됨 · 음성 대기",
            "TRUNCATED" to "발화 잘림 · 다시 말해 주세요",
        )) {
            val current = listening().copy(productVoiceRecognitionOutcome = outcome)
            val result = vehicleServicePresentation(current)
            assertEquals(VehicleServiceStatus.LISTENING, result.kind)
            assertTrue(result.text.contains(expected))
            assertTrue(vehicleServiceNotificationText(current).contains(expected))
            assertTrue(productMicrophoneNotificationText(current.productVoice, outcome).contains(expected))
            for (stage in ProductVoiceStage.entries.filter { it != ProductVoiceStage.LISTENING }) {
                val next = current.copy(productVoice = ProductVoiceState(stage))
                assertFalse(vehicleServiceNotificationText(next).contains(expected))
                assertFalse(productMicrophoneNotificationText(next.productVoice, outcome).contains(expected))
            }
        }
    }

    @Test
    fun arbitraryRecognitionOutcomeCannotReachEitherNotification() {
        val text = "SYNTHETIC_PRIVATE_NOT_A_FIXED_OUTCOME"
        val current = listening().copy(productVoiceRecognitionOutcome = text)
        assertFalse(vehicleServiceNotificationText(current).contains(text))
        assertFalse(productMicrophoneNotificationText(current.productVoice, text).contains(text))
    }

    @Test
    fun rejectedUtteranceNeverPresentsListeningOrSuccessfulRecognition() {
        for (reason in ProductVoiceGuardReason.entries) {
            val stopped = listening().copy(
                productVoice = ProductVoiceState(ProductVoiceStage.STOPPED, reason.code),
            )
            val result = vehicleServicePresentation(stopped)
            assertEquals(VehicleServiceStatus.VOICE_FAILED, result.kind)
            assertTrue(result.text.contains("음성 명령 중지"))
        }
    }

    @Test
    fun offCleanupAndMissingFleetAuthSuppressListening() {
        assertEquals(VehicleServiceStatus.OFF, vehicleServicePresentation(listening().copy(serviceEnabled = false)).kind)
        assertEquals(VehicleServiceStatus.STOPPED, vehicleServicePresentation(listening().copy(serviceActive = false)).kind)
        assertEquals(
            VehicleServiceStatus.BLOCKED,
            vehicleServicePresentation(listening().copy(fleet = FleetState(configStatus = FleetConfigStatus.UNCONFIGURED))).kind,
        )
        assertEquals(
            VehicleServiceStatus.BLOCKED,
            vehicleServicePresentation(
                listening().copy(fleet = FleetState(configStatus = FleetConfigStatus.READY, authStatus = FleetAuthStatus.SIGNED_OUT)),
            ).kind,
        )
        assertEquals(
            VehicleServiceStatus.CONSENT_REQUIRED,
            vehicleServicePresentation(listening().copy(productVoiceConsent = false)).kind,
        )
        assertEquals(
            VehicleServiceStatus.ASSISTANT_REQUIRED,
            vehicleServicePresentation(listening().copy(assistant = false)).kind,
        )
        assertEquals(
            VehicleServiceStatus.MICROPHONE_REQUIRED,
            vehicleServicePresentation(listening().copy(microphonePermission = false)).kind,
        )
    }

    @Test
    fun fleetExecutionStagesAndTimeoutAreHonest() {
        val base = listening()
        assertEquals(
            VehicleServiceStatus.CHECKING_VEHICLE,
            vehicleServicePresentation(base.copy(fleet = base.fleet.copy(stage = FleetStage.CHECKING_VEHICLE))).kind,
        )
        assertEquals(
            VehicleServiceStatus.WAKING_VEHICLE,
            vehicleServicePresentation(base.copy(fleet = base.fleet.copy(stage = FleetStage.WAKING_VEHICLE))).kind,
        )
        val sending = vehicleServicePresentation(
            base.copy(fleet = base.fleet.copy(stage = FleetStage.SENDING_COMMAND, frunkCommandSent = true)),
        )
        assertEquals(VehicleServiceStatus.EXECUTING, sending.kind)
        assertEquals(ProductFrunkResult.SENT, sending.frunkResult)

        val ack = vehicleServicePresentation(
            base.copy(
                fleet = base.fleet.copy(
                    stage = FleetStage.ACKNOWLEDGED,
                    frunkCommandSent = true,
                    frunkCommandAcknowledged = true,
                    lastLatencyMs = 640L,
                ),
            ),
        )
        assertEquals(ProductFrunkResult.ACKNOWLEDGED, ack.frunkResult)
        assertTrue(ack.frunkDescription.orEmpty().contains("640ms"))

        val timeout = vehicleServicePresentation(
            base.copy(fleet = base.fleet.copy(stage = FleetStage.TIMEOUT_UNKNOWN, frunkCommandSent = true)),
        )
        assertEquals(VehicleServiceStatus.FLEET_FAILED, timeout.kind)
        assertEquals(ProductFrunkResult.TIMEOUT_UNKNOWN, timeout.frunkResult)
        assertTrue(timeout.error)
    }

    @Test
    fun cleanupFailureHasPriorityOverOffAndConsentFailureWarningSurvivesOff() {
        val cleanup = listening().copy(
            serviceEnabled = false,
            productVoice = ProductVoiceState(ProductVoiceStage.FAILED, "LOCAL_CLEANUP_FAILED_RESTART_REQUIRED"),
        )
        assertEquals(VehicleServiceStatus.RESTART_REQUIRED, vehicleServicePresentation(cleanup).kind)
        assertTrue(vehicleServicePresentation(cleanup).error)

        val prefFailed = listening().copy(
            serviceEnabled = false,
            productVoiceConsent = false,
            productVoiceConsentSaveFailed = true,
        )
        val res = vehicleServicePresentation(prefFailed)
        assertEquals(VehicleServiceStatus.OFF, res.kind)
        assertTrue(res.voicePreferenceFailed)
        assertTrue(res.error)
    }
}
