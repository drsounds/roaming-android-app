package se.spacify.app.roaming.body

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import se.spacify.app.roaming.motion.MotionBroadcaster
import se.spacify.app.roaming.motion.MotionClients

/**
 * Sends each [BodyFrame] as the `se.spacify.app.roaming.event.BODY` broadcast, and to the apps bound
 * to [se.spacify.app.roaming.service.MotionLinkService] that asked for it. See [BodyFrame.extras]
 * for the extras; `data` holds the values as JSON.
 */
class BodyBroadcaster(private val context: Context) {
    private var finished = false
    private var inView = false

    @Synchronized
    fun send(frame: BodyFrame) {
        if (finished) return
        inView = !frame.isEmpty
        val extras = toBundle(frame)
        MotionClients.dispatchBody(extras)
        context.sendBroadcast(
            Intent(ACTION_BODY)
                .putExtras(extras)
                // These come with every camera picture. A receiver that can't keep up should get the
                // newest one next, not a growing queue of old ones.
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_RECEIVER_REPLACE_PENDING)
        )
        BodyBus.publish(frame)
    }

    /** Tracking has stopped: tells receivers that nobody is in view any more, and sends nothing after that. */
    @Synchronized
    fun finish() {
        if (inView) send(BodyFrame.empty(SystemClock.elapsedRealtime()))
        finished = true
        BodyBus.publish(null)
    }

    companion object {
        const val ACTION_BODY = "se.spacify.app.roaming.event.BODY"

        fun toBundle(frame: BodyFrame): Bundle = Bundle().apply {
            putString(MotionBroadcaster.EXTRA_DATA, frame.toJson().toString())
            for ((name, value) in frame.extras()) when (value) {
                is Boolean -> putBoolean(name, value)
                is Int -> putInt(name, value)
                is Long -> putLong(name, value)
                is Float -> putFloat(name, value)
                is String -> putString(name, value)
                is FloatArray -> putFloatArray(name, value)
                else -> error("Unsupported extra $name")
            }
            putLong(MotionBroadcaster.EXTRA_SENT_AT, SystemClock.elapsedRealtime())
        }
    }
}

/** In-process stream of the latest frame, for Roaming's own screen. */
object BodyBus {
    private val _latest = MutableStateFlow<BodyFrame?>(null)
    val latest: StateFlow<BodyFrame?> = _latest.asStateFlow()

    fun publish(frame: BodyFrame?) {
        _latest.value = frame
    }
}
