package com.bfr.buddyxbox

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.bfr.buddy.speech.shared.ITTSCallback
import com.bfr.buddy.ui.shared.FacialEvent
import com.bfr.buddy.ui.shared.FacialExpression
import com.bfr.buddysdk.BuddySDK

/**
 * Plays face reactions and speaks, shared by touch, proximity and chat.
 * All methods must be called on the main thread.
 */
class Reactions(private val settings: AppSettings, private val onStatus: (String) -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private val resetFace = Runnable { if (!busy) setFace(FacialExpression.NEUTRAL) }
    private val lastFired = HashMap<String, Long>()

    /** True while a chat exchange owns the face; reactions don't reset it. */
    @Volatile var busy = false

    /**
     * Plays [reaction] and says [phrase] unless [channel] fired less than [cooldownMs] ago.
     * @return true if it fired
     */
    fun react(channel: String, reaction: Reaction, phrase: String, cooldownMs: Int): Boolean {
        if (busy) return false
        if (reaction == Reaction.NONE && phrase.isBlank()) return false
        val now = SystemClock.uptimeMillis()
        val last = lastFired[channel] ?: 0L
        if (now - last < cooldownMs) return false
        lastFired[channel] = now

        Log.i(TAG, "React [$channel]: $reaction \"$phrase\"")
        play(reaction)
        if (phrase.isNotBlank()) say(settings.fill(phrase))
        onStatus("$channel → ${reaction.label}")
        return true
    }

    fun play(reaction: Reaction) {
        val expression = when (reaction) {
            Reaction.HAPPY -> FacialExpression.HAPPY
            Reaction.LOVE -> FacialExpression.LOVE
            Reaction.SURPRISED -> FacialExpression.SURPRISED
            Reaction.ANGRY -> FacialExpression.ANGRY
            Reaction.GRUMPY -> FacialExpression.GRUMPY
            Reaction.SAD -> FacialExpression.SAD
            Reaction.SCARED -> FacialExpression.SCARED
            Reaction.TIRED -> FacialExpression.TIRED
            Reaction.THINKING -> FacialExpression.THINKING
            else -> null
        }
        val event = when (reaction) {
            Reaction.SMILE -> FacialEvent.SMILE
            Reaction.BLINK -> FacialEvent.BLINK_EYES
            Reaction.WINK_LEFT -> FacialEvent.BLINK_LEFT_EYE
            Reaction.WINK_RIGHT -> FacialEvent.BLINK_RIGHT_EYE
            Reaction.WHAT -> FacialEvent.WHAT
            Reaction.TEASE -> FacialEvent.TEASE
            Reaction.YAWN -> FacialEvent.YAWN
            else -> null
        }
        try {
            if (expression != null) {
                setFace(expression)
                main.removeCallbacks(resetFace)
                main.postDelayed(resetFace, settings[Settings.REACTION_MS].toLong())
            }
            if (event != null) BuddySDK.UI.playFacialEvent(event)
        } catch (e: Exception) {
            Log.w(TAG, "Face reaction failed: ${e.message}")
        }
    }

    fun setFace(expression: FacialExpression) {
        try { BuddySDK.UI.setFacialExpression(expression) } catch (e: Exception) { Log.w(TAG, "setFacialExpression: ${e.message}") }
    }

    /** Speaks [text]; [onDone] runs on the main thread when speech ends or fails. */
    /** uptimeMillis when speech last ended; the wake listener waits a moment after it. */
    @Volatile var lastSpeechEndMs = 0L
        private set

    fun isSpeaking(): Boolean = try { BuddySDK.Speech.isSpeaking() } catch (e: Exception) { false }

    fun say(text: String, onDone: (() -> Unit)? = null) {
        val done = {
            lastSpeechEndMs = SystemClock.uptimeMillis()
            onDone?.invoke()
            Unit
        }
        sayRaw(text) { done() }
    }

    private fun sayRaw(text: String, onDone: (() -> Unit)?) {
        if (!BuddySDK.Speech.isReadyToSpeak()) {
            onStatus("TTS not ready")
            onDone?.let { main.post(it) }
            return
        }
        BuddySDK.Speech.startSpeaking(text, object : ITTSCallback.Stub() {
            override fun onSuccess(message: String?) { onDone?.let { main.post(it) } }
            override fun onPause() {}
            override fun onResume() {}
            override fun onError(error: String?) {
                onStatus("TTS error: $error")
                onDone?.let { main.post(it) }
            }
        })
    }

    fun stopSpeaking() {
        try { if (BuddySDK.Speech.isSpeaking()) BuddySDK.Speech.stopSpeaking() } catch (e: Exception) {}
    }

    fun cancel() {
        main.removeCallbacks(resetFace)
    }

    companion object {
        private const val TAG = "BuddyXbox"
    }
}
