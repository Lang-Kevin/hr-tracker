package com.kevin.hrtracker.domain

import com.kevin.hrtracker.data.entity.HrSample
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class HrvResult(
    val rmssd: Int,            // roundToInt(), nicht truncaten
    val validBeats: Int,       // Schläge ohne Artefakt-Flag im ausgewerteten Teil
    val artefactPct: Double,   // geflaggte / alle Schläge × 100
    val analysedSeconds: Int   // HrvQuality.analysedSeconds(activeMs, effektiver Discard)
)

object HrvCalculator {

    private val VALID_RR_MS = 300..2000
    private const val MEDIAN_HALF_WINDOW = 5          // ±5 Nachbarn = 11er-Fenster
    // ponytail: fester relativer Schwellwert (30 % des lokalen Medians). Ceiling: verpasst kleine
    // Ektopien bei hoher HRV, überflaggt stark unregelmäßige Rhythmen.
    private const val ARTEFACT_REL_THRESHOLD = 0.30
    // HR8 notifiziert ~1 Hz (gemessenes Δt p99 ≈ 1,2 s, max 1,44 s). Größere Lücken = verlorene Notification.
    private const val HRV_MAX_SAMPLE_GAP_MS = 1600L
    private const val RR_SLACK_MS = 400L
    // ponytail: vereinfachtes Berntson-artiges Kriterium (kurz-lang-Muster), kein Kubios-Modell.
    private const val ECTOPIC_K = 4.0
    private const val ECTOPIC_MIN_MS = 50.0
    private const val ECTOPIC_HALF_WINDOW = 45  // ±45 Diffs = 91er-Fenster
    // Armband sendet genau eine RR = 60000/bpm pro Notification → rr*1.024*bpm/1000 ≈ 60 (gemessen 59,8–60,1).
    private const val SYNTH_MIN_RR_SAMPLES = 30
    private const val SYNTH_MIN_DERIVED_PCT = 90
    // 0,4: deckt auch abschneidende Firmware bei 220 bpm (max. ~0,34); echte RR liegen bei ~61,44.
    private const val SYNTH_TOLERANCE = 0.4

    private class Beat(val rr: Int, val breakBefore: Boolean)

    /**
     * RMSSD aus den RR-Intervallen. Aufeinanderfolgende Samples sind aufeinanderfolgende Schläge;
     * über eine Sample-Lücke > MAX_GAP_MS (Pause, Dropout) hinweg wird nicht differenziert.
     * Artefakt: RR außerhalb 300–2000 ms ODER Abweichung > 30 % vom Median des 11er-Fensters
     * (Rohwerte), oder Ektopie-Muster (siehe [flagEctopics]).
     * Beat-Kette bricht bei Uhr-Rücksprung/Duplikat, Lücke > MAX_GAP_MS oder unerklärter Lücke
     * (siehe [isBreak]). Jede Differenz, die einen geflaggten Schlag berührt, entfällt
     * (keine Interpolation). Ergebnis wird gerundet.
     * [discardFirstMs] verwirft die erste aktive Zeit (Einschwingphase), nur wenn die Aufnahme
     * länger ist. Synthetische RR (z. B. optischer Sensor, siehe [isSyntheticRr]) ergibt kein RMSSD → null.
     * Invariante: ein Ergebnis ≠ null hat immer validBeats ≥ 2 (cnt > 0 braucht zwei ungeflaggte Schläge).
     * SessionMetrics nutzt rmssdValidBeats = 0 als Marker für synthetische RR, nie ein Ergebnis mit 0 liefern.
     */
    fun analyze(samples: List<HrSample>, discardFirstMs: Long = 0L): HrvResult? {
        // Einfügereihenfolge (Room-id), Zeitstempel nur als Tiebreaker: Wanduhr kann zurückspringen.
        val sorted = samples.sortedWith(compareBy<HrSample>({ it.id }, { it.timestampMs }))
        if (sorted.isEmpty() || isSyntheticRr(sorted)) return null
        val (activeMs, reachedIdx) = activeAndStart(sorted, discardFirstMs)
        // ponytail: kurze Messungen werden komplett ausgewertet und sind immer TOO_SHORT.
        val discard = if (discardFirstMs > 0 && activeMs > discardFirstMs) discardFirstMs else 0L
        val startIdx = if (discard > 0) reachedIdx else 0

        val beats = ArrayList<Beat>()
        var prev: HrSample? = null
        var pendingBreak = false
        for (k in startIdx until sorted.size) {
            val sample = sorted[k]
            val rrs = sample.rrIntervalsMs?.split(",")?.mapNotNull { it.trim().toIntOrNull() } ?: emptyList()
            if (prev != null && isBreak(prev, sample, rrs.sum())) pendingBreak = true
            prev = sample
            rrs.forEachIndexed { j, rr -> beats.add(Beat(rr, pendingBreak && j == 0)); pendingBreak = false }
        }
        val n = beats.size
        val flagged = flagArtefacts(beats.map { it.rr })
        flagEctopics(beats.map { it.rr }, beats.map { it.breakBefore }, flagged)
        var sumSq = 0.0
        var cnt = 0
        for (i in 1 until n) {
            if (beats[i].breakBefore || flagged[i] || flagged[i - 1]) continue
            val d = (beats[i].rr - beats[i - 1].rr).toDouble()
            sumSq += d * d
            cnt++
        }
        if (cnt == 0) return null
        val flaggedCount = flagged.count { it }
        return HrvResult(
            rmssd = sqrt(sumSq / cnt).roundToInt(),
            validBeats = n - flaggedCount,
            artefactPct = flaggedCount * 100.0 / n,
            analysedSeconds = HrvQuality.analysedSeconds(activeMs, discard)
        )
    }

