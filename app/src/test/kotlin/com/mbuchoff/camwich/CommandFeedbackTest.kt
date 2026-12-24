package com.mbuchoff.camwich

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CommandFeedbackTest {
    @Test
    fun `recording feedback shows a delayed REC refusal after a newer zoom succeeds`() {
        val feedback = CommandFeedback()
        feedback.complete(2, "zoom", null)
        feedback.complete(1, "rec", "Storage full")
        assertEquals("Storage full", feedback.message)
    }

    @Test
    fun `a successful REC reply clears its earlier refusal after a newer lens reply succeeds`() {
        val feedback = CommandFeedback()
        feedback.complete(1, "rec", "Storage full")
        feedback.complete(3, "lens", null)
        feedback.complete(2, "rec", null)
        assertNull(feedback.message)
    }

    @Test
    fun `active recording clears REC refusals and keeps lens refusals`() {
        val feedback = CommandFeedback()
        feedback.complete(1, "rec", "Storage full")
        feedback.recordingStarted(2)
        feedback.complete(2, "rec", "Storage full")
        assertNull(feedback.message)
        feedback.complete(3, "lens", "This lens is unavailable")
        feedback.recordingStarted(4)
        assertEquals("This lens is unavailable", feedback.message)
    }

    @Test
    fun `starting a new recording clears the previous STOP save failure even if that reply arrives late`() {
        val feedback = CommandFeedback()
        feedback.complete(1, "stop", "Could not save recording")
        assertEquals("Could not save recording", feedback.message)

        feedback.recordingStarted(2)
        assertNull(feedback.message)
        feedback.complete(2, "stop", "Could not save recording")
        assertNull(feedback.message)

        feedback.complete(3, "stop", "Could not save recording")
        assertEquals("Could not save recording", feedback.message)
    }
}
