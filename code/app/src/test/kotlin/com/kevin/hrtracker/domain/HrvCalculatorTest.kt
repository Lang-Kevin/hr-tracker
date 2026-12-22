package com.kevin.hrtracker.domain

import com.kevin.hrtracker.data.entity.HrSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class HrvCalculatorTest {

    // id = 0 (Default): Reihenfolge entscheidet allein der Zeitstempel.
    private fun s(t: Long, rr: String?) = HrSample(sessionId = 1, timestampMs = t, bpm = 60, rrIntervalsMs = rr)

    private fun sid(id: Long, t: Long, rr: String?) = HrSample(id = id, sessionId = 1, timestampMs = t, bpm = 60, rrIntervalsMs = rr)

    private fun seq(vararg rr: Int) = rr.mapIndexed { i, v -> s(i * 1000L, v.toString()) }

    @Test
    fun `rmssd over consecutive beats`() {
        // Diffs: +20, -20, +20 → RMSSD 20
        val samples = listOf(s(0, "1000"), s(1_000, "1020"), s(2_000, "1000"), s(3_000, "1020"))
        assertEquals(20, HrvCalculator.rmssd(samples))
    }

    @Test
    fun `multiple rr values per sample are chained`() {
        val samples = listOf(s(0, "1000,1020"), s(1_000, "1000,1020"))
        assertEquals(20, HrvCalculator.rmssd(samples))
    }

    @Test
    fun `no diff across a pause gap`() {
        // Vor der Pause 800 ms, danach 1200 ms: ohne Reset gäbe es einen 400-ms-Sprung
        val samples = listOf(
            s(0, "800"), s(1_000, "810"),
            s(120_000, "1200"), s(121_000, "1210")
        )
        assertEquals(10, HrvCalculator.rmssd(samples))
    }

    @Test
    fun `out of range beat excludes both adjacent diffs`() {
        val r = HrvCalculator.analyze(seq(1000, 1010, 5000, 1000, 1010))!!
        assertEquals(10, r.rmssd)
        assertEquals(4, r.validBeats)
        assertEquals(20.0, r.artefactPct, 1e-9)
        assertNull(HrvCalculator.analyze(seq(1000, 5000, 1010)))
    }

    @Test
    fun `rmssd is rounded not truncated`() {
        assertEquals(11, HrvCalculator.analyze(seq(1000, 1010, 999))!!.rmssd)
    }

    @Test
    fun `double detected beat is flagged and its diffs excluded`() {
        val rr = listOf(800, 820, 800, 820, 800, 400, 420, 800, 820, 800, 820, 800)
        val r = HrvCalculator.analyze(seq(*rr.toIntArray()))!!
        assertEquals(20, r.rmssd)
        assertEquals(10, r.validBeats)
        assertEquals(100.0 * 2 / 12, r.artefactPct, 1e-9)
        val flagged = HrvCalculator.flagArtefacts(rr)
        assertEquals(listOf(5, 6), flagged.indices.filter { flagged[it] })
    }

    @Test
    fun `hrv discard drops first active minute`() {
        val samples = (0 until 300).map { t ->
            val rr = if (t % 2 == 0) 1000 else if (t < 60) 1100 else 1020
            s(t * 1000L, rr.toString())
        }
        val all = HrvCalculator.analyze(samples)!!
        assertEquals(48, all.rmssd)
        assertEquals(299, all.analysedSeconds)
        val r = HrvCalculator.analyze(samples, HrvQuality.STABILISATION_MS)!!
        assertEquals(20, r.rmssd)
        assertEquals(240, r.validBeats)
        assertEquals(0.0, r.artefactPct, 0.0)
        assertEquals(239, r.analysedSeconds)
    }

    @Test
    fun `reading shorter than discard is analysed whole and too short`() {
        val samples = (0 until 30).map { t -> s(t * 1000L, if (t % 2 == 0) "1000" else "1020") }
        val r = HrvCalculator.analyze(samples, HrvQuality.STABILISATION_MS)!!
        assertEquals(20, r.rmssd)
        assertEquals(29, r.analysedSeconds)
        assertEquals(HrvUnreliableReason.TOO_SHORT, HrvQuality.reason(r))
    }

    // Synthetisch (kein echtes Session-Datum): Artefakt-Muster 799,401,280 am Anfang (Doppeldetektion)
    // plus ein großer physiologischer Sprung 842→1104→1085 (Idx 150ff), der NICHT geflaggt werden darf.
    private fun synthRr(i: Int): Int = when {
        i == 0 -> 810; i == 1 -> 825; i == 2 -> 790; i == 3 -> 799; i == 4 -> 401; i == 5 -> 280
        i == 150 -> 842; i == 151 -> 1104; i == 152 -> 1085
        i in 153..160 -> 1090 + ((i * 7) % 5 - 2) * 3
        else -> 805 + (if (i % 2 == 0) 15 else -15) + ((i * 7) % 5 - 2) * 3
    }

    private fun synth() = (0 until 300).map { s(it * 1000L, synthRr(it).toString()) }

    @Test
    fun `synthetic session flags only the double detection not the physiological jump`() {
        val rr = (0 until 300).map { synthRr(it) }
        val flagged = HrvCalculator.flagArtefacts(rr)
        assertEquals(listOf(4, 5), flagged.indices.filter { flagged[it] })
        assertEquals(listOf(401, 280), flagged.indices.filter { flagged[it] }.map { rr[it] })

        val r = HrvCalculator.analyze(synth())!!
        assertEquals(38, r.rmssd)
        assertEquals(298, r.validBeats)
        assertEquals(100.0 * 2 / 300, r.artefactPct, 1e-9)
        assertEquals(299, r.analysedSeconds)

        val d = HrvCalculator.analyze(synth(), HrvQuality.STABILISATION_MS)!!
        assertEquals(40, d.rmssd)
        assertEquals(240, d.validBeats)
        assertEquals(0.0, d.artefactPct, 0.0)
        assertEquals(239, d.analysedSeconds)
    }

    @Test
    fun `quality gates`() {
        assertNull(HrvQuality.reason(180, 180, 5.0))
        assertEquals(HrvUnreliableReason.TOO_SHORT, HrvQuality.reason(179, 500, 0.0))
        assertEquals(HrvUnreliableReason.TOO_FEW_BEATS, HrvQuality.reason(300, 179, 0.0))
        assertEquals(HrvUnreliableReason.TOO_MANY_ARTEFACTS, HrvQuality.reason(300, 300, 5.01))
        assertEquals(HrvUnreliableReason.TOO_SHORT, HrvQuality.reason(100, 100, 50.0))
    }

    @Test
    fun `analysedSeconds helper`() {
        assertEquals(240, HrvQuality.analysedSeconds(300_259, 60_000))
        assertEquals(59, HrvQuality.analysedSeconds(59_000, 60_000))
        assertEquals(180, HrvQuality.analysedSeconds(240_000, 60_000))
    }

    @Test
    fun `no diff across a gap when first sample after gap has no rr`() {
        // Diffs nur 1000→1010 und 1200→1210 (je 10); Sprung 1010→1200 über die Lücke entfällt
        val samples = listOf(
            s(0, "1000"), s(1_000, "1010"),
            s(120_000, null), s(121_000, "1200"), s(122_000, "1210")
        )
        assertEquals(10, HrvCalculator.rmssd(samples))
    }

    @Test
    fun `null without rr data`() {
        assertNull(HrvCalculator.rmssd(listOf(s(0, null), s(1_000, null))))
        assertNull(HrvCalculator.rmssd(listOf(s(0, "1000"))))
    }

    @Test
    fun `clock jump back keeps insert order and breaks the chain`() {
        // Wanduhr springt 1000 → 500 zurück; Reihenfolge über id. Ohne Break wäre RMSSD 49 statt 20.
        val samples = listOf(sid(1, 0, "1000"), sid(2, 1_000, "1020"), sid(3, 500, "1100"), sid(4, 1_500, "1120"))
        assertEquals(20, HrvCalculator.rmssd(samples))
    }

    @Test
    fun `lost notification breaks the chain`() {
        // Sample bei 2000 ms fehlt: Δt 2000 ms, Beat danach 1040 ms. Diff 1000→1040 entfällt; ohne Break wäre RMSSD 33.
        val samples = listOf(s(0, "1000"), s(1_000, "1000"), s(3_000, "1040"), s(4_000, "1000"))
        assertEquals(28, HrvCalculator.rmssd(samples))
    }

    @Test
    fun `normal jitter gap keeps the diff`() {
        // Δt 1440 ms mit RR vorhanden: kein Break, alle drei Diffs zählen (sqrt(3200/3) ≈ 33)
        val samples = listOf(s(0, "1000"), s(1_440, "1040"), s(2_880, "1000"), s(4_320, "1000"))
        assertEquals(33, HrvCalculator.rmssd(samples))
    }

    @Test
    fun `per beat strap at low hr keeps the diff`() {
        // Δt 1700 ms, RR 1700 ms: Schwelle max(1600, 1700+400) → kein Break (RMSSD 33, nicht 28)
        val samples = listOf(s(0, "1700"), s(1_700, "1700"), s(3_400, "1740"), s(5_100, "1700"))
        assertEquals(33, HrvCalculator.rmssd(samples))
    }

    @Test
    fun `ectopic short long pair is flagged and excluded`() {
        // Stabil ±10 ms um 1000, dann Vorzeitschlag 780 + Ausgleichspause 1220 (beide unter 30 %-Regel)
        val rr = (0 until 60).map { i -> when (i) { 30 -> 780; 31 -> 1220; else -> if (i % 2 == 0) 1010 else 990 } }
        val flagged = BooleanArray(rr.size)
        HrvCalculator.flagEctopics(rr, List(rr.size) { false }, flagged)
        assertEquals(listOf(30, 31), flagged.indices.filter { flagged[it] })
        assertEquals(20, HrvCalculator.rmssd(seq(*rr.toIntArray())))
    }

    @Test
    fun `smooth high variability sinus is not flagged as ectopic`() {
        // Sinus ±150 ms, Periode 5 Schläge: |Δ|max ≈ 176 ms, Schwelle ≥ 4 × Median(|Δ|) → nichts flaggen
        val rr = (0 until 200).map { i -> (1000 + 150 * sin(2 * PI * i / 5)).roundToInt() }
        val flagged = BooleanArray(rr.size)
        HrvCalculator.flagEctopics(rr, List(rr.size) { false }, flagged)
        assertEquals(emptyList<Int>(), flagged.indices.filter { flagged[it] })
    }

    @Test
    fun `rr-less sample inside a lost-notification gap keeps the break`() {
        // Δt 2000 → Break; Sample ohne RR dazwischen; Δt 1000 danach. Beat 1100 darf keine Differenz bilden.
        // Ohne Break: Diffs 10 und 90 → RMSSD 64; mit Break: nur 10.
        val samples = listOf(s(0, "1000"), s(1_000, "1010"), s(3_000, null), s(4_000, "1100"))
        assertEquals(10, HrvCalculator.rmssd(samples))
    }

    @Test
    fun `zero delta t duplicate breaks the chain`() {
        // Doppelter Zeitstempel (Δt 0) bei steigender id: Beat 1100 hängt nicht an 1010.
        // Ohne Break: Diffs 10, 90, 10 → RMSSD 53; mit Break: 10.
        val samples = listOf(sid(1, 0, "1000"), sid(2, 1_000, "1010"), sid(3, 1_000, "1100"), sid(4, 2_000, "1110"))
        assertEquals(10, HrvCalculator.rmssd(samples))
    }

    @Test
    fun `flagEctopics with fewer than three beats flags nothing`() {
        for (n in 0..2) {
            val rr = listOf(1000, 1500, 1000).take(n)
            val flagged = BooleanArray(n)
            HrvCalculator.flagEctopics(rr, List(n) { false }, flagged)
            assertEquals(emptyList<Int>(), flagged.indices.filter { flagged[it] })
        }
    }

    @Test
    fun `ectopic pattern adjacent to a break is not flagged`() {
        // Break vor Schlag 31: Kandidat 30 (breakBefore[i+1]) und Kandidat 31 (breakBefore[i]) bleiben ungeflaggt.
        val rr = (0 until 60).map { i -> when (i) { 30 -> 780; 31 -> 1220; else -> if (i % 2 == 0) 1010 else 990 } }
        val flagged = BooleanArray(rr.size)
        HrvCalculator.flagEctopics(rr, List(rr.size) { it == 31 }, flagged)
        assertEquals(emptyList<Int>(), flagged.indices.filter { flagged[it] })
    }

    @Test
    fun `ectopic floor is 50 ms on a quiet baseline`() {
        fun flagsFor(spike: Int): List<Int> {
            val rr = List(60) { i -> if (i == 30) spike else 1000 }
            val flagged = BooleanArray(rr.size)
            HrvCalculator.flagEctopics(rr, List(rr.size) { false }, flagged)
            return flagged.indices.filter { flagged[it] }
        }
        assertEquals(emptyList<Int>(), flagsFor(1040))
        assertEquals(listOf(30), flagsFor(1060))
    }

    // Armband: eine RR pro Notification, RR = 60000/bpm, gespeichert wie der Code es tut.
    private fun armband(n: Int, baseBpm: Int = 95) = (0 until n).map { i ->
        val bpm = baseBpm + (i * 7) % 36
        HrSample(sessionId = 1, timestampMs = i * 500L, bpm = bpm, rrIntervalsMs = ((60000 / bpm * 1000 + 512) / 1024).toString())
    }

    @Test
    fun `synthetic armband rr yields no rmssd`() {
        val samples = armband(200)
        assertTrue(HrvCalculator.isSyntheticRr(samples))
        assertNull(HrvCalculator.analyze(samples))
    }

    @Test
    fun `chest strap rr is not synthetic`() {
        val samples = (0 until 120).map { i -> s(i * 1000L, if (i % 2 == 0) "980,1020" else "1010") }
        assertFalse(HrvCalculator.isSyntheticRr(samples))
        assertNotNull(HrvCalculator.analyze(samples))
    }

    @Test
    fun `synthetic armband rr is detected at very high heart rate`() {
        assertTrue(HrvCalculator.isSyntheticRr(armband(200, baseBpm = 185)))
    }

    @Test
    fun `fewer than 30 synthetic rr samples are not synthetic`() {
        assertFalse(HrvCalculator.isSyntheticRr(armband(29)))
    }

    @Test
    fun `steady heart at 60 bpm with varying rr is not synthetic`() {
        val samples = (0 until 200).map { i -> s(i * 1000L, (950 + (i * 37) % 101).toString()) }
        assertFalse(HrvCalculator.isSyntheticRr(samples))
    }
}
