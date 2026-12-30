package com.heytesla.app.fleet

import android.content.Context
import androidx.core.content.edit
import java.time.Clock
import java.time.YearMonth
import java.time.ZoneOffset

internal enum class FleetUsageKind { DATA, COMMAND, WAKE }

data class FleetUsageSnapshot(
    val month: String,
    val dataCount: Int,
    val wakeCount: Int,
    val commandCount: Int,
    val estimatedUsd: Double,
    val proactiveWakePaused: Boolean,
) {
    val remainingUsd: Double
        get() = (FleetUsageMeter.MONTHLY_BUDGET_USD - estimatedUsd).coerceAtLeast(0.0)
    val remainingFraction: Float
        get() = (remainingUsd / FleetUsageMeter.MONTHLY_BUDGET_USD).toFloat().coerceIn(0f, 1f)
}

internal data class FleetUsageCounts(
    val month: String,
    val data: Int = 0,
    val wake: Int = 0,
    val command: Int = 0,
)

internal interface FleetUsageStore {
    fun read(): FleetUsageCounts?
    fun save(counts: FleetUsageCounts)
}

internal class PreferencesFleetUsageStore(context: Context) : FleetUsageStore {
    private val prefs = context.getSharedPreferences("fleet_usage_v1", Context.MODE_PRIVATE)

    override fun read(): FleetUsageCounts? = prefs.getString("month", null)?.let { month ->
        FleetUsageCounts(month, prefs.getInt("data", 0), prefs.getInt("wake", 0), prefs.getInt("command", 0))
    }

    override fun save(counts: FleetUsageCounts) {
        prefs.edit {
            putString("month", counts.month)
            putInt("data", counts.data)
            putInt("wake", counts.wake)
            putInt("command", counts.command)
        }
    }
}

/** 이 앱의 요청 횟수 기반 추정치. 응답 실패도 포함하며 Tesla 청구 내역은 아니다. */
internal class FleetUsageMeter(
    private val store: FleetUsageStore? = null,
    clock: Clock = Clock.systemUTC(),
) {
    private val utc = clock.withZone(ZoneOffset.UTC)
    private var counts = store?.read()

    private fun current(): FleetUsageCounts {
        val month = YearMonth.now(utc).toString()
        val saved = counts
        if (saved?.month == month) return saved
        return FleetUsageCounts(month).also {
            counts = it
            if (saved != null) store?.save(it)
        }
    }

    private fun FleetUsageCounts.snapshot(): FleetUsageSnapshot {
        val usd = data * DATA_USD + command * COMMAND_USD + wake * WAKE_USD
        return FleetUsageSnapshot(month, data, wake, command, usd, usd + 1e-9 >= PROACTIVE_WAKE_CAP_USD)
    }

    @Synchronized fun snapshot(): FleetUsageSnapshot = current().snapshot()

    @Synchronized fun allowsProactiveWake(): Boolean = !snapshot().proactiveWakePaused

    @Synchronized fun record(kind: FleetUsageKind): FleetUsageSnapshot {
        val c = current()
        val next = when (kind) {
            FleetUsageKind.DATA -> c.copy(data = c.data + 1)
            FleetUsageKind.WAKE -> c.copy(wake = c.wake + 1)
            FleetUsageKind.COMMAND -> c.copy(command = c.command + 1)
        }
        counts = next
        store?.save(next)
        return next.snapshot()
    }

    // 한도 검사와 예약 사이에 다른 요청이 끼어들지 않도록 한 번에 처리한다.
    @Synchronized fun tryRecordProactiveWake(): FleetUsageSnapshot? =
        if (allowsProactiveWake()) record(FleetUsageKind.WAKE) else null

    companion object {
        const val DATA_USD = 0.002
        const val COMMAND_USD = 0.001
        const val WAKE_USD = 0.02
        const val MONTHLY_BUDGET_USD = 10.0
        const val PROACTIVE_WAKE_CAP_USD = 8.50
        val safetyThresholdFraction =
            ((MONTHLY_BUDGET_USD - PROACTIVE_WAKE_CAP_USD) / MONTHLY_BUDGET_USD).toFloat()
    }
}
