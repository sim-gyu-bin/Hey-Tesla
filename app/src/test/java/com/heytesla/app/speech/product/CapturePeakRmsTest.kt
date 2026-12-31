package com.heytesla.app.speech.product

import org.junit.Assert.assertEquals
import org.junit.Test

class CapturePeakRmsTest {
    @Test fun splitReadsMeasureFrameEnergyAndKeepTheLoudestFrame() {
        val peak = CapturePeakRms()
        val silence = ByteArray(ProductUtteranceBuffer.CHUNK_BYTES)
        assertEquals(null, peak.value())
        peak.accept(silence, silence.size)
        assertEquals(0, peak.value())
        // 반 프레임 -32768, 반 프레임 무음: 최대 샘플이 아니라 RMS를 기록한다.
        val loud = ByteArray(silence.size) { if (it % 2 == 0) 0 else Byte.MIN_VALUE }
        peak.accept(loud, loud.size / 2)
        peak.accept(silence, silence.size / 2)
        peak.accept(silence, silence.size)
        assertEquals(23170, peak.value())
        peak.accept(loud, loud.size)
        assertEquals(32768, peak.value())
    }

    @Test fun partialLastFrameUsesOnlyReturnedSamples() {
        val peak = CapturePeakRms()
        peak.accept(byteArrayOf(0x58, 2, 0, Byte.MIN_VALUE), 2)
        assertEquals(600, peak.value())
    }
}
