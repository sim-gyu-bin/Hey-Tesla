package com.heytesla.app.speech.product

import com.heytesla.app.speech.KoreanSpeechStreamResult
import com.heytesla.app.speech.SpeechCommandPhrases
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class SyntheticVoiceTurn(
    @Volatile var stopped: Boolean = false,
    private val models: ProductVoiceModels? = null,
    private val speechAtEnd: Boolean = false,
) : ProductVad {
    private var primary = 0
    private var secondary = 0
    var elapsed = 2200L
    var localCalls = 0
    val route = ProductTranscription({ elapsed }) { stopped }
    val buffer = ProductUtteranceBuffer(models ?: this)
    private val pcm = ByteArray(2112 * 32)
    override fun reset() { primary = 0; secondary = 0 }
    override fun primary(window: FloatArray) = when (++primary) {
        50 -> ProductVad.State.END
        in 4..49 -> ProductVad.State.SPEECH
        else -> ProductVad.State.QUIET
    }
    private var guard: ProductVoiceGuardReason? = null
    override fun secondary(window: FloatArray): Boolean {
        secondary++
        if (speechAtEnd && secondary >= 31) return true
        return when (guard) {
            ProductVoiceGuardReason.SECONDARY_NO_SPEECH -> false
            ProductVoiceGuardReason.SECONDARY_MULTIPLE_REGIONS -> secondary in 5..12 || secondary in 19..24
            else -> secondary in 5..24
        }
    }

    fun feed(flag: ProductVoiceGuardReason? = null) {
        guard = flag
        for (i in 100 * 32 until 960 * 32 step 2) {
            if (flag == ProductVoiceGuardReason.INTERNAL_GAP && i in 400 * 32 until 680 * 32) continue
            pcm[i] = 1; pcm[i+1] = 10
        }
        val tailMs = when (flag) {
            ProductVoiceGuardReason.TRAILING_RELATIVE_LEVEL -> 80
            ProductVoiceGuardReason.TRAILING_ABSOLUTE_LEVEL -> 20
            else -> 0
        }
        for (i in 1660 * 32 until (1660 + tailMs) * 32 step 2) pcm[i + 1] = 10
        if (flag != null) pcm[pcm.lastIndex - 1] = 71
        for (offset in pcm.indices step 640) {
            val count = minOf(640, pcm.size - offset)
            buffer.append(pcm, count, (offset + count) / 32L, offset)
        }
    }

    suspend fun decode(): KoreanSpeechStreamResult {
        val original = buffer.pcm
        return route.decode(buffer, models ?: this) { input, canceled ->
            check(!canceled() && input === buffer && input.pcm === original && input.bytes == 1600 * 32)
            check(pcm.copyOf(input.bytes).contentEquals(requireNotNull(input.pcm).copyOf(input.bytes)))
            localCalls++
            models?.decode(input, canceled) ?:
                KoreanSpeechStreamResult(SpeechCommandPhrases.displaySentence, null, 1, 1, input.bytes, true, true, false)
        }
    }
}

class ProductTranscriptionTest {
    @Test fun callAndSilencingResumeOnlyInNormalMode() = runBlocking {
        val modes = listOf(2, 3, 0).iterator()
        val waits = mutableListOf<Long>()
        assertTrue(awaitAudioReady(ProductVoiceSession.SILENCED, { true }, { modes.next() }) { waits.add(it) })
        assertEquals(listOf(1000L, 500L, 500L), waits)
        var active = true
        assertFalse(awaitAudioReady(null, { active }, { 2 }) { active = false })
    }

    @Test fun onlyQuietCompleteGuardUsesWholePcmOnce() {
        for (flag in listOf(ProductVoiceGuardReason.INTERNAL_GAP, ProductVoiceGuardReason.TRAILING_RELATIVE_LEVEL,
            ProductVoiceGuardReason.TRAILING_ABSOLUTE_LEVEL)) {
            val t = SyntheticVoiceTurn()
            t.feed(flag)
            val original = checkNotNull(t.buffer.pcm)
            var calls = 0
            val result = t.route.review(t.buffer, t) { input, canceled ->
                calls++
                assertTrue(input.allowsBackup(t))
                assertFalse(canceled())
                assertEquals(2112 * 32, input.bytes)
                KoreanSpeechStreamResult(SpeechCommandPhrases.displaySentence, null, 1, 1, input.bytes, true, true, false)
            }
            val eligible = flag != ProductVoiceGuardReason.TRAILING_ABSOLUTE_LEVEL
            assertEquals(if (eligible) 1 else 0, calls)
            if (eligible) {
                assertEquals(SpeechCommandPhrases.displaySentence, (result as ProductTranscription.Review.FullAudio).result.text)
            } else assertEquals(ProductTranscription.Review.Rejected, result)
            assertNull(t.buffer.pcm)
            assertTrue(original.all { it == 0.toByte() })
        }
    }

    @Test fun failingBackupWipesAudioAndNeverReopensTheWindow() = runBlocking {
        val t = SyntheticVoiceTurn()
        t.feed(ProductVoiceGuardReason.INTERNAL_GAP)
        val original = checkNotNull(t.buffer.pcm)
        val failure = runCatching { t.route.review(t.buffer, t) { _, _ -> throw IOException() } }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertFalse(t.buffer.allowsBackup(t))
        assertNull(t.buffer.pcm)
        assertTrue(original.all { it == 0.toByte() })
    }

    private fun fillTail(turn: SyntheticVoiceTurn, level: Int): ByteArray {
        val pcm = checkNotNull(turn.buffer.pcm)
        for (i in (2112 - 60) * 32 until 2112 * 32 step 2) {
            val sample = if (i % 4 == 0) level else -level
            pcm[i] = sample.toByte()
            pcm[i + 1] = (sample shr 8).toByte()
        }
        return pcm
    }

    @Test fun tailAndExpirationCannotReachLocalDecode() {
        for (mode in listOf("tail", "speech", "expired", "off")) {
            val t = SyntheticVoiceTurn(speechAtEnd = mode == "speech")
            t.feed(ProductVoiceGuardReason.INTERNAL_GAP)
            val bytes = fillTail(t, if (mode == "tail") 1200 else 400)
            t.stopped = mode == "off"
            if (mode == "expired") t.elapsed += 10_000
            assertEquals(ProductTranscription.Review.Rejected, t.route.review(t.buffer, t) { _, _ -> error(mode) })
            assertTrue(bytes.all { it == 0.toByte() })
        }
    }
}
