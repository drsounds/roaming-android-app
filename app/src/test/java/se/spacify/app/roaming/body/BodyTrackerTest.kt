package se.spacify.app.roaming.body

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BodyTrackerTest {
    private var now = 1_000L

    private fun BodyTracker.see(vararg hands: DetectedHand, pose: List<BodyPoint>? = null): BodyFrame? {
        now += 33
        return update(pose, hands.toList(), TestHand.WIDTH, TestHand.HEIGHT, 65f, now)
    }

    /** A body whose wrists are at the given places in the picture. */
    private fun bodyWithWrists(left: Pair<Float, Float>, right: Pair<Float, Float>) = List(BODY_POINTS) { i ->
        when (i) {
            11 -> BodyPoint(0.6f, 0.5f, 0f, 0.9f)
            12 -> BodyPoint(0.4f, 0.5f, 0f, 0.9f)
            15 -> BodyPoint(left.first, left.second, 0f, 0.9f)
            16 -> BodyPoint(right.first, right.second, 0f, 0.9f)
            23, 24 -> BodyPoint(0.5f, 0.9f, 0f, 0.9f)
            // The legs are below the picture.
            in 25..32 -> BodyPoint(0.5f, 1.3f, 0f, 0.1f)
            else -> BodyPoint(0.5f, 0.3f, 0f, 0.9f)
        }
    }

    private val wristX = 0.174f
    private val wristY = 0.931f

    @Test
    fun `an open hand is placed in the room, from the user's point of view`() {
        val hand = BodyTracker().see(TestHand.make())!!.left!!
        // Left in the unmirrored picture is to the user's right.
        assertTrue("x ${hand.palm.x}", hand.palm.x > 0.05f)
        assertEquals(0.8f, hand.screenX, 0.05f)
        assertTrue("z ${hand.palm.z}", hand.palm.z in -0.6f..-0.1f)
        // Fingertips above the wrist.
        assertTrue(hand.points[12].y > hand.points[0].y)
        assertTrue(hand.bends.toString(), hand.bends.values.all { it < 0.3f })
        assertFalse(hand.fist)
        assertNull(hand.finger)
        assertTrue(hand.pinch < 0.2f)
        assertTrue(hand.tilt < 0.4f)
    }

    @Test
    fun `each finger is told apart`() {
        for (finger in Finger.entries - Finger.THUMB) {
            val hand = BodyTracker().see(TestHand.make(folded = setOf(finger)))!!.left!!
            assertEquals(finger, hand.finger)
            assertTrue(hand.bends.getValue(finger) > 0.6f)
            assertTrue(hand.bends.filterKeys { it != finger }.values.all { it < 0.3f })
            assertFalse(hand.fist)
        }
    }

    @Test
    fun `four folded fingers are a fist and no single finger`() {
        val hand = BodyTracker().see(TestHand.make(folded = Finger.entries.toSet() - Finger.THUMB))!!.left!!
        assertTrue(hand.fist)
        assertNull(hand.finger)
    }

    @Test
    fun `the finger bent last is the one that counts`() {
        val tracker = BodyTracker()
        repeat(20) { tracker.see(TestHand.make(folded = setOf(Finger.INDEX))) }
        var frame: BodyFrame? = null
        repeat(20) { frame = tracker.see(TestHand.make(folded = setOf(Finger.INDEX, Finger.RING))) }
        assertEquals(Finger.RING, frame!!.left!!.finger)
        repeat(20) { frame = tracker.see(TestHand.make(folded = setOf(Finger.INDEX))) }
        assertEquals(Finger.INDEX, frame!!.left!!.finger)
    }

    @Test
    fun `the label decides for a new hand`() {
        val left = BodyTracker().see(TestHand.make(isLeft = true))!!
        assertNotNull(left.left)
        assertNull(left.right)
        val right = BodyTracker().see(TestHand.make(isLeft = false))!!
        assertNull(right.left)
        assertNotNull(right.right)
    }

    @Test
    fun `a hand stays the same hand when its label flips`() {
        val tracker = BodyTracker()
        repeat(3) { tracker.see(TestHand.make(isLeft = true)) }
        val frame = tracker.see(TestHand.make(dx = 0.02f, isLeft = false))!!
        assertNotNull(frame.left)
        assertNull(frame.right)
    }

    @Test
    fun `two hands with the same label are told apart by their place`() {
        val frame = BodyTracker().see(TestHand.make(isLeft = true), TestHand.make(dx = 0.5f, isLeft = true))!!
        // The user's left hand is to the left in the mirrored picture.
        assertTrue(frame.left!!.screenX < frame.right!!.screenX)
    }

    @Test
    fun `the body's wrists win over the labels, also with crossed arms`() {
        val a = TestHand.make(isLeft = false)
        val b = TestHand.make(dx = 0.5f, isLeft = true)
        val crossed = bodyWithWrists(left = wristX to wristY, right = wristX + 0.5f to wristY)
        val frame = BodyTracker().see(a, b, pose = crossed)!!
        assertTrue(frame.left!!.screenX > frame.right!!.screenX)
        assertNotNull(frame.body)
    }

    @Test
    fun `a blurred picture or two are passed over, then one empty frame is sent`() {
        val tracker = BodyTracker()
        assertNull(tracker.see())
        tracker.see(TestHand.make())
        assertNotNull(tracker.see()!!.left)
        val rest = List(20) { tracker.see() }
        assertEquals(1, rest.count { it != null && it.isEmpty })
        assertNull(rest.last())
    }

    @Test
    fun `the broadcast holds the values and the points`() {
        val pose = bodyWithWrists(left = 0.9f to 0.6f, right = wristX to wristY)
        val frame = BodyTracker().see(TestHand.make(folded = setOf(Finger.INDEX)), pose = pose)!!
        val extras = frame.extras()
        assertEquals(true, extras["body_present"])
        assertEquals("standing", extras["body_posture"])
        assertEquals(0, extras["body_steps"])
        assertEquals(false, extras["left_hand_present"])
        assertFalse("left_hand_x" in extras)
        assertEquals(true, extras["right_hand_present"])
        assertEquals("index", extras["right_hand_finger"])
        assertTrue(extras["right_hand_index"] as Float > 0.6f)
        assertEquals(HAND_POINTS * 3, (extras["right_hand_landmarks"] as FloatArray).size)
        val body = extras["body_landmarks"] as FloatArray
        assertEquals(BODY_POINTS * 4, body.size)
        // Mirrored and y up: the left wrist, low and to the user's left.
        assertEquals(0.1f, body[15 * 4], 1e-4f)
        assertEquals(0.4f, body[15 * 4 + 1], 1e-4f)

        val json = JSONObject(frame.toJson().toString())
        assertTrue(json.isNull("left_hand"))
        assertEquals("index", json.getJSONObject("right_hand").getString("finger"))
        assertEquals("standing", json.getJSONObject("body").getString("posture"))
        assertEquals(now, json.getLong("timestamp"))
    }
}
