package com.bfr.buddyxbox

import android.util.Log
import com.bfr.buddy.usb.shared.IUsbAidlInterface
import com.bfr.buddy.usb.shared.IUsbCommadRsp
import com.bfr.buddysdk.BuddySDK

/**
 * Gain of Buddy's built-in microphone array (the STM32 audio board), via BuddyOS's USB service:
 *  - read:  getGeneralDomain → JSON with "Volume" (the mic gain), active channels, sample rate
 *  - write: changeAudioVolume(gain) ("Changing the mic gain volume" in the service). It re-sends the
 *           board's current config with only the gain field changed.
 * Neither call is in BuddySDK's public API, so they go through the SDK's binder (reflection on
 * ModuleUSB.mInterface). Factory gain on both robots checked: 64. Callbacks arrive on binder threads.
 */
object AudioBoard {
    private const val TAG = "BuddyXbox"
    const val FACTORY_GAIN = 64
    const val MIN_GAIN = 8
    const val MAX_GAIN = 255

    fun usbInterface(): IUsbAidlInterface? = try {
        val field = BuddySDK.USB.javaClass.getDeclaredField("mInterface")
        field.isAccessible = true
        field.get(BuddySDK.USB) as? IUsbAidlInterface
    } catch (e: Exception) {
        Log.w(TAG, "AudioBoard: USB interface unavailable: ${e.message}")
        null
    }

    /** Reads the current gain; [onResult] gets (gain, null) or (null, error). */
    fun readGain(onResult: (Int?, String?) -> Unit) {
        val usb = usbInterface() ?: return onResult(null, "USB service unavailable")
        try {
            usb.getGeneralDomain(object : IUsbCommadRsp.Stub() {
                override fun onSuccess(result: String?) {
                    val gain = parseGain(result)
                    if (gain != null) onResult(gain, null) else onResult(null, "unexpected reply: ${result?.take(80)}")
                }
                override fun onFailed(error: String?) = onResult(null, error ?: "failed")
            })
        } catch (e: Exception) {
            onResult(null, e.message ?: e.javaClass.simpleName)
        }
    }

    /** Sets the gain, then reads it back; [onResult] gets (gain read back, null) or (null, error). */
    fun setGain(gain: Int, onResult: (Int?, String?) -> Unit) {
        val target = gain.coerceIn(MIN_GAIN, MAX_GAIN)
        val usb = usbInterface() ?: return onResult(null, "USB service unavailable")
        Log.i(TAG, "AudioBoard: setting body-mic gain to $target")
        try {
            usb.changeAudioVolume(target, object : IUsbCommadRsp.Stub() {
                override fun onSuccess(result: String?) = readGain(onResult)
                override fun onFailed(error: String?) {
                    Log.w(TAG, "AudioBoard: changeAudioVolume($target) failed: $error")
                    onResult(null, error ?: "failed")
                }
            })
        } catch (e: Exception) {
            onResult(null, e.message ?: e.javaClass.simpleName)
        }
    }

    /** Extracts "Volume" from the getGeneralDomain JSON (regex, so it's unit-testable without org.json). */
    fun parseGain(json: String?): Int? =
        json?.let { Regex("\"Volume\"\\s*:\\s*(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
}
