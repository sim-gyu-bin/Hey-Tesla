package com.heytesla.app.speech.product

import com.heytesla.app.speech.KoreanSpeechFailure
import com.heytesla.app.speech.SpeechCommandPhraseSet
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

/** 연결 요청마다 하나. Main에서만 소유권을 옮기고 JNI에는 중단 신호만 전달한다. */
internal class ProductVoicePreload(val phrases: SpeechCommandPhraseSet?) {
    companion object {
        fun deferLocal(status: OpenAiKeyStatus, online: () -> Boolean): Boolean {
            if (status != OpenAiKeyStatus.REGISTERED) return false
            // ConnectivityManager의 권한·Binder 오류는 네트워크 불명이지 JNI 소유권 불명이 아니다.
            return try { online() } catch (_: RuntimeException) { false }
        }
    }

    private val sealed = AtomicBoolean(false)
    private var started = false
    private var pending: Deferred<ProductVoiceModels.Preparation>? = null

    fun start(scope: CoroutineScope, load: (() -> Boolean) -> ProductVoiceModels.Preparation) {
        if (phrases == null || started || sealed.get()) return
        started = true
        pending = scope.async(Dispatchers.Default) {
            // JNI 경계 밖에서 준비 자체가 실패해도 기다리는 BLE 정리 callback을 잃지 않는다.
            try {
                load(sealed::get)
            } catch (_: Exception) {
                ProductVoiceModels.Preparation(null, KoreanSpeechFailure.LOAD_FAILED, null, false)
            } catch (_: LinkageError) {
                ProductVoiceModels.Preparation(null, KoreanSpeechFailure.LOAD_FAILED, null, false)
            }
        }
    }

    fun seal() { sealed.set(true) }

    /** fresh P와 exact lease/service를 재검사한 뒤 대기 중인 작업 자체를 한 번만 넘긴다. */
    suspend fun take(ready: Boolean): ProductVoiceModels.Preparation? {
        if (!ready || sealed.get()) return null
        val task = pending ?: return null
        pending = null
        return task.await()
    }

    /** 인계된 모델은 음성 lease가 닫는다. 미인계 모델은 BLE 예약을 반환하기 전에 여기서 닫는다. */
    suspend fun closeUnclaimed(): Boolean {
        seal()
        val task = pending ?: return true
        val prepared = task.await()
        val owner = prepared.owner ?: return prepared.recognizerCleanupConfirmed
        val cleanup = withContext(Dispatchers.Default) { owner.close() }
        return cleanup.recognizerCleanupConfirmed && cleanup.streamCleanupConfirmed
    }
}
