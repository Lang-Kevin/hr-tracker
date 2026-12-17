package com.kevin.hrtracker.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import com.kevin.hrtracker.data.entity.HrSample

@Serializable
data class ZoneBounds(val zone: Int, val lo: Int, val hi: Int) {
    val label: String get() = "Z$zone"
}

enum class ZoneModel { HR_MAX, KARVONEN }

object HrZoneCalculator {

    private const val MIN_BPM = 30
    private const val MAX_BPM = 220
    // Lücke > MAX_SAMPLE_GAP_MS = Pause/BLE-Dropout, Dauer zählt nicht in Zeit-in-Zone.
    private const val MAX_SAMPLE_GAP_MS = SampleIntervals.MAX_GAP_MS

    fun zonesToBoundaries(zones: List<ZoneBounds>): List<Int> =
        listOf(zones.first().lo) + zones.map { it.hi }   // Größe 6

    fun boundariesToZones(b: List<Int>): List<ZoneBounds> =
        (0 until 5).map { ZoneBounds(it + 1, b[it], b[it + 1]) }

    // ponytail: Grenze[index]=value auf [MIN_BPM+index, MAX_BPM-(lastIndex-index)] klemmen,
    // damit Kaskade garantiert in 30..220 und streng aufsteigend bleibt.
    fun adjustBoundary(boundaries: List<Int>, index: Int, value: Int): List<Int> {
        val b = boundaries.toIntArray()
        val lastIndex = b.size - 1
        val lo = MIN_BPM + index
        val hi = MAX_BPM - (lastIndex - index)
        b[index] = value.coerceIn(lo, hi)
        for (i in index - 1 downTo 0) if (b[i] >= b[i + 1]) b[i] = b[i + 1] - 1
        for (i in index + 1 until b.size) if (b[i] <= b[i - 1]) b[i] = b[i - 1] + 1
        return b.toList()
    }

    private val zonePercentages = listOf(
        1 to (0.50 to 0.60),
        2 to (0.60 to 0.70),
        3 to (0.70 to 0.80),
        4 to (0.80 to 0.90),
        5 to (0.90 to 1.00)
    )

    fun tanakaMaxHr(age: Int): Int = (208 - 0.7 * age).toInt()

    // Zonenmodell ist explizit per ZoneModel wählbar (Default HR_MAX/%HRmax).
    // Bei KARVONEN wird die Herzfrequenzreserve (maxHr - restingHr) verwendet.
    fun calculateZones(
        maxHr: Int,
        restingHr: Int?,
        model: ZoneModel = ZoneModel.HR_MAX
    ): List<ZoneBounds> {
        // ponytail: KARVONEN ohne restingHr fällt bewusst auf %HRmax zurück (kein Crash, kein Fake-HRR).
        val useKarvonen = model == ZoneModel.KARVONEN && restingHr != null
        return zonePercentages.map { (zone, pcts) ->
            val (lo, hi) = if (useKarvonen) {
                val hrr = maxHr - restingHr!!
                Pair(
                    (hrr * pcts.first + restingHr).toInt(),
                    (hrr * pcts.second + restingHr).toInt()
                )
            } else {
                Pair(
                    (maxHr * pcts.first).toInt(),
                    (maxHr * pcts.second).toInt()
                )
            }
            ZoneBounds(zone, lo, hi)
        }
    }

    /**
     * Liefert die Zonen einer Session: bevorzugt den persistierten Snapshot
     * (zoneSnapshotJson, enthält ggf. Custom-Zonen), Fallback auf Neuberechnung
     * via calculateZones bei NULL oder Parse-Fehler. Der Fallback reproduziert
     * die Legacy-Regel (v1-Sessions ohne Snapshot): KARVONEN wenn restingHr
     * gesetzt ist, sonst HR_MAX.
     */
    fun resolveZones(
        zoneSnapshotJson: String?,
        maxHr: Int,
        restingHr: Int?
    ): List<ZoneBounds> =
        zoneSnapshotJson
            ?.let { runCatching { Json.decodeFromString<List<ZoneBounds>>(it) }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }
            // ponytail: Kein Snapshot = Session von vor DB-v2 (MIGRATION_1_2 hat nicht
            // backfilled). Damals galt implizit Karvonen, sobald ein Ruhepuls gesetzt war.
            // Genau so weiterbewerten, sonst verschieben sich die Grenzen alter Sessions
            // rückwirkend. Für alles ab v2 ist der Snapshot die Quelle der Wahrheit.
            ?: calculateZones(
                maxHr,
                restingHr,
                if (restingHr != null) ZoneModel.KARVONEN else ZoneModel.HR_MAX
            )

