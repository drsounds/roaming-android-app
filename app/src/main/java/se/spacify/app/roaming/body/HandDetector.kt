package se.spacify.app.roaming.body

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker

/**
 * MediaPipe's hand landmark model, the one Thereminen and Spacemin use, running on this device from
 * a file in the app. Not thread safe: use and [close] it on one thread.
 */
class HandDetector private constructor(private val landmarker: HandLandmarker) {
    private var lastTimestamp = 0L

    /** Finds up to two hands in an upright, unmirrored picture. */
    fun detect(picture: Bitmap, nowMillis: Long): List<DetectedHand> {
        // MediaPipe rejects timestamps that don't increase.
        lastTimestamp = maxOf(lastTimestamp + 1, nowMillis)
        val result = landmarker.detectForVideo(BitmapImageBuilder(picture).build(), lastTimestamp)
        return result.landmarks().mapIndexed { i, image ->
            DetectedHand(
                // MediaPipe's documentation says the labels are for mirrored pictures, but this
                // model gives the real hand for unmirrored ones (checked with its own test image).
                isLeft = result.handedness()[i].firstOrNull()?.categoryName() == "Left",
                image = image.map { Vec3(it.x(), it.y(), it.z()) },
                world = result.worldLandmarks()[i].map { Vec3(it.x(), it.y(), it.z()) },
            )
        }
    }

    fun close() = landmarker.close()

    companion object {
        private const val TAG = "HandDetector"
        private const val MODEL = "hand_landmarker.task"

        /** Loads the model, which takes a moment. Null if this phone can't run it. */
        fun create(context: Context): HandDetector? = try {
            HandDetector(
                HandLandmarker.createFromOptions(
                    context,
                    HandLandmarker.HandLandmarkerOptions.builder()
                        .setBaseOptions(
                            BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(Delegate.CPU).build()
                        )
                        .setRunningMode(RunningMode.VIDEO)
                        .setNumHands(2)
                        .setMinHandDetectionConfidence(0.5f)
                        .setMinHandPresenceConfidence(0.5f)
                        .setMinTrackingConfidence(0.5f)
                        .build(),
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not load the hand model", e)
            null
        } catch (e: LinkageError) {
            Log.e(TAG, "The hand model doesn't run on this phone", e)
            null
        }
    }
}
