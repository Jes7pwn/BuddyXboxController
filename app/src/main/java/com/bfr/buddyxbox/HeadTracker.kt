package com.bfr.buddyxbox

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.bfr.buddy.ui.shared.GazePosition
import com.bfr.buddy.vision.shared.Detections
import com.bfr.buddy.vision.shared.IVisionRsp
import com.bfr.buddysdk.BuddySDK
import kotlin.math.abs
import kotlin.math.sign

/**
 * Finds a face or person in Buddy's wide-angle head camera and turns it into head speeds that bring
 * the target to the image center.
 *
 * Detection (`Vision.detectFace` / `detectPerson`) is a blocking binder call, so it runs on its own
 * thread at [Settings.TRACK_RATE_HZ]. The control loop on the main thread reads [latest] and calls
 * [headCommand] every tick. The camera is mounted in the head, so this is a closed loop: moving the
 * head moves the target in the image.
 */
class HeadTracker(private val settings: AppSettings) {

    /** Target center in normalized image coordinates (0..1, origin top-left). */
    data class Target(val cx: Float, val cy: Float, val score: Float, val kind: String, val timeMs: Long)

    sealed class Command {
        data class Move(val yaw: Float, val pitch: Float) : Command()
        object Hold : Command()
        object Recenter : Command()
    }

    @Volatile var latest: Target? = null
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var running = false
        private set

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var frameWidth = 0
    private var frameHeight = 0
    private var cameraRequested = false
    private var lostSinceMs = 0L
    private var recentered = true
    private var lastGaze: GazePosition? = null

    private val detectLoop = object : Runnable {
        override fun run() {
            if (!running) return
            detectOnce()
            val period = 1000L / settings[Settings.TRACK_RATE_HZ].coerceAtLeast(1)
            handler?.postDelayed(this, period)
        }
    }

    fun start() {
        if (running) return
        running = true
        lostSinceMs = SystemClock.uptimeMillis()
        recentered = true
        val t = HandlerThread("BuddyXbox-tracker").also { it.start() }
        thread = t
        handler = Handler(t.looper).also { it.post(detectLoop) }
        Log.i(TAG, "Tracking started")
    }

    fun stop() {
        if (!running) return
        running = false
        handler?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread = null
        handler = null
        latest = null
        setGaze(GazePosition.CENTER)
        Log.i(TAG, "Tracking stopped")
    }

    /**
     * Head speeds for this tick.
     * @param yawPos   current head yaw in degrees (from Actuators.getNoPosition), or null if unknown
     * @param pitchPos current head pitch in degrees (from Actuators.getYesPosition), or null if unknown
     */
    fun headCommand(yawPos: Int?, pitchPos: Int?): Command {
        val now = SystemClock.uptimeMillis()
        val period = 1000L / settings[Settings.TRACK_RATE_HZ].coerceAtLeast(1)
        val target = latest?.takeIf { now - it.timeMs <= period * 2 + STALE_GRACE_MS }

        if (target == null) {
            if (lostSinceMs == 0L) lostSinceMs = now
            setGaze(GazePosition.CENTER)
            val recenterAfter = settings[Settings.TRACK_LOST_RECENTER_MS]
            if (recenterAfter > 0 && !recentered && now - lostSinceMs >= recenterAfter) {
                recentered = true
                return Command.Recenter
            }
            return Command.Hold
        }
        lostSinceMs = 0L
        recentered = false

        // Error: + means the target is right of / above the image center.
        var errX = target.cx - 0.5f
        var errY = 0.5f - target.cy
        if (settings[Settings.TRACK_INVERT_X]) errX = -errX
        if (settings[Settings.TRACK_INVERT_Y]) errY = -errY

        val deadBand = settings[Settings.TRACK_DEAD_BAND]
        val gain = settings[Settings.TRACK_GAIN]
        var yaw = proportional(errX, deadBand) * gain
        var pitch = proportional(errY, deadBand) * gain

        // Soft limits, using the encoder positions when they are available.
        val yawLimit = settings[Settings.TRACK_YAW_LIMIT]
        if (yawLimit > 0 && yawPos != null && abs(yawPos) >= yawLimit && sign(yaw) == sign(yawPos.toFloat())) yaw = 0f
        if (pitchPos != null) {
            if (pitch > 0 && pitchPos >= settings[Settings.TRACK_PITCH_MAX]) pitch = 0f
            if (pitch < 0 && pitchPos <= settings[Settings.TRACK_PITCH_MIN]) pitch = 0f
        }

        if (settings[Settings.TRACK_EYES]) setGaze(gazeFor(errX, errY, deadBand))
        return Command.Move(yaw, pitch)
    }

    fun describe(): String {
        val t = latest
        val age = t?.let { SystemClock.uptimeMillis() - it.timeMs }
        return when {
            !running -> "track: off"
            lastError != null -> "track: ${lastError}"
            t == null || (age ?: 0) > 1500 -> "track: searching"
            else -> "track: %s (%.2f, %.2f) s=%.2f".format(t.kind, t.cx, t.cy, t.score)
        }
    }

    // ── Detection thread ────────────────────────────────────────────────────

