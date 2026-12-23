package com.mbuchoff.camwich.camera

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RearLensPresetTest {
    @Test
    fun `a Main camera crop is listed as 2x and needs no physical camera switch`() {
        val main = CameraOptics(6.81f, 9.792f, 7.3728f)
        val crop = CameraOptics(6.81f, 4.896f, 3.6864f)

        val preset = crop.rearLensPreset("4", main, 0.7f..8f)

        assertEquals("2x", preset.label)
        assertEquals(2f, preset.zoom)
        assertNull(preset.physicalCamera)
        assertEquals("telephoto", preset.id, "Remembered lens selections still resolve to the preset")
    }

    @Test
    fun `a separate telephoto lens is listed as Telephoto with its physical camera ID`() {
        val main = CameraOptics(6.9f, 9.792f, 7.3536f)
        val telephoto = CameraOptics(19.52f, 6.4512f, 4.8384f)

        val preset = telephoto.rearLensPreset("4", main, 0.5f..30f)

        assertEquals("Telephoto", preset.label)
        assertEquals("4", preset.physicalCamera)
    }
}
