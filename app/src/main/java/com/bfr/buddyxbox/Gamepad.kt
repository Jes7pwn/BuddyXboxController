package com.bfr.buddyxbox

import android.view.InputDevice
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.sign

/**
 * Latest analog state of the Xbox controller.
 *
 * Android maps a Bluetooth Xbox controller to the standard gamepad layout:
 *   left stick  = AXIS_X / AXIS_Y
 *   right stick = AXIS_Z / AXIS_RZ
 *   triggers    = AXIS_LTRIGGER / AXIS_RTRIGGER (or AXIS_BRAKE / AXIS_GAS)
 *   d-pad       = AXIS_HAT_X / AXIS_HAT_Y
 * Stick Y axes are negative when pushed up.
 */
class GamepadState {
    var leftX = 0f
    var leftY = 0f
    var rightX = 0f
    var rightY = 0f
    var leftTrigger = 0f
    var rightTrigger = 0f
    var hatX = 0f
    var hatY = 0f

    fun update(event: MotionEvent) {
        val device = event.device ?: return
        leftX = centeredAxis(event, device, MotionEvent.AXIS_X)
        leftY = centeredAxis(event, device, MotionEvent.AXIS_Y)
        rightX = centeredAxis(event, device, MotionEvent.AXIS_Z)
        rightY = centeredAxis(event, device, MotionEvent.AXIS_RZ)
        leftTrigger = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
        rightTrigger = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))
        hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
    }

    fun reset() {
        leftX = 0f; leftY = 0f; rightX = 0f; rightY = 0f
        leftTrigger = 0f; rightTrigger = 0f; hatX = 0f; hatY = 0f
    }

    /** True when a stick or trigger is pushed past [threshold] (used to take control back from wander). */
    fun anyStickOrTrigger(threshold: Float): Boolean =
        abs(leftX) > threshold || abs(leftY) > threshold || abs(rightX) > threshold || abs(rightY) > threshold ||
            leftTrigger > threshold || rightTrigger > threshold

    fun describe(): String = "L(%+.2f, %+.2f)  R(%+.2f, %+.2f)\nLT %.2f  RT %.2f  HAT(%+.0f, %+.0f)"
        .format(leftX, leftY, rightX, rightY, leftTrigger, rightTrigger, hatX, hatY)

    /** Reads an axis, zeroing it inside the hardware-reported flat region. */
    private fun centeredAxis(event: MotionEvent, device: InputDevice, axis: Int): Float {
        val range = device.getMotionRange(axis, event.source) ?: return 0f
        val value = event.getAxisValue(axis)
        return if (abs(value) > range.flat) value else 0f
    }

    companion object {
        fun isGamepad(device: InputDevice?): Boolean {
            if (device == null) return false
            val sources = device.sources
            return sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
                sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK
        }
    }
}

/**
 * Applies a dead zone, rescales the remainder back to 0..1, then squares it
 * (keeping the sign) so small stick movements give fine control.
 */
fun shapeAxis(value: Float, deadZone: Float = 0.15f): Float {
    val magnitude = abs(value)
    if (magnitude < deadZone) return 0f
    val scaled = ((magnitude - deadZone) / (1f - deadZone)).coerceAtMost(1f)
    return sign(value) * scaled * scaled
}
