package com.heytesla.app.speech.product

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.heytesla.app.speech.SpeechCommandPhraseSet
import com.heytesla.app.speech.SpeechCommandPhrases
import com.heytesla.app.speech.WakeWordValidator
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 호출어 전용 파일. 읽기만으로 손상 데이터를 덮거나 기본값을 활성화하지 않는다. */
internal class WakeWordDiskPolicy {
    val key = stringPreferencesKey("product_wake_word")
    private val writer = Mutex()
    @Volatile private var replacement: String? = null

    fun read(data: Preferences, fileExists: Boolean): String? {
        val word = data[key]
        if (word == null && fileExists) throw IOException("Missing wake word in existing preference file")
        return word
    }

    fun recover(error: CorruptionException): Preferences = preferencesOf(key to (replacement ?: throw error))

    suspend fun writeValidated(word: String, edit: suspend () -> Unit) = writer.withLock {
        replacement = word
        try { edit() } finally { replacement = null }
    }
}

/** 확인된 문장만 회차에 전달한다. 초안·읽기 실패·저장 중 상태를 기본 문장으로 대체하지 않는다. */
class WakeWordState internal constructor(
    internal val phrases: SpeechCommandPhraseSet? = null,
    val pending: Boolean = true,
    val saveError: String? = null,
) {
    val wakeWordPreferenceFailed get() = phrases == null && (!pending || saveError != null)
    internal fun saving() = WakeWordState(phrases, pending = true)
}

internal class ProductWakeWordPreference(
    private val read: suspend () -> String?,
    private val write: suspend (String) -> Unit,
    loadVocabulary: () -> WakeWordValidator,
) {
    // 실제 파일 접근은 IO에서만 수행한다. 실패한 lazy 초기화는 명시적인 저장 때 다시 시도한다.
    private val vocabulary = lazy(loadVocabulary)

    fun inputError(raw: String): String? = if (vocabulary.isInitialized()) vocabulary.value.error(raw)
        else WakeWordValidator.formatError(raw)

    suspend fun restore(): WakeWordState {
        val phrases = try {
            val validator = vocabulary.value
            // 미설정과 명시 저장을 구분한다. 구 기본값도 저장된 경우에는 그대로 유지한다.
            val raw = read() ?: SpeechCommandPhrases.displayWakeWord
            if (validator.error(raw) == null) phraseSet(raw) else null
        } catch (_: IOException) { null }
        catch (_: IllegalArgumentException) { null }
        catch (_: ClassCastException) { null }
        return WakeWordState(phrases, pending = false)
    }

    suspend fun save(previous: WakeWordState, raw: String): WakeWordState {
        fun failed(reason: String) = WakeWordState(previous.phrases, pending = false, saveError = reason)
        val validator = try { vocabulary.value }
        catch (_: IOException) { return failed(MODEL_ERROR) }
        catch (_: IllegalArgumentException) { return failed(MODEL_ERROR) }
        validator.error(raw)?.let { return failed(it) }
        val phrases = phraseSet(raw)
        return try {
            write(phrases.displayWakeWord)
            WakeWordState(phrases, pending = false)
        } catch (_: IOException) {
            failed("호출어를 저장하지 못했어요. 다시 시도해 주세요.")
        }
    }

    private fun phraseSet(raw: String) = SpeechCommandPhrases.copy(displayWakeWord = WakeWordValidator.normalize(raw))

    companion object {
        private const val MODEL_ERROR = "음성 모델의 어휘를 확인하지 못했어요. 다시 시도해 주세요."
        fun create(context: Context, name: String): ProductWakeWordPreference {
            val disk = WakeWordDiskPolicy()
            val file = context.preferencesDataStoreFile("${name}_wake_word")
            val store = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { disk.recover(it) },
                produceFile = { file },
            )
            return ProductWakeWordPreference(
                read = { disk.read(store.data.first(), file.exists()) },
                write = { value -> disk.writeValidated(value) { store.edit { it[disk.key] = value } } },
                loadVocabulary = {
                    context.assets.open("zipformer-ko/bpe.vocab").use { vocab ->
                        context.assets.open("zipformer-ko/tokens.txt").use { tokens ->
                            WakeWordValidator.loadBundled(vocab, tokens)
                        }
                    }
                },
            )
        }
    }
}
