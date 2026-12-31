package com.heytesla.app.speech.product

import com.heytesla.app.speech.product.ProductUtteranceBuffer.Status
import com.heytesla.app.speech.product.ProductVoiceGuardReason.*
import org.junit.Assert.*
import org.junit.Test

class ProductUtteranceBufferTest {
    private class Detector(
        val detect: Int = 4,
        val end: Int = 50,
        val secondarySpeech: (Int) -> Boolean = { it in 5..24 },
    ) : ProductVad {
        var primaryWindows = 0
        var secondaryWindows = 0
        var lastWindow: FloatArray? = null
        override fun reset() { primaryWindows = 0; secondaryWindows = 0 }
        override fun primary(window: FloatArray): ProductVad.State {
            assertEquals(512, window.size)
            lastWindow = window
            return when (++primaryWindows) {
                end -> ProductVad.State.END
                in detect until end -> ProductVad.State.SPEECH
                else -> ProductVad.State.QUIET
            }
        }
        override fun secondary(window: FloatArray) = secondarySpeech(++secondaryWindows)
    }

    private fun ByteArray.tone(startMs: Int, endMs: Int, level: Int = 3000): ByteArray {
        for (i in startMs * 32 until endMs * 32 step 2) {
            this[i] = level.toByte()
            this[i + 1] = (level shr 8).toByte()
        }
        return this
    }

    private fun command() = ByteArray(2112 * 32).tone(100, 960)

    private fun feed(data: ByteArray, detector: Detector = Detector(), chunk: Int = 640,
        size: Int = data.size, fixedTime: Long? = null): ProductUtteranceBuffer {
        val buffer = ProductUtteranceBuffer(detector)
        var offset = 0
        while (offset < size) {
            val n = minOf(chunk, size - offset)
            buffer.append(data, n, fixedTime ?: ((offset + n) / 32L), offset)
            offset += n
        }
        return buffer
    }

    @Test fun longIdleAndPartialReadsKeepOnlyTheLast400msIncludingTheTriggerExactlyOnce() {
        val vad = Detector(detect = 1000, end = 1050)
        val pcm = ByteArray(32_000 * 32) { (it % 119).toByte() }
        val buffer = feed(pcm, vad, chunk = 318, size = pcm.size - 2)
        assertEquals(999, vad.primaryWindows)
        assertEquals(Status.WAITING, buffer.status)
        assertNull(buffer.pcm)
        assertEquals(Status.CAPTURING, buffer.append(pcm, 2, 32_000, pcm.size - 2))
        assertEquals(12_800, buffer.bytes)
        assertArrayEquals(pcm.copyOfRange(pcm.size - 12_800, pcm.size),
            requireNotNull(buffer.pcm).copyOf(buffer.bytes))
        val saved = requireNotNull(buffer.pcm)
        buffer.clear()
        assertTrue(saved.all { it == 0.toByte() })
        assertTrue(requireNotNull(vad.lastWindow).all { it == 0f })
        assertEquals(Status.TRUNCATED, buffer.append(pcm, 2, 32_001))
    }

    @Test fun primaryEndpointFreezesAsrSliceButCannotAuthorizeUntilBothGuardsFinish() {
        val data = command()
        val vad = Detector()
        val buffer = feed(data, vad, chunk = 222, size = data.size - 2)
        assertEquals(Status.CAPTURING, buffer.status)
        assertEquals(50, vad.primaryWindows)
        assertEquals(0, vad.secondaryWindows)
        assertEquals(1600 * 32, buffer.bytes)
        assertEquals(Status.CAPTURING, buffer.append(data, 0, 3000))
        assertEquals(Status.OBSERVED, buffer.append(data, 2, 3001, data.size - 2))
        assertFalse(buffer.verifiedBy(vad))
        assertTrue(buffer.verify())
        assertNull(buffer.guardReason)
        assertTrue(buffer.verifiedBy(vad))
        assertFalse(buffer.verifiedBy(Detector()))
        assertEquals(61, vad.secondaryWindows) // 1960ms, 마지막 미완성 창 제외
        assertEquals(860 * 32, buffer.voicedBytes)
        assertEquals(640 * 32, buffer.silenceBytesAtEnd)
        assertArrayEquals(data.copyOf(1600 * 32), requireNotNull(buffer.pcm).copyOf(buffer.bytes))
        buffer.clear()
        assertFalse(buffer.verifiedBy(vad))
    }

    @Test fun noSyntheticSilenceAtEofAndLoudFinalFrameExtendsObservationBeyond512ms() {
        val normal = command()
        val late = normal.copyOf(2600 * 32).tone(1580, 1600)
        for (data in listOf(normal, late)) {
            val buffer = feed(data, size = data.size - 2)
            assertEquals(Status.CAPTURING, buffer.status)
            assertRejected(buffer, TAIL_OBSERVATION_INCOMPLETE)
            assertEquals(Status.REJECTED, buffer.append(data, 2, 3000))
            assertTrue(feed(data).verify())
        }
    }

