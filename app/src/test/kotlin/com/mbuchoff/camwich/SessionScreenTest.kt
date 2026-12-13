package com.mbuchoff.camwich

import com.mbuchoff.camwich.pairing.Role
import org.junit.Test
import kotlin.test.assertEquals

class SessionScreenTest {
    @Test
    fun `fresh pairing replaces the pairing prompt with Live on both phones when the link is ready`() {
        for (role in Role.entries) {
            val pairing = SessionState(role = role, nfcReady = true, waitingForTap = true)
            val connected = pairing.copy(linked = true, waitingForTap = false)

            assertEquals(SessionScreen.PROMPT, sessionScreen(pairing, MediaState(), nearby = true))
            assertEquals(SessionScreen.LIVE, sessionScreen(connected, MediaState(), nearby = true))
        }
    }

    @Test
    fun `granting camera access changes the linked phone from the permission prompt to Live`() {
        val linked = SessionState(linked = true, role = Role.CAMERA, needsCamera = true)

        assertEquals(SessionScreen.PROMPT, sessionScreen(linked, MediaState(), nearby = true))
        assertEquals(SessionScreen.LIVE, sessionScreen(linked.copy(needsCamera = false), MediaState(), nearby = true))
    }
}
