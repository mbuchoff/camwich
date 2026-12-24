package com.mbuchoff.camwich

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CommandFeedbackTest {
    @Test
    fun `a REC refusal still appears when a later zoom succeeds first`() {
        val feedback = CommandFeedback()
        feedback.complete(2, "zoom", null)
        feedback.complete(1, "rec", "Storage full")
        assertEquals("Storage full", feedback.message)
    }

    @Test
    fun `a successful REC clears its earlier refusal even when a later lens selection succeeds first`() {
        val feedback = CommandFeedback()
        feedback.complete(1, "rec", "Storage full")
        feedback.complete(3, "lens", null)
        feedback.complete(2, "rec", null)
        assertNull(feedback.message)
    }

    @Test
    fun `an active recording keeps a lens refusal visible and clears an earlier REC refusal`() {
        val feedback = CommandFeedback()
        feedback.complete(1, "rec", "Storage full")
        feedback.recordingStarted(2)
        feedback.complete(2, "rec", "Storage full")
        assertNull(feedback.message)
        feedback.complete(3, "lens", "This lens is unavailable")
        feedback.recordingStarted(4)
        assertEquals("This lens is unavailable", feedback.message)
    }
}