    /** Zone number for BPM below the lower bound of zone 1 (does not count as zone 1). */
    const val BELOW_ZONE_1 = 0

    fun zoneFor(bpm: Int, zones: List<ZoneBounds>): Int {
        if (zones.isNotEmpty() && bpm < zones.first().lo) return BELOW_ZONE_1
        for (z in zones) { if (bpm <= z.hi) return z.zone }
        return 5
    }

    /** Zone with the most time among 1..N (never BELOW_ZONE_1). Only below-zone-1 time → 1, no time at all → 3 (previous default). */
    fun dominantZone(timeInZone: Map<Int, Long>): Int =
        // Zones with 0 s (key present, sub-second time floored) must not win over "only below".
        timeInZone.filter { it.key != BELOW_ZONE_1 && it.value > 0L }.maxByOrNull { it.value }?.key
            ?: if ((timeInZone[BELOW_ZONE_1] ?: 0L) > 0L) 1 else 3

    /**
     * Erkennt Verbindungs-Lücken (BLE-Dropout) als Timestamp-Bereiche.
     * Ein Bereich entsteht zwischen zwei aufeinanderfolgenden Samples mit Δt > MAX_SAMPLE_GAP_MS.
     * @return Liste von LongRange(startMs..endMs), aufsteigend nach Zeit. Leer wenn keine Lücke.
     */
    fun detectGaps(samples: List<HrSample>): List<LongRange> {
        if (samples.size < 2) return emptyList()
        val sorted = samples.sortedBy { it.timestampMs }
        val gaps = mutableListOf<LongRange>()
        for (i in 0 until sorted.size - 1) {
            val cur = sorted[i].timestampMs
            val next = sorted[i + 1].timestampMs
            if (next - cur > MAX_SAMPLE_GAP_MS) {
                gaps += cur..next
            }
        }
        return gaps
    }

    /**
     * Aggregates time spent in each zone from a list of HR samples.
     * Calculates duration between consecutive samples and assigns to the zone of the first sample.
     * Only valid intervals (Δt ≤ MAX_SAMPLE_GAP_MS) count, no last-sample credit; total ≈ SampleIntervals.activeMs (per-zone floor → up to 1 s below per zone).
     * Accumulates milliseconds per zone and divides by 1000 only once at the end,
     * to avoid systematic loss of sub-second remainders on BLE jitter.
     * BPM below zone 1 → key [BELOW_ZONE_1].
     *
     * @param samples List of HR samples, must be sorted by timestamp
     * @param zones Zone bounds (typically from calculateZones)
     * @return Map of zone -> total duration in seconds
     */
    fun aggregateTimeInZone(samples: List<HrSample>, zones: List<ZoneBounds>): Map<Int, Long> {
        if (samples.isEmpty()) return emptyMap()

        val sorted = samples.sortedBy { it.timestampMs }
        val msPerZone = mutableMapOf<Int, Long>()
        for (i in 0 until sorted.size - 1) {
            val gapMs = sorted[i + 1].timestampMs - sorted[i].timestampMs
            if (gapMs > MAX_SAMPLE_GAP_MS) continue
            val zone = zoneFor(sorted[i].bpm, zones)
            msPerZone[zone] = (msPerZone[zone] ?: 0L) + gapMs
        }
        return msPerZone.mapValues { it.value / 1000L }
    }

    /**
     * Erkennt das Zonenmodell einer Session aus ihren aufgelösten Zonen (ohne Migration).
     * Vergleicht die Grenzen mit beiden Modellen; keines passt → "custom".
     */
    fun detectZoneModel(zones: List<ZoneBounds>, maxHr: Int, restingHr: Int?): String {
        fun bounds(list: List<ZoneBounds>) = list.map { it.lo to it.hi }
        val actual = bounds(zones)
        return when {
            restingHr != null && actual == bounds(calculateZones(maxHr, restingHr, ZoneModel.KARVONEN)) -> "karvonen"
            actual == bounds(calculateZones(maxHr, restingHr, ZoneModel.HR_MAX)) -> "percent_hrmax"
            else -> "custom"
        }
    }
}