    @Test fun resumedSpeechAfter240msIsBlockedEvenAcrossAnIsolatedClick() {
        fun gap(ms: Int) = feed(ByteArray(2112 * 32).tone(100, 400, 600)
            .tone(480, 500, 700).tone(400 + ms, 920, 600))
        assertTrue(gap(220).verify())
        assertRejected(gap(240), INTERNAL_GAP)
        assertRejected(gap(260), INTERNAL_GAP)
    }

    @Test fun relativeLevelAndAbsolutePostEndpointChecksAreIndependent() {
        assertTrue(feed(command().tone(1660, 1720, 749)).verify())
        assertRejected(feed(command().tone(1660, 1720, 750)), TRAILING_RELATIVE_LEVEL)
        assertTrue(feed(command().tone(1660, 1680, 999)).verify())
        assertRejected(feed(command().tone(1660, 1680, 1000)), TRAILING_ABSOLUTE_LEVEL)
        assertRejected(feed(command().tone(100, 960, 400).tone(2000, 2060, 200)), TRAILING_RELATIVE_LEVEL)
        assertTrue(feed(command().tone(100, 960, 400).tone(2000, 2060, 199)).verify())
    }

    @Test fun shortSilenceDetectorRequiresExactlyOneIndependentSpeechRegion() {
        assertRejected(feed(command(), Detector { false }), SECONDARY_NO_SPEECH)
        assertRejected(feed(command(), Detector { it in 4..10 || it in 23..30 }), SECONDARY_MULTIPLE_REGIONS)
    }

    private fun assertRejected(buffer: ProductUtteranceBuffer, reason: ProductVoiceGuardReason) {
        val saved = requireNotNull(buffer.pcm)
        assertFalse(buffer.verify())
        assertEquals(Status.REJECTED, buffer.status)
        assertEquals(reason, buffer.guardReason)
        assertTrue(saved.all { it == 0.toByte() })
        assertNull(buffer.pcm)
    }

    @Test fun missingPrimaryEndpointDoesNotClaimTailObservation() {
        for (size in listOf(0, 1000 * 32)) {
            val buffer = feed(command(), size = size)
            assertFalse(buffer.verify())
            assertEquals(Status.REJECTED, buffer.status)
            assertNull(buffer.guardReason)
            assertNull(buffer.pcm)
        }
    }

    @Test fun idleBeforeTheFourCandidateWindowsDoesNotConsumeCommandTime() {
        val buffer = ProductUtteranceBuffer(Detector(detect = 5))
        val half = ByteArray(512)
        repeat(2) { buffer.append(half, 512, 16L * (it + 1)) }
        buffer.checkTime(15_000)
        repeat(8) { buffer.append(half, 512, 15_000 + 16L * (it + 1)) }
        assertEquals(Status.CAPTURING, buffer.status)
        assertEquals(15_000L, buffer.startedAt)
        assertEquals(Status.CAPTURING, buffer.checkTime(24_999))
        assertEquals(Status.TRUNCATED, buffer.checkTime(25_000))
    }

    @Test fun wallClockIncludesTheFirstPartialCandidateAndTheTailEvenWithEmptyReads() {
        val data = command()
        val stalled = ProductUtteranceBuffer(Detector())
        stalled.append(data, 2, 0)
        repeat(8) { stalled.append(data, 640, 10_000) }
        assertEquals(Status.TRUNCATED, stalled.status)
        assertNull(stalled.pcm)
        val pending = feed(data, size = data.size - 2)
        assertEquals(0L, pending.startedAt)
        assertEquals(Status.CAPTURING, pending.checkTime(9999))
        val previouslyCaptured = requireNotNull(pending.pcm)
        assertEquals(Status.TRUNCATED, pending.append(data, 2, 10_000))
        assertTrue(previouslyCaptured.all { it == 0.toByte() })
        assertFalse(pending.verify())
        assertNull(pending.guardReason)
        assertNull(pending.pcm)
    }

    @Test fun pcmLimitAndTailOverflowAreTerminalEvenWhenDeliveredFasterThanRealTime() {
        val data = ByteArray(320_000).tone(0, 10_000, -32768)
        for (end in listOf(500, 300)) {
            val buffer = feed(data, Detector(end = end), fixedTime = 20)
            assertEquals(Status.TRUNCATED, buffer.status)
            assertNull(buffer.pcm)
            assertFalse(buffer.verify())
            assertEquals(Status.TRUNCATED, buffer.append(data, 640, 21))
        }
    }

    @Test fun clockReversalAndClearCannotResurrectPartialPcm() {
        for (size in listOf(0, 2, 6400)) {
            val data = command()
            val buffer = feed(data, size = size, fixedTime = 1000)
            buffer.checkTime(1000)
            assertEquals(Status.CLOCK_REVERSED, buffer.checkTime(999))
            assertNull(buffer.pcm)
            assertEquals(Status.CLOCK_REVERSED, buffer.append(data, 640, 1001))
        }
        assertEquals(Status.CLOCK_REVERSED, ProductUtteranceBuffer(Detector()).checkTime(-1))
    }
}
