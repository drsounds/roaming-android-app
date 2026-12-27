package se.spacify.app.roaming.body

import org.json.JSONObject
import kotlin.math.roundToInt

/** One hand, from the user's point of view. */
data class HandSample(
    /** Middle of the palm in metres from the camera: x right, y up, z forward (towards the camera). */
    val palm: Vec3,
    /** Middle of the palm in the mirrored picture, 0..1 from its lower left corner. */
    val screenX: Float,
    val screenY: Float,
    val pinch: Float,
    val tilt: Float,
    val fist: Boolean,
    /** The finger bent last, null when none is or the hand is a fist. */
    val finger: Finger?,
    val bends: Map<Finger, Float>,
    /** The hand's 21 points, like [palm]. */
    val points: List<Vec3>,
) {
    /** The values with their wire names. A finger's value is how far it is bent. */
    fun values(): Map<String, Any> = buildMap {
        put("x", palm.x)
        put("y", palm.y)
        put("z", palm.z)
        put("screen_x", screenX)
        put("screen_y", screenY)
        put("pinch", pinch)
        put("tilt", tilt)
        put("fist", fist)
        put("finger", finger?.wire ?: "none")
        for ((finger, bend) in bends) put(finger.wire, bend)
    }
}

data class BodySample(
    val reading: BodyReading,
    /** The 33 points as the camera gave them, see [BodyPoint]. */
    val points: List<BodyPoint>,
) {
    fun values(): Map<String, Any> = mapOf(
        "height" to reading.height,
        "speed" to reading.speed,
        "away" to reading.away,
        "posture" to reading.posture.wire,
        "activity" to reading.activity,
        "walking" to reading.walking,
        "steps" to reading.steps,
    )
}

/**
 * What the body and finger tracking mode saw in one camera picture, null for what isn't in view.
 * Sent as the `se.spacify.app.roaming.event.BODY` broadcast.
 */
data class BodyFrame(
    val body: BodySample?,
    val left: HandSample?,
    val right: HandSample?,
    val timestampMillis: Long,
) {
    val isEmpty: Boolean get() = body == null && left == null && right == null

    /** Everything but the points: they are only in [extras], to keep the JSON small. */
    fun toJson(): JSONObject = JSONObject()
        .put("body", body?.values().toJson())
        .put("left_hand", left?.values().toJson())
        .put("right_hand", right?.values().toJson())
        .put("timestamp", timestampMillis)
        .put("source", SOURCE)

    /** The flat intent extras. For a part that isn't in view there is only `<part>_present` = false. */
    fun extras(): Map<String, Any> = buildMap {
        put("body_present", body != null)
        body?.let {
            it.values().forEach { (name, value) -> put("body_$name", value) }
            // From the user's point of view, like everything else: mirrored, y up and z forward.
            put("body_landmarks", it.points.flatMap { p -> listOf(1 - p.x, 1 - p.y, -p.z, p.likelihood) }.toFloatArray())
        }
        for ((name, hand) in listOf("left_hand" to left, "right_hand" to right)) {
            put("${name}_present", hand != null)
            if (hand == null) continue
            hand.values().forEach { (value, v) -> put("${name}_$value", v) }
            put("${name}_landmarks", hand.points.flatMap { p -> listOf(p.x, p.y, p.z) }.toFloatArray())
        }
        put("timestamp", timestampMillis)
        put("source", SOURCE)
    }

    private fun Map<String, Any>?.toJson(): Any {
        if (this == null) return JSONObject.NULL
        val json = JSONObject()
        for ((name, value) in this) {
            // Four decimals: plenty, and short, since this is sent for every picture.
            json.put(name, if (value is Float) (value * 10_000).roundToInt() / 10_000.0 else value)
        }
        return json
    }

    companion object {
        const val SOURCE = "camera"

        fun empty(nowMillis: Long) = BodyFrame(null, null, null, nowMillis)
    }
}
