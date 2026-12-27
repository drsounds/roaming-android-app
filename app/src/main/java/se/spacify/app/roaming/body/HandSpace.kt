package se.spacify.app.roaming.body

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.tan

/** A point in space. What the axes mean depends on where it comes from. */
data class Vec3(val x: Float, val y: Float, val z: Float) {
    fun distanceTo(o: Vec3): Float {
        val dx = x - o.x
        val dy = y - o.y
        val dz = z - o.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
}

/** Number of points per hand, in MediaPipe's order: 0 is the wrist, 4 the thumb tip, 8 the index fingertip. */
const val HAND_POINTS = 21

/** The fingers in the order they are reported, with their knuckle, middle joint and tip. */
enum class Finger(val wire: String, private val knuckle: Int, private val joint: Int, private val tip: Int) {
    THUMB("thumb", 2, 3, 4),
    INDEX("index", 5, 6, 8),
    MIDDLE("middle", 9, 10, 12),
    RING("ring", 13, 14, 16),
    LITTLE("little", 17, 18, 20);

    /** 0 (straight) to 1 (folded back on itself). */
    fun bend(points: List<Vec3>): Float {
        val a = points[knuckle]
        val b = points[joint]
        val c = points[tip]
        val size = a.distanceTo(b) * b.distanceTo(c)
        if (size == 0f) return 0f
        val dot = (b.x - a.x) * (c.x - b.x) + (b.y - a.y) * (c.y - b.y) + (b.z - a.z) * (c.z - b.z)
        return acos((dot / size).coerceIn(-1f, 1f)) / PI.toFloat()
    }
}

/**
 * From MediaPipe's landmarks to a hand standing in the room, as in Thereminen and Spacemin. The
 * result is in metres with the camera at the origin, from the user's point of view: x to their
 * right, y up, z forward (towards the camera, so a hand in front of it has a negative z).
 */
object HandSpace {
    /** Palm bones: rigid, so their real length against their length in the picture gives the depth. */
    private val PALM = listOf(0 to 5, 0 to 9, 0 to 17, 5 to 17, 1 to 5)
    private val PALM_POINTS = intArrayOf(0, 5, 9, 13, 17)

    /**
     * [image] holds places in the unmirrored front-camera picture, 0..1 from its top left corner,
     * and [world] the same points in metres around the middle of the hand (y down, z away).
     * [fovDegrees] is the field of view along the picture's long side. Null if the hand is unusable.
     */
    fun place(image: List<Vec3>, world: List<Vec3>, width: Int, height: Int, fovDegrees: Float): List<Vec3>? {
        if (image.size < HAND_POINTS || world.size < HAND_POINTS) return null
        val focal = max(width, height) / 2f / tan(fovDegrees * PI.toFloat() / 360f)
        var metres = 0f
        var pixels = 0f
        for ((a, b) in PALM) {
            metres += hypot(world[a].x - world[b].x, world[a].y - world[b].y)
            pixels += hypot((image[a].x - image[b].x) * width, (image[a].y - image[b].y) * height)
        }
        if (pixels < 1f || metres <= 0f) return null
        val depth = (focal * metres / pixels).coerceIn(0.08f, 3f)
        val palmZ = palm(world).z
        return List(HAND_POINTS) { i ->
            val z = max(0.05f, depth + world[i].z - palmZ)
            Vec3(
                x = -(image[i].x - 0.5f) * width / focal * z,
                y = -(image[i].y - 0.5f) * height / focal * z,
                z = -z,
            )
        }
    }

    /** Middle of the palm. */
    fun palm(points: List<Vec3>): Vec3 {
        var x = 0f
        var y = 0f
        var z = 0f
        for (i in PALM_POINTS) {
            x += points[i].x
            y += points[i].y
            z += points[i].z
        }
        val n = PALM_POINTS.size
        return Vec3(x / n, y / n, z / n)
    }

    /** 0 (thumb and index fingertip apart) to 1 (touching), relative to the hand's own size. */
    fun pinch(points: List<Vec3>): Float {
        val palm = points[0].distanceTo(points[9]).takeIf { it > 0f } ?: 0.09f
        return ((0.85f - points[4].distanceTo(points[8]) / palm) / 0.65f).coerceIn(0f, 1f)
    }

    /** 0 with the hand upright (or pointing straight down) to 1 with it lying on its side. */
    fun tilt(points: List<Vec3>): Float =
        atan2(abs(points[9].x - points[0].x), abs(points[9].y - points[0].y)) / (PI.toFloat() / 2)
}

/**
 * One Euro filter over a whole hand: steady when the hand is still, quick when it moves. Depth is
 * the noisiest thing the camera gives, so it is smoothed harder.
 */
class HandSmoother(private val amount: Float = 0.35f) {
    private var last: List<Vec3>? = null
    private var speed = 0f
    private var time = 0L

    fun reset() {
        last = null
    }

    fun apply(points: List<Vec3>, nowMillis: Long): List<Vec3> {
        val dt = (nowMillis - time) / 1000f
        val before = last
        time = nowMillis
        // First sight of the hand, or it was gone for a while: start fresh.
        if (before == null || dt <= 0f || dt > 0.4f) {
            speed = 0f
            last = points
            return points
        }
        var moved = 0f
        for (i in SPEED_POINTS) moved += hypot(points[i].x - before[i].x, points[i].y - before[i].y) / SPEED_POINTS.size
        speed += alpha(1.5f, dt) * (moved / dt - speed)
        val cutoff = 14f * (1 - amount) * (1 - amount) + 0.8f + speed * 30f
        val xy = alpha(cutoff, dt)
        val z = alpha(cutoff * 0.35f, dt)
        val smooth = points.mapIndexed { i, p ->
            val b = before[i]
            Vec3(b.x + xy * (p.x - b.x), b.y + xy * (p.y - b.y), b.z + z * (p.z - b.z))
        }
        last = smooth
        return smooth
    }

    private fun alpha(cutoff: Float, dt: Float) = 1f / (1f + 1f / (2f * PI.toFloat() * cutoff * dt))

    private companion object {
        val SPEED_POINTS = intArrayOf(0, 5, 8, 17)
    }
}

/**
 * Reads which finger of a hand is bent. The thumb is left out, since it bends much less and moves
 * along with the others.
 */
class FingerReader {
    private val bent = BooleanArray(Finger.entries.size)

    /** Bent fingers, the latest last. */
    private val order = mutableListOf<Finger>()

    /** All four fingers folded. */
    val isFist: Boolean get() = order.size == FINGERS.size

    /** The finger bent last, or null when none is or the hand is a fist. */
    val latest: Finger? get() = if (isFist) null else order.lastOrNull()

    fun read(bends: Map<Finger, Float>) {
        val started = mutableListOf<Finger>()
        for (finger in FINGERS) {
            val was = bent[finger.ordinal]
            val now = bends.getValue(finger) > if (was) STRAIGHT else BENT
            if (now && !was) started += finger
            if (!now) order -= finger
            bent[finger.ordinal] = now
        }
        // Neighbours follow along when a finger bends: the one bent the most is the one meant.
        order += started.sortedBy { bends.getValue(it) }
    }

    fun reset() {
        bent.fill(false)
        order.clear()
    }

    private companion object {
        val FINGERS = Finger.entries - Finger.THUMB

        /** Bent this much a finger counts as bent, and this little it is straight again. */
        const val BENT = 0.42f
        const val STRAIGHT = 0.3f
    }
}
