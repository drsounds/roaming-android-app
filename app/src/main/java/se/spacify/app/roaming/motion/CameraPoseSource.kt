package se.spacify.app.roaming.motion

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import se.spacify.app.roaming.body.BodyFrame
import se.spacify.app.roaming.body.BodyPoint
import se.spacify.app.roaming.body.BodyTracker
import se.spacify.app.roaming.body.DetectedHand
import se.spacify.app.roaming.body.HandDetector
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Executors
import kotlin.math.atan
import kotlin.math.max

/**
 * Runs ML Kit's bundled pose model on front-camera frames. Frames are analysed in memory and
 * dropped immediately: nothing is recorded, stored or sent anywhere.
 *
 * When the whole body (down to the hips) is in view, [PoseClassifier] detects jumps, squats,
 * leaning, raised arms and steps in place. Whenever it sees nothing, or only the head and shoulders
 * are in view (selfie mode, or a phone on an elliptical console), [UpperBodyTracker] reports
 * rhythmic upper-body exercise as walking / running. The gyroscope tells it how much the phone
 * itself is moving, so a hand-held camera isn't mistaken for the user moving.
 *
 * With [onBody], the body and finger tracking mode is on: MediaPipe's hand model runs next to the pose
 * model and every picture's values go there. Without [emitter] only that mode is on.
 *
 * The camera can be shared with [se.spacify.app.roaming.overlay.CameraPipOverlay], so this only
 * binds and unbinds its own use case.
 */
