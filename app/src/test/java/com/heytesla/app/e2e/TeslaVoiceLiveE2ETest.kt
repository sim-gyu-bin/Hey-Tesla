package com.heytesla.app.e2e

import com.heytesla.app.speech.product.ProductSpeechGuard
import com.heytesla.app.speech.product.ProductUtteranceBuffer
import com.heytesla.app.speech.product.ProductVad
import com.heytesla.app.speech.product.ProductVoiceGuardReason as Guard
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem

class TeslaVoiceLiveE2ETest {
    @Test fun bundledWavsAreBoundedPcm() {
        for (name in fixtures.keys) check(resource("$name.wav").use(::pcm).size in 32_000..160_000)
    }

    private fun checkGuard(vad: ProductVad, name: String, audio: ByteArray, expected: Set<Guard?>) {
        val buffer = ProductUtteranceBuffer(vad)
        try {
            for (offset in audio.indices step ProductUtteranceBuffer.CHUNK_BYTES) {
                val count = minOf(ProductUtteranceBuffer.CHUNK_BYTES, audio.size - offset)
                if (buffer.append(audio, count, (offset + count) / 32L, offset) ==
                    ProductUtteranceBuffer.Status.OBSERVED
                ) break
            }
            check(buffer.status == ProductUtteranceBuffer.Status.OBSERVED) { "$name ${buffer.status}" }
            val verified = buffer.verify()
            check(buffer.guardReason in expected && verified == (buffer.guardReason == null)) {
                "$name guard=${buffer.guardReason} verified=$verified"
            }
            if (!verified) check(buffer.pcm == null && !buffer.verifiedBy(vad))
            println("VOICE_FIXTURE $name guard=${buffer.guardReason?.name ?: "NONE"} PASS")
        } finally {
            buffer.clear()
            audio.fill(0)
        }
    }

    @Test(timeout = 45_000) fun bundledGuardStatesWithRealSilero() {
        assumeTrue("호스트 Silero 미설정", hostVadRequested())
        HostSilero().use { vad ->
            for ((name, expected) in fixtures) {
                checkGuard(vad, name, resource("$name.wav").use(::pcm), expected)
            }
        }
    }

    @Test(timeout = 45_000) fun noiseAndCancellationAfterPrimaryEndpointStillBlockLocalDecode() {
        assumeTrue("호스트 Silero 미설정", hostVadRequested())
        HostSilero().use { vad ->
            for (name in listOf("frunk_trailing_noise", "frunk_trailing_cancel")) {
                // 원본과 다른 시점에 후행 소리가 시작되는 경우를 확인한다.
                // 두 소리 사이의 무음만 늘려 endpoint 직후의 차단도 독립 검증한다.
                val audio = resource("$name.wav").use(::pcm)
                val split = 1_500 * 32
                val pause = 160 * 32
                val delayed = ByteArray(audio.size + pause)
                audio.copyInto(delayed, endIndex = split)
                audio.copyInto(delayed, destinationOffset = split + pause, startIndex = split)
                audio.fill(0)
                checkGuard(vad, "${name}_delayed", delayed, tail)
            }
        }
    }

    @Test(timeout = 45_000) fun realSileroDistinguishesWeakNoiseFromStrongCutoffOnGuardedWav() {
        assumeTrue("호스트 Silero 미설정", hostVadRequested())
        HostSilero().use { vad ->
            val audio = resource("frunk_internal_gap.wav").use(::pcm)
            for (level in listOf(400, 700, 1000)) {
                val buffer = ProductUtteranceBuffer(vad)
                try {
                    for (offset in audio.indices step ProductUtteranceBuffer.CHUNK_BYTES) {
                        val count = minOf(ProductUtteranceBuffer.CHUNK_BYTES, audio.size - offset)
                        if (buffer.append(audio, count, (offset + count) / 32L, offset) ==
                            ProductUtteranceBuffer.Status.OBSERVED
                        ) break
                    }
                    val pcm = checkNotNull(buffer.pcm)
                    val end = ProductSpeechGuard(pcm, buffer.bytes).requiredBytes
                    val noise = kotlin.random.Random(17)
                    for (i in end - 60 * 32 until end step 2) {
                        val sample = if (noise.nextBoolean()) level else -level
                        pcm[i] = sample.toByte()
                        pcm[i + 1] = (sample shr 8).toByte()
                    }
                    val safe = buffer.withBackupWindow(vad) {
                        check(!buffer.verify())
                        buffer.allowsBackup(vad)
                    }
                    check(buffer.guardReason == Guard.INTERNAL_GAP && safe == (level < 1000)) { "RMS=$level" }
                    check(pcm.all { it == 0.toByte() })
                } finally {
                    buffer.clear()
                }
            }
            audio.fill(0)
        }
    }