    private fun detectOnce() {
        try {
            ensureCamera()
            val mode = settings[Settings.TRACK_TARGET]
            val found = when (mode) {
                "person" -> best(BuddySDK.Vision.detectPerson(), "person")
                "face_then_person" -> best(BuddySDK.Vision.detectFace(), "face")
                    ?: best(BuddySDK.Vision.detectPerson(), "person")
                else -> best(BuddySDK.Vision.detectFace(), "face")
            }
            if (found != null) latest = found
            lastError = null
        } catch (e: IllegalStateException) {
            lastError = e.message ?: "vision not ready"
        } catch (e: Exception) {
            lastError = e.javaClass.simpleName
            Log.w(TAG, "Detection failed", e)
        }
    }

    /** Picks the largest detection above the score threshold and converts it to normalized coords. */
    private fun best(d: Detections?, kind: String): Target? {
        if (d == null || d.numOfDetections <= 0) return null
        val left = d.leftPos ?: return null
        val right = d.rightPos ?: return null
        val top = d.topPos ?: return null
        val bottom = d.bottomPos ?: return null
        val scores = d.score
        val minScore = settings[Settings.TRACK_MIN_SCORE]

        var bestIndex = -1
        var bestArea = -1f
        for (i in 0 until minOf(d.numOfDetections, left.size, right.size, top.size, bottom.size)) {
            val score = scores?.getOrNull(i) ?: 1f
            if (score < minScore) continue
            val area = abs(right[i] - left[i]) * abs(bottom[i] - top[i])
            if (area > bestArea) { bestArea = area; bestIndex = i }
        }
        if (bestIndex < 0) return null

        var cx = (left[bestIndex] + right[bestIndex]) / 2f
        var cy = (top[bestIndex] + bottom[bestIndex]) / 2f
        // The SDK doesn't document the units. Values above ~1 are pixels, so scale by the frame size.
        if (maxOf(right[bestIndex], bottom[bestIndex]) > 1.5f) {
            ensureFrameSize()
            cx /= frameWidth
            cy /= frameHeight
        }
        return Target(cx.coerceIn(0f, 1f), cy.coerceIn(0f, 1f), scores?.getOrNull(bestIndex) ?: 1f, kind,
            SystemClock.uptimeMillis())
    }

    private fun ensureFrameSize() {
        if (frameWidth > 0) return
        val frame = try { BuddySDK.Vision.getGrandAngleFrame() } catch (e: Exception) { null }
        if (frame != null && frame.width > 0) {
            frameWidth = frame.width
            frameHeight = frame.height
        } else {
            frameWidth = DEFAULT_FRAME_WIDTH
            frameHeight = DEFAULT_FRAME_HEIGHT
        }
        Log.i(TAG, "Camera frame ${frameWidth}x$frameHeight")
    }

    /** Buddy's vision service normally keeps camera 0 open; ask once in case it isn't. */
    private fun ensureCamera() {
        if (cameraRequested) return
        cameraRequested = true
        try {
            BuddySDK.Vision.startCamera(0, object : IVisionRsp.Stub() {
                override fun onSuccess(result: String?) { Log.d(TAG, "startCamera -> $result") }
                override fun onFailed(error: String?) { Log.d(TAG, "startCamera failed: $error") }
            })
        } catch (e: Exception) {
            Log.d(TAG, "startCamera threw: ${e.message}")
        }
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private fun setGaze(gaze: GazePosition) {
        if (gaze == lastGaze) return
        lastGaze = gaze
        try { BuddySDK.UI.lookAt(gaze, true) } catch (e: Exception) { Log.d(TAG, "lookAt failed: ${e.message}") }
    }

    private fun gazeFor(errX: Float, errY: Float, deadBand: Float): GazePosition {
        val h = when { errX > deadBand -> 1; errX < -deadBand -> -1; else -> 0 }
        val v = when { errY > deadBand -> 1; errY < -deadBand -> -1; else -> 0 }
        return when (h to v) {
            1 to 1 -> GazePosition.TOP_RIGHT
            -1 to 1 -> GazePosition.TOP_LEFT
            1 to -1 -> GazePosition.BOTTOM_RIGHT
            -1 to -1 -> GazePosition.BOTTOM_LEFT
            1 to 0 -> GazePosition.RIGHT
            -1 to 0 -> GazePosition.LEFT
            0 to 1 -> GazePosition.TOP
            0 to -1 -> GazePosition.BOTTOM
            else -> GazePosition.CENTER
        }
    }

    companion object {
        private const val TAG = "BuddyXbox"
        private const val STALE_GRACE_MS = 600L
        private const val DEFAULT_FRAME_WIDTH = 1024
        private const val DEFAULT_FRAME_HEIGHT = 768

        /**
         * Maps an error in -0.5..0.5 to -1..1, zero inside the dead band, and linear outside it.
         * Pure function so it can be unit tested.
         */
        fun proportional(error: Float, deadBand: Float): Float {
            val magnitude = abs(error)
            if (magnitude <= deadBand) return 0f
            val span = (0.5f - deadBand).coerceAtLeast(0.01f)
            return sign(error) * ((magnitude - deadBand) / span).coerceAtMost(1f)
        }
    }
}
