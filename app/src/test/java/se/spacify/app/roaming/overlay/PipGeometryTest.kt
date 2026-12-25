package se.spacify.app.roaming.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

class PipGeometryTest {
    @Test
    fun `is upright on a portrait screen and lying down on a landscape one`() {
        assertEquals(360 to 480, PipGeometry.size(480, 1080, 2400))
        assertEquals(480 to 360, PipGeometry.size(480, 2400, 1080))
    }

    @Test
    fun `never takes more than half of a small screen`() {
        assertEquals(150 to 200, PipGeometry.size(480, 400, 800))
    }

    @Test
    fun `stays on the screen`() {
        assertEquals(0, PipGeometry.clamp(-50, 360, 1080))
        assertEquals(300, PipGeometry.clamp(300, 360, 1080))
        assertEquals(720, PipGeometry.clamp(1000, 360, 1080))
    }

    @Test
    fun `a view larger than the screen starts at the edge`() {
        assertEquals(0, PipGeometry.clamp(40, 500, 400))
    }
}
