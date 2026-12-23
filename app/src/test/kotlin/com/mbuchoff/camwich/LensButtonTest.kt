package com.mbuchoff.camwich

import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals

class LensButtonTest {
    @Test
    fun `the Remote lens button shows a 24 fps limit at 1080p`() {
        val info = JSONObject().put("id", "main").put("label", "Main").put("zoom", 1)
            .put("video", JSONObject().put("h", 1080).put("w", 1920).put("fps", 24))

        assertEquals("Main · 1080p24", LensButton.from(info).label)
    }
}
