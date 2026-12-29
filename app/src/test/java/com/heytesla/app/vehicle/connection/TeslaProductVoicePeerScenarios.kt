package com.heytesla.app.vehicle.connection

import com.heytesla.app.peer.OfficialTeslaPeer
import com.heytesla.app.speech.KoreanSpeechCleanup
import com.heytesla.app.speech.KoreanSpeechRecognizerTest.NativeBoundary
import com.heytesla.app.speech.KoreanSpeechRecognizerTest.VadBoundary
import com.heytesla.app.speech.product.OpenAiKeyStatus
import com.heytesla.app.speech.product.ProductVoiceModels
import com.heytesla.app.speech.product.ProductTranscription
import com.heytesla.app.speech.KoreanSpeechStreamResult
import com.heytesla.app.speech.SpeechCommandPhraseSet
import com.heytesla.app.speech.SpeechCommandPhrases
import com.heytesla.app.speech.product.ProductVoicePreload
import com.heytesla.app.speech.product.WakeWordState
import com.heytesla.app.speech.product.ProductVoiceCompletion
import com.heytesla.app.speech.product.ProductVoiceGuardReason
import com.heytesla.app.speech.product.ProductUtteranceBuffer
import com.heytesla.app.speech.product.ProductVoiceSession
import com.heytesla.app.speech.product.SyntheticLiveSocket
import com.heytesla.app.speech.product.SyntheticVoiceTurn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import com.heytesla.app.vehicle.frunk.FrunkVoicePolicy
import com.heytesla.app.vehicle.frunk.TeslaFrunkPolicy
import com.heytesla.app.vehicle.key.TeslaKeyStage
import com.heytesla.app.vehicle.protocol.TeslaGear