    private companion object {
        val tail = setOf(Guard.TRAILING_RELATIVE_LEVEL, Guard.TRAILING_ABSOLUTE_LEVEL)
        val fixtures: Map<String, Set<Guard?>> = mapOf(
            "frunk_clean" to setOf(null),
            "frunk_internal_gap" to setOf(Guard.INTERNAL_GAP),
            "frunk_trailing_noise" to setOf(Guard.TRAILING_RELATIVE_LEVEL),
            "frunk_trailing_cancel" to setOf(Guard.INTERNAL_GAP),
            "negative_trunk" to setOf(null),
            "negative_dont_open" to setOf(null),
        )
        fun hostVadRequested() = java.lang.Boolean.getBoolean("heytesla.realSileroHostTest") ||
            !System.getenv("HEY_TESLA_E2E_PYTHON").isNullOrBlank()
        fun millis() = System.nanoTime() / 1_000_000L
        fun resource(name: String): InputStream = checkNotNull(TeslaVoiceLiveE2ETest::class.java
            .getResourceAsStream("/e2e-audio/$name"))
        fun pcm(input: InputStream): ByteArray = AudioSystem.getAudioInputStream(BufferedInputStream(input)).use { wav ->
            val f = wav.format
            check(f.encoding == AudioFormat.Encoding.PCM_SIGNED && f.sampleRate == 16_000f &&
                f.channels == 1 && f.sampleSizeInBits == 16 && !f.isBigEndian)
            val max = 15 * 32_000
            check(wav.frameLength in 1..(max / 2).toLong())
            wav.readNBytes(wav.frameLength.toInt() * 2).also { check(it.size == wav.frameLength.toInt() * 2) }
        }
    }

    private class HostSilero : ProductVad, AutoCloseable {
        private val worker = ProcessBuilder(
            System.getenv("HEY_TESLA_E2E_PYTHON") ?: "python3", "-B", "-u", "-c",
            resource("silero_bridge.py").bufferedReader().use { it.readText() },
            File("../.local-models/sherpa-assets/silero-vad/silero_vad.int8.onnx").absolutePath,
        ).redirectError(File("/dev/null")).start()
        private val send = DataOutputStream(BufferedOutputStream(worker.outputStream))
        private val receive = BufferedInputStream(worker.inputStream)
        private var closed = false
        private val deadline = millis() + 35_000L

        init {
            try { check(response(15_000) == 'K'.code) }
            catch (e: Exception) { close(); throw e }
        }

        override fun reset() { check(exchange('R') == 'K'.code) }
        override fun primary(window: FloatArray) = when (exchange('P', window)) {
            'S'.code -> ProductVad.State.SPEECH
            'E'.code -> ProductVad.State.END
            'Q'.code -> ProductVad.State.QUIET
            else -> error("SILERO_PROTOCOL")
        }
        override fun secondary(window: FloatArray) = when (exchange('S', window)) {
            'S'.code -> true
            'E'.code, 'Q'.code -> false
            else -> error("SILERO_PROTOCOL")
        }

        private fun exchange(op: Char, window: FloatArray? = null): Int {
            send.writeByte(op.code)
            window?.forEach(send::writeFloat)
            send.flush()
            return response(2_000)
        }

        private fun response(timeoutMs: Long): Int {
            val until = minOf(millis() + timeoutMs, deadline)
            while (receive.available() == 0) {
                check(worker.isAlive && millis() < until) { "SILERO_RESPONSE_TIMEOUT" }
                Thread.sleep(1)
            }
            return receive.read()
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                send.close()
                check(worker.waitFor(2, TimeUnit.SECONDS) && worker.exitValue() == 0) { "SILERO_CLOSE" }
            } finally {
                if (worker.isAlive) worker.destroyForcibly()
                receive.close()
            }
        }
    }
}
