package com.mbuchoff.camwich.camera

import java.time.Instant
import java.time.OffsetDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class ClipTimeTest {
    @Test
    fun `a listed clip carries its recording timestamp as ISO time with an offset`() {
        val instant = Instant.parse("2026-01-20T12:01:02Z")
        val clip = Clip("fixture", instant.toEpochMilli(), 1_000, 4_096, "Camera")

        val packet = clip.json()

        assertEquals(instant, OffsetDateTime.parse(packet.getString("time")).toInstant())
        assertEquals(clip, Clip.decode(packet))
    }
}