/** Synthetic final text and cleanup reports, not a microphone/STT or Android-service exercise. */
internal object TeslaProductVoicePeerScenarios {
    val cases: List<Pair<String, () -> Unit>> = buildList {
        for (mode in listOf("live", "timeout", "connect-timeout", "disconnect", "offline", "no-key", "cleanup-failure")) {
            add("lease-models-$mode" to {
                VehiclePeerHarness().use { h ->
                    h.startDrive()
                    val asr = NativeBoundary(SpeechCommandPhrases.displaySentence)
                    val vad = VadBoundary(failRelease = if (mode == "cleanup-failure") 2 else 0)
                    val status = if (mode == "no-key") OpenAiKeyStatus.ABSENT else OpenAiKeyStatus.REGISTERED
                    val preload = ProductVoicePreload(SpeechCommandPhrases)
                    runBlocking {
                        preload.start(this) { canceled ->
                            ProductVoiceModels.prepare(asr, vad, { 0L }, SpeechCommandPhrases,
                                ProductVoicePreload.deferLocal(status) { mode != "offline" }, canceled)
                        }
                        check(preload.take(false) == null)
                        h.replyDrive()
                        val owner = checkNotNull(preload.take(true)?.owner)
                        check(owner.beforeCapture(status, { mode != "offline" }) { false } == null)
                        val voice = startVoice(h)
                        val turn = SyntheticVoiceTurn(SyntheticLiveSocket(mode = mode), models = owner)
                        if (mode == "connect-timeout" || mode == "disconnect") {
                            val loading = CompletableDeferred<Unit>()
                            asr.onLoad = { loading.complete(Unit) }
                            check(turn.beforeStart(this) { true })
                            withTimeout(4000) { loading.await() }
                            check(h.requests.none { it.kind == OfficialTeslaPeer.RequestKind.FRUNK })
                            turn.feed()
                        } else {
                            turn.capture(this)
                            check(("load" in asr.events) == (mode == "offline" || mode == "no-key"))
                        }
                        voice.captureFinished(true, true)
                        check(turn.buffer.verify() && voice.beginRecognition())
                        val result = turn.decode()
                        check(voice.acceptRecognition(result, turn.buffer.bytes, h.clock.elapsed, h.clock.elapsed)
                            == ProductVoiceSession.Decision.ACCEPTED)
                        turn.buffer.clear()
                        check(!voice.cleanupConfirmed)
                        voice.recognizerClosed(owner.close())
                        val done = checkNotNull(voice.complete(h.clock.elapsed))
                        check(vad.releases == listOf(2, 1))
                        val loads = if (mode == "live" || mode == "cleanup-failure") 0 else 1
                        check(asr.events.count { it == "load" } == loads)
                        check(asr.events.count { it == "recognizerRelease" } == loads)
                        if (mode == "cleanup-failure") {
                            check(done.reason == ProductVoiceSession.CLEANUP_FAILED && !handoff(done, h))
                            h.session.cancel(reason = ProductVoiceSession.CLEANUP_FAILED)
                            assertNoActuator(h)
                        } else {
                            check(handoff(done, h) && !handoff(done, h))
                            h.settle()
                            check(h.requests.last().kind == OfficialTeslaPeer.RequestKind.DRIVE)
                            check(h.requests.none { it.kind == OfficialTeslaPeer.RequestKind.FRUNK })
                            h.replyDrive()
                            check(h.requests.count { it.kind == OfficialTeslaPeer.RequestKind.FRUNK } == 1)
                        }
                    }
                }
            })
        }
        for (scenario in listOf("live", "401", "trunk", "cancel", "park-loss", "guard-retry",
            "full-live", "full-tail", "full-cancel", "full-empty", "full-trunk", "full-park-loss")) {
            add("hybrid-single-turn-$scenario" to {
                VehiclePeerHarness().use { h ->
                    h.startDrive(); h.replyDrive()
                    val voice = startVoice(h)
                    val text = when (scenario) {
                        "trunk", "full-trunk" -> "트렁크 열어줘"
                        "cancel" -> "프렁크 열지 마"
                        "full-tail" -> "프렁크 열어줘 아니"
                        "full-cancel" -> "프렁크 열어줘 취소"
                        "full-empty" -> ""
                        else -> "프렁크 열어줘"
                    }
                    runBlocking {
                        if (scenario == "guard-retry") {
                            val rejected = SyntheticVoiceTurn(SyntheticLiveSocket(mode = "error"))
                            rejected.capture(this, ProductVoiceGuardReason.INTERNAL_GAP)
                            voice.captureFinished(true, true)
                            check(rejected.review() == ProductTranscription.Review.Rejected)
                            check(rejected.fullAudioMatches() && rejected.localCalls == 0 && rejected.buffer.pcm == null)
                            check(voice.retryGuardRejected(rejected.buffer.status, rejected.buffer.guardReason, null))
                            check(voice.beginCapture() && h.requests.none { it.kind == OfficialTeslaPeer.RequestKind.FRUNK })
                        }
                        val turn = SyntheticVoiceTurn(SyntheticLiveSocket(text, scenario))
                        val guarded = scenario.startsWith("full-")
                        turn.capture(this, if (guarded) ProductVoiceGuardReason.TRAILING_RELATIVE_LEVEL else null)
                        voice.captureFinished(true, true)
                        val review = turn.review()
                        check(voice.beginRecognition())
                        val result = if (guarded) {
                            check(turn.fullAudioMatches() && turn.buffer.pcm == null && turn.socket.commits == 1)
                            (review as ProductTranscription.Review.FullLive).result
                        } else {
                            check(review == ProductTranscription.Review.Verified)
                            turn.decode()
                        }
                        check(turn.socket.canceled && turn.localCalls == if (scenario == "401") 1 else 0)
                        val decision = voice.acceptRecognition(result, turn.buffer.bytes, h.clock.elapsed, h.clock.elapsed)
                        turn.buffer.clear()
                        voice.recognizerClosed(KoreanSpeechCleanup(true, true, 1))
                        val done = checkNotNull(voice.complete(h.clock.elapsed))
                        if (scenario in listOf("trunk", "cancel", "full-tail", "full-cancel", "full-empty", "full-trunk")) {
                            check(decision == if (scenario.endsWith("cancel")) ProductVoiceSession.Decision.STOP
                                else ProductVoiceSession.Decision.WAIT)
                            check(!handoff(done, h))
                            h.session.cancel(reason = "SYNTHETIC_REJECT")
                            assertNoActuator(h)
                        } else {
                            check(handoff(done, h) && !handoff(done, h)); h.settle()
                            check(h.requests.last().kind == OfficialTeslaPeer.RequestKind.DRIVE)
                            check(h.requests.none { it.kind == OfficialTeslaPeer.RequestKind.FRUNK })
                            h.replyDrive(if (scenario.endsWith("park-loss")) TeslaGear.D else TeslaGear.P)
                            if (scenario.endsWith("park-loss")) assertNoActuator(h)
                            else check(h.requests.count { it.kind == OfficialTeslaPeer.RequestKind.FRUNK } == 1)
                        }
                    }
                }
            })
        }
        add("guard-live-failures-retain-original-reason-and-two-retries-only" to {
            VehiclePeerHarness().use { h ->
                h.startDrive(); h.replyDrive()
                val voice = startVoice(h)
                runBlocking {
                    val flag = ProductVoiceGuardReason.TRAILING_ABSOLUTE_LEVEL
                    for (mode in listOf("offline", "timeout", "error")) {
                        val turn = SyntheticVoiceTurn(SyntheticLiveSocket(mode = mode))
                        turn.capture(this, flag)
                        voice.captureFinished(true, true)
                        check(turn.review() == ProductTranscription.Review.Rejected)
                        check(turn.buffer.guardReason == flag && turn.buffer.pcm == null && turn.localCalls == 0)
                        val retry = voice.retryGuardRejected(turn.buffer.status, turn.buffer.guardReason, null)
                        check(retry == (mode != "error") && voice.beginCapture() == retry)
                    }
                    check(voice.stopReason.get() == flag.code)
                }
                voice.recognizerClosed(KoreanSpeechCleanup(true, true, 1))
                check(!handoff(checkNotNull(voice.complete(h.clock.elapsed)), h))
                h.session.cancel(reason = "SYNTHETIC_REJECT")
                assertNoActuator(h)
            }
        })
        add("service-on-wake-word-change-only-next-connection-can-use-new-command" to {
            val custom = SpeechCommandPhrases.copy(displayWakeWord = "안녕 자동차")
            var confirmed = WakeWordState(SpeechCommandPhrases, pending = false)
            repeat(2) { index ->
                VehiclePeerHarness().use { h ->
                    val preload = ProductVoicePreload(confirmed.phrases)
                    h.startDrive()
                    if (index == 0) confirmed = WakeWordState(custom, pending = false)
                    h.replyDrive()
                    val voice = startVoice(h, checkNotNull(preload.phrases))
                    val wrong = if (index == 0) custom else SpeechCommandPhrases
                    val correct = if (index == 0) SpeechCommandPhrases else custom
                    prepareRecognition(voice)
                    check(voice.acceptRecognition(KoreanSpeechStreamResult(wrong.displaySentence, null, 1, 1,
                        32_000, true, true, false), 32_000, h.clock.elapsed, h.clock.elapsed) ==
                        ProductVoiceSession.Decision.WAIT)
                    check(h.requests.none { it.kind == OfficialTeslaPeer.RequestKind.FRUNK })
                    check(voice.beginCapture())
                    prepareRecognition(voice)
                    check(command(voice, h, text = correct.displaySentence) == ProductVoiceSession.Decision.ACCEPTED)
                    val done = checkNotNull(voice.complete(h.clock.elapsed))
                    check(handoff(done, h) && !handoff(done, h))
                    h.settle()
                    check(h.requests.last().kind == OfficialTeslaPeer.RequestKind.DRIVE)
                    h.replyDrive()
                    check(h.requests.count { it.kind == OfficialTeslaPeer.RequestKind.FRUNK } == 1)
                    h.inject(h.peer.encryptedResponse(h.requests.last().id, byteArrayOf())); h.settle()
                    h.replyBody()
                    check(h.stopStage == TeslaKeyStage.COMPLETE)
                }
            }
        })
        for (end in listOf("third-rejection", "park-loss", "new-exact-command")) {
            add("product-guard-retry-$end" to {
                VehiclePeerHarness().use { h ->
                    h.startDrive(); h.replyDrive()
                    val voice = startVoice(h)
                    val guard = ProductVoiceGuardReason.INTERNAL_GAP
                    repeat(if (end == "park-loss") 1 else 2) {
                        voice.captureFinished(released = true, clean = true)
                        check(voice.retryGuardRejected(ProductUtteranceBuffer.Status.REJECTED, guard, null))
                        check(!voice.beginRecognition())
                        check(!h.session.sealed && h.requests.none { it.kind == OfficialTeslaPeer.RequestKind.FRUNK })
                        if (end == "park-loss") {
                            h.advance(TeslaParkMonitor.POLL_MS)
                            h.replyDrive(TeslaGear.D)
                            check(h.session.sealed && !voice.beginCapture())
                        } else check(voice.beginCapture())
                    }
                    when (end) {
                        "third-rejection" -> {
                            voice.captureFinished(true, true)
                            check(!voice.retryGuardRejected(ProductUtteranceBuffer.Status.REJECTED, guard, null))
                            check(!voice.beginCapture() && !voice.beginRecognition())
                            check(voice.stopReason.get() == guard.code)
                            h.session.cancel(reason = guard.code)
                        }
                        "new-exact-command" -> {
                            prepareRecognition(voice)
                            check(command(voice, h) == ProductVoiceSession.Decision.ACCEPTED)
                            val completion = checkNotNull(voice.complete(h.clock.elapsed))
                            check(handoff(completion, h) && !handoff(completion, h))
                            h.settle()
                            check(!h.session.sealed && h.requests.none { it.kind == OfficialTeslaPeer.RequestKind.FRUNK })
                            h.replyDrive()
                            check(h.requests.count { it.kind == OfficialTeslaPeer.RequestKind.FRUNK } == 1)
                            return@use
                        }
                    }
                    voice.recognizerClosed(KoreanSpeechCleanup(true, true, 1))
                    check(!handoff(checkNotNull(voice.complete(h.clock.elapsed)), h))
                    assertNoActuator(h)
                }
            })
        }
        for (pendingMonitor in listOf(false, true)) {
            add("product-synthetic-final-text-gate-same-gatt-${if (pendingMonitor) "drain" else "idle"}-single-frunk" to {
                VehiclePeerHarness().use { h ->
                    h.startDrive(); h.replyDrive()
                    val nativeHandle = checkNotNull(h.owner.handle)
                    val generation = h.owner.connectionGeneration
                    val voice = startVoice(h)
                    if (pendingMonitor) h.advance(TeslaParkMonitor.POLL_MS)
                    prepareRecognition(voice)
                    check(command(voice, h) == ProductVoiceSession.Decision.ACCEPTED)
                    val completion = checkNotNull(voice.complete(h.clock.elapsed))
                    check(completion.reason == null && completion.cleanupConfirmed && completion.microphoneReleased)
                    check(handoff(completion, h))
                    check(!handoff(completion, h) && voice.complete(h.clock.elapsed) == null)
                    h.settle()
                    if (pendingMonitor) {
                        check(h.requests.size == 3 && h.requests.last().kind == OfficialTeslaPeer.RequestKind.DRIVE)
                        h.replyDrive() // The monitor reply is consumed, not reused as the command's P.
                    }
                    check(h.owner.handle === nativeHandle && h.owner.connectionGeneration == generation)
                    check(h.requests.last().kind == OfficialTeslaPeer.RequestKind.DRIVE)
                    check(h.requests.none { it.kind == OfficialTeslaPeer.RequestKind.FRUNK })
                    h.replyDrive()
                    check(h.requests.last().kind == OfficialTeslaPeer.RequestKind.FRUNK)
                    check(h.owner.handle === nativeHandle && h.owner.connectionGeneration == generation)
                    h.inject(h.peer.encryptedResponse(h.requests.last().id, byteArrayOf())); h.settle()
                    check(h.requests.last().kind == OfficialTeslaPeer.RequestKind.BODY)
                    h.replyBody()
                    check(h.stopStage == TeslaKeyStage.COMPLETE && h.session.frunkPolicy?.openObserved == true)
                    check(h.requests.count { it.kind == OfficialTeslaPeer.RequestKind.FRUNK } == 1)
                    check(!h.command() && !handoff(completion, h))
                }
            })
        }
        for (failure in listOf("microphone", "capture-cleanup", "recognizer-cleanup")) {
            add("product-synthetic-final-text-$failure-failure-has-no-gate-or-actuator" to {
                VehiclePeerHarness().use { h ->
                    h.startDrive(); h.replyDrive()
                    val voice = startVoice(h)
                    if (failure == "recognizer-cleanup") {
                        voice.captureFinished(released = true, clean = true)
                        check(voice.beginRecognition())
                        check(command(voice, h, cleanupConfirmed = false) == ProductVoiceSession.Decision.STOP)
                    } else {
                        voice.captureFinished(released = failure != "microphone", clean = false)
                        check(!voice.beginRecognition())
                    }
                    check(command(voice, h) == ProductVoiceSession.Decision.STOP)
                    val completion = checkNotNull(voice.complete(h.clock.elapsed))
                    check(completion.gate == null && !completion.cleanupConfirmed)
                    check(completion.reason == ProductVoiceSession.CLEANUP_FAILED)
                    check(!handoff(completion, h))
                    h.session.cancel(reason = completion.reason!!)
                    assertNoActuator(h)
                }
            })
        }
        for (afterCompletion in listOf(false, true)) {
            add("product-synthetic-final-text-cancel-${if (afterCompletion) "after-completion" else "before-final"}-cannot-dispatch" to {
                VehiclePeerHarness().use { h ->
                    h.startDrive(); h.replyDrive()
                    val voice = startVoice(h)
                    prepareRecognition(voice)
                    val completion = if (afterCompletion) {
                        check(command(voice, h) == ProductVoiceSession.Decision.ACCEPTED)
                        checkNotNull(voice.complete(h.clock.elapsed))
                    } else null
                    h.session.cancel(reason = "SERVICE_OFF")
                    check(command(voice, h) == ProductVoiceSession.Decision.STOP)
                    val stopped = completion ?: checkNotNull(voice.complete(h.clock.elapsed))
                    check(!handoff(stopped, h))
                    assertNoActuator(h)
                }
            })
        }
        for (accepted in listOf(false, true)) {
            add("product-synthetic-final-text-park-to-drive-${if (accepted) "accepted-gate" else "late-result"}-zero-actuator" to {
                VehiclePeerHarness().use { h ->
                    h.startDrive(); h.replyDrive()
                    val voice = startVoice(h)
                    prepareRecognition(voice)
                    val completion = if (accepted) {
                        check(command(voice, h) == ProductVoiceSession.Decision.ACCEPTED)
                        checkNotNull(voice.complete(h.clock.elapsed))
                    } else null
                    h.advance(TeslaParkMonitor.POLL_MS)
                    h.replyDrive(TeslaGear.D)
                    check(voice.stopReason.get() == "CONNECTION_EXPLICIT_P_REQUIRED")
                    check(h.parkStates.last().first?.gear == TeslaGear.D)
                    check(command(voice, h) == ProductVoiceSession.Decision.STOP)
                    check(!handoff(completion ?: checkNotNull(voice.complete(h.clock.elapsed)), h))
                    assertNoActuator(h)
                }
            })
        }
        add("product-synthetic-final-text-expired-handoff-cannot-renew-park-or-actuate" to {
            VehiclePeerHarness().use { h ->
                h.startDrive(); h.replyDrive()
                val voice = startVoice(h)
                prepareRecognition(voice)
                check(command(voice, h) == ProductVoiceSession.Decision.ACCEPTED)
                val completion = checkNotNull(voice.complete(h.clock.elapsed))
                // Keep receiving genuine fresh P, so the rejection is the original voice handoff deadline.
                repeat(2) { h.advance(TeslaParkMonitor.POLL_MS); h.replyDrive() }
                h.advance(FrunkVoicePolicy.HANDOFF_MS - 2 * TeslaParkMonitor.POLL_MS)
                check(!h.session.sealed && !handoff(completion, h))
                check(completion.gate?.reason == "FRUNK_VOICE_EXPIRED")
                check(!handoff(completion, h))
                h.session.cancel(reason = "FRUNK_VOICE_EXPIRED")
                assertNoActuator(h)
            }
        })
        add("product-synthetic-final-text-expired-park-and-late-rx-cannot-dispatch" to {
            VehiclePeerHarness().use { h ->
                h.startDrive(); h.replyDrive()
                val voice = startVoice(h)
                prepareRecognition(voice)
                check(command(voice, h) == ProductVoiceSession.Decision.ACCEPTED)
                val completion = checkNotNull(voice.complete(h.clock.elapsed))
                h.advance(TeslaParkMonitor.POLL_MS)
                val late = h.peer.encryptedResponse(h.requests.last().id, h.driveBody())
                h.advance(TeslaFrunkPolicy.PARK_RECEIPT_MS - TeslaParkMonitor.POLL_MS + 1)
                check(voice.stopReason.get() == "CONNECTION_P_RECEIPT_STALE")
                h.inject(late); h.settle()
                check(!handoff(completion, h) && voice.complete(h.clock.elapsed) == null)
                assertNoActuator(h)
            }
        })
        add("product-synthetic-final-text-handoff-command-drive-rechecks-nonpark-before-actuator" to {
            VehiclePeerHarness().use { h ->
                h.startDrive(); h.replyDrive()
                val voice = startVoice(h)
                prepareRecognition(voice)
                check(command(voice, h) == ProductVoiceSession.Decision.ACCEPTED)
                val completion = checkNotNull(voice.complete(h.clock.elapsed))
                check(handoff(completion, h)); h.settle()
                h.replyDrive(TeslaGear.D)
                check(!handoff(completion, h))
                assertNoActuator(h)
            }
        })
    }

