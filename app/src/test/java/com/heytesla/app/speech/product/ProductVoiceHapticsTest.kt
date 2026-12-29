package com.heytesla.app.speech.product

import com.heytesla.app.speech.product.ProductVoiceHaptics.Signal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProductVoiceHapticsTest {
    private class Motor : ProductVoiceHaptics.Driver {
        val pulses = mutableListOf<Signal>()
        var canceled = 0
        var failure: Throwable? = null
        var supported = true
        override fun play(signal: Signal): Boolean {
            failure?.let { throw it }
            if (supported) pulses.add(signal)
            return supported
        }
        override fun cancel() {
            canceled++
            failure?.let { throw it }
        }
    }

    @Test fun allPulsesRequestMaximumAmplitudeAndGapsStaySilent() {
        for ((signal, pattern) in mapOf(
            Signal.LISTENING_READY to longArrayOf(0, 180, 90, 180),
            Signal.RETRY_LISTENING to longArrayOf(0, 120, 80, 120),
            Signal.FRUNK_ACK to longArrayOf(0, 300),
            Signal.TERMINAL_FAILURE to longArrayOf(0, 220, 100, 220),
        )) {
            assertArrayEquals(pattern, signal.timings)
            assertArrayEquals(if (signal == Signal.FRUNK_ACK) intArrayOf(0, 255)
                else intArrayOf(0, 255, 0, 255), signal.amplitudes)
        }
    }

    @Test fun readinessAndRetryFinishBeforeRecordingAndDoNotAnnounceAnAck() = runBlocking {
        val motor = Motor()
        val feedback = ProductVoiceHaptics({ true }, motor)
        for (retry in listOf(false, true)) {
            var elapsed = 0L
            val expected = if (retry) Signal.RETRY_LISTENING else Signal.LISTENING_READY
            val canStart = feedback.beforeRecording(retry, { true }) {
                assertEquals(expected, motor.pulses.last())
                elapsed += it
            }
            assertTrue(canStart)
            assertEquals(if (retry) 420L else 550L, elapsed)
        }
        feedback.finished(false)
        assertEquals(listOf(Signal.LISTENING_READY, Signal.RETRY_LISTENING), motor.pulses)
        feedback.acknowledged()
        assertEquals(Signal.FRUNK_ACK, motor.pulses.last())
        feedback.finished(true)
        assertEquals(Signal.TERMINAL_FAILURE, motor.pulses.last())
    }

    @Test fun offAndReadinessLossDuringIsolationPreventRecordingAndOffIsSilent() = runBlocking {
        for (off in listOf(false, true)) {
            val motor = Motor()
            val feedback = ProductVoiceHaptics({ true }, motor)
            var ready = true
            var elapsed = 0L
            assertFalse(feedback.beforeRecording(true, { ready }) {
                elapsed += it
                ready = false
                if (off) feedback.userOff()
            })
            assertTrue(elapsed in 1L..20L)
            assertTrue(motor.canceled > 0)
            feedback.finished(true)
            assertEquals(!off, Signal.TERMINAL_FAILURE in motor.pulses)
            feedback.serviceStarted()
            feedback.finished(true)
            assertEquals(Signal.TERMINAL_FAILURE, motor.pulses.last())
        }
    }

    @Test fun disabledUnsupportedAndFailedVibrationNeverGrantOrBlockAnOtherwiseAllowedStart() = runBlocking {
        val motor = Motor()
        var enabled = false
        val feedback = ProductVoiceHaptics({ enabled }, motor)
        for (failure in listOf(null, SecurityException(), UnsatisfiedLinkError())) {
            motor.failure = failure
            assertFalse(feedback.beforeRecording(false, { false }) { fail() })
            assertTrue(feedback.beforeRecording(false, { true }) { fail() })
            feedback.acknowledged()
            feedback.finished(true)
            feedback.cancel()
            assertTrue(motor.pulses.isEmpty())
            enabled = true
        }
        motor.failure = null
        motor.supported = false
        assertTrue(feedback.beforeRecording(true, { true }) { fail() })
        assertTrue(motor.pulses.isEmpty())
    }
}
