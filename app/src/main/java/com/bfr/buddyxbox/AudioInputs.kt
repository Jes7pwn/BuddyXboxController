package com.bfr.buddyxbox

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler

/**
 * Which microphone Knowi is listening with.
 *
 * On Buddy, BuddyOS's speech service owns the microphone and records from whatever input Android routes to it.
 * Buddy's body mic array is itself a USB audio device ("STM32 AUDIO Streaming"). Android 9 keeps only one USB
 * audio device active, so plugging in an external USB mic or interface (e.g. a Shure MVX2U) makes Android switch
 * speech recognition, wake word included, to that mic and drop the body array until it's unplugged. Verified on
 * Knowi: the speech service's capture moved to AUDIO_DEVICE_IN_USB_HEADSET (Shure MVX2U).
 */
object AudioInputs {

    data class Mic(val name: String, val type: Int, val kind: Kind)
    enum class Kind { EXTERNAL, BODY_ARRAY, BUILT_IN, OTHER }

    private val USB_TYPES = setOf(AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET)

    fun inputs(context: Context): List<Mic> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).map { d ->
            val name = cleanName(d.productName?.toString())
            Mic(name.ifEmpty { typeName(d.type) }, d.type, classify(d.type, name))
        }
    }

    /** The mic speech recognition is using: an external USB mic if present, else the body array. */
    fun active(context: Context): Mic? {
        val all = inputs(context)
        return all.firstOrNull { it.kind == Kind.EXTERNAL }
            ?: all.firstOrNull { it.kind == Kind.BODY_ARRAY }
            ?: all.firstOrNull { it.kind == Kind.BUILT_IN }
    }

    fun describeActive(context: Context): String = when (val m = active(context)) {
        null -> "mic: none found"
        else -> when (m.kind) {
            Kind.EXTERNAL -> "mic: ${m.name} (external)"
            Kind.BODY_ARRAY -> "mic: body array"
            else -> "mic: ${m.name}"
        }
    }

    /** "USB-Audio - Shure MVX2U" -> "Shure MVX2U". */
    fun cleanName(raw: String?): String = raw.orEmpty().trim().removePrefix("USB-Audio - ").trim()

    fun classify(type: Int, name: String): Kind = when {
        type in USB_TYPES && name.contains("STM32", ignoreCase = true) -> Kind.BODY_ARRAY
        type in USB_TYPES || type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> Kind.EXTERNAL
        type == AudioDeviceInfo.TYPE_BUILTIN_MIC -> Kind.BUILT_IN
        else -> Kind.OTHER
    }

    private fun typeName(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "built-in mic"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB mic"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "headset mic"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth mic"
        else -> "input $type"
    }

    /**
     * Calls [onChange] with (mic, plugged) when an external or body-array microphone appears or disappears.
     * Returns the callback so it can be unregistered.
     */
    fun watch(context: Context, handler: Handler, onChange: (Mic, Boolean) -> Unit): AudioDeviceCallback {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val cb = object : AudioDeviceCallback() {
            private var initial = true
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
                // The first callback lists devices that were already present; don't announce those.
                if (initial) { initial = false; return }
                report(added, true)
            }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = report(removed, false)
            private fun report(devices: Array<out AudioDeviceInfo>, plugged: Boolean) {
                devices.filter { it.isSource }
                    .map { Mic(cleanName(it.productName?.toString()), it.type, classify(it.type, it.productName?.toString().orEmpty())) }
                    .filter { it.kind == Kind.EXTERNAL || it.kind == Kind.BODY_ARRAY }
                    .distinctBy { it.name }
                    .forEach { onChange(it, plugged) }
            }
        }
        am.registerAudioDeviceCallback(cb, handler)
        return cb
    }

    fun unwatch(context: Context, cb: AudioDeviceCallback) {
        (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).unregisterAudioDeviceCallback(cb)
    }
}
