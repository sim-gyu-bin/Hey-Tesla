package com.heytesla.app.speech.product

import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.emptyPreferences
import com.heytesla.app.speech.SpeechCommandPhrases
import com.heytesla.app.speech.WakeWordValidator
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProductWakeWordPreferenceTest {
    private fun vocabulary(): WakeWordValidator {
        val pieces = listOf("<unk>", "▁프렁크", "▁열어줘", "▁헤이", "▁테슬라", "▁안녕", "▁자동차")
        return WakeWordValidator.load(pieces.joinToString("\n") { "$it\t-1" }.reader(),
            pieces.mapIndexed { i, p -> "$p $i" }.joinToString("\n").reader())
    }

    @Test fun missingKeyUsesDefaultButReadErrorAndCorruptValueBlockPreloadUntilExplicitSave() = runBlocking {
        val absent = ProductWakeWordPreference({ null }, { error("초기 복원은 쓰지 않음") }, ::vocabulary)
        assertEquals(SpeechCommandPhrases, absent.restore().phrases)
        for (bad in listOf(null, "헤이/테슬라", "헤이 취소", "미지원어")) {
            var stored = bad
            val preference = ProductWakeWordPreference({ stored ?: throw IOException() }, { stored = it }, ::vocabulary)
            val failed = preference.restore()
            assertTrue(failed.wakeWordPreferenceFailed)
            assertNull(failed.phrases)
            val blocked = ProductVoicePreload(failed.phrases)
            blocked.start(this) { error("복원 실패 시 모델을 열면 안 됨") }
            val repaired = preference.save(failed, "  안녕    자동차 ")
            assertEquals("안녕 자동차", stored)
            assertEquals("안녕 자동차/프렁크 열어줘", repaired.phrases?.sherpaHotwords)
            assertEquals(repaired.phrases, preference.restore().phrases)
            assertNull(blocked.take(true))
        }
    }

    @Test fun explicitLegacyWordIsNotMigratedAndBlankSaveSurvivesRestore() = runBlocking {
        var stored = "헤이 테슬라"
        var writes = 0
        val pref = ProductWakeWordPreference({ stored }, { stored = it; writes++ }, ::vocabulary)
        val old = pref.restore()
        assertEquals("헤이 테슬라/프렁크 열어줘", old.phrases?.sherpaHotwords)
        assertEquals(0, writes)
        val saved = pref.save(old, "  ")
        assertEquals("", stored)
        assertEquals(1, writes)
        assertEquals(SpeechCommandPhrases, saved.phrases)
        assertEquals(SpeechCommandPhrases, pref.restore().phrases)
        assertEquals("헤이 테슬라 프렁크 열어줘", old.phrases?.displaySentence)
    }

    @Test fun failedWriteRetainsLastConfirmedWordAndInvalidInputNeverWrites() = runBlocking {
        var writes = 0
        val preference = ProductWakeWordPreference({ "안녕 자동차" }, { writes++; throw IOException() }, ::vocabulary)
        val previous = preference.restore()
        assertNotNull(preference.save(previous, "안녕/자동차").saveError)
        assertEquals(0, writes)
        val failed = preference.save(previous, SpeechCommandPhrases.displayWakeWord)
        assertEquals(1, writes)
        assertNotNull(failed.saveError)
        assertSame(previous.phrases, failed.phrases)
        assertEquals("안녕자동차프렁크열어줘", failed.phrases?.normalizedSentence)
        assertFalse(failed.wakeWordPreferenceFailed)
        assertFalse(failed.pending)
    }

    @Test fun damagedDedicatedFileCanOnlyBeRepairedByAnExplicitValidatedSave() = runBlocking {
        val disk = WakeWordDiskPolicy()
        val corrupt = CorruptionException("damaged")
        assertNull(disk.read(emptyPreferences(), fileExists = false))
        assertThrows(IOException::class.java) { disk.read(emptyPreferences(), fileExists = true) }
        assertThrows(CorruptionException::class.java) { disk.recover(corrupt) }
        val preference = ProductWakeWordPreference(
            read = { disk.read(disk.recover(corrupt), true) },
            write = { value ->
                disk.writeValidated(value) {
                    assertEquals("안녕 자동차", disk.read(disk.recover(corrupt), true))
                }
            }, loadVocabulary = ::vocabulary)
        val failed = preference.restore()
        assertTrue(failed.wakeWordPreferenceFailed)
        assertNull(preference.save(failed, "열지마 취소").phrases)
        assertEquals("안녕 자동차", preference.save(failed, "안녕 자동차").phrases?.displayWakeWord)
        assertThrows(CorruptionException::class.java) { disk.recover(corrupt) }
        Unit
    }

    @Test fun unavailableVocabularyRejectsBothRestoreAndSave() = runBlocking {
        val preference = ProductWakeWordPreference({ null }, { error("모델 누락 상태로 저장") }, { throw IOException() })
        val failed = preference.restore()
        assertTrue(failed.wakeWordPreferenceFailed)
        val result = preference.save(failed, "안녕 자동차")
        assertNull(result.phrases)
        assertNotNull(result.saveError)
        assertTrue(result.wakeWordPreferenceFailed)
    }

    @Test fun requestDuringSaveKeepsPriorPhraseAfterPublication() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val preference = ProductWakeWordPreference({ null }, { started.complete(Unit); finish.await() }, ::vocabulary)
        val previous = preference.restore()
        val save = async { preference.save(previous, "안녕 자동차") }
        started.await()
        val inFlight = ProductVoicePreload(previous.saving().phrases)
        finish.complete(Unit)
        val next = ProductVoicePreload(save.await().phrases)
        assertEquals("프렁크 열어줘", inFlight.phrases?.sherpaHotwords)
        assertEquals("안녕 자동차/프렁크 열어줘", next.phrases?.sherpaHotwords)
    }
}
