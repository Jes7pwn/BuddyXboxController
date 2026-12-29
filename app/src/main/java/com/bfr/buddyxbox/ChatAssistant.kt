package com.bfr.buddyxbox

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.bfr.buddy.speech.shared.ISTTCallback
import com.bfr.buddy.speech.shared.ISTTTaskLifecycleCallback
import com.bfr.buddy.speech.shared.STTResultsData
import com.bfr.buddy.ui.shared.FacialExpression
import com.bfr.buddysdk.BuddySDK
import com.bfr.buddysdk.services.speech.STTTask
import org.json.JSONArray
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Listen → ask the LLM (with the SD-card knowledge folder) → speak → (conversation mode) listen again.
 * Started by a mouth tap, a wake phrase, wander mode, or a typed question. Call everything on the main thread.
 *
 * Listening modes:
 *  - continuous: the recognizer runs in continuous mode and every recognized phrase is appended; the turn ends
 *    after [Settings.LISTEN_END_SILENCE_MS] without a new phrase. If the engine stops on its own mid-turn it is
 *    restarted, so long sentences with pauses aren't cut off.
 *  - single: one phrase; the engine decides when it ends (the old behaviour, which cuts off at the first pause).
 */
class ChatAssistant(
    private val settings: AppSettings,
    private val reactions: Reactions,
    private val knowledge: KnowledgeBase,
    private val onStatus: (String) -> Unit,
) {
    enum class State { IDLE, LISTENING, THINKING, SPEAKING }
    enum class Caption { LISTENING, HEARD, ANSWER, CLEAR }

    var state = State.IDLE
        private set

    /** uptimeMillis when the last exchange ended; used to hold off the wake listener. */
    var lastFinishedMs = 0L
        private set
    var lastHeard = ""
        private set
    var lastError = ""
        private set

    /** Live captions for the screen. */
    var onCaption: ((Caption, String) -> Unit)? = null

    val isIdle get() = state == State.IDLE

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val history = ArrayDeque<Pair<String, String>>()
    private var sttTask: STTTask? = null
    private var session = 0   // bumps on cancel so late callbacks are ignored

    // Current listening turn
    private val segments = ArrayList<String>()
    private var listenStartMs = 0L
    private var lastSegmentMs = 0L
    private var followUp = false
    private var turns = 0
    private var engineRestarts = 0

    private val endCheck = object : Runnable {
        override fun run() {
            if (state != State.LISTENING) return
            checkTurnEnd()
            if (state == State.LISTENING) main.postDelayed(this, 200)
        }
    }

    /** Mouth tap: start a conversation, or cancel the current one. */
    fun onMouthTapped() {
        if (state != State.IDLE) cancel("Cancelled") else startListening(sayPrompt = true)
    }

    /** Says the listening prompt (optionally), then listens. Starts a new conversation. */
    fun startListening(sayPrompt: Boolean) {
        if (state != State.IDLE) return
        session++
        turns = 0
        reactions.busy = true
        reactions.stopSpeaking()
        val prompt = settings.text(Settings.LISTEN_PROMPT)
        if (sayPrompt && prompt.isNotBlank()) {
            val s = session
            state = State.SPEAKING
            reactions.say(prompt) { if (s == session) listen(followUp = false) }
        } else {
            listen(followUp = false)
        }
    }

    /** Asks [question] directly (wake phrase with a question, or typed). Conversation mode continues after. */
    fun ask(question: String) {
        if (state != State.IDLE) cancel("Interrupted")
        session++
        turns = 0
        reactions.busy = true
        reactions.stopSpeaking()
        onHeard(question)
    }

    fun cancel(reason: String = "Cancelled") {
        if (state == State.IDLE) return
        session++
        reactions.stopSpeaking()
        finish(reason)
    }

    fun shutdown() {
        cancel("Stopped")
        worker.shutdownNow()
    }

    fun clearHistory() = history.clear()

    // ── Listening ───────────────────────────────────────────────────────────

    private fun listen(followUp: Boolean) {
        this.followUp = followUp
        state = State.LISTENING
        segments.clear()
        engineRestarts = 0
        listenStartMs = SystemClock.uptimeMillis()
        lastSegmentMs = 0L
        onStatus(if (followUp) "Listening for a follow-up…" else "Listening…")
        onCaption?.invoke(Caption.LISTENING, "")
        reactions.setFace(FacialExpression.LISTENING)
        try { BuddySDK.UI.startListenAnimation() } catch (e: Exception) {}
        startEngine()
        main.removeCallbacks(endCheck)
        main.postDelayed(endCheck, 200)
    }

    private fun startEngine() {
        val s = session
        val continuous = settings[Settings.LISTEN_MODE] == "continuous"
        try {
            val task = createSttTask(settings)
            sttTask = task
            if (continuous) task.subscribeToLifecycle(object : ISTTTaskLifecycleCallback.Stub() {
                override fun onInitializationStarted() {}
                override fun onStopped() { main.post { if (s == session) onEngineStopped(task) } }
            })
            task.initialize()
            task.start(continuous, object : ISTTCallback.Stub() {
                override fun onSuccess(results: STTResultsData?) {
                    val heard = bestUtterance(results)
                    main.post { if (s == session && state == State.LISTENING) onPhrase(heard, continuous) }
                }

                override fun onError(error: String?) {
                    main.post { if (s == session && state == State.LISTENING) onEngineError(error ?: "unknown") }
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "STT start failed", e)
            lastError = e.message ?: e.javaClass.simpleName
            finish("Speech recognition unavailable: $lastError")
        }
    }

    private fun onPhrase(text: String, continuous: Boolean) {
        if (text.isBlank()) return
        mergeSegment(segments, text)
        lastSegmentMs = SystemClock.uptimeMillis()
        onCaption?.invoke(Caption.LISTENING, segments.joinToString(" "))
        if (!continuous) completeTurn()
    }

    /** Continuous engines sometimes end after a phrase; restart to keep the turn open. */
    private fun onEngineStopped(task: STTTask) {
        if (state != State.LISTENING || task !== sttTask) return
        if (engineRestarts >= MAX_ENGINE_RESTARTS) return
        engineRestarts++
        Log.d(TAG, "STT engine stopped mid-turn; restarting ($engineRestarts)")
        try { task.stop() } catch (e: Exception) {}
        startEngine()
    }

    private fun onEngineError(error: String) {
        lastError = error
        Log.w(TAG, "STT error: $error")
        when {
            segments.isNotEmpty() -> completeTurn()
            followUp -> finish("Conversation ended")
            else -> finish("Listening failed: $error")
        }
    }

    private fun checkTurnEnd() {
        val now = SystemClock.uptimeMillis()
        val elapsed = now - listenStartMs
        when {
            segments.isNotEmpty() && now - lastSegmentMs >= settings[Settings.LISTEN_END_SILENCE_MS] -> completeTurn()
            segments.isEmpty() && elapsed >= settings[Settings.LISTEN_START_TIMEOUT_S] * 1000L ->
                if (followUp) finish("Conversation ended") else finish("Didn't hear anything")
            elapsed >= settings[Settings.LISTEN_MAX_S] * 1000L -> completeTurn()
        }
    }

    private fun completeTurn() {
        val text = segments.joinToString(" ").trim()
        if (text.isEmpty()) { finish("Didn't catch that"); return }
        onHeard(text)
    }

    // ── Asking ──────────────────────────────────────────────────────────────

    private fun onHeard(question: String) {
        main.removeCallbacks(endCheck)
        stopListening()
        if (question.isBlank()) { finish("Didn't catch that"); return }
        lastHeard = question
        onCaption?.invoke(Caption.HEARD, question)

        if (isEndPhrase(question, endPhrases())) {
            val bye = settings.text(Settings.CONVO_BYE)
            state = State.SPEAKING
            reactions.setFace(FacialExpression.HAPPY)
            if (bye.isNotBlank()) reactions.say(bye) { finish("Conversation ended") } else finish("Conversation ended")
            return
        }

        state = State.THINKING
        onStatus("Q: $question")
        reactions.setFace(FacialExpression.THINKING)
        val s = session
        val past = history.toList()
        val useKnowledge = settings[Settings.KNOW_ENABLED]
        val autoContext = useKnowledge && settings[Settings.KNOW_AUTO_CONTEXT]
        val useTools = useKnowledge && settings[Settings.KNOW_TOOLS]
        val topK = settings[Settings.KNOW_TOP_K]
        worker.execute {
            val result = runCatching {
                val config = LlmConfig.from(settings)
                val context = if (autoContext) contextFor(question, topK) else null
                val tools = if (useTools && knowledge.root.isDirectory) toolsAdapter() else null
                Log.i(TAG, "Asking ${config.providerLabel} (${config.model}) ctx=${context != null} tools=${tools != null}: $question")
                LlmClient.complete(config, past, question, context, tools) { name ->
                    main.post { if (s == session) onStatus("Looking in my files… ($name)") }
                }
            }
            main.post { if (s == session) onAnswer(question, result) }
        }
    }

    private fun contextFor(question: String, k: Int): String? {
        val hits = try { knowledge.search(question, k) } catch (e: Exception) { emptyList() }
        if (hits.isEmpty()) return null
        return "Notes from your knowledge folder that may help. Use them if relevant; don't mention file names " +
            "unless asked.\n\n" + hits.joinToString("\n\n") { "[${it.file}]\n${it.text}" }
    }

    private fun toolsAdapter() = object : LlmClient.Tools {
        override fun definitions(): JSONArray = knowledge.tools()
        override fun run(name: String, argsJson: String): String {
            Log.i(TAG, "Tool $name $argsJson")
            return knowledge.runTool(name, argsJson)
        }
    }

    private fun onAnswer(question: String, result: Result<String>) {
        val answer = result.getOrElse { e ->
            Log.e(TAG, "LLM request failed", e)
            lastError = e.message ?: e.javaClass.simpleName
            onStatus("AI error: ${e.message}")
            val sorry = settings.text(Settings.NO_ANSWER_PHRASE)
            state = State.SPEAKING
            reactions.setFace(FacialExpression.SAD)
            if (sorry.isNotBlank()) reactions.say(sorry) { finish(null) } else finish(null)
            return
        }

        val keep = settings[Settings.MEMORY_TURNS]
        if (keep > 0) {
            history.addLast(question to answer)
            while (history.size > keep) history.removeFirst()
        }
        state = State.SPEAKING
        onStatus("A: ${answer.take(120)}")
        if (settings[Settings.SHOW_ANSWER_TEXT]) onCaption?.invoke(Caption.ANSWER, answer)
        reactions.setFace(FacialExpression.HAPPY)
        val s = session
        reactions.say(answer) { if (s == session) afterAnswer() }
    }

    /** Conversation mode: listen again for a follow-up instead of ending. */
    private fun afterAnswer() {
        turns++
        if (settings[Settings.CONVO_MODE] && turns < settings[Settings.CONVO_MAX_TURNS]) {
            main.postDelayed({ if (state == State.SPEAKING) listen(followUp = true) }, FOLLOW_UP_DELAY_MS)
        } else {
            finish(null)
        }
    }

    private fun finish(message: String?) {
        main.removeCallbacks(endCheck)
        stopListening()
        state = State.IDLE
        lastFinishedMs = SystemClock.uptimeMillis()
        reactions.busy = false
        reactions.setFace(FacialExpression.NEUTRAL)
        onCaption?.invoke(Caption.CLEAR, "")
        if (message != null) onStatus(message)
    }

    private fun stopListening() {
        try { BuddySDK.UI.stopListenAnimation() } catch (e: Exception) {}
        val task = sttTask
        sttTask = null
        try { task?.stop() } catch (e: Exception) {}
    }

    private fun endPhrases(): List<String> =
        settings.text(Settings.CONVO_END_PHRASES).split(',', '\n').map { WakeWordListener.normalize(it) }.filter { it.isNotEmpty() }

    companion object {
        private const val TAG = "BuddyXbox"
        private const val MAX_ENGINE_RESTARTS = 20
        private const val FOLLOW_UP_DELAY_MS = 400L

        fun createSttTask(settings: AppSettings): STTTask {
            val locale = Locale.forLanguageTag(settings[Settings.LANGUAGE])
            return when (settings[Settings.STT_ENGINE]) {
                "cerence" -> BuddySDK.Speech.createCerenceFreeSpeechTask(locale)
                else -> BuddySDK.Speech.createGoogleSTTTask(locale)
            }
        }

        fun bestUtterance(results: STTResultsData?): String =
            results?.results?.map { it.utterance?.trim().orEmpty() }?.firstOrNull { it.isNotEmpty() }.orEmpty()

        /**
         * Adds a recognized phrase. Some engines resend a growing hypothesis ("what is", "what is the time"),
         * so a phrase that extends (or is contained in) the previous one replaces it instead of repeating.
         */
        fun mergeSegment(segments: MutableList<String>, phrase: String) {
            val p = phrase.trim()
            if (p.isEmpty()) return
            val last = segments.lastOrNull()
            when {
                last == null -> segments.add(p)
                p.startsWith(last, ignoreCase = true) -> segments[segments.size - 1] = p
                last.startsWith(p, ignoreCase = true) -> {}
                else -> segments.add(p)
            }
        }

        /** True for short utterances that are (or contain) an end phrase, e.g. "okay goodbye". */
        fun isEndPhrase(utterance: String, phrases: List<String>): Boolean {
            val words = WakeWordListener.normalize(utterance).split(' ').count { it.isNotEmpty() }
            return words <= 5 && WakeWordListener.matchWake(utterance, phrases) != null
        }
    }
}
