package com.kevin.hrtracker.data.repository

import android.util.Log
import com.kevin.hrtracker.ble.BleConnectionEvent
import com.kevin.hrtracker.ble.HrBleManager
import com.kevin.hrtracker.ble.ParsedHr
import com.kevin.hrtracker.data.db.HrDatabase
import com.kevin.hrtracker.data.entity.ConnectionEvent
import com.kevin.hrtracker.data.entity.HrSample
import com.kevin.hrtracker.data.entity.Session
import com.kevin.hrtracker.data.entity.isHrvMeasurement
import com.kevin.hrtracker.data.entity.toHrvMeasurements
import com.kevin.hrtracker.domain.ActiveClock
import com.kevin.hrtracker.domain.Readiness
import com.kevin.hrtracker.domain.SessionMetrics
import com.kevin.hrtracker.domain.HrZoneCalculator
import com.kevin.hrtracker.domain.ZoneBounds
import com.kevin.hrtracker.domain.ZoneModel
import com.kevin.shared.domain.SavedDevice
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SessionRepository @Inject constructor(
    private val db: HrDatabase,
    private val bleManager: HrBleManager,
    private val settingsRepository: SettingsRepository
) {
    companion object {
        private const val TAG = "SessionRepository"

        internal fun newSession(
            label: String, startedAtMs: Long, maxHrUsed: Int, restingHr: Int?, zoneJson: String, posture: String?,
            deviceName: String? = null, deviceAddress: String? = null
        ) = Session(
            label = label,
            startedAt = startedAtMs,
            endedAt = null,
            maxHrUsed = maxHrUsed,
            restingHr = restingHr,
            zoneSnapshotJson = zoneJson,
            posture = posture,
            deviceName = deviceName,
            deviceAddress = deviceAddress
        )

        /** Gespeicherter Name (ohne Adress-Platzhalter) vor BLE-Name; null ohne Adresse. */
        internal fun deviceNameFor(address: String?, saved: List<SavedDevice>, bleName: String?): String? {
            if (address == null) return null
            return saved.firstOrNull { it.address == address }?.name?.takeIf { it.isNotBlank() && it != address }
                ?: bleName?.takeIf { it.isNotBlank() }
        }

        internal fun connectionEventRow(sessionId: Long, e: BleConnectionEvent) = ConnectionEvent(
            sessionId = sessionId, timestampMs = e.timestampMs, type = e.type.name, gattStatus = e.gattStatus
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _activeSessionId = MutableStateFlow<Long?>(null)
    val activeSessionId: StateFlow<Long?> = _activeSessionId.asStateFlow()

    private val _hrvRemainingSec = MutableStateFlow<Int?>(null)
    val hrvRemainingSec: StateFlow<Int?> = _hrvRemainingSec.asStateFlow()
    @Volatile private var hrvTargetSec = 0

    fun setHrvTarget(sec: Int) {
        hrvTargetSec = sec
        _hrvRemainingSec.value = sec
    }

    /** Aktualisiert die verbleibenden HRV-Sekunden (ohne Pausen) und gibt sie zurück. */
    fun tickHrv(): Int? {
        if (_activeSessionId.value == null || hrvTargetSec <= 0) return null
        val remaining = hrvTargetSec - (activeElapsedMs() / 1000).toInt()
        _hrvRemainingSec.value = remaining.coerceAtLeast(0)
        return remaining
    }

    val activeSession = activeSessionId.flatMapLatest { id ->
        if (id == null) flowOf(null) else db.sessionDao().getByIdFlow(id)
    }

    private var sampleJob: Job? = null
    private var activeHrFlow: Flow<ParsedHr>? = null
    @Volatile
    private var clock: ActiveClock? = null

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _pausedByConnectionLoss = MutableStateFlow(false)
    val pausedByConnectionLoss: StateFlow<Boolean> = _pausedByConnectionLoss.asStateFlow()

    init {
        // Taken before launch: sessions started after construction must not count as orphans
        val cutoff = System.currentTimeMillis()
        scope.launch {
            try {
                db.sessionDao().closeOrphanedSessions(cutoff = cutoff)
                db.sessionDao().permanentlyDeleteTrashed()
                Log.d("HRTracker", "Orphaned sessions closed, trash purged")
                // Einmalig nach Update/Formeländerung: fehlende oder veraltete Kennzahlen nachrechnen
                val stale = db.sessionDao().getWithStaleMetrics(SessionMetrics.VERSION)
                var successful = 0
                stale.forEach { session ->
                    try {
                        refreshMetrics(session)
                        successful++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Error refreshing metrics for session ${session.id}", e)
                    }
                }
                if (successful > 0) Log.d("HRTracker", "Metrics backfilled: $successful sessions")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Error during initialization", e)
            }
        }
    }

    suspend fun startSession(
        label: String,
        maxHrUsed: Int,
        restingHr: Int?,
        zoneModel: ZoneModel = ZoneModel.HR_MAX,
        hrSamples: Flow<ParsedHr> = bleManager.hrSamples,
        customZones: List<ZoneBounds>? = null,
        posture: String? = null,
        connectionEvents: Flow<BleConnectionEvent> = bleManager.connectionEvents
    ): Long {
        return mutex.withLock {
            _activeSessionId.value?.let { return@withLock it }

            val zones = customZones ?: HrZoneCalculator.calculateZones(maxHrUsed, restingHr, zoneModel)
            val zoneJson = Json.encodeToString<List<ZoneBounds>>(zones)
            val startedAtMs = System.currentTimeMillis()
            val deviceAddress = bleManager.deviceAddress.value
            val saved = try { settingsRepository.savedDevices.first() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { Log.w(TAG, "Saved devices unreadable", e); emptyList() }
            val deviceName = deviceNameFor(deviceAddress, saved, bleManager.deviceName)
            val id = db.sessionDao().insert(
                newSession(label, startedAtMs, maxHrUsed, restingHr, zoneJson, posture, deviceName, deviceAddress)
            )
            clock = ActiveClock(startedAtMs)
            hrvTargetSec = 0
            _hrvRemainingSec.value = null
            _activeSessionId.value = id
            activeHrFlow = hrSamples
            sampleJob?.cancel()
            sampleJob = launchSampleJob(id, hrSamples)
            eventJob?.cancel()
            eventJob = launchEventJob(id, connectionEvents)
            Log.d("HRTracker", "Session $id started: $label posture=$posture")
            id
        }
    }

    private var eventJob: Job? = null

    // UNDISPATCHED: subscribes to the hot flow before startSession returns (no lost first event)
    private fun launchEventJob(id: Long, events: Flow<BleConnectionEvent>): Job =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            events.collect { e ->
                try {
                    db.connectionEventDao().insert(connectionEventRow(id, e))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    // e.g. FK violation if discard raced an in-flight insert — never crash the scope
                    Log.w(TAG, "Connection event not stored for session $id: $e", ex)
                }
            }
        }

    private fun launchSampleJob(id: Long, hrSamples: Flow<ParsedHr>): Job = scope.launch {
        hrSamples.collect { parsed ->
            db.hrSampleDao().insert(
                HrSample(
                    sessionId = id,
                    timestampMs = System.currentTimeMillis(),
                    bpm = parsed.bpm,
                    rrIntervalsMs = if (parsed.rrIntervalsMs.isEmpty()) null
                                    else parsed.rrIntervalsMs.joinToString(",")
                )
            )
            Log.d("HRTracker", "DB: BPM=${parsed.bpm} RR=${parsed.rrIntervalsMs} → session $id")
        }
    }

    fun pause() {
        _activeSessionId.value ?: return
        sampleJob?.cancel()
        sampleJob = null
        _isPaused.value = true
        clock?.pause(System.currentTimeMillis())
    }

    fun resume() {
        val id = _activeSessionId.value ?: return
        val flow = activeHrFlow ?: return
        sampleJob?.cancel()
        sampleJob = null
        _pausedByConnectionLoss.value = false
        sampleJob = launchSampleJob(id, flow)
        clock?.resume(System.currentTimeMillis())
        _isPaused.value = false
    }

    /** Called by service on BLE disconnect — auto-pause, does not interfere with user-pause. */
    fun autoPause() {
        if (_isPaused.value) return // already paused (user or auto)
        _pausedByConnectionLoss.value = true
        pause()
    }

    /** Called by service on BLE reconnect — only resumes if WE caused the pause. */
    fun autoResume() {
        if (!_pausedByConnectionLoss.value) return
        _pausedByConnectionLoss.value = false
        resume()
    }

    suspend fun stopSession(): Long? {
        return mutex.withLock {
            val id = _activeSessionId.value ?: return@withLock null
            sampleJob?.cancel()
            sampleJob = null
            eventJob?.cancel()
            eventJob = null
            _isPaused.value = false
            _pausedByConnectionLoss.value = false
            activeHrFlow = null
            clock = null
            _hrvRemainingSec.value = null
            hrvTargetSec = 0

            withContext(NonCancellable) {
                try {
                    db.sessionDao().closeSession(id, System.currentTimeMillis())
                    Log.d("HRTracker", "Session $id stopped")
                } finally {
                    _activeSessionId.value = null
                }
                // Im Repository-Scope, damit die Navigation zum Detail-Screen nicht auf HRR & Co. wartet
                scope.launch {
                    try {
                        val session = db.sessionDao().getById(id) ?: return@launch
                        refreshMetrics(session)
                        if (session.isHrvMeasurement) updateRestingHrFromHrv()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Error finalizing session $id", e)
                    }
                }
            }
            id
        }
    }

    private suspend fun refreshMetrics(session: Session) {
        val samples = db.hrSampleDao().getSamplesOnce(session.id)
        val zones = HrZoneCalculator.resolveZones(session.zoneSnapshotJson, session.maxHrUsed, session.restingHr)
        val m = SessionMetrics.compute(
            samples, session.maxHrUsed, session.restingHr, session.isHrvMeasurement, zones = zones
        )
        db.sessionDao().updateMetrics(
            id = session.id, activeMs = m.activeMs, avgBpm = m.avgBpm, trimp = m.trimp,
            hrr60 = m.hrr60, rmssd = m.rmssd,
            rmssdValidBeats = m.rmssdValidBeats, rmssdArtefactPct = m.rmssdArtefactPct,
            version = SessionMetrics.VERSION, zoneSeconds = m.zoneSeconds
        )
    }

    /** Übernimmt den 7-Tage-Ø-Ruhepuls der HRV-Messungen, wenn in den Settings aktiviert. */
    private suspend fun updateRestingHrFromHrv() {
        if (!settingsRepository.userSettings.first().autoRestingHr) return
        val measurements = db.sessionDao().getByLabelFlow(Readiness.HRV_LABEL).first().toHrvMeasurements()
        val restingHr = Readiness.summarize(measurements, LocalDate.now()).restingHr7 ?: return
        settingsRepository.setRestingHr(restingHr.coerceIn(20, 100))
        Log.d("HRTracker", "Ruhepuls automatisch aktualisiert: $restingHr")
    }

    suspend fun discardSession() {
        mutex.withLock {
            val id = _activeSessionId.value ?: return@withLock
            sampleJob?.cancel()
            sampleJob = null
            eventJob?.cancel()
            eventJob = null
            _isPaused.value = false
            _pausedByConnectionLoss.value = false
            activeHrFlow = null
            clock = null
            _hrvRemainingSec.value = null
            hrvTargetSec = 0

            withContext(NonCancellable) {
                try {
                    db.milestoneDao().deleteBySession(id)
                    db.sessionDao().deleteById(id)
                    Log.d("HRTracker", "Session $id discarded")
                } finally {
                    _activeSessionId.value = null
                }
            }
        }
    }

    fun stopSessionDetached() {
        scope.launch {
            try {
                stopSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Detached stop failed", e)
            }
        }
    }

    suspend fun getSamplesForSession(sessionId: Long) =
        db.hrSampleDao().getSamplesForSession(sessionId).first()

    fun activeElapsedMs(nowMs: Long = System.currentTimeMillis()): Long =
        clock?.activeElapsedMs(nowMs) ?: 0L

    fun observedMaxBpm(sinceMs: Long): Flow<Int?> = db.hrSampleDao().getObservedMaxBpm(sinceMs)

    fun getSessionsFlow() = db.sessionDao().getAllSessions()

    fun getTrashFlow() = db.sessionDao().getTrashFlow()

    suspend fun deleteSessionsByIds(ids: List<Long>) =
        db.sessionDao().softDeleteByIds(ids, System.currentTimeMillis())

    suspend fun restoreSessionsByIds(ids: List<Long>) = db.sessionDao().restoreByIds(ids)
}
