package se.spacify.app.roaming.body

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sign

/** Number of points of a body, in the order ML Kit and MediaPipe share (0 nose, 11/12 shoulders, 15/16 wrists...). */
const val BODY_POINTS = 33

/**
 * One point of a body in the unmirrored front-camera picture. [x] and [y] are 0..1 from the top
 * left corner; [z] is the depth against the middle of the hips, in picture widths, smaller closer.
 */
data class BodyPoint(val x: Float, val y: Float, val z: Float, val likelihood: Float)

enum class Posture(val wire: String) {
    STANDING("standing"), BENDING("bending"), SITTING("sitting"), LYING("lying")
}

/** What the body is doing. */
data class BodyReading(
    /** Height of the leading hand: 0 at the feet of a bent body to 1 stretched above the head. */
    val height: Float,
    /** How fast the body moves, in its own torso lengths a second. */
    val speed: Float,
    /** 0 facing the camera, 0.5 side on, 1 with the back to it. */
    val away: Float,
    val posture: Posture,
    val walking: Boolean,
    /** Steps since tracking started. A counter, so a step isn't lost when a reading is. */
    val steps: Int,
) {
    /** One word for all of it. */
    val activity: String
        get() = when {
            walking -> "walking"
            posture != Posture.STANDING -> posture.wire
            away > 0.6f -> "turned"
            speed > 0.4f -> "moving"
            else -> "still"
        }
}

/**
 * Reads how one body moves, picture by picture. The same reading as Thereminen's Bodymin, from
 * ML Kit's pose points: everything is measured in the body's own torso lengths, so the user can
 * stand at any distance.
 */
class BodyReader {
    private var state = State()
    private var steps = 0

    /** Forgets the body, but keeps counting steps. */
    fun reset() {
        state = State()
    }

    /** Null when there is no body to be sure of. [aspect] is the picture's width / height. */
    fun read(points: List<BodyPoint>, aspect: Float, nowMillis: Long): BodyReading? {
        if (points.size < BODY_POINTS || !SHOULDERS.all { points[it].seen() }) return null
        if (state.started && nowMillis - state.time > BREAK_MILLIS) reset()
        val reading = state.read(points, aspect, nowMillis)
        if (reading.stepped) steps++
        return BodyReading(reading.height, reading.speed, reading.away, reading.posture, reading.walking, steps)
    }

    private class Raw(
        val height: Float, val speed: Float, val away: Float,
        val posture: Posture, val walking: Boolean, val stepped: Boolean,
    )

    private class State {
        var started = false
        var time = 0L

        /** Length of the torso in the picture, in picture heights. */
        private var scale = 0f
        private var height = 0.3f
        private var speed = 0f

        /** Which hand leads: 0 the left one to 1 the right one. */
        private var share = 0.5f
        private var facingX = 1f
        private var facingZ = 0f
        private var posture = Posture.STANDING
        private var shown = Posture.STANDING
        private var shownSince = 0L
        private val hands = listOf(Tracked(), Tracked())
        private val body = Tracked()
        private val head = Tracked()
        private val lift = Swing(LIFT)
        private val stride = Swing(STRIDE)

        /** Steps are read from the feet passing each other, not from their lifting. */
        private var across = false
        private var stepCount = 0
        private var lastStep = 0L

