package com.heytesla.app.speech.product

import android.content.Context
import android.media.AudioManager
import android.os.Looper
import java.util.concurrent.atomic.AtomicReference
import com.heytesla.app.speech.KoreanSpeechFailure
import com.heytesla.app.speech.KoreanSpeechStreamResult
import com.heytesla.app.speech.SpeechCommandParser
import com.heytesla.app.speech.SpeechCommandPhraseSet
import com.heytesla.app.vehicle.frunk.FrunkVoicePolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal suspend fun awaitAudioReady(
    previous: String?, allowed: () -> Boolean, mode: () -> Int?,
    wait: suspend (Long) -> Unit = { delay(it) },
): Boolean {
    if (previous == ProductVoiceSession.SILENCED && allowed()) wait(1_000)
    while (allowed()) {
        if (mode() == AudioManager.MODE_NORMAL) return true
        wait(500)
    }
    return false
}

/**
 * 한 활성 제품 lease만의 RAM 음성 경로. PCM 저장소와 전역 모델 cache를 사용하지 않는다.
 * Main은 즉시 봉인하며 JNI load/decode/close는 다른 dispatcher에서 순차 반환까지 기다린다.
 */
internal class ProductVoiceController(
    context: Context,
    private val now: () -> Long,
    private val allowed: () -> String?,
    private val phrases: SpeechCommandPhraseSet,
    private val geminiKey: (() -> GeminiKey?)?,
    private val haptics: ProductVoiceHaptics,
    private val takeModels: suspend () -> ProductVoiceModels.Preparation?,
    private val onState: (ProductVoiceState) -> Unit,
    private val onFinished: (ProductVoiceCompletion) -> Unit,
    private val onDiagnostic: (ProductVoiceDiagnostic, String?, String?) -> Unit = { _, _, _ -> },
) {
    private val app = context.applicationContext
    private val audioManager = app.getSystemService(AudioManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val session = ProductVoiceSession(phrases)
    private var launched = false
    private var finished = false
    private var state = ProductVoiceState()
    private var terminalStage = ProductVoiceStage.STOPPED
    private var activeGemini: GeminiLiveStream? = null
    private val leaseStart = now()
    private var turnStop: AtomicReference<String?>? = null

    private fun interrupt(reason: String) {
        turnStop?.compareAndSet(null, reason)
        activeGemini?.close()
    }

    fun start() {
        mainThread()
        if (launched) return
        launched = true
        session.start()
        scope.launch { run() }
    }

    fun stop(reason: String) {
        mainThread()
        session.stop(reason)
        interrupt(reason)
        if (!finished) publish(ProductVoiceState(ProductVoiceStage.STOPPING, session.stopReason.get()))
    }

    private suspend fun run() {
        var watcher: Job? = null
        var owner: ProductVoiceModels? = null
        var recognitionStartedAt: Long? = null
        var acceptedDiagnostic: ProductVoiceDiagnostic? = null
        var acceptedText: String? = null
        var loadMs: Long? = null
        try {
            if (checkAllowed() != null) return
            publish(ProductVoiceState(ProductVoiceStage.PREPARING))
            watcher = scope.launch {
                while (session.stopReason.get() == null) {
                    if (checkAllowed() != null) break
                    recognitionStartedAt?.let { startedAt ->
                        val at = now()
                        if (at < startedAt) session.stop("CLOCK_REVERSED")
                        else if (at - startedAt >= FrunkVoicePolicy.COMMAND_MS) {
                            interrupt(ProductVoiceSession.EXPIRED)
                            recognitionStartedAt = null
                        }
                    }
                    delay(READINESS_POLL_MS)
                }
                if (session.stopReason.get() != null && !finished) {
                    interrupt(requireNotNull(session.stopReason.get()))
                    try {
                        publish(ProductVoiceState(ProductVoiceStage.STOPPING, session.stopReason.get()))
                    } catch (_: Exception) {
                        terminalStage = ProductVoiceStage.FAILED
                        session.stop("PRODUCT_VOICE_STATE_FAILED")
                    } catch (_: LinkageError) {
                        terminalStage = ProductVoiceStage.FAILED
                        session.stop("PRODUCT_VOICE_STATE_FAILED")
                    }
                }
            }
            if (checkAllowed() != null || !session.beginPreparation()) return
            val preparation = takeModels()
            if (preparation == null) {
                checkAllowed()
                session.preparationFinished(false, true, KoreanSpeechFailure.CANCELED)
                return
            }
            owner = preparation.owner
            loadMs = preparation.loadMs
            session.preparationFinished(owner != null, preparation.recognizerCleanupConfirmed, preparation.failure)
            checkAllowed()
            if (preparation.failure != null && preparation.failure != KoreanSpeechFailure.CANCELED) {
                terminalStage = ProductVoiceStage.FAILED
            }
            if (session.stopReason.get() != null || owner == null) return
            if (owner.phrases !== phrases) {
                terminalStage = ProductVoiceStage.FAILED
                session.stop("PRODUCT_VOICE_MODEL_LOAD_FAILED")
                return
            }
            val prepared = requireNotNull(owner)
            var retry = false
            var pause: String? = null
            var gemini = geminiKey
            while (session.stopReason.get() == null) {
                publish(ProductVoiceState(ProductVoiceStage.PREPARING, pause))
                if (!awaitAudioReady(pause, { checkAllowed() == null }, { audioManager?.mode })) break
                publish(ProductVoiceState(ProductVoiceStage.PREPARING))
                val started = now()
                val readGemini = gemini
                if (readGemini != null) {
                    val interruption = AtomicReference<String?>()
                    val stream = GeminiLiveStream(phrases, now) { turn ->
                        scope.launch {
                            if (!finished && turnStop === interruption && checkAllowed() == null &&
                                interruption.get() == null && state.stage == ProductVoiceStage.LISTENING) {
                                diagnostic(turn.diagnostic, turn.text, "FRUNK_VOICE_GRAMMAR_NO_MATCH")
                            }
                        }
                    }
                    turnStop = interruption
                    activeGemini = stream
                    try {
                        val connected = withContext(Dispatchers.IO) {
                            stream.connect(readGemini) { ProductTranscription.online(app) }
                        }
                        val setupMs = elapsed(started)
                        if (checkAllowed() != null) break
                        pause = interruption.get()
                        if (pause != null) continue
                        if (!connected || stream.failure != null) {
                            diagnostic(ProductVoiceDiagnostic("FAILURE", loadMs = setupMs,
                                engine = VoiceEngine.GEMINI_LIVE, geminiStatus = stream.failure))
                            gemini = null
                            continue
                        }
                        diagnostic(ProductVoiceDiagnostic("PREPARED", loadMs = setupMs,
                            engine = VoiceEngine.GEMINI_LIVE, geminiStatus = GeminiStatus.GEMINI_READY))
                        if (checkAllowed() != null || !session.beginCapture()) break
                        val captureStarted = now()
                        var networkCheck = captureStarted
                        val captured = ProductMicCapture.record(app, audioManager, now, interruption,
                            beforeStart = {
                                withContext(Dispatchers.Main.immediate) {
                                    val ready = haptics.beforeRecording(retry, allowed = {
                                        checkAllowed() == null && interruption.get() == null && stream.failure == null
                                    })
                                    retry = true
                                    ready
                                }
                            },
                            onListening = {
                                withContext(Dispatchers.Main.immediate) {
                                    if (checkAllowed() == null && interruption.get() == null)
                                        publish(ProductVoiceState(ProductVoiceStage.LISTENING))
                                }
                            }) { chunk, count, at ->
                            if (session.reachedGeminiLimit(at - leaseStart)) return@record true
                            if (at - networkCheck >= 500L) {
                                networkCheck = at
                                stream.networkReady { ProductTranscription.online(app) }
                            }
                            stream.consume(chunk, count, at)
                        }
                        stream.close()
                        session.captureFinished(captured.microphoneReleased, captured.cleanupConfirmed)
                        if (checkAllowed() != null) break
                        pause = captured.failure ?: interruption.get()
                        if (session.retryInterrupted(pause, null)) continue
                        if (pause != null) {
                            session.stop(requireNotNull(pause))
                            break
                        }
                        val turn = stream.acceptedTurn
                        if (turn == null || stream.failure != null) {
                            diagnostic(ProductVoiceDiagnostic("FAILURE", captureMs = elapsed(captureStarted),
                                engine = VoiceEngine.GEMINI_LIVE, geminiStatus = stream.failure))
                            if (!session.retryCapture(checkAllowed())) break
                            gemini = null
                            continue
                        }
                        if (session.acceptStream(turn.text, turn.startedAt, now()) == ProductVoiceSession.Decision.ACCEPTED) {
                            acceptedDiagnostic = turn.diagnostic
                            acceptedText = turn.text
                        }
                        break
                    } finally {
                        stream.close()
                        activeGemini = null
                        turnStop = null
                    }
                }
                val localFailure = withContext(Dispatchers.Default) {
                    prepared.beforeCapture {
                        session.stopReason.get() != null
                    }
                }
                if (localFailure != null) {
                    terminalStage = ProductVoiceStage.FAILED
                    session.stop(session.failureReason(localFailure))
                    break
                }
                if (checkAllowed() != null) break
                if (!retry) {
                    loadMs = loadMs?.plus(now() - started)
                    diagnostic(ProductVoiceDiagnostic("PREPARED", loadMs = loadMs,
                        microphoneReleased = session.microphoneReleased,
                        streamCleanupConfirmed = session.streamCleanupConfirmed,
                        recognizerCleanupConfirmed = session.recognizerCleanupConfirmed))
                }
                if (checkAllowed() != null || !session.beginCapture()) break
                val utterance = ProductUtteranceBuffer(prepared)
                val interruption = AtomicReference<String?>()
                turnStop = interruption
                val turn = ProductTranscription(now) {
                    session.stopReason.get() != null || interruption.get() != null
                }
                val captureStarted = now()
                var captureMs: Long? = null
                var peakRms: Int? = null
                var result: KoreanSpeechStreamResult? = null
                var decision: ProductVoiceSession.Decision? = null
                var truncated = false
                var rejectedGuard: ProductVoiceGuardReason? = null
                try {
                    val captured = ProductMicCapture.capture(app, audioManager, utterance, now, interruption,
                        beforeStart = {
                            withContext(Dispatchers.Main.immediate) {
                                checkAllowed() == null && haptics.beforeRecording(retry, allowed = {
                                    checkAllowed() == null && interruption.get() == null
                                })
                            }
                        }) {
                        withContext(Dispatchers.Main.immediate) {
                            if (checkAllowed() == null && interruption.get() == null)
                                publish(ProductVoiceState(ProductVoiceStage.LISTENING))
                        }
                    }
                    captureMs = elapsed(captureStarted)
                    peakRms = captured.peakRms
                    session.captureFinished(captured.microphoneReleased, captured.cleanupConfirmed)
                    if (session.retryInterrupted(captured.failure, checkAllowed())) {
                        retry = true
                        continue
                    }
                    truncated = utterance.status == ProductUtteranceBuffer.Status.TRUNCATED &&
                        captured.failure == ProductVoiceSession.TRUNCATED
                    if (truncated) {
                        val blocked = checkAllowed()
                        if (session.retryTruncated(utterance.status, captured.failure, blocked)) {
                            // finally의 잘림 진단이 이전 LISTENING에 붙어 조기 재발화 안내가 되지 않게 한다.
                            publish(ProductVoiceState(ProductVoiceStage.PREPARING))
                            retry = true
                            continue
                        }
                        if (blocked == null) terminalStage = ProductVoiceStage.FAILED
                        session.stop(ProductVoiceSession.TRUNCATED)
                        publish(ProductVoiceState(ProductVoiceStage.STOPPING, session.stopReason.get()))
                        break
                    }
                    if (captured.failure != null) {
                        if (session.stopReason.get() == null ||
                            captured.failure == "PRODUCT_VOICE_MODEL_MISSING" ||
                            captured.failure == "PRODUCT_VOICE_MODEL_LOAD_FAILED") terminalStage = ProductVoiceStage.FAILED
                        session.stop(captured.failure)
                    }
                    if (checkAllowed() != null) break
                    val startedAt = requireNotNull(utterance.startedAt)
                    val recognitionAt = now()
                    if (recognitionAt < startedAt) {
                        session.stop("CLOCK_REVERSED")
                        break
                    }
                    if (recognitionAt - startedAt >= FrunkVoicePolicy.COMMAND_MS) {
                        interrupt(ProductVoiceSession.EXPIRED)
                        if (!session.retryExpired(checkAllowed())) break
                        retry = true
                        continue
                    }
                    publish(ProductVoiceState(ProductVoiceStage.RECOGNIZING))
                    if (checkAllowed() != null) break
                    recognitionStartedAt = startedAt
                    val review = withContext(Dispatchers.Default) { turn.review(utterance, prepared, prepared::decode) }
                    if (review == ProductTranscription.Review.Rejected) {
                        recognitionStartedAt = null
                        rejectedGuard = utterance.guardReason
                        if (now() - startedAt >= FrunkVoicePolicy.COMMAND_MS) interrupt(ProductVoiceSession.EXPIRED)
                        val blocked = checkAllowed()
                        if (session.retryGuardRejected(utterance.status, rejectedGuard, blocked)) {
                            publish(ProductVoiceState(ProductVoiceStage.PREPARING))
                            retry = true
                            continue
                        }
                        if (blocked == null) terminalStage = ProductVoiceStage.FAILED
                        session.stop(rejectedGuard?.code ?: "PRODUCT_VOICE_UTTERANCE_INCOMPLETE")
                        break
                    }
                    if (checkAllowed() != null || !session.beginRecognition()) break
                    val decoded = when (review) {
                        is ProductTranscription.Review.FullAudio -> review.result
                        ProductTranscription.Review.Verified -> withContext(Dispatchers.Default) {
                            turn.decode(utterance, prepared, prepared::decode)
                        }
                        ProductTranscription.Review.Rejected ->
                            error("Rejected audio cannot be decoded")
                    }
                    result = decoded
                    recognitionStartedAt = null
                    checkAllowed()
                    if (!decoded.streamCleanupConfirmed ||
                        (decoded.failure != null && decoded.failure != KoreanSpeechFailure.CANCELED)) {
                        terminalStage = ProductVoiceStage.FAILED
                    }
                    val endedAt = now()
                    if (endedAt - startedAt >= FrunkVoicePolicy.COMMAND_MS) interrupt(ProductVoiceSession.EXPIRED)
                    decision = session.acceptRecognition(decoded, utterance.bytes, startedAt, endedAt, interruption.get())
                    if (decision != ProductVoiceSession.Decision.WAIT) break
                    retry = true
                } catch (failure: Exception) {
                    terminalStage = ProductVoiceStage.FAILED
                    session.stop("PRODUCT_VOICE_FAILED")
                    throw failure
                } catch (failure: LinkageError) {
                    terminalStage = ProductVoiceStage.FAILED
                    session.stop("PRODUCT_VOICE_FAILED")
                    throw failure
                } finally {
                    turnStop = null
                    val discarded = interruption.get()?.takeIf {
                        ProductVoiceSession.isAudioPause(it) || it == ProductVoiceSession.EXPIRED
                    }
                    pause = discarded?.takeIf { ProductVoiceSession.isAudioPause(it) }
                    recognitionStartedAt = null
                    val decoded = result
                    val stillAllowed = checkAllowed() == null
                    val outcome = when {
                        discarded != null -> "SEALED"
                        truncated -> "TRUNCATED"
                        rejectedGuard != null -> "FAILURE"
                        decision == ProductVoiceSession.Decision.ACCEPTED -> "ACCEPTED"
                        decision == ProductVoiceSession.Decision.WAIT && stillAllowed -> if (
                            SpeechCommandParser.normalize(requireNotNull(decoded?.text)).isEmpty()
                        ) "EMPTY" else "GRAMMAR_NO_MATCH"
                        terminalStage == ProductVoiceStage.FAILED -> "FAILURE"
                        else -> "SEALED"
                    }
                    // clear 전에 수치·고정 사유만 snapshot하고 PCM을 먼저 지운 뒤 Main callback에 넘긴다.
                    val observation = ProductVoiceDiagnostic(outcome,
                        utteranceBytes = utterance.bytes, voicedBytes = utterance.voicedBytes,
                        silenceBytesAtEnd = utterance.silenceBytesAtEnd,
                        captureMs = captureMs ?: elapsed(captureStarted), decodeMs = decoded?.decodeMs,
                        cleanupMs = decoded?.cleanupMs, modelReused = decoded?.modelReused,
                        microphoneReleased = session.microphoneReleased,
                        streamCleanupConfirmed = session.streamCleanupConfirmed,
                        recognizerCleanupConfirmed = session.recognizerCleanupConfirmed,
                        peakRms = peakRms,
                        guardReason = rejectedGuard, engine = decoded?.let { VoiceEngine.ZIPFORMER },
                        fullLocalGuard = utterance.guardReason.takeIf { decoded != null })
                    utterance.clear()
                    if (decision == ProductVoiceSession.Decision.ACCEPTED) {
                        acceptedDiagnostic = observation
                        acceptedText = decoded?.text
                    } else {
                        val text = decoded?.text.takeIf {
                            discarded == null && decision == ProductVoiceSession.Decision.WAIT && stillAllowed
                        }
                        val reason = when (outcome) {
                            "TRUNCATED" -> ProductVoiceSession.TRUNCATED
                            "EMPTY" -> "FRUNK_VOICE_EMPTY"
                            "GRAMMAR_NO_MATCH" -> "FRUNK_VOICE_GRAMMAR_NO_MATCH"
                            else -> discarded ?: rejectedGuard?.code ?: session.stopReason.get()
                        }
                        diagnostic(observation, text, reason)
                    }
                }
            }
        } catch (_: Exception) {
            terminalStage = ProductVoiceStage.FAILED
            session.stop("PRODUCT_VOICE_FAILED")
        } catch (_: LinkageError) {
            terminalStage = ProductVoiceStage.FAILED
            session.stop("PRODUCT_VOICE_FAILED")
        } finally {
            // watchdog은 close 중에도 봉인만 한다. native owner를 동시에 release하지 않는다.
            val cleanup = owner?.let { prepared ->
                withContext(NonCancellable + Dispatchers.Default) { prepared.close() }
            }
            if (cleanup != null) session.recognizerClosed(cleanup)
            watcher?.cancelAndJoin()
            checkAllowed()
            var completion = requireNotNull(session.complete(now()))
            finished = true
            val stage = when {
                !completion.cleanupConfirmed -> ProductVoiceStage.FAILED
                completion.gate != null -> ProductVoiceStage.COMMAND_READY
                else -> terminalStage
            }
            try {
                publish(ProductVoiceState(stage, completion.reason))
            } catch (_: Exception) {
                session.stop("PRODUCT_VOICE_STATE_FAILED")
                terminalStage = ProductVoiceStage.FAILED
            } catch (_: LinkageError) {
                session.stop("PRODUCT_VOICE_STATE_FAILED")
                terminalStage = ProductVoiceStage.FAILED
            }
            checkAllowed()
            if (session.stopReason.get() != null && completion.gate != null) {
                completion.gate?.cancel(requireNotNull(session.stopReason.get()))
                completion = completion.copy(gate = null, reason = session.stopReason.get())
            }
            val closedOutcome = when {
                !completion.cleanupConfirmed || terminalStage == ProductVoiceStage.FAILED -> "FAILURE"
                completion.gate != null -> "CLOSED"
                else -> "SEALED"
            }
            val closeReported = diagnostic(ProductVoiceDiagnostic(closedOutcome, loadMs = loadMs,
                cleanupMs = cleanup?.cleanupMs, microphoneReleased = session.microphoneReleased,
                streamCleanupConfirmed = session.streamCleanupConfirmed,
                recognizerCleanupConfirmed = session.recognizerCleanupConfirmed))
            val accepted = acceptedDiagnostic
            if (accepted != null) {
                if (completion.gate?.validTime(now()) == false) session.stop("FRUNK_VOICE_EXPIRED")
                val canAccept = closeReported && completion.gate != null && checkAllowed() == null &&
                    completion.gate?.validTime(now()) == true
                val outcome = when {
                    canAccept -> "ACCEPTED"
                    !completion.cleanupConfirmed || terminalStage == ProductVoiceStage.FAILED -> "FAILURE"
                    else -> "SEALED"
                }
                val text = acceptedText.takeIf { canAccept }
                acceptedText = null
                diagnostic(accepted.copy(outcome = outcome,
                    cleanupMs = (accepted.cleanupMs ?: 0) + (cleanup?.cleanupMs ?: 0),
                    microphoneReleased = session.microphoneReleased,
                    streamCleanupConfirmed = session.streamCleanupConfirmed,
                    recognizerCleanupConfirmed = session.recognizerCleanupConfirmed), text,
                    if (canAccept) null else session.stopReason.get())
            }
            if (session.stopReason.get() != null ||
                (completion.gate != null && completion.gate?.phase != FrunkVoicePolicy.Phase.ACCEPTED) ||
                completion.gate?.validTime(now()) == false) {
                completion.gate?.cancel(session.stopReason.get() ?: "FRUNK_VOICE_EXPIRED")
                completion = completion.copy(gate = null, reason = if (completion.cleanupConfirmed)
                    session.stopReason.get() ?: "FRUNK_VOICE_EXPIRED" else ProductVoiceSession.CLEANUP_FAILED)
            }
            onFinished(completion)
        }
    }

    private fun diagnostic(value: ProductVoiceDiagnostic, text: String? = null,
        reason: String? = session.stopReason.get()): Boolean = try {
        mainThread()
        onDiagnostic(value, text, reason)
        true
    } catch (_: Exception) {
        terminalStage = ProductVoiceStage.FAILED
        session.stop("PRODUCT_VOICE_DIAGNOSTIC_FAILED")
        false
    } catch (_: LinkageError) {
        terminalStage = ProductVoiceStage.FAILED
        session.stop("PRODUCT_VOICE_DIAGNOSTIC_FAILED")
        false
    }

    private fun elapsed(started: Long): Long? = (now() - started).takeIf { it >= 0 }

    private fun checkAllowed(): String? {
        val reason = session.stopReason.get() ?: try {
            if (geminiKey != null && session.reachedGeminiLimit(now() - leaseStart)) session.stopReason.get()
            else allowed() ?: ProductMicCapture.safetyReason(app, audioManager)
        } catch (_: Exception) {
            "PRODUCT_VOICE_READINESS_UNKNOWN"
        }
        if (ProductVoiceSession.isAudioPause(reason) && session.stopReason.get() == null &&
            state.stage != ProductVoiceStage.STOPPING && state.stage != ProductVoiceStage.COMMAND_READY) {
            if (turnStop != null) interrupt(requireNotNull(reason))
            return null
        }
        if (reason != null) {
            session.stop(reason)
            interrupt(reason)
        }
        return reason
    }

    private fun publish(value: ProductVoiceState) {
        if (state == value) return
        state = value
        onState(value)
    }

    private fun mainThread() = check(Looper.myLooper() == Looper.getMainLooper())

    private companion object {
        const val READINESS_POLL_MS = 100L
    }
}
