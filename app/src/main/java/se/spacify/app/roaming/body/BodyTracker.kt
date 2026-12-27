package se.spacify.app.roaming.body

import kotlin.math.hypot

/** One hand as the hand model found it, in the unmirrored front-camera picture. See [HandSpace.place]. */
class DetectedHand(
    /** Whether the model thinks it is the left hand. */
    val isLeft: Boolean,
    val image: List<Vec3>,
    val world: List<Vec3>,
)

/**
 * Turns the points the pose and hand models find in each picture into [BodyFrame]s. Pure Kotlin:
 * the camera and the models are in [se.spacify.app.roaming.motion.CameraPoseSource].
 */
class BodyTracker {
    private val bodyReader = BodyReader()
    private val left = HandTrack()
    private val right = HandTrack()
    private var body: BodySample? = null
    private var bodySeen = 0L

    /** Whether the last frame was empty, so that only the first empty one is sent. */
    private var wasEmpty = true

    /**
     * Reads one picture of [width] x [height] pixels. Null when nobody is in view and that has
     * already been told.
     */
    fun update(
        pose: List<BodyPoint>?, hands: List<DetectedHand>, width: Int, height: Int, fovDegrees: Float, nowMillis: Long,
    ): BodyFrame? {
        val aspect = width.toFloat() / height
        val sample = pose?.let { points -> bodyReader.read(points, aspect, nowMillis)?.let { BodySample(it, points) } }
        if (sample != null) {
            body = sample
            bodySeen = nowMillis
        } else if (nowMillis - bodySeen > HOLD_MILLIS) {
            body = null
        }

        val (leftHand, rightHand) = assignSides(hands, pose, aspect, nowMillis)
        left.update(leftHand, width, height, fovDegrees, nowMillis)
        right.update(rightHand, width, height, fovDegrees, nowMillis)

        val frame = BodyFrame(body, left.sample, right.sample, nowMillis)
        if (frame.isEmpty && wasEmpty) return null
        wasEmpty = frame.isEmpty
        return frame
    }

    /**
     * Decides which hand is which. The model's own labels swap when hands turn or cross, so the
     * body's wrists decide when they are in view, then where each hand was a moment ago, and only
     * then the label.
     */
    private fun assignSides(
        hands: List<DetectedHand>, pose: List<BodyPoint>?, aspect: Float, now: Long,
    ): Pair<DetectedHand?, DetectedHand?> {
        if (hands.isEmpty()) return null to null
        val wrists = pose?.takeIf { it.size >= BODY_POINTS }
            ?.let { it[LEFT_WRIST] to it[RIGHT_WRIST] }
            ?.takeIf { (l, r) -> l.likelihood >= WRIST_SEEN && r.likelihood >= WRIST_SEEN }
        fun gap(hand: DetectedHand, x: Float, y: Float) = hypot((hand.image[0].x - x) * aspect, hand.image[0].y - y)

        /** Below 0 for a left hand, above 0 for a right one; further from 0 the surer. */
        fun side(hand: DetectedHand): Float {
            if (wrists != null) {
                return gap(hand, wrists.first.x, wrists.first.y) - gap(hand, wrists.second.x, wrists.second.y)
            }
            val label = if (hand.isLeft) -LABEL_WEIGHT else LABEL_WEIGHT
            val l = left.wristAt(now)?.let { gap(hand, it.x, it.y) }
            val r = right.wristAt(now)?.let { gap(hand, it.x, it.y) }
            return when {
                l != null && r != null -> l - r
                l != null && l < NEAR -> -1f
                r != null && r < NEAR -> 1f
                else -> label
            }
        }
        if (hands.size == 1) return if (side(hands[0]) < 0) hands[0] to null else null to hands[0]
        val (a, b) = hands
        val sideA = side(a)
        val sideB = side(b)
        // The same label twice: in the unmirrored picture the user's left hand is to the right.
        val aIsLeft = if (sideA == sideB) a.image[0].x > b.image[0].x else sideA < sideB
        return if (aIsLeft) a to b else b to a
    }

    /** What is remembered about one of the user's hands from picture to picture. */
    private class HandTrack {
        var sample: HandSample? = null
            private set
        private val smoother = HandSmoother()
        private val screenSmoother = HandSmoother()
        private val fingers = FingerReader()
        private var wrist: Vec3? = null
        private var seen = 0L

        /** Where the wrist was in the picture, if that was just now. */
        fun wristAt(now: Long): Vec3? = wrist?.takeIf { now - seen <= REMEMBER_MILLIS }

        fun update(hand: DetectedHand?, width: Int, height: Int, fovDegrees: Float, now: Long) {
            val placed = hand?.let { HandSpace.place(it.image, it.world, width, height, fovDegrees) }
            if (hand == null || placed == null) {
                // Hold on through a blurred picture or two.
                if (sample != null && now - seen > HOLD_MILLIS) {
                    sample = null
                    smoother.reset()
                    screenSmoother.reset()
                    fingers.reset()
                }
                return
            }
            seen = now
            wrist = hand.image[0]
            val points = smoother.apply(placed, now)
            val screen = HandSpace.palm(screenSmoother.apply(hand.image, now))
            val bends = Finger.entries.associateWith { it.bend(points) }
            fingers.read(bends)
            sample = HandSample(
                palm = HandSpace.palm(points),
                screenX = (1 - screen.x).coerceIn(0f, 1f),
                screenY = (1 - screen.y).coerceIn(0f, 1f),
                pinch = HandSpace.pinch(points),
                tilt = HandSpace.tilt(points),
                fist = fingers.isFist,
                finger = fingers.latest,
                bends = bends,
                points = points,
            )
        }
    }

    private companion object {
        const val LEFT_WRIST = 15
        const val RIGHT_WRIST = 16
        const val WRIST_SEEN = 0.5f

        /** Keeps what was seen through this many milliseconds of lost tracking. */
        const val HOLD_MILLIS = 150L

        /** How long a hand's last place still tells which hand it is. */
        const val REMEMBER_MILLIS = 400L

        /** A hand this close to where one just was is the same hand, in picture heights. */
        const val NEAR = 0.2f
        const val LABEL_WEIGHT = 0.5f
    }
}
