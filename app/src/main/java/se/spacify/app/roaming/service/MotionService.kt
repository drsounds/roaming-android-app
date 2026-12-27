package se.spacify.app.roaming.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import se.spacify.app.roaming.R
import se.spacify.app.roaming.body.BodyBroadcaster
import se.spacify.app.roaming.gamepad.GamepadHidDevice
import se.spacify.app.roaming.gamepad.GamepadSettings
import se.spacify.app.roaming.gamepad.GamepadSupport
import se.spacify.app.roaming.motion.CameraPoseSource
import se.spacify.app.roaming.motion.MotionBroadcaster
import se.spacify.app.roaming.motion.MotionBus
import se.spacify.app.roaming.motion.MotionEmitter
import se.spacify.app.roaming.motion.MotionEvent
import se.spacify.app.roaming.motion.StepSensorSource
import se.spacify.app.roaming.overlay.CameraPipBus
import se.spacify.app.roaming.overlay.CameraPipOverlay
import se.spacify.app.roaming.overlay.OverlayBubble
import se.spacify.app.roaming.safety.SafetySettings
import se.spacify.app.roaming.ui.MainActivity

/**
 * Foreground service that owns all motion tracking and the floating camera view. The two can run
 * together or on their own; the service ends when neither is left. Broadcasts are only sent while
 * tracking, and the service always shows an ongoing notification (with a Stop action that ends
 * everything), so the user can always see that Roaming is active and turn it off.
 */
class MotionService : LifecycleService() {

    private var stepSource: StepSensorSource? = null
    private var cameraSource: CameraPoseSource? = null
    private var bodyBroadcaster: BodyBroadcaster? = null
    private var overlay: OverlayBubble? = null
    private var gamepad: GamepadHidDevice? = null
    private var cameraPip: CameraPipOverlay? = null

    /** Coroutines that live as long as tracking, which can end before the service does. */
    private var trackingScope: CoroutineScope? = null
    private var inputs = Inputs()

    private val isTracking get() = stepSource != null || cameraSource != null

