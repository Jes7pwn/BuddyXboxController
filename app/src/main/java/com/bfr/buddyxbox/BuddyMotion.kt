package com.bfr.buddyxbox

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.bfr.buddy.usb.shared.IUsbCommadRsp
import com.bfr.buddysdk.BuddySDK
import com.bfr.buddysdk.services.ModuleUSB
import kotlin.math.roundToInt

/**
 * Sends continuous speed commands to Buddy's wheels and head, only when the
 * requested speed changes, so the USB service isn't flooded at the loop rate.
 *
 * SDK calls used (BuddySDK 2.4.4):
 *   wheels: setBuddySpeed(m/s, rad/s, accel)  blended drive; moveBuddy/rotateBuddy wrap this
 *   head:   buddySayNoStraight(deg/s) / buddyStopNoMove()   yaw, > 0 right
 *           buddySayYesStraight(deg/s) / buddyStopYesMove() pitch, > 0 up
 */
class BuddyMotion(private val onStatus: (String) -> Unit) {

    // Set from SDK binder callbacks, read on the main thread.
    @Volatile var wheelsEnabled = false
        private set
    @Volatile var headEnabled = false
        private set

    private var lastLinear = 0f
    private var lastAngular = 0f
    private var lastYawSpeed = 0f
    private var lastPitchSpeed = 0f

    private val main = Handler(Looper.getMainLooper())
    /** True between enableAll and a disable; retries stop once it's false. */
    @Volatile private var wantWheels = false
    private var wheelGeneration = 0

    fun enableAll() {
        wantWheels = true
        enableWheels(++wheelGeneration, attempt = 1)
        BuddySDK.USB.enableYesMove(true, callback("enableYesMove") { headEnabled = true })
        BuddySDK.USB.enableNoMove(true, callback("enableNoMove") { headEnabled = true })
    }

    /**
     * The motor board answers NOK while BuddyOS is still resetting services (e.g. right after the
     * Companion launches or relaunches the app), so a refusal is retried a few times before giving up.
     */
    private fun enableWheels(generation: Int, attempt: Int) {
        BuddySDK.USB.enableWheels(true, object : IUsbCommadRsp.Stub() {
            override fun onSuccess(result: String?) {
                Log.d(TAG, "enableWheels -> $result (attempt $attempt)")
                if (wantWheels && generation == wheelGeneration) {
                    wheelsEnabled = true
                    if (attempt > 1) onStatus("Wheels enabled (attempt $attempt)")
                }
            }

            override fun onFailed(error: String?) {
                Log.e(TAG, "enableWheels failed: $error (attempt $attempt)")
                if (!wantWheels || generation != wheelGeneration) return
                if (attempt < WHEEL_ENABLE_ATTEMPTS) {
                    onStatus("Wheels refused ($error), retrying ${attempt + 1}/$WHEEL_ENABLE_ATTEMPTS…")
                    main.postDelayed({
                        if (wantWheels && generation == wheelGeneration) enableWheels(generation, attempt + 1)
                    }, WHEEL_RETRY_MS * attempt)
                } else {
                    onStatus(if (error == "NOK") WHEELS_REFUSED else "enableWheels failed: $error")
                    MotorDiagnostics.run()
                }
            }
        })
    }

    fun disableAll() {
        wantWheels = false
        wheelGeneration++
        stopAll()
        try {
            BuddySDK.USB.enableWheels(false, callback("disableWheels"))
            BuddySDK.USB.enableYesMove(false, callback("disableYesMove"))
            BuddySDK.USB.enableNoMove(false, callback("disableNoMove"))
        } catch (e: Exception) {
            Log.w(TAG, "Motor disable threw: ${e.message}")
        }
        wheelsEnabled = false
        headEnabled = false
    }

    /** Head motors only, for tracking while the wheels stay disarmed. */
    fun enableHead() {
        BuddySDK.USB.enableYesMove(true, callback("enableYesMove") { headEnabled = true })
        BuddySDK.USB.enableNoMove(true, callback("enableNoMove") { headEnabled = true })
    }

    /** Disables the wheels but leaves the head enabled (tracking while disarmed). */
    fun disableWheelsOnly() {
        wantWheels = false
        wheelGeneration++
        if (lastLinear != 0f || lastAngular != 0f) stopWheels()
        lastLinear = 0f
        lastAngular = 0f
        try {
            BuddySDK.USB.enableWheels(false, callback("disableWheels"))
        } catch (e: Exception) {
            Log.w(TAG, "Wheel disable threw: ${e.message}")
        }
        wheelsEnabled = false
    }

