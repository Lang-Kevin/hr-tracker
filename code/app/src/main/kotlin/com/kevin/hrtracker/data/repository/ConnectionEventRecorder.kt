package com.kevin.hrtracker.data.repository

import com.kevin.hrtracker.ble.BleConnectionEvent
import com.kevin.hrtracker.data.entity.ConnectionEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** Persists BLE connection events of one session. Runs from start() to stop(), independent of pause/resume. */
internal class ConnectionEventRecorder(
    private val scope: CoroutineScope,
    private val insert: suspend (ConnectionEvent) -> Unit,
    private val onError: (sessionId: Long, BleConnectionEvent, Exception) -> Unit = { _, _, _ -> }
) {
    // Not thread-safe: start()/stop() are called under the repository mutex.
    private var job: Job? = null

    // UNDISPATCHED: subscribes to the hot flow before start() returns (no lost first event)
    fun start(sessionId: Long, events: Flow<BleConnectionEvent>) {
        job?.cancel()
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            events.collect { e ->
                try {
                    insert(SessionRepository.connectionEventRow(sessionId, e))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    // e.g. FK violation if discard raced an in-flight insert — never crash the scope
                    onError(sessionId, e, ex)
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
