package com.kevin.hrtracker.data.repository

import com.kevin.hrtracker.ble.BleConnectionEvent
import com.kevin.hrtracker.ble.ConnectionEventType
import com.kevin.shared.domain.SavedDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionRepositoryTest {
    @Test
    fun newSession_persistsPosture() {
        val s = SessionRepository.newSession("HRV RMSSD", 1L, 190, 60, "[]", "SITTING")
        assertEquals("SITTING", s.posture)
        assertNull(SessionRepository.newSession("Run", 1L, 190, 60, "[]", null).posture)
    }

    @Test
    fun newSession_persistsDevice() {
        val s = SessionRepository.newSession("Run", 1L, 190, 60, "[]", null, "Pseudo-Sensor [Test]", "AA:BB")
        assertEquals("Pseudo-Sensor [Test]", s.deviceName)
        assertEquals("AA:BB", s.deviceAddress)
        val d = SessionRepository.newSession("Run", 1L, 190, 60, "[]", null)
        assertNull(d.deviceName)
        assertNull(d.deviceAddress)
    }

    @Test
    fun deviceNameFor_savedNameWins() {
        val saved = listOf(SavedDevice("AA:BB", "Brustgurt"))
        assertEquals("Brustgurt", SessionRepository.deviceNameFor("AA:BB", saved, "moofit HR8"))
    }

    @Test
    fun deviceNameFor_savedNameEqualsAddress_usesBleName() {
        val saved = listOf(SavedDevice("AA:BB", "AA:BB"))
        assertEquals("moofit HR8", SessionRepository.deviceNameFor("AA:BB", saved, "moofit HR8"))
    }

    @Test
    fun deviceNameFor_noSavedEntry_usesBleName() {
        assertEquals("moofit HR8", SessionRepository.deviceNameFor("AA:BB", emptyList(), "moofit HR8"))
    }

    @Test
    fun deviceNameFor_blank_returnsNull() {
        assertNull(SessionRepository.deviceNameFor("AA:BB", emptyList(), "  "))
        assertNull(SessionRepository.deviceNameFor("AA:BB", emptyList(), null))
    }

    @Test
    fun deviceNameFor_nullAddress_returnsNull() {
        val saved = listOf(SavedDevice("AA:BB", "Brustgurt"))
        assertNull(SessionRepository.deviceNameFor(null, saved, "moofit HR8"))
    }

    @Test
    fun connectionEventRow_copiesEventFields() {
        val row = SessionRepository.connectionEventRow(
            7L, BleConnectionEvent(ConnectionEventType.DISCONNECTED, 1_234L, 8)
        )
        assertEquals(7L, row.sessionId)
        assertEquals(1_234L, row.timestampMs)
        assertEquals("DISCONNECTED", row.type)
        assertEquals(8, row.gattStatus)
        assertNull(SessionRepository.connectionEventRow(7L, BleConnectionEvent(ConnectionEventType.CONNECTED, 1L)).gattStatus)
    }

    @Test
    fun connectionEventType_namesPinned() {
        // Persisted as TEXT: renaming an entry breaks stored data.
        assertEquals(listOf("CONNECTED", "DISCONNECTED", "RECONNECT_ATTEMPT"), ConnectionEventType.entries.map { it.name })
    }
}
