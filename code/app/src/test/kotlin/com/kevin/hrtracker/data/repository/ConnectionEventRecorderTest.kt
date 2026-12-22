package com.kevin.hrtracker.data.repository

import com.kevin.hrtracker.ble.BleConnectionEvent
import com.kevin.hrtracker.ble.ConnectionEventType
import com.kevin.hrtracker.data.entity.ConnectionEvent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// Synchronous: Unconfined scope + UNDISPATCHED start means no sleeps or timing needed.
class ConnectionEventRecorderTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val events = MutableSharedFlow<BleConnectionEvent>(replay = 0, extraBufferCapacity = 64)
    private val rows = mutableListOf<ConnectionEvent>()
    private val errors = mutableListOf<Pair<BleConnectionEvent, Exception>>()

    private fun recorder(insert: suspend (ConnectionEvent) -> Unit = { rows.add(it) }) =
        ConnectionEventRecorder(scope, insert, onError = { _, e, ex -> errors.add(e to ex) })

    private fun event(type: ConnectionEventType, ts: Long, status: Int? = null) =
        BleConnectionEvent(type, ts, status)

    @Test
    fun start_subscribesBeforeReturning() {
        // Queueing dispatcher like Dispatchers.IO: without UNDISPATCHED the body would still be queued
        // when the first event is emitted, and the event would be lost (replay = 0).
        val queue = ArrayDeque<Runnable>()
        val queued = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { queue.add(block) }
        }
        val r = ConnectionEventRecorder(CoroutineScope(SupervisorJob() + queued), { rows.add(it) })
        r.start(7L, events)
        events.tryEmit(event(ConnectionEventType.DISCONNECTED, 1000L, 133))
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(1, rows.size)
        assertEquals(7L, rows[0].sessionId)
        assertEquals("DISCONNECTED", rows[0].type)
        assertEquals(1000L, rows[0].timestampMs)
        assertEquals(133, rows[0].gattStatus)
    }

    @Test
    fun keepsRecordingUntilStop() {
        val r = recorder()
        r.start(1L, events)
        events.tryEmit(event(ConnectionEventType.DISCONNECTED, 1L, 8))
        events.tryEmit(event(ConnectionEventType.RECONNECT_ATTEMPT, 2L))
        events.tryEmit(event(ConnectionEventType.RECONNECT_ATTEMPT, 3L))
        events.tryEmit(event(ConnectionEventType.CONNECTED, 4L))
        assertEquals(listOf("DISCONNECTED", "RECONNECT_ATTEMPT", "RECONNECT_ATTEMPT", "CONNECTED"), rows.map { it.type })
        assertEquals(listOf(1L, 2L, 3L, 4L), rows.map { it.timestampMs })

        r.stop()
        events.tryEmit(event(ConnectionEventType.CONNECTED, 5L))
        assertEquals(4, rows.size)
    }

    @Test
    fun insertFailure_doesNotEndRecording() {
        var first = true
        val r = recorder(insert = {
            if (first) { first = false; throw IllegalStateException("FK") }
            rows.add(it)
        })
        r.start(1L, events)
        val failing = event(ConnectionEventType.DISCONNECTED, 1L)
        events.tryEmit(failing)
        assertEquals(1, errors.size)
        assertEquals(failing, errors[0].first)
        assertTrue(errors[0].second is IllegalStateException)

        events.tryEmit(event(ConnectionEventType.CONNECTED, 2L))
        assertEquals(listOf("CONNECTED"), rows.map { it.type })
    }

    @Test
    fun start_replacesPreviousSession() {
        val r = recorder()
        r.start(1L, events)
        r.start(2L, events)
        events.tryEmit(event(ConnectionEventType.CONNECTED, 1L))
        assertEquals(1, rows.size)
        assertEquals(2L, rows[0].sessionId)
    }

    @Test
    fun stop_withoutStart_isNoOp() {
        recorder().stop()
        assertTrue(rows.isEmpty())
    }
}
