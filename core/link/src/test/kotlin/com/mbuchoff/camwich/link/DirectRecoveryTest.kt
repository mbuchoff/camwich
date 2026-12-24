package com.mbuchoff.camwich.link

import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectRecoveryTest {
    @Test
    fun `checking a timed-out Wi-Fi Direct join again does not count it twice`() {
        val recovery = DirectRecovery { 0L }

        assertFalse(recovery.observeJoin(DirectAttempt.GroupAbsentTimeout))
        repeat(5) { assertFalse(recovery.observeJoin(DirectAttempt.JoinSettling)) }
        assertFalse(recovery.observeJoin(DirectAttempt.GroupAbsentTimeout))
        assertTrue(recovery.observeJoin(DirectAttempt.GroupAbsentTimeout))
    }

    @Test
    fun `after three consecutive Wi-Fi Direct join timeouts Camwich waits for the last join to end before resetting the channel`() = runBlocking {
        val recovery = DirectRecovery { 0L }

        assertFalse(recovery.observeJoin(DirectAttempt.GroupAbsentTimeout))
        assertFalse(recovery.observeJoin(DirectAttempt.GroupAbsentTimeout))
        assertTrue(recovery.observeJoin(DirectAttempt.GroupAbsentTimeout))
        repeat(3) {
            assertFalse(recovery.recoverJoin { false })
            assertTrue(recovery.joinResetDue)
        }
        assertTrue(recovery.recoverJoin { true })
        assertFalse(recovery.joinResetDue)
        assertFalse(recovery.observeJoin(DirectAttempt.GroupAbsentTimeout))
    }

    @Test
    fun `a join that sees a group breaks the run of absent group timeouts`() {
        val recovery = DirectRecovery { 0L }

        repeat(2) { assertFalse(recovery.observeJoin(DirectAttempt.GroupAbsentTimeout)) }
        assertFalse(recovery.observeJoin(DirectAttempt.Retry))
        repeat(2) { assertFalse(recovery.observeJoin(DirectAttempt.GroupAbsentTimeout)) }
        assertTrue(recovery.observeJoin(DirectAttempt.GroupAbsentTimeout))
    }

    @Test
    fun `the host can recycle after 30 seconds empty then after 60 seconds with an empty replacement group`() {
        var now = 100L
        val recovery = DirectRecovery { now }

        assertFalse(recovery.hostGroupEmpty(empty = true))
        now += 29_999L
        assertFalse(recovery.hostGroupEmpty(empty = true))
        now++
        assertTrue(recovery.hostGroupEmpty(empty = true))
        recovery.hostRecycleAttempted()

        assertFalse(recovery.hostGroupEmpty(empty = true))
        now += 59_999L
        assertFalse(recovery.hostGroupEmpty(empty = true))
        now++
        assertTrue(recovery.hostGroupEmpty(empty = true))
        recovery.hostRecycleAttempted()

        assertFalse(recovery.hostGroupEmpty(empty = true))
        now += 120_000L
        assertFalse(recovery.hostGroupEmpty(empty = true))
    }

    @Test
    fun `the host waits a fresh 30 seconds after its group becomes empty again`() {
        var now = 0L
        val recovery = DirectRecovery { now }

        assertFalse(recovery.hostGroupEmpty(empty = true))
        now = 29_999L
        assertFalse(recovery.hostGroupEmpty(empty = false))
        now = 31_000L
        assertFalse(recovery.hostGroupEmpty(empty = true))
        now = 61_000L
        assertTrue(recovery.hostGroupEmpty(empty = true))
    }

    @Test
    fun `an authenticated link restores the first 30 second recycle after both attempts were used`() {
        var now = 0L
        val recovery = DirectRecovery { now }

        repeat(2) {
            recovery.hostGroupEmpty(empty = true)
            now += 60_000L
            assertTrue(recovery.hostGroupEmpty(empty = true))
            recovery.hostRecycleAttempted()
        }
        recovery.linked()
        assertFalse(recovery.hostGroupEmpty(empty = true))
        now += 30_000L
        assertTrue(recovery.hostGroupEmpty(empty = true))
    }
}