    /**
     * @param linear  forward speed in m/s (negative = backward)
     * @param angular turn rate in deg/s (positive = counter-clockwise)
     */
    fun drive(linear: Float, angular: Float) {
        if (!wheelsEnabled) return
        val lin = quantize(linear, LINEAR_STEP)
        val ang = quantize(angular, ANGULAR_STEP)
        if (lin == lastLinear && ang == lastAngular) return

        if (lin == 0f && ang == 0f) stopWheels()
        else setSpeed(lin, ang, callback("setBuddySpeed"))
        lastLinear = lin
        lastAngular = ang
    }

    /**
     * @param yaw   head "no" speed in deg/s (positive = look right)
     * @param pitch head "yes" speed in deg/s (positive = look up)
     */
    fun moveHead(yaw: Float, pitch: Float) {
        if (!headEnabled) return
        val y = quantize(yaw, HEAD_STEP)
        val p = quantize(pitch, HEAD_STEP)

        if (y != lastYawSpeed) {
            if (y == 0f) BuddySDK.USB.buddyStopNoMove(callback("buddyStopNoMove"))
            else BuddySDK.USB.buddySayNoStraight(y, callback("buddySayNoStraight"))
            lastYawSpeed = y
        }
        if (p != lastPitchSpeed) {
            if (p == 0f) BuddySDK.USB.buddyStopYesMove(callback("buddyStopYesMove"))
            else BuddySDK.USB.buddySayYesStraight(p, callback("buddySayYesStraight"))
            lastPitchSpeed = p
        }
    }

    /** Returns the head to straight ahead (absolute angles 0°, 0°). */
    fun centerHead() {
        if (!headEnabled) return
        BuddySDK.USB.buddySayNo(HEAD_CENTER_SPEED, 0f, callback("centerNo"))
        BuddySDK.USB.buddySayYes(HEAD_CENTER_SPEED, 0f, callback("centerYes"))
        lastYawSpeed = 0f
        lastPitchSpeed = 0f
    }

    fun stopAll() {
        if (lastLinear != 0f || lastAngular != 0f) stopWheels()
        lastLinear = 0f
        lastAngular = 0f
        if (lastYawSpeed != 0f) BuddySDK.USB.buddyStopNoMove(callback("buddyStopNoMove"))
        if (lastPitchSpeed != 0f) BuddySDK.USB.buddyStopYesMove(callback("buddyStopYesMove"))
        lastYawSpeed = 0f
        lastPitchSpeed = 0f
    }

    fun emergencyStop() {
        BuddySDK.USB.emergencyStopMotors(callback("emergencyStopMotors"))
        lastLinear = 0f
        lastAngular = 0f
        lastYawSpeed = 0f
        lastPitchSpeed = 0f
    }

    private fun setSpeed(linear: Float, angularDeg: Float, cb: IUsbCommadRsp) =
        BuddySDK.USB.setBuddySpeed(linear, Math.toRadians(angularDeg.toDouble()).toFloat(), ACCELERATION, cb)

    /** Zero-speed command; falls back to the emergency stop if BuddyCore rejects it. */
    private fun stopWheels() {
        setSpeed(0f, 0f, object : IUsbCommadRsp.Stub() {
            override fun onSuccess(result: String?) {}
            override fun onFailed(error: String?) {
                Log.e(TAG, "setBuddySpeed(0, 0) failed: $error — using emergency stop")
                BuddySDK.USB.emergencyStopMotors(callback("emergencyStopMotors"))
            }
        })
    }

    private fun callback(name: String, onOk: () -> Unit = {}) = object : IUsbCommadRsp.Stub() {
        override fun onSuccess(result: String?) {
            Log.d(TAG, "$name -> $result")
            onOk()
        }

        override fun onFailed(error: String?) {
            Log.e(TAG, "$name failed: $error")
            onStatus(if (name == "enableWheels" && error == "NOK") WHEELS_REFUSED else "$name failed: $error")
        }
    }

    private fun quantize(value: Float, step: Float) = (value / step).roundToInt() * step

    companion object {
        private const val TAG = "BuddyXbox"
        private const val LINEAR_STEP = 0.02f   // m/s
        private const val ANGULAR_STEP = 5f     // deg/s
        private const val HEAD_STEP = 5f        // deg/s
        private const val HEAD_CENTER_SPEED = 40f
        private const val WHEEL_ENABLE_ATTEMPTS = 6
        private const val WHEEL_RETRY_MS = 700L
        const val WHEELS_REFUSED = "Wheels refused by Buddy's motor board (NOK). Check: on the charger? lifted or " +
            "cliff alarm? wheel fault? See the 'motors' line."
        private val ACCELERATION = ModuleUSB.BuddyAccelerations.NORMAL
    }
}
