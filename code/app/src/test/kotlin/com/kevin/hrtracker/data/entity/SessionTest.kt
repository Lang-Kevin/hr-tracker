package com.kevin.hrtracker.data.entity

import com.kevin.hrtracker.domain.Readiness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTest {

    private fun s(
        id: Long,
        label: String = Readiness.HRV_LABEL,
        rmssd: Int? = null,
        valid: Int? = null,
        startedAt: Long = 10_000L,
        deletedAt: Long? = null
    ) = Session(
        id = id, label = label, startedAt = startedAt, endedAt = startedAt + 1, maxHrUsed = 190,
        restingHr = 60, rmssd = rmssd, rmssdValidBeats = valid, deletedAt = deletedAt
    )

    @Test
    fun `rrSynthetic only for null rmssd with zero valid beats`() {
        assertTrue(s(1, rmssd = null, valid = 0).rrSynthetic)
        assertFalse(s(2, rmssd = null, valid = null).rrSynthetic)
        assertFalse(s(3, rmssd = 40, valid = 0).rrSynthetic)
        assertFalse(s(4, rmssd = 40, valid = 200).rrSynthetic)
    }

    @Test
    fun `syntheticRrHrvCount filters label, window and trash`() {
        val list = listOf(
            s(1, rmssd = null, valid = 0, startedAt = 10_000L),                  // counts
            s(2, rmssd = null, valid = 0, startedAt = 1_000L),                   // before window
            s(3, label = "Training", rmssd = null, valid = 0, startedAt = 10_000L), // wrong label
            s(4, rmssd = null, valid = 0, startedAt = 10_000L, deletedAt = 5L),  // trashed
            s(5, rmssd = 40, valid = 200, startedAt = 10_000L)                   // normal HRV
        )
        assertEquals(1, list.syntheticRrHrvCount(sinceMs = 5_000L))
    }
}
