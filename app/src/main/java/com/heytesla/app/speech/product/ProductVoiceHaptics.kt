package com.heytesla.app.speech.product

import android.content.Context
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import kotlinx.coroutines.delay

/** Main 직렬 안내 전용. 신호의 전달 여부는 마이크·명령의 허용 조건이 아니다. */
internal class ProductVoiceHaptics(private val enabled: () -> Boolean, private val driver: Driver) {
    enum class Signal(vararg val timings: Long) {
        LISTENING_READY(0, 180, 90, 180), RETRY_LISTENING(0, 120, 80, 120),
        FRUNK_ACK(0, 300), TERMINAL_FAILURE(0, 220, 100, 220);

        val amplitudes = IntArray(timings.size) { if (it % 2 == 0) 0 else 255 }
    }

    interface Driver {
        fun play(signal: Signal): Boolean
        fun cancel()
    }

    class AndroidDriver(private val context: Context) : Driver {
        private val vibrator get() = context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        override fun play(signal: Signal): Boolean {
            val motor = vibrator ?: return false
            if (!motor.hasVibrator()) return false
            val effect = if (motor.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(signal.timings, signal.amplitudes, -1)
            } else VibrationEffect.createWaveform(signal.timings, -1)
            motor.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION))
            return true
        }
        override fun cancel() { vibrator?.cancel() }
    }

    private var userStopped = false
    fun serviceStarted() { userStopped = false }
    fun userOff() {
        userStopped = true
        cancel()
    }

    fun cancel() {
        try { driver.cancel() } catch (_: Exception) { } catch (_: LinkageError) { }
    }

    private fun play(signal: Signal): Boolean {
        if (userStopped || !enabled()) return false
        return try { driver.play(signal) } catch (_: Exception) { false } catch (_: LinkageError) { false }
    }

    fun acknowledged() { play(Signal.FRUNK_ACK) }
    fun finished(failed: Boolean) {
        if (failed) play(Signal.TERMINAL_FAILURE)
    }

    /** AudioRecord 초기화와 callback 등록 후, startRecording 직전. 대기 중 봉인은 마이크에 우선한다. */
    suspend fun beforeRecording(retry: Boolean, allowed: () -> Boolean,
        wait: suspend (Long) -> Unit = { delay(it) }): Boolean {
        if (!allowed()) return false
        val signal = if (retry) Signal.RETRY_LISTENING else Signal.LISTENING_READY
        if (play(signal)) {
            var remaining = signal.timings.sum() + 100L
            while (remaining > 0) {
                val step = minOf(20L, remaining)
                wait(step)
                if (!allowed()) {
                    cancel()
                    return false
                }
                remaining -= step
            }
        }
        return allowed()
    }
}
