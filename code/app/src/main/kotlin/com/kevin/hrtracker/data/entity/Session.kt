package com.kevin.hrtracker.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.kevin.hrtracker.domain.HrvMeasurement
import com.kevin.hrtracker.domain.HrvPosture
import com.kevin.hrtracker.domain.HrvQuality
import com.kevin.hrtracker.domain.Readiness
import com.kevin.shared.domain.SoftDeletable
import java.time.Instant
import java.time.ZoneId

@Entity
data class Session(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val label: String,
    val startedAt: Long,
    val endedAt: Long?,
    val maxHrUsed: Int,
    val restingHr: Int?,
    val note: String? = null,
    val zoneSnapshotJson: String? = null,
    override val deletedAt: Long? = null,
    // Gecachte Kennzahlen aus SessionMetrics (null bis berechnet, siehe metricsVersion)
    val activeMs: Long? = null,
    val avgBpm: Int? = null,
    val trimp: Int? = null,
    val hrr60: Int? = null,
    val rmssd: Int? = null,
    @ColumnInfo(defaultValue = "0") val metricsVersion: Int = 0,
    /** Subjektive Belastung (CR-10, 0–10), null = nicht bewertet. */
    val rpe: Int? = null,
    /** Anteil geflaggter Schläge in %, DB v7, aus SessionMetrics. */
    val rmssdArtefactPct: Double? = null,
    /** Anzahl gültiger Schläge der RMSSD-Auswertung, DB v7, aus SessionMetrics; 0 mit rmssd == null = synthetische RR (siehe rrSynthetic). */
    val rmssdValidBeats: Int? = null,
    /** Körperhaltung (HrvPosture.name), DB v7, nur HRV-Messungen. */
    val posture: String? = null,
    /** Sekunden je Zone als CSV "s1,…,sN", DB v8, Cache aus SessionMetrics. */
    val zoneSeconds: String? = null,
    /** BLE-Name des Sensors bei Session-Start, DB v9; null = unbekannt/Altdaten. */
    val deviceName: String? = null,
    /** MAC-Adresse des Sensors bei Session-Start, DB v9; null = unbekannt/Altdaten. */
    val deviceAddress: String? = null
) : SoftDeletable

/** Ruhe-HRV-Messung statt Training — zählt nicht in Trainings-Statistiken und Last. */
val Session.isHrvMeasurement: Boolean get() = label == Readiness.HRV_LABEL

/** Sensor sendet nur aus dem Puls abgeleitete RR (z. B. optischer Sensor) → kein RMSSD. Cache-Marker aus SessionMetrics.compute (VERSION ≥ 7). */
val Session.rrSynthetic: Boolean get() = rmssd == null && rmssdValidBeats == 0

/** HRV-Messungen seit [sinceMs] ohne RMSSD wegen synthetischer RR (Hinweis im Form-Tab). */
fun List<Session>.syntheticRrHrvCount(sinceMs: Long): Int =
    count { it.isHrvMeasurement && it.rrSynthetic && it.deletedAt == null && it.startedAt >= sinceMs }

/** HRV-Sessions mit berechneter RMSSD als Messpunkte; Ø-Puls der Messung = Ruhepuls. */
fun List<Session>.toHrvMeasurements(zone: ZoneId = ZoneId.systemDefault()): List<HrvMeasurement> =
    filter { it.isHrvMeasurement && it.rmssd != null && it.deletedAt == null }.map {
        HrvMeasurement(
            date = Instant.ofEpochMilli(it.startedAt).atZone(zone).toLocalDate(),
            timestampMs = it.startedAt,
            rmssd = it.rmssd!!,
            restingHr = it.avgBpm,
            posture = it.posture?.let { p -> runCatching { HrvPosture.valueOf(p) }.getOrNull() },
            reliable = HrvQuality.reason(
                HrvQuality.analysedSeconds(it.activeMs ?: 0L, HrvQuality.STABILISATION_MS),
                it.rmssdValidBeats ?: 0,
                it.rmssdArtefactPct ?: 100.0
            ) == null
        )
    }