        fun read(image: List<BodyPoint>, aspect: Float, now: Long): Raw {
            val first = !started
            val dt = if (first) 1 / 30f else max(1e-3f, (now - time) / 1000f)
            started = true
            time = now

            // The body in space, in picture heights.
            val world = image.map { Vec3(it.x * aspect, it.y, it.z * aspect) }
            val hips = middle(world, HIPS)
            val shoulders = middle(world, SHOULDERS)
            val torso = max(0.02f, hips.distanceTo(shoulders))
            // In the picture, a torso leaning towards the camera looks short, so its longest counts.
            val seen = max(0.02f, hypot(hips.x - shoulders.x, hips.y - shoulders.y))
            val grown = if (first) 0f else ln(seen / scale) / dt
            scale = if (first) seen else scale + (seen - scale) * follow(dt, if (seen > scale) 0.15f else 2f)

            readTurn(world, dt)
            readHands(image, world, hips, torso, dt, first)
            body.move(shoulders.x / scale, shoulders.y / scale, dt)
            if (image[NOSE].seen()) head.move((world[NOSE].x - hips.x) / torso, (world[NOSE].y - hips.y) / torso, dt)
            else head.lose()
            val moving = max(hands[0].speed, hands[1].speed) + body.speed * 0.5f + head.speed * 0.5f +
                // Coming closer, or going away.
                (abs(grown) - 0.5f).coerceIn(0f, 1f)
            speed += ((moving - SHAKE).coerceIn(0f, FASTEST) - speed) * follow(dt, 0.1f)

            readPosture(image, world, (hips.y - shoulders.y) / torso, now, first)
            val stepped = readFeet(image, world, now, dt)
            return Raw(
                height = height,
                speed = speed,
                away = abs(atan2(facingZ, facingX)) / PI.toFloat(),
                posture = posture,
                walking = stepCount >= 2 && now - lastStep < WALK_GAP_MILLIS,
                stepped = stepped,
            )
        }

        private fun readTurn(world: List<Vec3>, dt: Float) {
            // Facing the camera, the left shoulder is to the right in the picture.
            val x = world[SHOULDERS[0]].x - world[SHOULDERS[1]].x
            val z = world[SHOULDERS[0]].z - world[SHOULDERS[1]].z
            val size = hypot(x, z).takeIf { it > 0f } ?: 1f
            val k = follow(dt, 0.2f)
            facingX += (x / size - facingX) * k
            facingZ += (z / size - facingZ) * k
        }

        /** The hand that moves the most leads, and at rest the higher one. */
        private fun readHands(
            image: List<BodyPoint>, world: List<Vec3>, hips: Vec3, torso: Float, dt: Float, first: Boolean,
        ) {
            val heights = WRISTS.map { (hips.y - world[it].y) / torso }
            val weights = WRISTS.mapIndexed { n, i ->
                if (image[i].seen()) {
                    hands[n].move((world[i].x - hips.x) / torso, (world[i].y - hips.y) / torso, dt)
                    val w = 0.1f + hands[n].speed + max(0f, heights[n]) * 0.6f
                    w * w
                } else {
                    hands[n].lose()
                    0f
                }
            }
            val sum = weights[0] + weights[1]
            // Both hands hidden, as with the back turned: the height stays where it was.
            if (sum == 0f) return
            share += (weights[1] / sum - share) * if (first) 1f else follow(dt, 0.25f)
            val at = heights[0] * (1 - share) + heights[1] * share
            val target = ((at - LOW) / (HIGH - LOW)).coerceIn(0f, 1f)
            height += (target - height) * if (first) 1f else follow(dt, 0.06f)
        }

        private fun readPosture(image: List<BodyPoint>, world: List<Vec3>, upright: Float, now: Long, first: Boolean) {
            val thighs = HIPS.indices.mapNotNull { n ->
                val hip = HIPS[n]
                val knee = KNEES[n]
                if (!image[hip].within() || !image[knee].within()) return@mapNotNull null
                val length = world[knee].distanceTo(world[hip]).takeIf { it > 0f } ?: 1f
                (world[knee].y - world[hip].y) / length
            }
            // Without legs in the picture there is only the back to go by.
            val thigh = if (thighs.isEmpty()) null else thighs.average().toFloat()
            // What it is now is left a little late, so it doesn't flicker on the border.
            val folded = thigh != null && thigh < if (posture == Posture.SITTING) 0.72f else 0.6f
            val down = upright < (if (posture == Posture.LYING) 0.55f else 0.4f) && (thigh == null || thigh < 0.6f)
            val bent = upright < if (posture == Posture.BENDING) 0.85f else 0.75f
            val now0 = when {
                // Somebody walking into the picture from below is only half there.
                !HIPS.all { image[it].within() } -> Posture.STANDING
                down -> Posture.LYING
                folded -> Posture.SITTING
                bent -> Posture.BENDING
                else -> Posture.STANDING
            }
            if (now0 != shown) {
                shown = now0
                shownSince = now
            }
            if (first || now - shownSince >= SETTLE_MILLIS) posture = shown
        }

