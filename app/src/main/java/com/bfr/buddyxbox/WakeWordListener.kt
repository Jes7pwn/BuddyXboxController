package com.bfr.buddyxbox

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.bfr.buddy.speech.shared.ISTTCallback
import com.bfr.buddy.speech.shared.ISTTTaskLifecycleCallback
import com.bfr.buddy.speech.shared.STTResultsData
import com.bfr.buddysdk.services.speech.STTTask

/**
 * Background speech recognition that waits for a wake phrase ("Hey Knowi", "Hello", …).
 *
 * The owner calls [update] every control tick with whether listening is currently allowed (feature on,
 * chat idle, Knowi not speaking, …). It shares the microphone with [ChatAssistant], so it stops itself
 * before reporting a wake-up. Errors restart it with a growing back-off so a dead network can't spin.
 */
class WakeWordListener(
    private val settings: AppSettings,
    private val onWake: (remainder: String) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    @Volatile var running = false
        private set
    var lastHeard = ""
        private set

    private val main = Handler(Looper.getMainLooper())
    private var task: STTTask? = null
    private var generation = 0
    private var retryAtMs = 0L
    private var backoffMs = MIN_BACKOFF_MS
    private var lastCheckMs = 0L

    /** Starts or stops to match [allowed]. Main thread. */
    fun update(allowed: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (allowed && running && now - lastCheckMs >= CHECK_MS) {
            lastCheckMs = now
            // Some engines end a "continuous" session on their own; restart when that happens.
            val alive = try { task?.isRunning ?: false } catch (e: Exception) { false }
            if (!alive) { stop(); retryAtMs = now + RESTART_MS }
        }
        if (allowed && !running && now >= retryAtMs) start()
        else if (!allowed && running) stop()
    }

    /** Lets the next [update] start immediately (after a manual "restart speech input"). */
    fun resetBackoff() {
        retryAtMs = 0L
        backoffMs = MIN_BACKOFF_MS
    }

    fun stop() {
        if (!running) return
        running = false
        generation++
        try { task?.stop() } catch (e: Exception) {}
        task = null
    }

    fun describe(): String = when {
        !settings[Settings.WAKE_ENABLED] -> "wake: off"
        running -> "wake: listening" + if (lastHeard.isNotEmpty()) " (\"${lastHeard.take(30)}\")" else ""
        else -> "wake: paused"
    }

    private fun start() {
        val gen = ++generation
        running = true
        try {
            val t = ChatAssistant.createSttTask(settings)
            task = t
            t.subscribeToLifecycle(object : ISTTTaskLifecycleCallback.Stub() {
                override fun onInitializationStarted() {}
                override fun onStopped() {
                    main.post {
                        if (gen == generation && running) {
                            running = false
                            task = null
                            retryAtMs = SystemClock.uptimeMillis() + RESTART_MS
                        }
                    }
                }
            })
            t.initialize()
            lastCheckMs = SystemClock.uptimeMillis()
            t.start(true, object : ISTTCallback.Stub() {
                override fun onSuccess(results: STTResultsData?) {
                    val utterances = results?.results?.mapNotNull { it.utterance?.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                    main.post { if (gen == generation) onUtterances(utterances) }
                }

                override fun onError(error: String?) {
                    main.post { if (gen == generation) failed("wake listener error: $error") }
                }
            })
            Log.i(TAG, "Wake listener started")
        } catch (e: Exception) {
            failed("wake listener unavailable: ${e.message}")
        }
    }

    private fun onUtterances(utterances: List<String>) {
        if (utterances.isEmpty()) return
        backoffMs = MIN_BACKOFF_MS
        lastHeard = utterances.first()
        val phrases = phrases(settings)
        for (u in utterances) {
            val remainder = matchWake(u, phrases) ?: continue
            Log.i(TAG, "Wake phrase in \"$u\" → remainder \"$remainder\"")
            stop()
            onWake(remainder)
            return
        }
    }

    private fun failed(message: String) {
        Log.w(TAG, message)
        stop()
        retryAtMs = SystemClock.uptimeMillis() + backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        if (backoffMs >= MAX_BACKOFF_MS) onStatus(message)
    }

    companion object {
        private const val TAG = "BuddyXbox"
        private const val MIN_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 60_000L
        private const val CHECK_MS = 3_000L
        private const val RESTART_MS = 500L

        fun phrases(settings: AppSettings): List<String> =
            settings.text(Settings.WAKE_PHRASES).split(',', '\n').map { normalize(it) }.filter { it.isNotEmpty() }

        fun normalize(text: String): String =
            text.lowercase().replace(Regex("[^\\p{L}\\p{N}' ]"), " ").replace(Regex("\\s+"), " ").trim()

        /**
         * If [utterance] contains one of [phrases] as whole words, returns what was said after it
         * (possibly empty); otherwise null. Longer phrases win, so "hello knowi" beats "hello".
         */
        fun matchWake(utterance: String, phrases: List<String>): String? {
            val u = " ${normalize(utterance)} "
            for (p in phrases.sortedByDescending { it.length }) {
                val idx = u.indexOf(" $p ")
                if (idx >= 0) return u.substring(idx + p.length + 2).trim()
            }
            return null
        }
    }
}
