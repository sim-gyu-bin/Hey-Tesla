package com.heytesla.app.app

/** Main-thread confined. Manual microphone and explicit speech diagnostics share one lease. */
class SessionPolicy {
    data class Session(val id: Long, val deadline: Long, val diagnostic: Boolean = false)
    var current: Session? = null
        private set
    private var nextId = 0L

    fun startManual(now: Long): Session? {
        if (current != null) return null
        return Session(++nextId, now + MANUAL_MS).also { current = it }
    }

    /** STT→dry-run→입력 해제→TTS→출력 해제를 동일 current 안에서 소유한다. */
    internal fun startDiagnostic(now: Long): Session? {
        if (current != null) return null
        return Session(++nextId, now + DIAGNOSTIC_MS, diagnostic = true).also { current = it }
    }

    fun expired(id: Long, now: Long) = current?.let { it.id == id && now >= it.deadline } == true
    fun accepts(id: Long) = current?.id == id
    fun finish(id: Long): Boolean {
        val session = current ?: return false
        if (session.id != id) return false
        current = null
        return true
    }

    companion object {
        const val MANUAL_MS = 10_000L
        const val DIAGNOSTIC_MS = 40_000L
    }
}
