package com.kevin.hrtracker.domain

import com.kevin.hrtracker.data.entity.HrSample

/**
 * Pro Session persistierte Kennzahlen. Hängen nur an den Samples und am Zonen-Snapshot der
 * Session (maxHrUsed, restingHr), nicht an aktuellen Settings — daher sicher cachebar.
 * Kalorien bleiben on-read, weil sie vom aktuellen Gewicht abhängen.
 *
 * VERSION erhöhen, wenn sich eine Formel ändert: Sessions mit kleinerer metricsVersion
 * werden beim App-Start neu berechnet.
 * v7: synthetische RR → rmssdValidBeats = 0 (Marker für History/Form).
 * v8: zoneSeconds mit Unter-Z1-Bucket am Ende; BPM unter Z1 zählt nicht mehr als Z1.
 */
data class SessionMetrics(
    val activeMs: Long,
    val avgBpm: Int?,
    val trimp: Int?,
    val hrr60: Int?,
    val rmssd: Int?,
    val rmssdValidBeats: Int?,
    val rmssdArtefactPct: Double?,
    val zoneSeconds: String? = null
) {
    companion object {
        const val VERSION = 8

        fun compute(
            samples: List<HrSample>, maxHr: Int, restingHr: Int?, isHrvMeasurement: Boolean = false,
            zones: List<ZoneBounds>? = null
        ): SessionMetrics {
            val hrv = HrvCalculator.analyze(samples, HrvQuality.discardMsFor(isHrvMeasurement))
            return SessionMetrics(
                activeMs = SampleIntervals.activeMs(samples),
                avgBpm = SampleIntervals.avgBpm(samples),
                trimp = TrimpCalculator.compute(samples, maxHr, restingHr),
                hrr60 = HrRecovery.computeHrRecovery(samples.sortedBy { it.timestampMs }, maxHr)?.hrr60,
                rmssd = hrv?.rmssd,
                // 0 = synthetic RR (no real beats); analyze() never yields 0 valid beats, so the combination rmssd == null && rmssdValidBeats == 0 is unique.
                rmssdValidBeats = hrv?.validBeats ?: if (HrvCalculator.isSyntheticRr(samples)) 0 else null,
                rmssdArtefactPct = hrv?.artefactPct,
                zoneSeconds = zones?.let { encodeZoneSeconds(HrZoneCalculator.aggregateTimeInZone(samples, it), it.size) }
            )
        }

        /** "s1,…,sN,sU" in whole seconds: zone 1 first, last = time below zone 1 ([HrZoneCalculator.BELOW_ZONE_1]); missing zones are 0. Rows before VERSION 8 lack sU. */
        fun encodeZoneSeconds(timeInZone: Map<Int, Long>, zoneCount: Int): String =
            ((1..zoneCount) + HrZoneCalculator.BELOW_ZONE_1).joinToString(",") { z -> (timeInZone[z] ?: 0L).toString() }

        /** History mini bar: [below Z1, Z1..ZN]. Old format without the below bucket → 0. null for invalid input or length. */
        fun zoneBarDurations(csv: String?, zoneCount: Int = 5): List<Long>? {
            val v = decodeZoneSeconds(csv) ?: return null
            return when (v.size) {
                zoneCount + 1 -> listOf(v[zoneCount]) + v.take(zoneCount)
                zoneCount -> listOf(0L) + v
                else -> null
            }
        }

        /** Inverse of [encodeZoneSeconds]; null for null/blank/malformed/negative input (UI then hides the bar). */
        fun decodeZoneSeconds(csv: String?): List<Long>? {
            if (csv.isNullOrBlank()) return null
            val values = csv.split(',').map { it.trim().toLongOrNull() ?: return null }
            return values.takeIf { v -> v.isNotEmpty() && v.all { it >= 0 } }
        }
    }
}