        private fun readFeet(image: List<BodyPoint>, world: List<Vec3>, now: Long, dt: Float): Boolean {
            if (now - lastStep > WALK_GAP_MILLIS) stepCount = 0
            val onFeet = posture == Posture.STANDING || posture == Posture.BENDING
            if (!onFeet || !ANKLES.all { image[it].seen(FOOT_SEEN) }) return false
            val left = world[ANKLES[0]]
            val right = world[ANKLES[1]]
            val lifted = lift.read((left.y - right.y) / scale, dt)
            val strode = stride.read((left.x - right.x) / scale, dt)
            // Towards the camera the feet go up and down, across the picture they go past each
            // other. At an angle they do both, and only the clearer one counts, or every step
            // would be two.
            if (stride.size > lift.size * 1.5f) across = true
            else if (lift.size > stride.size * 1.5f) across = false
            val swapped = if (across) strode else lifted
            if (!swapped || (stepCount > 0 && now - lastStep < STEP_GAP_MILLIS)) return false
            stepCount++
            lastStep = now
            return true
        }
    }

    /** A point that is smoothed a little, and its speed. */
    private class Tracked {
        var speed = 0f
            private set
        private var known = false
        private var x = 0f
        private var y = 0f

        fun move(toX: Float, toY: Float, dt: Float) {
            if (!known) {
                known = true
                x = toX
                y = toY
                speed = 0f
                return
            }
            val k = follow(dt, 0.08f)
            val dx = (toX - x) * k
            val dy = (toY - y) * k
            x += dx
            y += dy
            speed = hypot(dx, dy) / dt
        }

        /** The point isn't seen: it stops, and starts afresh when it is back. */
        fun lose() {
            known = false
            speed = 0f
        }
    }

    /** Finds the swings of one foot against the other, whatever way the body faces. */
    private class Swing(private val enough: Float) {
        /** How big the swings are, against what counts as one. */
        var size = 0f
            private set
        private var middle: Float? = null
        private var side = 0f

        /** True when the feet have swapped places. */
        fun read(value: Float, dt: Float): Boolean {
            val before = middle ?: value
            val now = before + (value - before) * follow(dt, 1f)
            middle = now
            val swing = (value - now) / enough
            size = max(abs(swing), size * exp(-dt / 0.8f))
            if (size < 0.5f) side = 0f
            if (abs(swing) < 1f || sign(swing) == side) return false
            side = sign(swing)
            return true
        }
    }

    private companion object {
        const val NOSE = 0
        val SHOULDERS = intArrayOf(11, 12)
        val WRISTS = intArrayOf(15, 16)
        val HIPS = intArrayOf(23, 24)
        val KNEES = intArrayOf(25, 26)
        val ANKLES = intArrayOf(27, 28)

        const val SEEN = 0.5f

        /** Ankles are often half hidden by the other leg. */
        const val FOOT_SEEN = 0.3f

        /** The leading hand's range, in torso lengths above the hips. Hanging arms are around 0. */
        const val LOW = -0.9f
        const val HIGH = 1.9f

        /** Slower than this is the tracking's own shake, faster is the tracking finding its feet. */
        const val SHAKE = 0.25f
        const val FASTEST = 5f

        /** A pause between two pictures longer than this starts over. */
        const val BREAK_MILLIS = 500L

        /** A new posture counts once it has lasted this long. */
        const val SETTLE_MILLIS = 400L

        /** How far a foot moves against the other one to count, in torso lengths. */
        const val LIFT = 0.07f
        const val STRIDE = 0.16f
        const val STEP_GAP_MILLIS = 250L
        const val WALK_GAP_MILLIS = 1200L

        fun BodyPoint.seen(enough: Float = SEEN) = likelihood >= enough

        /** The model also guesses where a body goes on below the picture; that is no ground to stand on. */
        fun BodyPoint.within() = seen() && y in 0f..1f

        fun middle(p: List<Vec3>, pair: IntArray): Vec3 {
            val a = p[pair[0]]
            val b = p[pair[1]]
            return Vec3((a.x + b.x) / 2, (a.y + b.y) / 2, (a.z + b.z) / 2)
        }

        fun follow(dt: Float, tau: Float) = 1 - exp(-dt / tau)
    }
}
