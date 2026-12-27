package se.spacify.app.roaming.body

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** The cases of Thereminen's Bodymin tests, with the points as ML Kit gives them. */
class BodyReaderTest {
    /** A person in metres, hips at the origin, y up, facing the camera. Angles in degrees. */
    private data class Figure(
        val left: Vec3 = Vec3(0.25f, -0.05f, 0f),
        val right: Vec3 = Vec3(-0.25f, -0.05f, 0f),
        /** Height of each foot over the floor, and how far ahead it is. */
        val feet: List<Pair<Float, Float>> = listOf(0f to 0f, 0f to 0f),
        val seated: Boolean = false,
        val turn: Float = 0f,
        val lean: Float = 0f,
        val at: Float = 0f,
        val hidden: Set<Int> = emptySet(),
    )

    private val aspect = 3 / 4f

    /** The figure seen from 3 m by a level camera. */
    private fun pose(f: Figure): List<BodyPoint> {
        val lean = f.lean * PI.toFloat() / 180
        val turn = f.turn * PI.toFloat() / 180
        val body = MutableList(BODY_POINTS) { Vec3(0f, 0.7f, 0f) }
        fun upper(x: Float, y: Float) = Vec3(x, y * cos(lean), -y * sin(lean))
        body[0] = upper(0f, 0.75f)
        body[11] = upper(0.18f, 0.5f)
        body[12] = upper(-0.18f, 0.5f)
        body[15] = f.left
        body[16] = f.right
        for (n in 0..1) {
            val side = if (n == 1) -0.1f else 0.1f
            val (lift, ahead) = f.feet[n]
            body[23 + n] = Vec3(side, 0f, 0f)
            body[25 + n] = if (f.seated) Vec3(side, -0.05f, -0.42f) else Vec3(side, -0.42f, -ahead / 2)
            body[27 + n] = if (f.seated) Vec3(side, -0.47f, -0.42f) else Vec3(side, -0.85f + lift, -ahead)
        }
        return body.mapIndexed { i, p ->
            val x = p.x * cos(turn) - p.z * sin(turn)
            val z = p.x * sin(turn) + p.z * cos(turn)
            BodyPoint(
                x = 0.5f + (x + f.at) / (3 + z) / aspect,
                y = 0.45f - p.y / (3 + z),
                z = z / 3 / aspect,
                likelihood = if (i in f.hidden) 0.1f else 0.95f,
            )
        }
    }

    private fun watch(reader: BodyReader, seconds: Float, from: Float = 0f, figure: (Float) -> Figure): List<BodyReading> =
        (0 until (seconds * 30).toInt()).map { i ->
            val t = i / 30f
            reader.read(pose(figure(t)), aspect, 10_000L + ((from + t) * 1000).toLong())!!
        }

    private fun see(figure: Figure) = watch(BodyReader(), 1.5f) { figure }.last()

    /** Two steps a second: one foot swings forward in the air while the other stands. */
    private fun stride(t: Float): List<Pair<Float, Float>> {
        val phase = t * PI.toFloat() * 2
        return listOf(
            max(0f, cos(phase)) * 0.12f to sin(phase) * 0.3f,
            max(0f, -cos(phase)) * 0.12f to -sin(phase) * 0.3f,
        )
    }

    @Test
    fun `a still body is still, and nobody is nobody`() {
        val r = see(Figure())
        assertTrue(r.speed < 0.05f)
        assertEquals("still", r.activity)
        assertEquals(0, r.steps)
        assertNull(BodyReader().read(emptyList(), aspect, 0))
        assertNull(BodyReader().read(pose(Figure(hidden = setOf(11, 12))), aspect, 0))
    }

    @Test
    fun `a raised hand is higher, a hand at the floor lower`() {
        val hanging = see(Figure()).height
        val raised = see(Figure(right = Vec3(-0.2f, 0.95f, 0f))).height
        val floor = see(Figure(lean = 70f, right = Vec3(-0.1f, -0.4f, -0.5f), left = Vec3(0.1f, -0.35f, -0.5f))).height
        assertTrue("raised $raised", raised > 0.75f)
        assertTrue("hanging $hanging", hanging < 0.4f)
        assertTrue("floor $floor", floor < hanging)
    }

