package com.bfr.buddyxbox

import android.util.Log
import com.bfr.buddy.usb.shared.IUsbAidlInterface
import com.bfr.buddy.usb.shared.IUsbCommadRsp
import com.bfr.buddysdk.BuddySDK

/**
 * Read-only motor-board diagnostics that BuddySDK doesn't expose: the raw motor controller status bytes and
 * each board's firmware version. They go through the SDK's own binder to BuddyOS's USB service
 * (com.bfr.buddy.usb), using calls from its public AIDL interface (getMotorBoardStatus, getFirmwareVersion).
 *
 * Found by decompiling the USB service (v1.7.1): enableWheels forwards ENABLE_WHEEL (cmd 208) straight to the
 * MOTORS_CONTROLLER board, and any non-zero reply becomes "NOK", so the reason for a refusal is only visible
 * in the controller's own status.
 */
object MotorDiagnostics {
    private const val TAG = "BuddyXbox"

    /** Board addresses from the USB protocol. */
    private val BOARDS = linkedMapOf(
        48 to "mother", 49 to "headSensor", 50 to "bodySensor", 51 to "motors", 52 to "audio",
    )

    private fun usbInterface(): IUsbAidlInterface? = try {
        val field = BuddySDK.USB.javaClass.getDeclaredField("mInterface")
        field.isAccessible = true
        field.get(BuddySDK.USB) as? IUsbAidlInterface
    } catch (e: Exception) {
        Log.w(TAG, "diag: can't reach the USB service interface: ${e.message}")
        null
    }

    /** Logs motor status and firmware versions; [onLine] gets each result too (any thread). */
    fun run(onLine: (String) -> Unit = {}) {
        val usb = usbInterface() ?: return onLine("diag: USB interface unavailable")
        fun cb(label: String) = object : IUsbCommadRsp.Stub() {
            override fun onSuccess(result: String?) { report("diag $label: $result", onLine) }
            override fun onFailed(error: String?) { report("diag $label FAILED: $error", onLine) }
        }
        try { usb.getMotorBoardStatus(cb("motor status")) } catch (e: Exception) { report("diag motor status threw: ${e.message}", onLine) }
        // Audio board: active mic channels MIC1-4, mic gain ("Volume"), sample rate, enabled algorithms.
        try { usb.getGeneralDomain(cb("audio board")) } catch (e: Exception) { report("diag audio board threw: ${e.message}", onLine) }
        try { usb.getMotorBoardSoftVersion(cb("motor soft version")) } catch (e: Exception) { report("diag motor version threw: ${e.message}", onLine) }
        for ((address, name) in BOARDS) {
            try { BuddySDK.USB.getFirmwareVersion(address, cb("fw $name")) } catch (e: Exception) { report("diag fw $name threw: ${e.message}", onLine) }
        }
    }

    private fun report(line: String, onLine: (String) -> Unit) {
        Log.i(TAG, line)
        onLine(line)
    }
}
