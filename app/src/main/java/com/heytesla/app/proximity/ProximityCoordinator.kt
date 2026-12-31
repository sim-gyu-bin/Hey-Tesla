package com.heytesla.app.proximity

sealed interface ProximityAction {
    data object None : ProximityAction
    data class ScheduleDebounce(val delayMs: Long, val token: Long) : ProximityAction
    data class Enter(val source: ProximitySignalSource) : ProximityAction
    data class Leave(val reason: String) : ProximityAction
}

/**
 * 스캔 없는 차량 근접 상태 머신.
 * - 연결 이벤트는 근접 추정 신호일 뿐 차량 제어 권한이 아니다.
 * - 디바운스(1.5초)와 이탈/완료 쿨다운(30초)으로 스쳐 지나감·중복 트리거를 억제한다.
 * - disarm/re-arm 시 이전 신호를 절대 재생하지 않는다.
 */
class ProximityCoordinator(
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    var armed: Boolean = false
        private set
    var stage: ProximityStage = ProximityStage.IDLE
        private set
    var phoneKeyConnected: Boolean = false
        private set
    var lastSource: ProximitySignalSource? = null
        private set
    var reason: String? = null
        private set

    private var debounceToken = 0L
    private var debounceDueAtMs: Long? = null
    private var pendingSource: ProximitySignalSource? = null
    private var cooldownUntilMs: Long = 0L

    fun snapshot(listenerConnected: Boolean, gattConnectedCount: Int): ProximityState =
        ProximityState(
            stage = stage,
            notificationListenerConnected = listenerConnected,
            phoneKeyConnected = phoneKeyConnected,
            gattConnectedCount = gattConnectedCount,
            lastSource = lastSource,
            reason = reason,
        )

    /** 서비스 ON 시 새 신호부터 받는다. 직전 phoneKeyConnected 상태로 자동 진입하지 않는다. */
    fun arm(): ProximityAction {
        armed = true
        debounceToken++
        debounceDueAtMs = null
        pendingSource = null
        stage = ProximityStage.IDLE
        reason = null
        return ProximityAction.None
    }

    fun disarm(stopReason: String = "DISABLED"): ProximityAction {
        val wasNear = stage == ProximityStage.NEAR
        armed = false
        debounceToken++
        debounceDueAtMs = null
        pendingSource = null
        stage = ProximityStage.IDLE
        reason = stopReason
        return if (wasNear) ProximityAction.Leave(stopReason) else ProximityAction.None
    }

    /** 초기 리스너 연결 시 현재 알림 상태만 수동 반영하며 접근을 트리거하지 않는다. */
    fun syncInitialPhoneKeyState(connected: Boolean) {
        phoneKeyConnected = connected
    }

    fun onSignal(signal: ProximitySignal, listenerConnected: Boolean): ProximityAction {
        if (signal.source == ProximitySignalSource.TESLA_NOTIFICATION) {
            phoneKeyConnected = signal.kind == ProximitySignalKind.CONNECTED
        }
        // 공식 앱 알림 리스너가 활성 상태일 때 보조 ACL 단독 CONNECTED로 중복 진입하지 않는다.
        if (listenerConnected && signal.confidence == ProximityConfidence.SECONDARY &&
            signal.kind == ProximitySignalKind.CONNECTED && !phoneKeyConnected
        ) {
            return ProximityAction.None
        }

        lastSource = signal.source
        if (!armed) return ProximityAction.None

        val now = signal.receivedElapsedMs
        return when (signal.kind) {
            ProximitySignalKind.CONNECTED -> handleConnected(signal, now)
            ProximitySignalKind.DISCONNECTED -> handleDisconnected(signal, now)
        }
    }

    private fun handleConnected(signal: ProximitySignal, now: Long): ProximityAction {
        if (stage == ProximityStage.NEAR || stage == ProximityStage.DEBOUNCING) {
            return ProximityAction.None
        }
        if (stage == ProximityStage.COOLDOWN) {
            if (now < cooldownUntilMs) {
                reason = "PROXIMITY_COOLDOWN"
                return ProximityAction.None
            }
            stage = ProximityStage.IDLE
        }
        val token = ++debounceToken
        debounceDueAtMs = now + debounceMs
        pendingSource = signal.source
        stage = ProximityStage.DEBOUNCING
        reason = null
        return ProximityAction.ScheduleDebounce(debounceMs, token)
    }

    private fun handleDisconnected(signal: ProximitySignal, now: Long): ProximityAction {
        // 알림 리스너가 연결 중이고 Phone Key가 아직 연결됨이면 보조 BLE 해제 하나로 이탈 확정하지 않는다.
        if (signal.confidence == ProximityConfidence.SECONDARY && phoneKeyConnected) {
            return ProximityAction.None
        }
        return endObservation(now)
    }

    fun endObservation(now: Long, endReason: String = "PROXIMITY_DEPARTED"): ProximityAction {
        debounceToken++
        debounceDueAtMs = null
        pendingSource = null
        val wasNear = stage == ProximityStage.NEAR
        cooldownUntilMs = now + cooldownMs
        stage = if (wasNear || endReason == "CAR_BOARDED") ProximityStage.COOLDOWN else ProximityStage.IDLE
        reason = endReason
        return if (wasNear) ProximityAction.Leave(endReason) else ProximityAction.None
    }

    fun onDebounceElapsed(token: Long, now: Long): ProximityAction {
        if (!armed || stage != ProximityStage.DEBOUNCING || token != debounceToken) {
            return ProximityAction.None
        }
        val due = debounceDueAtMs ?: return ProximityAction.None
        if (now < due) {
            return ProximityAction.ScheduleDebounce(due - now, token)
        }
        val source = pendingSource ?: ProximitySignalSource.TESLA_NOTIFICATION
        debounceDueAtMs = null
        pendingSource = null
        stage = ProximityStage.NEAR
        reason = null
        return ProximityAction.Enter(source)
    }

    /** 한 번의 접근에서 명령이 실행 완료되면 쿨다운을 설정해 재진입을 막는다. */
    fun markCommandCompleted(now: Long) {
        debounceToken++
        debounceDueAtMs = null
        pendingSource = null
        cooldownUntilMs = now + cooldownMs
        stage = ProximityStage.COOLDOWN
        reason = "COMMAND_COMPLETED_COOLDOWN"
    }

    /** 음성 회차가 종료되었으나 아직 차량 근처에 있을 때 이탈 전까지 재실행하지 않는다. */
    fun markSessionEnded(now: Long, endReason: String) {
        debounceToken++
        debounceDueAtMs = null
        pendingSource = null
        cooldownUntilMs = now + cooldownMs
        stage = ProximityStage.COOLDOWN
        reason = endReason
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 1_500L
        const val DEFAULT_COOLDOWN_MS = 30_000L
    }
}