    private fun startVoice(h: VehiclePeerHarness, phrases: SpeechCommandPhraseSet = SpeechCommandPhrases): ProductVoiceSession {
        check(h.parkStates.last().first?.gear == TeslaGear.P && h.parkStates.last().second == null)
        return ProductVoiceSession(phrases).also { voice ->
            h.stoppingObserver = { reason ->
                check(h.session.sealed) // Mirrors the parent's immediate stop callback boundary.
                voice.stop(reason)
            }
            check(voice.start() && voice.beginPreparation())
            voice.preparationFinished(prepared = true, clean = false, failure = null)
            check(voice.beginCapture())
        }
    }

    private fun prepareRecognition(voice: ProductVoiceSession) {
        voice.captureFinished(released = true, clean = true)
        check(voice.beginRecognition())
    }

    private fun command(voice: ProductVoiceSession, h: VehiclePeerHarness, cleanupConfirmed: Boolean = true,
        text: String = SpeechCommandPhrases.displaySentence): ProductVoiceSession.Decision {
        val decision = voice.acceptRecognition(
            KoreanSpeechStreamResult(text, failure = null, decodeMs = 1, cleanupMs = 1,
                consumedBytes = 32_000, decodeCompleted = true, streamCleanupConfirmed = cleanupConfirmed,
                modelReused = false),
            expectedBytes = 32_000, startedAt = h.clock.elapsed, now = h.clock.elapsed)
        // Native 호출 자체는 fixture다. 제품 정책은 stream 완료와 owner full-close를 구분한다.
        voice.recognizerClosed(KoreanSpeechCleanup(cleanupConfirmed, true, 1))
        return decision
    }

    private fun handoff(completion: ProductVoiceCompletion, h: VehiclePeerHarness): Boolean {
        val gate = completion.gate ?: return false
        if (!gate.takeForDispatch(h.clock.elapsed, completion.microphoneReleased, completion.cleanupConfirmed)) return false
        val acceptedAt = checkNotNull(gate.commandAcceptedAtElapsedMs)
        return h.session.dispatchServiceFrunk(TeslaFrunkPolicy(acceptedAt, { h.clock.elapsed }, { h.wallEpochMs }))
    }

    private fun assertNoActuator(h: VehiclePeerHarness) {
        check(h.session.sealed && h.stopCount == 1)
        check(h.requests.none { it.kind == OfficialTeslaPeer.RequestKind.FRUNK })
        check(h.session.frunkPolicy?.commandSent != true)
    }
}
