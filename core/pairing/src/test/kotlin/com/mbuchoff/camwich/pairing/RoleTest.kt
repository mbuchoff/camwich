package com.mbuchoff.camwich.pairing

import org.junit.Test
import kotlin.test.assertEquals

class RoleTest {
    @Test
    fun `after a lost Swap answer the phone with the newer count keeps its role`() {
        val initiator = resolveRole(Role.CAMERA, 4, host = true, peerRole = Role.CAMERA, peerSwaps = 5)
        val responder = resolveRole(Role.CAMERA, 5, host = false, peerRole = Role.CAMERA, peerSwaps = 4)
        assertEquals(Role.REMOTE, initiator.role)
        assertEquals(Role.CAMERA, responder.role)
        assertEquals(5L, initiator.swaps)
        assertEquals(5L, responder.swaps)
    }

    @Test
    fun `when both claim the same role with equal Swap counts the network host keeps its role`() {
        for (role in Role.entries) {
            val host = resolveRole(role, 3, host = true, peerRole = role, peerSwaps = 3)
            val joiner = resolveRole(role, 3, host = false, peerRole = role, peerSwaps = 3)
            assertEquals(role, host.role)
            assertEquals(role.other(), joiner.role)
            assertEquals(3L, host.swaps)
            assertEquals(3L, joiner.swaps)
        }
    }

    @Test
    fun `a reconnect adopts the higher Swap count when the roles already agree`() {
        val local = resolveRole(Role.CAMERA, 2, host = false, peerRole = Role.REMOTE, peerSwaps = 4)
        assertEquals(Role.CAMERA, local.role)
        assertEquals(4L, local.swaps)
    }
}
