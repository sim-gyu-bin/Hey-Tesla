package com.heytesla.app.fleet

import com.heytesla.app.ui.diagnosticUsageLabel
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FleetUsageMeterTest {
    private class MemoryStore : FleetUsageStore {
        var saved: FleetUsageCounts? = null
        override fun read() = saved
        override fun save(counts: FleetUsageCounts) { saved = counts }
    }

    private class TestClock(var time: Instant, private val zone: ZoneId = ZoneOffset.UTC) : Clock() {
        override fun getZone() = zone
        override fun withZone(zone: ZoneId): Clock = if (this.zone == zone) this else TestClock(time, zone)
        override fun instant() = time
    }

    @Test fun pricesCountsAndRestoresOnlyMonthlyTotals() {
        val store = MemoryStore()
        val clock = Clock.fixed(Instant.parse("2026-12-31T23:59:59Z"), ZoneId.of("Asia/Seoul"))
        val meter = FleetUsageMeter(store, clock)
        repeat(3) { meter.record(FleetUsageKind.DATA) }
        repeat(2) { meter.record(FleetUsageKind.WAKE) }
        meter.record(FleetUsageKind.COMMAND)
        val snapshot = FleetUsageMeter(store, clock).snapshot()
        assertEquals(FleetUsageCounts("2026-12", 3, 2, 1), store.saved)
        assertEquals(0.047, snapshot.estimatedUsd, 1e-9)
        assertFalse(snapshot.proactiveWakePaused)
    }

    @Test fun utcRolloverClearsPauseAndPersistsNewMonthWithoutRestart() {
        val store = MemoryStore().apply { saved = FleetUsageCounts("2026-12", wake = 425) }
        val clock = TestClock(Instant.parse("2026-12-31T23:59:59.999Z"))
        val meter = FleetUsageMeter(store, clock)
        assertFalse(meter.allowsProactiveWake())
        clock.time = Instant.parse("2027-01-01T00:00:00Z")
        assertEquals(FleetUsageSnapshot("2027-01", 0, 0, 0, 0.0, false), meter.snapshot())
        assertEquals(FleetUsageCounts("2027-01"), store.saved)
        assertTrue(meter.allowsProactiveWake())
    }

    @Test fun exactCapPausesOnlyProactiveRequests() {
        val meter = FleetUsageMeter()
        repeat(424) { meter.record(FleetUsageKind.WAKE) }
        repeat(9) { meter.record(FleetUsageKind.DATA) }
        val below = meter.record(FleetUsageKind.COMMAND)
        // 화면에는 같은 센트 값으로 반올림되더라도 제어 기준은 실제 추정액이다.
        assertTrue(below.diagnosticUsageLabel().startsWith("\$8.50 / \$10.00"))
        assertTrue(meter.allowsProactiveWake())
        val atCap = meter.record(FleetUsageKind.COMMAND)
        assertEquals(8.50, atCap.estimatedUsd, 1e-9)
        assertTrue(atCap.diagnosticUsageLabel().contains("조회 9 · 깨우기 424 · 명령 2"))
        assertFalse(meter.allowsProactiveWake())
        assertNull(meter.tryRecordProactiveWake())
        assertEquals(425, meter.record(FleetUsageKind.WAKE).wakeCount)
        assertTrue(meter.snapshot().proactiveWakePaused)
    }

    @Test fun onlyOneConcurrentWakeCanUseLastBudgetSlot() {
        val meter = FleetUsageMeter()
        repeat(424) { meter.record(FleetUsageKind.WAKE) }
        val pool = Executors.newFixedThreadPool(4)
        try {
            val attempts = List(12) { pool.submit<Boolean> { meter.tryRecordProactiveWake() != null } }
            assertEquals(1, attempts.count { it.get() })
            assertEquals(425, meter.snapshot().wakeCount)
        } finally {
            pool.shutdown()
        }
    }
}
