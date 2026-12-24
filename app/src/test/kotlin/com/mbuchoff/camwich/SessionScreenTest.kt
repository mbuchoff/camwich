package com.mbuchoff.camwich

import com.mbuchoff.camwich.pairing.Role
import org.junit.Test
import kotlin.test.assertEquals

class SessionScreenTest {
    @Test
    fun `the Live route selects the pairing prompt when unlinked and the Live screen for either linked role`() {
        for (role in Role.entries) {
            val pairing = SessionState(role = role, nfcReady = true, waitingForTap = true)
            val connected = pairing.copy(linked = true, waitingForTap = false)

            assertEquals(SessionScreen.PROMPT, sessionScreen(pairing, MediaState(), nearby = true))
            assertEquals(SessionScreen.LIVE, sessionScreen(connected, MediaState(), nearby = true))
        }
    }

    @Test
    fun `screen selection chooses Live when a linked Camera phone has camera and microphone access`() {
        val linked = SessionState(linked = true, role = Role.CAMERA, needsCamera = true)

        assertEquals(SessionScreen.PROMPT, sessionScreen(linked, MediaState(), nearby = true))
        assertEquals(SessionScreen.LIVE, sessionScreen(linked.copy(needsCamera = false), MediaState(), nearby = true))
    }
}
