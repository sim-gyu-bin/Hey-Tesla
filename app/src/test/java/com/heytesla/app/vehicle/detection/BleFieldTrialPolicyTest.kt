package com.heytesla.app.vehicle.detection

import com.heytesla.app.vehicle.ble.BleProbeState
import com.heytesla.app.vehicle.ble.BleProbeStatus

import org.altbeacon.beacon.Settings.ForegroundServiceScanStrategy
import org.altbeacon.beacon.Settings.ForegroundServiceScanStrategy.NotificationSource
import org.junit.Assert.*
import org.junit.Test

class BleFieldTrialPolicyTest {
    @Test fun changingNotificationSourceRequiresReconfiguringTheForegroundService() {
        val own = ForegroundServiceScanStrategy(NotificationSource.NEW, 102)
        val shared = ForegroundServiceScanStrategy(NotificationSource.EXISTING_NOTIFICATION_OR_EXCEPTION, 102)
        assertEquals(0, own.compareTo(own.clone()))
        assertNotEquals(0, own.compareTo(shared))
        assertNotEquals(0, shared.compareTo(own))
    }
    @Test fun yieldRequiresNewRadioSampleNotATimerOrDelayedDelivery() {
        var time = 1_000L
        val p = BleFieldTrialPolicy({ time })
        p.scanAvailabilityChanged(true)
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        assertFalse(p.waitingForDeparture)
        assertFalse(p.localGattActive)
        time = 5_000
        assertNull(p.tick().startAttempt)
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, 4_999).startAttempt)
        assertNull(p.signal(BleEvidenceSignal.BT_CONNECTED, time).startAttempt)
        assertEquals(1L, p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, ++time).startAttempt)
        assertEquals(1L, p.attemptCount)
    }

    @Test fun stoppedExpiredOrInterruptedScanNeverResumesAnOldYield() {
        for (loss in listOf("off", "scan", "expiry", "late-timer")) {
            var time = 1_000L
            val p = BleFieldTrialPolicy({ time })
            p.scanAvailabilityChanged(true)
            p.signal(BleEvidenceSignal.FILTERED_SCAN, time)
            time += 2_000
            when (loss) {
                "off" -> p.stop()
                "scan" -> p.scanAvailabilityChanged(false)
            }
            time = 11_000
            if (loss != "late-timer") p.tick()
            p.scanAvailabilityChanged(true)
            assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, 6_000).startAttempt)
            assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
            assertEquals(0L, p.attemptCount)
            time += 4_000
            assertEquals(if (loss == "off") null else 1L, p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        }
    }

    @Test fun delayedAdvertisementBeforeDepartureCutoffCannotCreateAnotherServiceSession() {
        for (timerRan in listOf(false, true)) {
            var time = 1_000L
            val p = BleFieldTrialPolicy({ time })
            p.scanAvailabilityChanged(true)
            assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
            time += 4_000
            val attempt = checkNotNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
            p.finished(attempt, BleProbeState(status = BleProbeStatus.BLOCKED,
                reason = "PRODUCT_VOICE_CONSENT_REQUIRED", localClosed = true), true)
            time = 16_000
            if (timerRan) p.tick()
            // 10초 기한보다 앞선 실제 수신값: 전달이 늦었을 뿐 차량 이탈·재접근이 아니다.
            assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, 14_500).startAttempt)
            assertTrue(p.present)
            assertEquals(1L, p.candidateCount)
            assertEquals(1L, p.attemptCount)
            time = 25_000
            p.tick()
            assertFalse(p.present)
            assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
            time += 4_000
            assertEquals(2L, p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        }
    }

    @Test fun serviceConnectionRequiresFreshAdvertisementFromCurrentRunningScan() {
        var time = 20_000L
        val p = BleFieldTrialPolicy({ time })
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        p.scanAvailabilityChanged(true)
        for (signal in BleEvidenceSignal.entries.filter { it != BleEvidenceSignal.FILTERED_SCAN }) {
            assertNull(p.signal(signal, time).startAttempt)
        }
        for (received in listOf(0L, time - 1, time + 1)) {
            assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, received).startAttempt)
        }
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        time += 4_000
        assertEquals(1L, p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        repeat(10) { assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt) }
        assertEquals(2L, p.acceptedAdvertisementCount)
        assertEquals(1L, p.candidateCount)
    }

    @Test fun serviceConnectionPauseAndResumeCannotBecomeDepartureOrRetry() {
        var time = 1_000L
        val p = BleFieldTrialPolicy({ time })
        p.scanAvailabilityChanged(true)
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        time += 4_000
        val first = checkNotNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        p.scanAvailabilityChanged(false)
        time += 5_000
        p.finished(first, BleProbeState(status = BleProbeStatus.FAILED,
            reason = "GATT_CONNECT_FAILED", localClosed = true), true)
        time += 3_600_000
        assertNull(p.tick().startAttempt)
        assertNull(p.nextWakeAt)
        assertTrue(p.present)
        assertTrue(p.waitingForDeparture)
        p.scanAvailabilityChanged(true)
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time - 1).startAttempt)
        repeat(20) {
            time += 1_000
            for (signal in BleEvidenceSignal.entries) assertNull(p.signal(signal, time).startAttempt)
        }
        assertEquals(1L, p.attemptCount)
        time += BleFieldTrialPolicy.READ_START_FRESH_MS
        assertNull(p.tick().startAttempt)
        assertFalse(p.present)
        time++
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        time += 4_000
        assertEquals(2L, p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        p.finished(first, BleProbeState(status = BleProbeStatus.COMPLETE, localClosed = true), true)
        assertEquals(2L, p.currentAttempt)
        assertEquals(2L, p.candidateCount)
    }

    @Test fun renewalGapCannotRearmAnApproachAtTheDepartureBoundary() {
        var time = 1_000L
        val p = BleFieldTrialPolicy({ time })
        p.scanAvailabilityChanged(true)
        p.signal(BleEvidenceSignal.FILTERED_SCAN, time)
        time += 4_000
        val attempt = checkNotNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        p.finished(attempt, BleProbeState(status = BleProbeStatus.COMPLETE, localClosed = true), true)
        time += 9_800
        p.scanAvailabilityChanged(false, renewing = true)
        time += 500
        p.tick()
        assertNull(p.nextWakeAt)
        p.scanAvailabilityChanged(true)
        assertEquals(time + 200, p.nextWakeAt)
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        time += 4_000
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        assertTrue(p.waitingForDeparture)
        assertEquals(1L, p.candidateCount)
    }

    @Test fun renewalPreservesYieldButCannotExtendFreshnessOrSurviveAnExplicitStop() {
        for (scenario in listOf("short", "expired", "stop")) {
            var time = 1_000L
            val p = BleFieldTrialPolicy({ time })
            p.scanAvailabilityChanged(true)
            p.signal(BleEvidenceSignal.FILTERED_SCAN, time)
            time += 3_800
            p.scanAvailabilityChanged(false, renewing = true)
            if (scenario == "stop") p.scanAvailabilityChanged(false)
            time += if (scenario == "expired") 7_000 else 500
            assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
            p.scanAvailabilityChanged(true)
            assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time - 1).startAttempt)
            assertEquals(if (scenario == "short") 1L else null,
                p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        }
    }

    @Test fun serviceConnectionOnlyObservedScanTimeCountsTowardDeparture() {
        var time = 1_000L
        val p = BleFieldTrialPolicy({ time })
        p.scanAvailabilityChanged(true)
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        time += 4_000
        val attempt = checkNotNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        p.scanAvailabilityChanged(false)
        p.finished(attempt, BleProbeState(status = BleProbeStatus.COMPLETE, localClosed = true), true)
        p.scanAvailabilityChanged(true)
        time += 4_000
        p.scanAvailabilityChanged(false)
        time += 60_000
        p.tick()
        assertTrue(p.present)
        p.scanAvailabilityChanged(true)
        time += 5_999
        p.tick()
        assertTrue(p.present)
        time++
        p.tick()
        assertFalse(p.present)
        assertEquals(1L, p.attemptCount)
    }

    @Test fun serviceInitialBudgetEndsUnlessCurrentOwnerEntersMonitoring() {
        for (monitoring in listOf(false, true)) {
            var time = 1_000L
            val p = BleFieldTrialPolicy({ time })
            p.scanAvailabilityChanged(true)
            assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
            time += 4_000
            val attempt = checkNotNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
            p.scanAvailabilityChanged(false)
            p.serviceMonitoring(attempt + 1)
            assertEquals(185_000L, p.attemptDeadline)
            if (monitoring) p.serviceMonitoring(attempt)
            time = 185_000
            assertEquals(if (monitoring) null else attempt, p.tick().cancelAttempt)
            if (monitoring) {
                time += 3_600_000
                assertNull(p.tick().cancelAttempt)
                assertEquals(attempt, p.currentAttempt)
            }
            p.stop()
            assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
            p.finished(attempt, BleProbeState(status = BleProbeStatus.CANCELED, localClosed = true), true)
            assertNull(p.currentAttempt)
            assertFalse(p.accepting)
        }
    }

    @Test fun serviceCleanupFailureRetainsExactAttemptDespiteLateCloseOrScanResume() {
        var time = 1_000L
        val p = BleFieldTrialPolicy({ time })
        p.scanAvailabilityChanged(true)
        assertNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        time += 4_000
        val attempt = checkNotNull(p.signal(BleEvidenceSignal.FILTERED_SCAN, time).startAttempt)
        p.scanAvailabilityChanged(false)
        p.finished(attempt, BleProbeState(status = BleProbeStatus.CLEANUP_FAILED), false)
        assertTrue(p.leaseRetained)
        assertFalse(p.accepting)
        p.finished(attempt, BleProbeState(status = BleProbeStatus.COMPLETE, localClosed = true), true)
        p.scanAvailabilityChanged(true)
        time += 3_600_000
        for (signal in BleEvidenceSignal.entries) assertNull(p.signal(signal, time).startAttempt)
        assertNull(p.tick().startAttempt)
        assertEquals(attempt, p.currentAttempt)
        assertEquals(1L, p.attemptCount)
    }

}
