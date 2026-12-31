package com.heytesla.app.speech

import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.heytesla.app.R
import com.heytesla.app.speech.product.ProductUtteranceBuffer
import com.heytesla.app.speech.product.ProductVoiceModels
import com.heytesla.app.vehicle.frunk.FrunkVoicePolicy
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test

/**
 * ADB 개발 전용: 저장 PCM → Android 온디바이스 SpeechRecognizer(ko-KR) → 결과 파일·logcat.
 * 마이크·차량 런타임을 호출하지 않는다.
 */
class SpeechRecordingReplayDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /**
     * 제품과 같은 수집·거절·디코드 경로. 원본 끝을 무음으로 보충하지 않는다.
     * 별도 반입한 백업은 productBackup=true로만 선택한다. 결과 파일·차량 gate는 만들지 않는다.
     */
    @Test fun replayProduct() {
        val backup = InstrumentationRegistry.getArguments().getString("productBackup") == "true"
        val store = if (backup) SpeechRecordingStore(File(context.noBackupFilesDir, "product-voice-replay"))
            else SpeechRecordingStore(context)
        val recordings = store.list().asReversed()
        val before = Debug.getPss()
        val preparation = ProductVoiceModels.prepare(context, SystemClock::elapsedRealtime, SpeechCommandPhrases,
            deferLocal = false) { false }
        val owner = requireNotNull(preparation.owner) { "모델 준비 실패: ${preparation.failure}" }
        try {
            Log.i(TAG, "product count=${recordings.size} loadMs=${preparation.loadMs} " +
                "beforePssKb=$before loadedPssKb=${Debug.getPss()}")
            val silence = ByteArray(ProductUtteranceBuffer.BYTES_PER_SECOND)
            assertFalse(reportProduct(owner, "silence", silence))
            for ((index, info) in recordings.withIndex()) {
                val recording = store.load(info.id)
                try {
                    reportProduct(owner, "R${index + 1} source=${info.source}", recording.pcm)
                } finally {
                    recording.pcm.fill(0)
                }
            }
        } finally {
            val cleanup = owner.close()
            assertTrue(cleanup.streamCleanupConfirmed && cleanup.recognizerCleanupConfirmed)
            Log.i(TAG, "product cleanupMs=${cleanup.cleanupMs} closedPssKb=${Debug.getPss()}")
        }
        if (backup) assertTrue("반입한 완료 녹음 없음", recordings.isNotEmpty())
    }

    private fun reportProduct(owner: ProductVoiceModels, label: String, pcm: ByteArray): Boolean {
        val utterance = ProductUtteranceBuffer(owner)
        try {
            val started = SystemClock.elapsedRealtime()
            var offset = 0
            while (offset < pcm.size && (utterance.status == ProductUtteranceBuffer.Status.WAITING ||
                    utterance.status == ProductUtteranceBuffer.Status.CAPTURING)) {
                val count = minOf(ProductUtteranceBuffer.CHUNK_BYTES, pcm.size - offset)
                val sampleMs = (offset + count) * 1000L / ProductUtteranceBuffer.BYTES_PER_SECOND
                utterance.append(pcm, count, sampleMs, offset)
                offset += count
            }
            val collected = SystemClock.elapsedRealtime()
            val captureStatus = utterance.status
            val verified = utterance.verify()
            val checked = SystemClock.elapsedRealtime()
            val decoded = if (verified) owner.decode(utterance) { false } else null
            val finished = SystemClock.elapsedRealtime()
            if (decoded != null) {
                assertNull(decoded.failure)
                assertTrue(decoded.streamCleanupConfirmed && decoded.decodeCompleted)
                assertEquals(utterance.bytes, decoded.consumedBytes)
            }
            val matched = decoded?.text?.let {
                it.length <= SpeechCommandParser.MAX_NORMALIZED_LENGTH &&
                    SpeechCommandParser.normalize(it) == SpeechCommandPhrases.normalizedSentence
            } == true
            val audioMs = offset * 1000L / ProductUtteranceBuffer.BYTES_PER_SECOND
            val candidateMs = utterance.startedAt?.let { audioMs - it + (finished - collected) }
            Log.i(TAG, "product $label capture=$captureStatus verified=$verified matched=$matched " +
                "audioMs=$audioMs vadMs=${collected - started} guardMs=${checked - collected} " +
                "decodeMs=${decoded?.decodeMs} candidateMs=$candidateMs pssKb=${Debug.getPss()}")
            return verified
        } finally {
            utterance.clear()
        }
    }

    @Test fun replaySavedRecording() {
        val id = InstrumentationRegistry.getArguments().getString("recordingId")
        assumeNotNull(id)
        val store = SpeechRecordingStore(context)
        val recording = store.load(requireNotNull(id))
        val started = SystemClock.elapsedRealtime()
        try {
            val result = recognize(recording.pcm, recording.pcm.size)
            store.saveResult(recording.info.id, result.candidates.firstOrNull()?.text, result.failure,
                SystemClock.elapsedRealtime() - started)
            assertEquals(recording.pcm.size, result.acceptedBytes)
        } finally {
            recording.pcm.fill(0)
        }
    }

    @Test fun savedSyntheticSpeechDecodesIdentically() {
        val pcm = ByteArray(SpeechMicCapture.MAX_BYTES)
        try {
            val size = context.resources.openRawResource(R.raw.speech_trial_ko).use {
                SpeechPcmFixture.read(it, pcm) { false }
            }
            val store = SpeechRecordingStore(context)
            val info = store.save(pcm, size, "SYNTHETIC_FIXTURE")
            val restored = store.load(info.id)
            try {
                assertArrayEquals("파일 보관·복원 중 PCM 변형", pcm.copyOf(size), restored.pcm)
                val direct = recognize(pcm, size)
                val started = SystemClock.elapsedRealtime()
                val replay = recognize(restored.pcm, restored.pcm.size)
                assertNull(direct.failure)
                assertNull(replay.failure)
                assertEquals(size, direct.acceptedBytes)
                assertEquals(size, replay.acceptedBytes)
                assertTrue("합성 음성에서 후보 없음", replay.candidates.isNotEmpty())
                store.saveResult(info.id, replay.candidates.first().text, replay.failure,
                    SystemClock.elapsedRealtime() - started)
            } finally { restored.pcm.fill(0) }
        } finally { pcm.fill(0) }
    }

    /**
     * 보관 녹음 전체와 합성 fixture를 실제 프렁크 문법 게이트에 넣어 logcat(HTSTT)에만 남긴다. 결과 파일은 바꾸지 않는다.
     * sherpa-onnx 그림자 인식은 원문 없이 일치·판정·시간만 남긴다.
     */
    @Test fun replayAll() {
        val store = SpeechRecordingStore(context)
        val pcm = ByteArray(SpeechMicCapture.MAX_BYTES)
        try {
            val size = context.resources.openRawResource(R.raw.speech_trial_ko).use {
                SpeechPcmFixture.read(it, pcm) { false }
            }
            report("fixture", pcm, size)
        } finally { pcm.fill(0) }
        for (info in store.list().sortedBy { it.id }) {
            val recording = store.load(info.id)
            try { report("saved", recording.pcm, recording.pcm.size) } finally { recording.pcm.fill(0) }
        }
    }

    private fun report(name: String, pcm: ByteArray, size: Int) {
        val result = recognize(pcm, size)
        val texts = AndroidPcmRecognizer.texts(result.candidates)
        val scores = AndroidPcmRecognizer.scores(result.candidates)
        val gate = FrunkVoicePolicy(deadline = Long.MAX_VALUE, startedAtElapsedMs = 0L)
        val accepted = result.failure == null &&
            gate.command(1L, SpeechTrialMode.DIRECT_MIC, final = true, candidates = texts, confidence = scores)
        Log.i(TAG, "$name segments=${result.segments.size} candidateCount=${texts.size} " +
            "matched=${texts.any { SpeechCommandParser.normalize(it) == SpeechCommandPhrases.normalizedSentence }} " +
            "failure=${result.failure} " +
            "accepted=$accepted reason=${gate.reason} cleanup=${result.cleanupFailures}")
        assertEquals("$name 정리 실패", emptyList<String>(), result.cleanupFailures)
        val shadow = KoreanSpeechRecognizer.decode(context, pcm, size, SpeechCommandPhrases)
            .shadowTranscript().judged(SpeechCommandPhrases)
        Log.i(TAG, "$name shadow matched=${shadow.matched} decision=${shadow.decision} empty=${shadow.text.isNullOrEmpty()} " +
            "failure=${shadow.failure} loadMs=${shadow.loadMs} decodeMs=${shadow.decodeMs}")
        assertNull("$name 그림자 인식 실패", shadow.failure)
    }

    private fun recognize(pcm: ByteArray, size: Int): AndroidPcmResult = runBlocking {
        AndroidPcmRecognizer(context).recognize(pcm, size, RECOGNITION_TIMEOUT_MS) { false }
    }

    private companion object {
        const val TAG = "HTSTT"
        const val RECOGNITION_TIMEOUT_MS = 30_000L
    }
}