    fun rmssd(samples: List<HrSample>): Int? = analyze(samples)?.rmssd

    // "RR-Samples" = Samples mit mindestens einem parsebaren RR-Wert.
    internal fun isSyntheticRr(samples: List<HrSample>): Boolean {
        val rrSamples = samples.mapNotNull { s ->
            s.rrIntervalsMs?.split(",")?.mapNotNull { it.trim().toIntOrNull() }?.takeIf { it.isNotEmpty() }?.let { s.bpm to it }
        }
        if (rrSamples.size < SYNTH_MIN_RR_SAMPLES) return false
        val derived = rrSamples.count { (bpm, rrs) ->
            rrs.size == 1 && abs(rrs[0] * 1.024 * bpm / 1000.0 - 60.0) <= SYNTH_TOLERANCE
        }
        return derived * 100 >= rrSamples.size * SYNTH_MIN_DERIVED_PCT
    }

    internal fun flagArtefacts(rr: List<Int>): BooleanArray {
        val n = rr.size
        return BooleanArray(n) { i ->
            val w = rr.subList(max(0, i - MEDIAN_HALF_WINDOW), min(n, i + MEDIAN_HALF_WINDOW + 1)).sorted()
            val med = if (w.size % 2 == 1) w[w.size / 2].toDouble() else (w[w.size / 2 - 1] + w[w.size / 2]) / 2.0
            rr[i] !in VALID_RR_MS || abs(rr[i] - med) > ARTEFACT_REL_THRESHOLD * med
        }
    }

    /**
     * Ektopie-Kriterium für isolierten Spike oder Dip (kurz-lang bzw. lang-kurz: Vorzeitschlag +
     * Ausgleichspause). Schwelle = ECTOPIC_K × Median der lokalen |Δ| (91er-Fenster, Breaks
     * ausgenommen), mindestens ECTOPIC_MIN_MS. Setzt [flagged] in-place; bereits geflaggte Schläge
     * und Break-Grenzen werden übersprungen.
     */
    internal fun flagEctopics(rr: List<Int>, breakBefore: List<Boolean>, flagged: BooleanArray) {
        val n = rr.size
        for (i in 1 until n - 1) {
            if (breakBefore[i] || breakBefore[i + 1] || flagged[i]) continue
            val dIn = (rr[i] - rr[i - 1]).toDouble()
            val dOut = (rr[i + 1] - rr[i]).toDouble()
            // t >= ECTOPIC_MIN_MS: kleine |Δ| oder gleiches Vorzeichen können nie flaggen.
            if (abs(dIn) <= ECTOPIC_MIN_MS || abs(dOut) <= ECTOPIC_MIN_MS || dIn * dOut >= 0) continue
            // Fenster enthält k = i (kein Break bei i, sonst oben übersprungen) → m >= 1.
            val lo = max(1, i - ECTOPIC_HALF_WINDOW)
            val hi = min(n, i + ECTOPIC_HALF_WINDOW + 1)
            val ad = DoubleArray(hi - lo)
            var m = 0
            for (k in lo until hi) if (!breakBefore[k]) ad[m++] = abs(rr[k] - rr[k - 1]).toDouble()
            ad.sort(0, m)
            val med = if (m % 2 == 1) ad[m / 2] else (ad[m / 2 - 1] + ad[m / 2]) / 2.0
            val t = max(ECTOPIC_K * med, ECTOPIC_MIN_MS)
            if (abs(dIn) > t && abs(dOut) > t) flagged[i] = true
        }
    }

    // Aktive Zeit und Startindex (erster Index nach Erreichen von [discard]) in Einfügereihenfolge.
    // Gleiche Semantik wie SampleIntervals.activeMs/activeToWallMs, nur ohne Wanduhr-Sortierung.
    private fun activeAndStart(sorted: List<HrSample>, discard: Long): Pair<Long, Int> {
        var acc = 0L
        var reached = 0
        var found = false
        for (i in 0 until sorted.size - 1) {
            val dt = sorted[i + 1].timestampMs - sorted[i].timestampMs
            if (dt in 1..SampleIntervals.MAX_GAP_MS) acc += dt
            if (!found && discard > 0 && acc >= discard) { reached = i + 1; found = true }
        }
        return acc to reached
    }

    // Beat-Kette bricht bei Uhr-Rücksprung/Duplikat, Lücke > MAX_GAP_MS oder Lücke, die die RR-Summe
    // von b nicht erklärt (verlorene Notification).
    private fun isBreak(a: HrSample, b: HrSample, rrSum: Int): Boolean {
        val dt = b.timestampMs - a.timestampMs
        return dt <= 0 || dt > SampleIntervals.MAX_GAP_MS || dt > max(HRV_MAX_SAMPLE_GAP_MS, rrSum + RR_SLACK_MS)
    }
}
