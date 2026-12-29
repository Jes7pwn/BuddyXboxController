package com.bfr.buddyxbox

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.bfr.buddy.speech.shared.ISTTCallback
import com.bfr.buddy.speech.shared.STTResultsData
import com.bfr.buddysdk.BuddySDK
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Microphone troubleshooting overlay on the main screen:
 *  - live body-mic readings from BuddyCore (ambient level, sound direction, "OK Buddy" trigger score)
 *  - an Android microphone level test (AudioRecord) to see if the audio input works at all / is busy
 *  - a speech-recognition test that shows exactly what was heard
 *  - "Restart speech input" to reset recognizers and the sensor module
 *  - a text box to ask Knowi a question by typing (works even with a broken mic)
 */
class MicPanel(
    private val activity: Activity,
    private val root: FrameLayout,
    private val settings: AppSettings,
    private val status: () -> String,
    private val activeMic: () -> String,
    private val onRestartInput: () -> Unit,
    private val onAsk: (String) -> Unit,
    private val onClosed: () -> Unit,
) {
    var isOpen = false
        private set

    private val main = Handler(Looper.getMainLooper())
    private var panel: View? = null
    private lateinit var bodyLevel: ProgressBar
    private lateinit var bodyText: TextView
    private lateinit var androidLevel: ProgressBar
    private lateinit var androidText: TextView
    private lateinit var sttText: TextView
    private lateinit var statusText: TextView
    private lateinit var micText: TextView
    private lateinit var gainText: TextView
    private var currentGain: Int? = null
    private lateinit var askEdit: EditText
    @Volatile private var recording = false
    private var sttRunning = false
    private var sttTask: com.bfr.buddysdk.services.speech.STTTask? = null

    private val refresh = object : Runnable {
        override fun run() {
            if (!isOpen) return
            updateBody()
            statusText.text = status()
            micText.text = activeMic()
            main.postDelayed(this, 150)
        }
    }

    fun open() {
        if (isOpen) return
        isOpen = true
        val view = build()
        panel = view
        root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        main.post(refresh)
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        recording = false
        stopSttTest()
        main.removeCallbacks(refresh)
        panel?.let { root.removeView(it) }
        panel = null
        onClosed()
    }

    fun onRecordPermissionResult(granted: Boolean) {
        if (granted) startAndroidTest() else androidText.text = "Microphone permission denied"
    }

    // ── Body mic (BuddyCore) ────────────────────────────────────────────────

    private fun updateBody() {
        try {
            val mic = BuddySDK.Sensors.Microphone()
            val ambient = mic.ambiantSound
            val direction = mic.soundLocalisation
            val trigger = mic.triggerScore
            bodyLevel.progress = ambient.toInt().coerceIn(0, 100)
            bodyText.text = "Ambient %.0f   direction %.0f°   trigger %.2f%s".format(
                ambient, direction, trigger, if (ambient == 0f && direction == 0f) "   (no data yet)" else "")
        } catch (e: Exception) {
            bodyText.text = "Body mic unavailable: ${e.javaClass.simpleName}"
        }
    }

    // ── Body mic gain ───────────────────────────────────────────────────────

    private fun refreshGain() {
        AudioBoard.readGain { gain, error -> main.post { if (isOpen) showGain(gain, error) } }
    }

    private fun changeGain(delta: Int) {
        val base = currentGain ?: return
        applyGain((base + delta).coerceIn(AudioBoard.MIN_GAIN, AudioBoard.MAX_GAIN))
    }

    private fun applyGain(gain: Int) {
        gainText.text = "Setting $gain…"
        AudioBoard.setGain(gain) { readBack, error -> main.post { if (isOpen) showGain(readBack, error) } }
    }

    private fun keepGain() {
        val gain = currentGain ?: return
        settings.set(Settings.BODY_MIC_GAIN, if (gain == AudioBoard.FACTORY_GAIN) 0 else gain)
        gainText.text = "Gain $gain saved. It's applied every time the app starts."
    }

    private fun showGain(gain: Int?, error: String?) {
        if (gain == null) { gainText.text = "Can't read gain: $error"; return }
        currentGain = gain
        val saved = settings[Settings.BODY_MIC_GAIN]
        gainText.text = "Current gain: $gain  (factory ${AudioBoard.FACTORY_GAIN}" +
            (if (saved > 0) ", saved $saved)" else ", none saved)")
    }

    // ── Android mic (AudioRecord) ───────────────────────────────────────────

    private fun testAndroidMic() {
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD)
            return
        }
        startAndroidTest()
    }

    private fun startAndroidTest() {
        if (recording) return
        recording = true
        androidText.text = "Recording 4 s — speak now…"
        Thread {
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            var record: AudioRecord? = null
            var peakDb = -120.0
            var message: String
            try {
                record = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 4096))
                if (record.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("AudioRecord not initialized")
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException(BUSY)
                }
                val buf = ShortArray(1024)
                val end = System.currentTimeMillis() + 4000
                var silentReads = 0
                var reads = 0
                while (recording && System.currentTimeMillis() < end) {
                    val n = record.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    reads++
                    var sum = 0.0
                    var allZero = true
                    for (i in 0 until n) { val v = buf[i].toDouble(); sum += v * v; if (buf[i].toInt() != 0) allZero = false }
                    if (allZero) silentReads++
                    val rms = sqrt(sum / n)
                    val db = if (rms > 0) 20 * log10(rms / 32768.0) else -120.0
                    if (db > peakDb) peakDb = db
                    val pct = ((db + 90) / 90 * 100).toInt().coerceIn(0, 100)
                    main.post { if (isOpen) { androidLevel.progress = pct; androidText.text = "Level %.0f dBFS".format(db) } }
                }
                message = when {
                    reads > 0 && silentReads == reads ->
                        "Android mic returned only silence (all zeros): the input is likely blocked or muted."
                    peakDb < -70 -> "Peak %.0f dBFS: very quiet. Check the mic or speak closer.".format(peakDb)
                    else -> "Android mic OK — peak %.0f dBFS".format(peakDb)
                }
            } catch (e: Exception) {
                message = if (e.message == BUSY) BUSY_EXPLAINED else "Android mic failed: ${e.message}"
                Log.w(TAG, "AudioRecord test failed", e)
            } finally {
                try { record?.stop() } catch (e: Exception) {}
                record?.release()
                recording = false
            }
            main.post { if (isOpen) androidText.text = message }
        }.start()
    }

    // ── Speech recognition test ─────────────────────────────────────────────

    private fun testStt() {
        if (sttRunning) { stopSttTest(); sttText.text = "Stopped"; return }
        sttRunning = true
        sttText.text = "Listening… say a sentence (10 s)"
        try {
            val task = ChatAssistant.createSttTask(settings)
            sttTask = task
            task.initialize()
            task.start(false, object : ISTTCallback.Stub() {
                override fun onSuccess(results: STTResultsData?) {
                    val all = results?.results.orEmpty()
                    val text = if (all.isEmpty()) "(empty result)" else all.joinToString("\n") {
                        "\"${it.utterance}\"  confidence ${it.confidence}"
                    }
                    main.post { if (isOpen) { sttText.text = "Heard:\n$text"; stopSttTest() } }
                }

                override fun onError(error: String?) {
                    main.post { if (isOpen) { sttText.text = "Recognition error: $error"; stopSttTest() } }
                }
            })
            main.postDelayed({ if (sttRunning) { sttText.text = "Nothing recognized in 10 s"; stopSttTest() } }, 10_000)
        } catch (e: Exception) {
            sttText.text = "Can't start recognition: ${e.message}"
            stopSttTest()
        }
    }

    private fun stopSttTest() {
        sttRunning = false
        val t = sttTask
        sttTask = null
        try { t?.stop() } catch (e: Exception) {}
    }

    // ── Layout ──────────────────────────────────────────────────────────────

    private fun build(): View {
        val c = activity
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F01A1F27"))
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        card.addView(LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label("🎤 Microphone & speech input", 22f, bold = true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(button("Close") { close() })
        })

        card.addView(label("Microphone in use", 17f, bold = true, top = 12))
        micText = label(activeMic(), 15f)
        card.addView(micText)
        card.addView(label("Speech recognition and the wake word listen through this mic. An external USB mic " +
            "replaces the body mics while it's plugged in.", 13f).apply { setTextColor(Color.parseColor("#FF98A2B3")) })

        card.addView(label("Body mic gain", 17f, bold = true, top = 12))
        gainText = label("Reading…", 15f)
        card.addView(gainText)
        card.addView(LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button("− 16") { changeGain(-16) })
            addView(button("+ 16") { changeGain(+16) })
            addView(button("Factory (${AudioBoard.FACTORY_GAIN})") { applyGain(AudioBoard.FACTORY_GAIN) })
            addView(button("Keep this gain") { keepGain() })
        })
        card.addView(label("Changes apply right away. Talk from where visitors stand and watch the level bar below, then " +
            "test speech recognition. 'Keep this gain' reapplies it whenever the app starts.", 13f)
            .apply { setTextColor(Color.parseColor("#FF98A2B3")) })
        refreshGain()

        card.addView(label("Body microphones (BuddyCore sensor data)", 17f, bold = true, top = 12))
        bodyLevel = bar()
        card.addView(bodyLevel)
        bodyText = label("", 15f)
        card.addView(bodyText)

        card.addView(label("Android microphone (direct access)", 17f, bold = true, top = 12))
        androidLevel = bar()
        card.addView(androidLevel)
        androidText = label("Not tested", 15f)
        card.addView(androidText)

        card.addView(label("Speech recognition", 17f, bold = true, top = 12))
        sttText = label("Engine: ${settings[Settings.STT_ENGINE]}, language ${settings[Settings.LANGUAGE]}", 15f)
        card.addView(sttText)

        card.addView(LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button("Test Android mic") { testAndroidMic() })
            addView(button("Test speech recognition") { testStt() })
        })
        card.addView(LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button("Restart speech input") {
                stopSttTest()
                onRestartInput()
                sttText.text = "Speech input restarted. Try 'Test speech recognition'."
            })
        })

        card.addView(label("Ask by typing", 17f, bold = true, top = 12))
        askEdit = EditText(c).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#FF98A2B3"))
            hint = "Type a question for Knowi…"
            textSize = 17f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEND ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) { sendTyped(); true } else false
            }
        }
        card.addView(LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(askEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(button("Ask") { sendTyped() })
        })

        statusText = label("", 13f, top = 8).apply { setTextColor(Color.parseColor("#FFB3E5FC")); typeface = Typeface.MONOSPACE }
        card.addView(statusText)

        // Dim backdrop that swallows touches so they don't reach the face underneath.
        return FrameLayout(c).apply {
            setBackgroundColor(Color.parseColor("#99000000"))
            isClickable = true
            // Side margins keep the card clear of BuddyOS's floating corner buttons.
            addView(ScrollView(c).apply { addView(card) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                leftMargin = dp(112); rightMargin = dp(112); topMargin = dp(16); bottomMargin = dp(16)
            })
        }
    }

    private fun sendTyped() {
        val q = askEdit.text.toString().trim()
        if (q.isEmpty()) return
        askEdit.setText("")
        val imm = activity.getSystemService(Activity.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(askEdit.windowToken, 0)
        close()
        onAsk(q)
    }

    private fun label(text: String, size: Float, bold: Boolean = false, top: Int = 0) = TextView(activity).apply {
        this.text = text
        textSize = size
        setTextColor(Color.parseColor("#FFECEFF4"))
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(top), 0, dp(2))
    }

    private fun bar() = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(18))
    }

    private fun button(text: String, onClick: () -> Unit) = Button(activity).apply {
        this.text = text
        isAllCaps = false
        textSize = 15f
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics).toInt()

    companion object {
        private const val TAG = "BuddyXbox"
        const val REQ_RECORD = 51
        private const val BUSY = "busy"
        private const val BUSY_EXPLAINED = "In use by BuddyOS — this is normal on Buddy. Its speech service keeps " +
            "the microphone open (for the 'OK Buddy' wake word) and shares it with speech recognition, so apps " +
            "can't open it directly. Use 'Test speech recognition' to check the mic."
    }
}