class CameraPoseSource(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val emitter: MotionEmitter?,
    private val onBody: ((BodyFrame) -> Unit)? = null,
) {
    private val classifier = PoseClassifier(frontCamera = true)
    private val upperBody = UpperBodyTracker()
    private val steadiness = CameraSteadiness()
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            steadiness.onRotationRate(event.values[0], event.values[1], event.values[2], SystemClock.elapsedRealtime())
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    /** A game may turn the screen after tracking has started. Pictures on their side can't be read. */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) analysis?.targetRotation = screenRotation()
        }

        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
    }
    private val detector = PoseDetection.getClient(
        PoseDetectorOptions.Builder()
            .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
            .build()
    )
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    /**
     * Runs work on [executor], and drops it once tracking has stopped. ML Kit finishes frames that
     * were in flight when [stop] ran; handing their callbacks to the shut-down executor threw a
     * [RejectedExecutionException] on ML Kit's thread and crashed the app.
     */
    private val safeExecutor = Executor { task ->
        if (stopped) return@Executor
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            // Stopped meanwhile: nothing left to do with this frame.
        }
    }

    @Volatile
    private var stopped = false
    private var cameraProvider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null

    // Body and finger tracking. The detector is only used on [executor], where it is also loaded.
    private val bodyTracker = BodyTracker()
    private var handDetector: HandDetector? = null
    private var handDetectorLoaded = false

    /** The camera's field of view along the picture's long side, in degrees. */
    @Volatile
    private var fieldOfView = DEFAULT_FIELD_OF_VIEW

    fun start() {
        // Without a gyroscope we assume the phone is mounted (steadiness stays 1).
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(gyroListener, it, SensorManager.SENSOR_DELAY_GAME)
        }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            // Tracking may already have stopped (the service is gone): don't open the camera.
            if (stopped) return@addListener
            val provider = runCatching { future.get() }.getOrElse { e ->
                Log.e(TAG, "Could not get the camera", e)
                return@addListener
            }
            cameraProvider = provider
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                        )
                        .build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setTargetRotation(screenRotation())
                .build()
            analysis.setAnalyzer(safeExecutor, ::analyze)
            this.analysis = analysis
            displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            try {
                val camera = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
                fieldOfView = fieldOfViewOf(camera) ?: DEFAULT_FIELD_OF_VIEW
            } catch (e: Exception) {
                Log.e(TAG, "Could not start the front camera", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun stop() {
        if (stopped) return
        stopped = true
        sensorManager.unregisterListener(gyroListener)
        displayManager.unregisterDisplayListener(displayListener)
        // Only this use case: the floating camera view may still be showing the camera.
        analysis?.let { use ->
            use.clearAnalyzer()
            runCatching { cameraProvider?.unbind(use) }
        }
        analysis = null
        cameraProvider = null
        // After the picture that may still be in the works.
        executor.execute {
            runCatching { handDetector?.close() }
            handDetector = null
        }
        executor.shutdown()
        runCatching { detector.close() }
        classifier.reset()
        upperBody.reset()
        steadiness.reset()
    }


    private fun screenRotation(): Int =
        displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0

    @SuppressLint("UnsafeOptInUsageError")
    private fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        if (media == null || stopped) {
            proxy.close()
            return
        }
        // Copied before the pose model starts, since the frame is closed as soon as that is done.
        val picture = if (onBody == null) null else runCatching { proxy.toUprightBitmap() }.getOrNull()
        // Filled in below while the pose model runs. Both are used on this one thread only, and the
        // listener can't run there before this function is done.
        var hands = emptyList<DetectedHand>()
        val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        try {
            detector.process(image)
                .addOnSuccessListener(safeExecutor) { pose ->
                    if (emitter != null) handle(pose, emitter)
                    if (onBody != null && picture != null) {
                        handleBody(pose, hands, picture.width, picture.height, onBody)
                    }
                }
                // Close the frame on whatever thread finishes it, so it is closed even after stop.
                .addOnCompleteListener { proxy.close() }
        } catch (e: Exception) {
            // The detector was closed under us.
            proxy.close()
            return
        }
        if (picture != null) hands = detectHands(picture)
    }

    private fun detectHands(picture: Bitmap): List<DetectedHand> {
        if (!handDetectorLoaded) {
            handDetectorLoaded = true
            handDetector = HandDetector.create(context)
        }
        return try {
            handDetector?.detect(picture, SystemClock.elapsedRealtime()).orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Could not look for hands", e)
            emptyList()
        }
    }

    private fun handleBody(
        pose: Pose, hands: List<DetectedHand>, width: Int, height: Int, onBody: (BodyFrame) -> Unit,
    ) {
        if (stopped) return
        bodyTracker.update(pose.toBodyPoints(width, height), hands, width, height, fieldOfView, SystemClock.elapsedRealtime())
            ?.let(onBody)
    }

    /** The whole pose, or null when there is none. ML Kit's landmark types are the points' order. */
    private fun Pose.toBodyPoints(width: Int, height: Int): List<BodyPoint>? =
        allPoseLandmarks.takeIf { it.isNotEmpty() }?.sortedBy { it.landmarkType }?.map {
            val p = it.position3D
            BodyPoint(p.x / width, p.y / height, p.z / width, it.inFrameLikelihood)
        }

    private fun ImageProxy.toUprightBitmap(): Bitmap {
        val bitmap = toBitmap()
        val degrees = imageInfo.rotationDegrees
        if (degrees == 0) return bitmap
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun fieldOfViewOf(camera: Camera): Float? = runCatching {
        val info = Camera2CameraInfo.from(camera.cameraInfo)
        val sensor = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val focal = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull()?.takeIf { it > 0f } ?: return null
        Math.toDegrees(2.0 * atan(max(sensor.width, sensor.height) / 2f / focal)).toFloat()
    }.getOrNull()?.takeIf { it in 30f..120f }

    private fun handle(pose: Pose, emitter: MotionEmitter) {
        if (stopped) return
        val now = SystemClock.elapsedRealtime()
        // The upper body runs on every frame where head and shoulders are visible, so its rhythm
        // and intensity stay continuous when the hips move in and out of frame.
        val upper = pose.toUpperBodyPose()?.let { upperBody.update(it, now, steadiness.value) }
        val full = pose.toBodyPose()?.let { classifier.classify(it, now) }
        val (state, stepped) = when {
            // A whole-body motion (jump, squat, lean, knee lifts...) wins when there is one.
            full != null && full.first.motionType != MotionType.IDLE -> full
            upper != null -> upper
            else -> full ?: (MotionState.IDLE to false)
        }
        emitter.submit(state, now, pulse = stepped)
    }

    private fun Pose.toBodyPose(): BodyPose? {
        fun p(type: Int): Point? = getPoseLandmark(type)
            ?.takeIf { it.inFrameLikelihood >= MIN_LIKELIHOOD }
            ?.position
            ?.let { Point(it.x, it.y) }
        return BodyPose(
            nose = p(PoseLandmark.NOSE) ?: return null,
            leftShoulder = p(PoseLandmark.LEFT_SHOULDER) ?: return null,
            rightShoulder = p(PoseLandmark.RIGHT_SHOULDER) ?: return null,
            leftHip = p(PoseLandmark.LEFT_HIP) ?: return null,
            rightHip = p(PoseLandmark.RIGHT_HIP) ?: return null,
            leftWrist = p(PoseLandmark.LEFT_WRIST) ?: return null,
            rightWrist = p(PoseLandmark.RIGHT_WRIST) ?: return null,
            leftKnee = p(PoseLandmark.LEFT_KNEE),
            rightKnee = p(PoseLandmark.RIGHT_KNEE),
        )
    }

    private fun Pose.toUpperBodyPose(): UpperBodyPose? {
        fun p(type: Int): Point? = getPoseLandmark(type)
            ?.takeIf { it.inFrameLikelihood >= MIN_LIKELIHOOD }
            ?.position
            ?.let { Point(it.x, it.y) }
        return UpperBodyPose(
            nose = p(PoseLandmark.NOSE) ?: return null,
            leftShoulder = p(PoseLandmark.LEFT_SHOULDER) ?: return null,
            rightShoulder = p(PoseLandmark.RIGHT_SHOULDER) ?: return null,
            leftElbow = p(PoseLandmark.LEFT_ELBOW),
            rightElbow = p(PoseLandmark.RIGHT_ELBOW),
            leftWrist = p(PoseLandmark.LEFT_WRIST),
            rightWrist = p(PoseLandmark.RIGHT_WRIST),
        )
    }

    private companion object {
        const val TAG = "CameraPoseSource"
        const val MIN_LIKELIHOOD = 0.5f

        /** For a camera that doesn't tell. */
        const val DEFAULT_FIELD_OF_VIEW = 70f
    }
}
