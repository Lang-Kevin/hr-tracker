package com.kevin.hrtracker.domain

import com.kevin.hrtracker.data.entity.HrSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class SessionMetricsTest {

    @Test
    fun `metrics ignore pause`() {
        // 30 min @150, 10 min Pause, 30 min @150
        val first = (0..1800).map { HrSample(sessionId = 1, timestampMs = it * 1_000L, bpm = 150) }
        val offset = first.last().timestampMs + 10 * 60_000L
        val second = (0..1800).map { HrSample(sessionId = 1, timestampMs = offset + it * 1_000L, bpm = 150) }
        val m = SessionMetrics.compute(first + second, maxHr = 190, restingHr = 60)
        assertEquals(60 * 60_000L, m.activeMs)
        assertEquals(150, m.avgBpm)
        assertEquals(156, m.trimp)
    }

    @Test
    fun `hrv session discards stabilisation minute`() {
        val samples = (0 until 300).map { t ->
            val rr = if (t % 2 == 0) 1000 else if (t < 60) 1100 else 1020
            HrSample(sessionId = 1, timestampMs = t * 1_000L, bpm = 60, rrIntervalsMs = rr.toString())
        }
        val hrv = SessionMetrics.compute(samples, maxHr = 190, restingHr = 60, isHrvMeasurement = true)
        assertEquals(20, hrv.rmssd)
        assertEquals(240, hrv.rmssdValidBeats)
        assertEquals(0.0, hrv.rmssdArtefactPct!!, 1e-9)
        assertEquals(48, SessionMetrics.compute(samples, maxHr = 190, restingHr = 60).rmssd)
    }

    private val zoneSamples = (0..600).map { HrSample(sessionId = 1, timestampMs = it * 1_000L, bpm = 100 + it / 10) }

    @Test
    fun `zone seconds codec round trip`() {
        val csv = SessionMetrics.encodeZoneSeconds(mapOf(1 to 90L, 3 to 916L, 0 to 42L), zoneCount = 5)
        assertEquals("90,0,916,0,0,42", csv)
        assertEquals(listOf(90L, 0L, 916L, 0L, 0L, 42L), SessionMetrics.decodeZoneSeconds(csv))
    }

    @Test
    fun `zone bar durations put below first and accept legacy rows`() {
        assertEquals(listOf(6L, 1L, 2L, 3L, 4L, 5L), SessionMetrics.zoneBarDurations("1,2,3,4,5,6"))
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L, 5L), SessionMetrics.zoneBarDurations("1,2,3,4,5"))
        assertNull(SessionMetrics.zoneBarDurations("1,2,3"))
        assertNull(SessionMetrics.zoneBarDurations(null))
    }

    @Test
    fun `decode rejects null, blank, garbage and negatives`() {
        listOf(null, "", " ", "1,x,3", "1,-2").forEach { assertNull(SessionMetrics.decodeZoneSeconds(it)) }
    }

    @Test
    fun `compute caches exactly aggregateTimeInZone`() {
        val zones = HrZoneCalculator.resolveZones(null, 190, 60)
        val m = SessionMetrics.compute(zoneSamples, 190, 60, false, zones = zones)
        val expected = HrZoneCalculator.aggregateTimeInZone(zoneSamples, zones)
        assertTrue((expected[0] ?: 0L) > 0L)  // samples at 100..124 bpm are below Z1 (125)
        assertEquals((1..zones.size).map { expected[it] ?: 0L } + (expected[0] ?: 0L), SessionMetrics.decodeZoneSeconds(m.zoneSeconds))
    }

    @Test
    fun `no zones means no cache`() =
        assertNull(SessionMetrics.compute(zoneSamples, 190, 60, false).zoneSeconds)

    // Optischer Sensor: RR nur aus dem Puls abgeleitet (ganzzahlig gerundet, 1.024-Faktor).
    private fun armband(n: Int) = (0 until n).map { i ->
        val bpm = 95 + i % 5
        HrSample(sessionId = 1, timestampMs = i * 1_000L, bpm = bpm,
            rrIntervalsMs = (60_000.0 / (1.024 * bpm)).roundToInt().toString())
    }

    @Test
    fun `synthetic rr caches no rmssd and zero valid beats`() {
        val m = SessionMetrics.compute(armband(60), 190, 60)
        assertNull(m.rmssd)
        assertEquals(0, m.rmssdValidBeats)
    }

    @Test
    fun `samples without rr cache null valid beats not zero`() {
        val noRr = (0 until 60).map { i -> HrSample(sessionId = 1, timestampMs = i * 1_000L, bpm = 95, rrIntervalsMs = null) }
        val m = SessionMetrics.compute(noRr, 190, 60)
        assertNull(m.rmssd)
        assertNull(m.rmssdValidBeats)
    }

    @Test
    fun `fewer than 30 synthetic samples are not marked`() {
        val m = SessionMetrics.compute(armband(29), 190, 60)
        assertFalse(m.rmssd == null && m.rmssdValidBeats == 0)
    }
}
