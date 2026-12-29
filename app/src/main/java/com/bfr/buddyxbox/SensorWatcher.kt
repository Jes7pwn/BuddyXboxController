package com.bfr.buddyxbox

import android.util.Log
import com.bfr.buddy.usb.shared.IUsbCommadRsp
import com.bfr.buddysdk.BuddySDK
import com.bfr.buddysdk.sensors.TofSensor
import com.bfr.buddysdk.sensors.USSensor

/**
 * Polls Buddy's body sensors once per control tick:
 *  - capacitive touch: head top/left/right, torso, shoulders (rising edges → [onTouch])
 *  - infrared time-of-flight: front left/middle/right and back
 *  - ultrasonic: front left/right
 *  - cliff (floor) sensors
 *
 * The SDK keeps the latest values cached (pushed by BuddyCore over USB once the sensor module is
 * enabled), so reading them on the main thread is cheap.
 */
class SensorWatcher(private val onStatus: (String) -> Unit) {

    enum class TouchZone { HEAD_TOP, HEAD_LEFT, HEAD_RIGHT, TORSO, LEFT_SHOULDER, RIGHT_SHOULDER }

    /** Nearest valid readings in mm, or null when no sensor reports anything. */
    data class Proximity(val front: Int?, val back: Int?, val cliff: Boolean, val detail: String)

    @Volatile var enabled = false
        private set

    private val wasTouched = BooleanArray(TouchZone.values().size)

    fun enable() {
        BuddySDK.USB.enableSensorModule(true, object : IUsbCommadRsp.Stub() {
            override fun onSuccess(result: String?) {
                enabled = true
                Log.i(TAG, "Sensor module enabled")
            }
            override fun onFailed(error: String?) {
                Log.e(TAG, "enableSensorModule failed: $error")
                onStatus("Sensors failed: $error")
            }
        })
    }

    /** Calls [onTouch] once per new touch (rising edge). */
    fun pollTouch(onTouch: (TouchZone) -> Unit) {
        if (!enabled) return
        val s = BuddySDK.Sensors
        val now = try {
            booleanArrayOf(
                s.HeadTouchSensors().Top().isTouched,
                s.HeadTouchSensors().Left().isTouched,
                s.HeadTouchSensors().Right().isTouched,
                s.BodyTouchSensors().Torso().isTouched,
                s.BodyTouchSensors().LeftShoulder().isTouched,
                s.BodyTouchSensors().RightShoulder().isTouched,
            )
        } catch (e: Exception) {
            return
        }
        for (i in now.indices) {
            if (now[i] && !wasTouched[i]) onTouch(TouchZone.values()[i])
            wasTouched[i] = now[i]
        }
    }

    fun readProximity(useUltrasonic: Boolean): Proximity {
        if (!enabled) return Proximity(null, null, false, "sensors: off")
        return try {
            val tof = BuddySDK.Sensors.TofSensors()
            val fl = tof(tof.FrontLeft())
            val fm = tof(tof.FrontMiddle())
            val fr = tof(tof.FrontRight())
            val back = tof(tof.Back())
            val us = BuddySDK.Sensors.USSensors()
            val usl = if (useUltrasonic) us(us.LeftUS()) else null
            val usr = if (useUltrasonic) us(us.RightUS()) else null
            val cliffs = BuddySDK.Sensors.CliffSensors()
            val cliff = listOf(cliffs.Cliff1(), cliffs.Cliff2(), cliffs.Cliff3(), cliffs.Cliff4(),
                cliffs.Cliff5(), cliffs.Cliff6(), cliffs.Cliff7()).any { !it.error && it.alarm }

            val front = listOfNotNull(fl, fm, fr, usl, usr).minOrNull()
            val detail = "ToF L${fmt(fl)} M${fmt(fm)} R${fmt(fr)} B${fmt(back)}" +
                (if (useUltrasonic) "  US L${fmt(usl)} R${fmt(usr)}" else "") +
                (if (cliff) "  CLIFF" else "") +
                // IMU acceleration is never 0 when data is flowing (gravity), so it shows link health.
                "  accZ ${BuddySDK.Sensors.BodyIMU().accZ}"
            Proximity(front, back, cliff, detail)
        } catch (e: Exception) {
            Proximity(null, null, false, "sensors: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Battery, charging, wheel status and per-sensor cliff alarms. Buddy's motor board refuses to enable the
     * wheels in some of these states (e.g. on the charger or with floor sensors seeing a drop).
     */
    fun describeMotorSafety(): String = try {
        val battery = BuddySDK.Sensors.Battery()
        val c = BuddySDK.Sensors.CliffSensors()
        val cliffs = listOf(c.Cliff1(), c.Cliff2(), c.Cliff3(), c.Cliff4(), c.Cliff5(), c.Cliff6(), c.Cliff7())
        val cliffBits = cliffs.joinToString("") { if (it.error) "E" else if (it.alarm) "1" else "0" }
        val a = BuddySDK.Actuators
        "batt ${battery.batteryLevel}%${if (battery.isCharging) " CHARGING" else ""}  " +
            "wheels L:${a.leftWheelStatus ?: "?"} R:${a.rightWheelStatus ?: "?"}  cliff[1-7] $cliffBits " +
            "(mm ${cliffs.joinToString(",") { it.distance.toString() }})"
    } catch (e: Exception) {
        "motors: ${e.javaClass.simpleName}"
    }

    private fun tof(sensor: TofSensor): Int? =
        if (sensor.error) null else validMm(sensor.distance)

    private fun us(sensor: USSensor): Int? =
        if (sensor.error) null else validMm(sensor.distance)

    private fun fmt(mm: Int?) = mm?.toString() ?: "-"

    companion object {
        private const val TAG = "BuddyXbox"

        /** Zero / negative readings mean "no echo". */
        fun validMm(value: Int): Int? = if (value > 0) value else null
    }
}
