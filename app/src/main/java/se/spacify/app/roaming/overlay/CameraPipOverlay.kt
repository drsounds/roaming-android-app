package se.spacify.app.roaming.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import se.spacify.app.roaming.R
import kotlin.math.abs

/**
 * A small draggable window over other apps with the live front camera (picture-in-picture). Frames
 * are only drawn on the screen, never stored.
 *
 * It works next to the camera motion input as well as without it: the preview is an extra CameraX
 * use case on [lifecycleOwner]. That must be the same owner as
 * [se.spacify.app.roaming.motion.CameraPoseSource] uses, since CameraX only runs the camera for one
 * lifecycle at a time.
 */
class CameraPipOverlay(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onTap: () -> Unit,
    private val onClose: () -> Unit,
    private val onCameraError: () -> Unit,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var root: View? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    /** Adds the window and opens the camera. Throws if the system refuses the overlay window. */
    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    fun show() {
        if (root != null) return
        val view = LayoutInflater.from(context).inflate(R.layout.overlay_camera_pip, null)
        view.clipToOutline = true
        view.setOnTouchListener(DragListener())
        view.setOnClickListener { onTap() }
        // Posted: closing removes this view, which shouldn't happen while it handles the click.
        view.findViewById<View>(R.id.pip_close).setOnClickListener { mainHandler.post(onClose) }
        // Start in the top right corner; the motion bubble starts in the top left one.
        val metrics = context.resources.displayMetrics
        params.x = metrics.widthPixels
        params.y = (metrics.density * TOP_MARGIN_DP).toInt()
        fitToScreen()
        windowManager.addView(view, params)
        root = view
        startPreview(view)
    }

    /** Call when the screen has turned or changed size. */
    fun onConfigurationChanged() {
        val view = root ?: return
        fitToScreen()
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    /** Removes the window and the preview. The camera stays on only if motion detection uses it. */
    fun hide() {
        val view = root ?: return
        root = null
        preview?.let { use -> runCatching { cameraProvider?.unbind(use) } }
        preview = null
        cameraProvider = null
        runCatching { windowManager.removeView(view) }
    }

    private fun startPreview(view: View) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            // Closed (or closed and opened again) before the camera was ready.
            if (root !== view) return@addListener
            try {
                val provider = future.get()
                val preview = Preview.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                            )
                            .build()
                    )
                    .build()
                preview.surfaceProvider = view.findViewById<PreviewView>(R.id.pip_preview).surfaceProvider
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, preview)
                cameraProvider = provider
                this.preview = preview
            } catch (e: Exception) {
                Log.e(TAG, "Could not show the front camera", e)
                onCameraError()
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun fitToScreen() {
        val metrics = context.resources.displayMetrics
        val (width, height) = PipGeometry.size(
            (metrics.density * LONG_SIDE_DP).toInt(), metrics.widthPixels, metrics.heightPixels,
        )
        params.width = width
        params.height = height
        moveTo(params.x, params.y)
    }

    private fun moveTo(x: Int, y: Int) {
        val metrics = context.resources.displayMetrics
        params.x = PipGeometry.clamp(x, params.width, metrics.widthPixels)
        params.y = PipGeometry.clamp(y, params.height, metrics.heightPixels)
    }

    private inner class DragListener : View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var touchX = 0f
        private var touchY = 0f
        private var dragging = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y
                    touchX = event.rawX; touchY = event.rawY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) dragging = true
                    if (dragging) {
                        moveTo(startX + dx.toInt(), startY + dy.toInt())
                        runCatching { windowManager.updateViewLayout(v, params) }
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragging) v.performClick()
            }
            return true
        }
    }

    private companion object {
        const val TAG = "CameraPipOverlay"
        const val LONG_SIDE_DP = 180
        const val TOP_MARGIN_DP = 72
    }
}

/** In-process state of the floating camera view, for the switch in the app. */
object CameraPipBus {
    private val _open = MutableStateFlow(false)
    val open: StateFlow<Boolean> = _open.asStateFlow()

    fun setOpen(value: Boolean) {
        _open.value = value
    }
}