    @Test
    fun `the moving hand leads, not the one resting higher up`() {
        val wiping = watch(BodyReader(), 3f) {
            Figure(left = Vec3(0.2f, 0.45f, 0f), right = Vec3(-0.3f + 0.25f * sin(it * 9), 0.1f, -0.3f))
        }
        val wiper = see(Figure(left = Vec3(0.25f, 0.1f, 0f), right = Vec3(-0.3f, 0.1f, -0.3f))).height
        val resting = see(Figure(left = Vec3(0.2f, 0.45f, 0f), right = Vec3(-0.3f, 0.45f, 0f))).height
        val mean = wiping.drop(30).map { it.height }.average().toFloat()
        assertTrue(abs(mean - wiper) < abs(mean - resting))
        assertTrue(wiping.last().speed > 1)
        assertEquals("moving", wiping.last().activity)
    }

    @Test
    fun `with both hands hidden the height stays`() {
        val reader = BodyReader()
        val up = watch(reader, 1f) { Figure(right = Vec3(-0.2f, 0.9f, 0f)) }.last().height
        val gone = watch(reader, 1f, from = 1f) { Figure(hidden = setOf(15, 16)) }.last().height
        assertEquals(up, gone, 1e-4f)
    }

    @Test
    fun `sitting, bending and lying down`() {
        assertEquals(Posture.SITTING, see(Figure(seated = true)).posture)
        assertEquals(Posture.BENDING, see(Figure(lean = 55f)).posture)
        assertEquals(Posture.LYING, see(Figure(lean = 88f, seated = true)).posture)
        assertEquals(Posture.STANDING, see(Figure(lean = 10f)).posture)
        // Behind a table there is no telling.
        assertEquals(Posture.STANDING, see(Figure(seated = true, hidden = setOf(25, 26, 27, 28))).posture)
    }

    @Test
    fun `a moment's wrong posture is passed over`() {
        val reader = BodyReader()
        watch(reader, 1f) { Figure() }
        assertEquals(Posture.STANDING, watch(reader, 0.2f, 1f) { Figure(seated = true) }.last().posture)
        assertEquals(Posture.SITTING, watch(reader, 0.8f, 1.2f) { Figure(seated = true) }.last().posture)
    }

    @Test
    fun `turning around`() {
        assertTrue(see(Figure()).away < 0.05f)
        assertEquals(0.5f, see(Figure(turn = 90f)).away, 0.05f)
        assertEquals(0.5f, see(Figure(turn = -90f)).away, 0.05f)
        assertEquals("turned", see(Figure(turn = 180f)).activity)
    }

    @Test
    fun `every step counts once, whatever way the body faces`() {
        for (turn in listOf(0f, 45f, 90f, 180f)) {
            val last = watch(BodyReader(), 6f) {
                Figure(feet = stride(it), turn = turn, at = if (turn == 90f) it * 0.3f - 1 else 0f)
            }.last()
            assertTrue("$turn degrees: ${last.steps} steps", last.steps in 10..13)
            assertEquals("walking", last.activity)
        }
    }

    @Test
    fun `walking stops when the feet do, and the count stays`() {
        val reader = BodyReader()
        val walked = watch(reader, 3f) { Figure(feet = stride(it)) }.last().steps
        val stopped = watch(reader, 2f, from = 3f) { Figure() }.last()
        assertEquals(false, stopped.walking)
        assertTrue(stopped.steps >= walked)
        // Out of view for a while: the body is new, the count isn't.
        assertEquals(stopped.steps, watch(reader, 1f, from = 10f) { Figure() }.last().steps)
        assertEquals(0, watch(BodyReader(), 3f) { Figure(seated = true) }.last().steps)
    }
}
