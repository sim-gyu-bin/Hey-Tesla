package com.heytesla.app.speech.product

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.heytesla.app.speech.KoreanSpeechFailure
import com.heytesla.app.speech.KoreanSpeechStreamResult
import com.heytesla.app.vehicle.frunk.FrunkVoicePolicy

enum class VoiceEngine { ZIPFORMER, GEMINI_LIVE }

/** Gemini 미사용·종료 후에는 기기에서만 판정한다. 잘린 꼬리는 재해석하지 않는다. */
internal class ProductTranscription(private val now: () -> Long, private val stopped: () -> Boolean) {
    sealed interface Review {
        data object Verified : Review
        data object Rejected : Review
        class FullAudio(val result: KoreanSpeechStreamResult) : Review
    }

    private fun canceled(buffer: ProductUtteranceBuffer) = stopped() ||
        now() - requireNotNull(buffer.startedAt) !in 0 until FrunkVoicePolicy.COMMAND_MS

    fun review(buffer: ProductUtteranceBuffer, owner: ProductVad,
        local: (ProductUtteranceBuffer, () -> Boolean) -> KoreanSpeechStreamResult): Review =
        buffer.withBackupWindow(owner) {
            when {
                buffer.verify() -> Review.Verified
                canceled(buffer) || !buffer.checkBackupSpeech(owner) || canceled(buffer) -> Review.Rejected
                else -> Review.FullAudio(local(buffer) { canceled(buffer) })
            }
        }

    fun decode(buffer: ProductUtteranceBuffer, owner: ProductVad,
        local: (ProductUtteranceBuffer, () -> Boolean) -> KoreanSpeechStreamResult): KoreanSpeechStreamResult {
        check(buffer.verifiedBy(owner))
        if (canceled(buffer)) return KoreanSpeechStreamResult(null, KoreanSpeechFailure.CANCELED,
            0L, null, 0, false, true, false)
        return local(buffer) { canceled(buffer) }
    }

    companion object {
        fun online(context: Context): Boolean {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val network = manager.activeNetwork ?: return false
            val caps = manager.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }
}