    /** What tracking currently uses; nothing when it is off. */
    private data class Inputs(
        val steps: Boolean = false,
        val camera: Boolean = false,
        val body: Boolean = false,
        val gamepad: Boolean = false,
    )

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP_TRACKING -> {
                stopTracking()
                return START_NOT_STICKY
            }
            ACTION_OPEN_CAMERA_PIP -> {
                openCameraPip()
                return START_NOT_STICKY
            }
            ACTION_CLOSE_CAMERA_PIP -> {
                closeCameraPip()
                return START_NOT_STICKY
            }
        }
        if (intent?.action == ACTION_CONNECT_HOST) {
            val pad = gamepad
            if (pad == null) {
                // Not tracking: don't leave an idle service behind.
                stopIfUnused()
            } else {
                intent.getStringExtra(EXTRA_HOST_ADDRESS)?.let(pad::connect)
            }
            return START_NOT_STICKY
        }
        if (isTracking) return START_NOT_STICKY

        val useSteps = intent?.getBooleanExtra(EXTRA_USE_STEPS, true) ?: true
        val useCamera = intent?.getBooleanExtra(EXTRA_USE_CAMERA, false) ?: false
        val useBody = intent?.getBooleanExtra(EXTRA_USE_BODY, false) ?: false
        val useGamepad = (intent?.getBooleanExtra(EXTRA_USE_GAMEPAD, false) ?: false) && GamepadSupport.isSupported()
        val requested = Inputs(useSteps, useCamera, useBody, useGamepad)
        try {
            startInForeground(requested, showsCameraPip = cameraPip != null)
        } catch (e: Exception) {
            // Missing runtime permission or a background start the OS refused: never track silently.
            Log.e(TAG, "Could not start foreground tracking", e)
            stopIfUnused()
            return START_NOT_STICKY
        }
        inputs = requested
        val scope = CoroutineScope(lifecycleScope.coroutineContext + Job(lifecycleScope.coroutineContext[Job]))
        trackingScope = scope

        val broadcaster = MotionBroadcaster(this)
        if (useGamepad && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            gamepad = GamepadHidDevice(this).also { pad ->
                pad.start()
                scope.launch { GamepadSettings.mapping.collect { pad.mapper.mapping = it } }
            }
        }
        val sink: (MotionEvent) -> Unit = { event ->
            broadcaster.send(event)
            gamepad?.onMotion(event)
        }
        if (useSteps) {
            stepSource = StepSensorSource(this, MotionEmitter(MotionEvent.Source.STEP_SENSOR, sink = sink))
                .also { it.start() }
        }
        if (useCamera || useBody) {
            val bodyBroadcaster = if (useBody) BodyBroadcaster(this).also { this.bodyBroadcaster = it } else null
            cameraSource = CameraPoseSource(
                this, this,
                emitter = if (useCamera) MotionEmitter(MotionEvent.Source.CAMERA, sink = sink) else null,
                onBody = bodyBroadcaster?.let { it::send },
            ).also { it.start() }
        }
        MotionBus.setRunning(true)

        if (Settings.canDrawOverlays(this)) {
            overlay = OverlayBubble(this, onTap = ::openApp, onDropOnTrash = ::stopTracking).also { bubble ->
                bubble.show()
                scope.launch {
                    MotionBus.latest.filterNotNull().collect { bubble.update(it.new) }
                }
                // Remind the user to keep track of their surroundings: once right away, then
                // regularly for as long as tracking runs. The interval is re-read every time, so
                // a change in the app applies without restarting tracking.
                scope.launch {
                    bubble.showSafetyReminder()
                    while (isActive) {
                        delay(SafetySettings.reminderInterval(this@MotionService).millis)
                        bubble.showSafetyReminder()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        endTracking()
        endCameraPip()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        cameraPip?.onConfigurationChanged()
    }

    private fun endTracking() {
        trackingScope?.cancel()
        trackingScope = null
        // Each part is torn down on its own, so one failing can't crash the app or leave the
        // others (camera, sensors, Bluetooth) running.
        teardown("step sensor") { stepSource?.stop() }
        teardown("camera") { cameraSource?.stop() }
        teardown("body broadcast") { bodyBroadcaster?.finish() }
        teardown("overlay") { overlay?.hide() }
        teardown("gamepad") { gamepad?.stop() }
        gamepad = null
        stepSource = null
        cameraSource = null
        bodyBroadcaster = null
        overlay = null
        inputs = Inputs()
        MotionBus.setRunning(false)
    }

    private fun endCameraPip() {
        teardown("floating camera view") { cameraPip?.hide() }
        cameraPip = null
        CameraPipBus.setOpen(false)
    }

    private inline fun teardown(part: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "Could not stop the $part", e)
        }
    }

    /** Stops tracking. The floating camera view stays if it is open. */
    private fun stopTracking() {
        endTracking()
        stopIfUnused()
    }

    private fun openCameraPip() {
        if (cameraPip != null) return
        try {
            // Adds the camera type when tracking runs without the camera.
            startInForeground(inputs, showsCameraPip = true)
            cameraPip = CameraPipOverlay(
                this, this, onTap = ::openApp, onClose = ::closeCameraPip, onCameraError = ::onCameraPipError,
            ).also { it.show() }
            CameraPipBus.setOpen(true)
        } catch (e: Exception) {
            Log.e(TAG, "Could not open the floating camera view", e)
            onCameraPipError()
        }
    }

    private fun closeCameraPip() {
        endCameraPip()
        stopIfUnused()
    }

    private fun onCameraPipError() {
        Toast.makeText(this, R.string.camera_pip_failed, Toast.LENGTH_LONG).show()
        closeCameraPip()
    }

    /**
     * After a part has ended: removes the notification and ends the service when nothing is left,
     * otherwise updates the notification. It doesn't call startForeground again to drop service
     * types, because in the background Android could then take the camera from the remaining part.
     */
    private fun stopIfUnused() {
        if (isTracking || cameraPip != null) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(inputs))
        } else {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** Brings Roaming to the front, from a tap on the overlay bubble or the camera view. */
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            // Allowed from the background because what was tapped is a visible overlay window.
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Could not open Roaming", e)
        }
    }

    private fun startInForeground(inputs: Inputs, showsCameraPip: Boolean) {
        createChannel()
        val useCamera = inputs.camera || inputs.body || showsCameraPip
        var types = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (inputs.steps) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
            if (useCamera) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            // The connectedDevice type needs the Bluetooth permission; without it the gamepad
            // reports "permission needed" and the rest of tracking still runs.
            if (inputs.gamepad && GamepadSupport.hasPermission(this)) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && useCamera) {
            types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(inputs), types)
    }

    /** The notification for tracking with [inputs], or for only the floating camera view without any. */
    private fun buildNotification(inputs: Inputs): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getBroadcast(
            this, 1, Intent(this, StopTrackingReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val tracking = inputs.steps || inputs.camera || inputs.body
        val names = listOfNotNull(
            getString(R.string.input_steps).takeIf { inputs.steps },
            getString(R.string.input_camera).takeIf { inputs.camera },
            getString(R.string.input_body).takeIf { inputs.body },
            getString(R.string.gamepad_short).takeIf { inputs.gamepad },
        ).joinToString(" + ")
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_roaming)
            .setColor(ContextCompat.getColor(this, R.color.roaming_green))
            .setContentTitle(
                getString(if (tracking) R.string.notification_title else R.string.notification_title_camera_pip)
            )
            .setContentText(
                if (tracking) getString(R.string.notification_text, names)
                else getString(R.string.notification_text_camera_pip)
            )
            .setContentIntent(openApp)
            .addAction(0, getString(R.string.stop), stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    companion object {
        private const val TAG = "MotionService"
        private const val CHANNEL_ID = "roaming_tracking"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "se.spacify.app.roaming.action.STOP"
        private const val ACTION_STOP_TRACKING = "se.spacify.app.roaming.action.STOP_TRACKING"
        private const val ACTION_OPEN_CAMERA_PIP = "se.spacify.app.roaming.action.OPEN_CAMERA_PIP"
        private const val ACTION_CLOSE_CAMERA_PIP = "se.spacify.app.roaming.action.CLOSE_CAMERA_PIP"
        const val EXTRA_USE_STEPS = "use_steps"
        const val EXTRA_USE_CAMERA = "use_camera"
        const val EXTRA_USE_BODY = "use_body"
        const val EXTRA_USE_GAMEPAD = "use_gamepad"
        const val ACTION_CONNECT_HOST = "se.spacify.app.roaming.action.CONNECT_HOST"
        const val EXTRA_HOST_ADDRESS = "host_address"

        fun start(
            context: Context, useSteps: Boolean, useCamera: Boolean, useBody: Boolean = false, useGamepad: Boolean = false,
        ) {
            val intent = Intent(context, MotionService::class.java)
                .putExtra(EXTRA_USE_STEPS, useSteps)
                .putExtra(EXTRA_USE_CAMERA, useCamera)
                .putExtra(EXTRA_USE_BODY, useBody)
                .putExtra(EXTRA_USE_GAMEPAD, useGamepad)
            ContextCompat.startForegroundService(context, intent)
        }

        /** Asks a running gamepad to connect to an already paired host. */
        fun connectHost(context: Context, address: String) {
            context.startService(
                Intent(context, MotionService::class.java)
                    .setAction(ACTION_CONNECT_HOST)
                    .putExtra(EXTRA_HOST_ADDRESS, address)
            )
        }

        /** Stops tracking but keeps the floating camera view, if it is open. */
        fun stopTracking(context: Context) = send(context, ACTION_STOP_TRACKING)

        /**
         * Opens the floating camera view, with or without tracking. Call it from a visible activity,
         * with the camera and overlay permissions granted.
         */
        fun openCameraPip(context: Context) = send(context, ACTION_OPEN_CAMERA_PIP)

        fun closeCameraPip(context: Context) = send(context, ACTION_CLOSE_CAMERA_PIP)

        private fun send(context: Context, action: String) {
            context.startService(Intent(context, MotionService::class.java).setAction(action))
        }
    }
}
