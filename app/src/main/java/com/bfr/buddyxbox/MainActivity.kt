package com.bfr.buddyxbox

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.input.InputManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.bfr.buddy.ui.shared.FaceArea
import com.bfr.buddy.ui.shared.FaceTouchData
import com.bfr.buddy.ui.shared.FacialExpression
import com.bfr.buddy.ui.shared.IUIFaceTouchCallback
import com.bfr.buddy.usb.shared.IUsbCommadRsp
import com.bfr.buddy.utils.events.EventItem
import com.bfr.buddysdk.BuddyActivity
import com.bfr.buddysdk.BuddySDK
import java.io.File

/**
 * Drives Buddy with a Bluetooth Xbox controller paired directly to the robot.
 *
 *   START        arm / disarm (starts disarmed; motors only enabled while armed)
 *   B            emergency stop + disarm (also stops tracking-while-disarmed until next arm)
 *   Left stick   arcade drive: up/down = forward/back, left/right = turn
 *   Right stick  head: left/right = yaw ("no"), up/down = pitch ("yes").
 *                When idle, visual tracking takes over the head.
 *   RB (hold)    turbo      LB (hold) precision
 *   D-pad ↑/↓    speed level 1–5
 *   A            say a phrase      X  next facial expression
 *   Y            center head       VIEW  tap: axis overlay, hold 1 s: settings
 *   D-pad → hold 2 s   wander mode (supervised); any button/stick takes control back, B = e-stop
 *   D-pad ←      toggle the wake phrase listener ("Hey Knowi")
 *
 * On the face: eyes/face taps play reactions; a mouth tap asks the AI (or opens TeamChatBuddy).
 * Head/body touch sensors and the IR/ultrasonic proximity sensors trigger reactions too.
 *
 * Motion stops automatically when the controller disconnects or the app leaves the foreground.
 */
class MainActivity : BuddyActivity(), InputManager.InputDeviceListener {

    private lateinit var settings: AppSettings
    private lateinit var debugPanel: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var tvSensors: TextView
    private lateinit var tvAxes: TextView
    private lateinit var btnSettings: Button
    private lateinit var wanderBanner: TextView
    private lateinit var btnSearch: Button
    private lateinit var tvCaption: TextView
    private lateinit var micPanel: MicPanel

    private val gamepad = GamepadState()
    private val motion = BuddyMotion { setStatus(it) }
    private val loopHandler = Handler(Looper.getMainLooper())
    private lateinit var inputManager: InputManager
    private lateinit var reactions: Reactions
    private lateinit var tracker: HeadTracker
    private lateinit var chat: ChatAssistant
    private lateinit var knowledge: KnowledgeBase
    private lateinit var wake: WakeWordListener
    private val wanderer = Wanderer()
    private val sensors = SensorWatcher { setStatus(it) }

    private var sdkReady = false
    private var resumed = false
    private var armed = false
    private var estopLatched = false
    private var speedLevel = 2
    private var turbo = false
    private var precision = false
    private var lastHatY = 0f
    private var expressionIndex = 0
    private var phraseIndex = 0
    private var gamepadId: Int? = null
    private var lastMessage = ""
    private var obstacleMessage = ""
    private var lastHeadInputMs = 0L
    private var lastMouthTapMs = 0L
    private var viewDownMs = 0L
    private var viewLongFired = false
    private var faceTouchCallback: IUIFaceTouchCallback? = null
    private var wasClose = false
    private var lastHatX = 0f
    private var wanderHoldSinceMs = 0L
    private var wanderHoldConsumed = false
    private var lastStrobeMs = 0L
    private var strobePhase = false
    private var lastDriveInputMs = 0L
    private var bannerHideAtMs = 0L
    private var lastMotorLogMs = 0L
    private var micCallback: android.media.AudioDeviceCallback? = null
    private var micText = ""
    @Volatile private var appliedMicGain = 0
    private val hideCaption = Runnable { if (::tvCaption.isInitialized) tvCaption.visibility = View.GONE }

    private val controlLoop = object : Runnable {
        override fun run() {
            tick()
            loopHandler.postDelayed(this, LOOP_PERIOD_MS)
        }
    }

    // ── Lifecycle ───────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settings = AppSettings(this)
        reactions = Reactions(settings) { setStatus(it) }
        tracker = HeadTracker(settings)
        knowledge = KnowledgeBase({ File(settings[Settings.KNOW_DIR].trim()) }, { settings[Settings.KNOW_MAX_READ] })
        chat = ChatAssistant(settings, reactions, knowledge) { setStatus(it) }
        wake = WakeWordListener(settings, { onWakePhrase(it) }) { setStatus(it) }

        debugPanel = findViewById(R.id.debug_panel)
        tvStatus = findViewById(R.id.tv_status)
        tvSensors = findViewById(R.id.tv_sensors)
        tvAxes = findViewById(R.id.tv_axes)
        btnSettings = findViewById(R.id.btn_settings)
        btnSettings.setOnClickListener { openSettings() }
        wanderBanner = findViewById(R.id.wander_banner)
        btnSearch = findViewById(R.id.btn_search)
        btnSearch.setOnClickListener { openSettings(search = true) }
        tvCaption = findViewById(R.id.tv_caption)
        chat.onCaption = { kind, text -> showCaption(kind, text) }
        micPanel = MicPanel(this, findViewById(R.id.view_face), settings,
            activeMic = { micDescription() },
            status = { "chat: ${chat.state}   ${wake.describe()}   last heard: \"${chat.lastHeard.take(40)}\"" +
                if (chat.lastError.isNotEmpty()) "\nlast error: ${chat.lastError}" else "" },
            onRestartInput = { restartSpeechInput() },
            onAsk = { q -> if (sdkReady) chat.ask(q) else setStatus("SDK not ready yet") },
            onClosed = { refreshStatus() })
        requestStorageIfNeeded()

        inputManager = getSystemService(INPUT_SERVICE) as InputManager
        gamepadId = findGamepad()
        speedLevel = settings[Settings.DEFAULT_SPEED_LEVEL]
    }

    override fun onSDKReady() {
        Log.i(TAG, "onSDKReady")
        BuddySDK.UI.setViewAsFace(findViewById(R.id.view_face))
        BuddySDK.UI.setFacialExpression(FacialExpression.NEUTRAL)
        BuddySDK.Speech.loadReadSpeaker()
        sensors.enable()
        registerFaceTouch()
        // Read-only motor board status/firmware to the log, to help diagnose wheels that won't enable.
        loopHandler.postDelayed({ MotorDiagnostics.run() }, 3000)
        loopHandler.postDelayed({ applyMicGain() }, 4000)
        sdkReady = true
        runOnUiThread {
            setLeds(disarmedColor())
            updateTracking()
            refreshStatus()
        }
    }

    override fun onEvent(event: EventItem?) {}

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SETTINGS && resultCode == SettingsActivity.RESULT_MIC_PANEL) {
            loopHandler.post { micPanel.open() }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MicPanel.REQ_RECORD) {
            micPanel.onRecordPermissionResult(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        applyDisplaySettings()
        micText = AudioInputs.describeActive(this)
        Log.i(TAG, "Inputs: ${AudioInputs.inputs(this).joinToString { "${it.name}/${it.kind}" }} -> $micText")
        micCallback = AudioInputs.watch(this, loopHandler) { mic, plugged -> onMicChanged(mic, plugged) }
        inputManager.registerInputDeviceListener(this, loopHandler)
        loopHandler.post(controlLoop)
        updateTracking()
        if (sdkReady) applyMicGain()
        refreshStatus()
    }

    override fun onPause() {
        resumed = false
        loopHandler.removeCallbacks(controlLoop)
        inputManager.unregisterInputDeviceListener(this)
        micCallback?.let { AudioInputs.unwatch(this, it) }
        micCallback = null
        if (::chat.isInitialized) chat.cancel("App paused")
        wake.stop()
        if (micPanel.isOpen) micPanel.close()
        stopWander("app paused")
        tracker.stop()
        disarm("app paused")
        super.onPause()
    }

    override fun onDestroy() {
        faceTouchCallback?.let { cb -> try { BuddySDK.UI.removeFaceTouchListener(cb) } catch (e: Exception) {} }
        chat.shutdown()
        wake.stop()
        reactions.cancel()
        super.onDestroy()
    }

    // ── Input ───────────────────────────────────────────────────────────────

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_JOYSTICK) && event.action == MotionEvent.ACTION_MOVE) {
            gamepad.update(event)
            gamepadId = event.deviceId
            handleDpad()
            if (wanderer.active && gamepad.anyStickOrTrigger(TAKEOVER_THRESHOLD)) stopWander("Handler took control")
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!GamepadState.isGamepad(event.device) || !isGamepadKey(event.keyCode)) {
            return super.dispatchKeyEvent(event)
        }
        gamepadId = event.deviceId
        val down = event.action == KeyEvent.ACTION_DOWN

        // Wander: any new button press takes control back (B still does the emergency stop).
        if (wanderer.active && down && event.repeatCount == 0) {
            if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B) emergencyStop() else stopWander("Handler took control")
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            setWanderHold(down)
            return true
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_R1 -> turbo = down
            KeyEvent.KEYCODE_BUTTON_L1 -> precision = down
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BACK -> { handleViewButton(event); return true }
        }
        // Consume both down and up so B never falls through to BACK and closes the app.
        if (down && event.repeatCount == 0) onButton(event.keyCode)
        return true
    }

    private fun onButton(keyCode: Int) {
        when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_START -> if (armed) disarm("disarmed") else arm()
            KeyEvent.KEYCODE_BUTTON_B -> emergencyStop()
            KeyEvent.KEYCODE_BUTTON_A -> speak()
            KeyEvent.KEYCODE_BUTTON_X -> nextExpression()
            KeyEvent.KEYCODE_BUTTON_Y -> if (motion.headEnabled) {
                lastHeadInputMs = SystemClock.uptimeMillis()
                motion.centerHead()
            }
            KeyEvent.KEYCODE_DPAD_UP -> changeSpeedLevel(+1)
            KeyEvent.KEYCODE_DPAD_DOWN -> changeSpeedLevel(-1)
            KeyEvent.KEYCODE_DPAD_LEFT -> toggleWake()
        }
    }

    /** VIEW: short press toggles the axis overlay, hold 1 s opens settings. */
    private fun handleViewButton(event: KeyEvent) {
        val now = SystemClock.uptimeMillis()
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) { viewDownMs = now; viewLongFired = false }
                else if (!viewLongFired && now - viewDownMs >= VIEW_HOLD_MS) { viewLongFired = true; openSettings() }
            }
            KeyEvent.ACTION_UP -> {
                if (viewLongFired) return
                if (now - viewDownMs >= VIEW_HOLD_MS) openSettings()
                else tvAxes.visibility = if (tvAxes.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
    }

    /** Some controllers report the d-pad only as hat axes, so treat hat edges as presses. */
    private fun handleDpad() {
        val hatY = gamepad.hatY
        if (hatY != lastHatY) {
            if (hatY < -0.5f) changeSpeedLevel(+1)
            if (hatY > 0.5f) changeSpeedLevel(-1)
            lastHatY = hatY
        }
        val hatX = gamepad.hatX
        if (hatX != lastHatX) {
            setWanderHold(hatX > 0.5f)
            if (hatX < -0.5f) toggleWake()
            lastHatX = hatX
        }
    }

    private fun setWanderHold(held: Boolean) {
        if (held) {
            if (wanderHoldSinceMs == 0L && !wanderHoldConsumed) wanderHoldSinceMs = SystemClock.uptimeMillis()
        } else {
            wanderHoldSinceMs = 0L
            wanderHoldConsumed = false
        }
    }

    override fun onInputDeviceAdded(deviceId: Int) {
        if (GamepadState.isGamepad(inputManager.getInputDevice(deviceId))) {
            gamepadId = deviceId
            refreshStatus()
        }
    }

    override fun onInputDeviceRemoved(deviceId: Int) {
        if (deviceId == gamepadId) {
            gamepadId = null
            gamepad.reset()
            disarm("controller disconnected")
        }
    }

    override fun onInputDeviceChanged(deviceId: Int) {}

    // ── Face touch ──────────────────────────────────────────────────────────

    private fun registerFaceTouch() {
        val cb = object : IUIFaceTouchCallback.Stub() {
            override fun onTouch(data: FaceTouchData?) {
                val area = data?.area ?: return
                runOnUiThread { onFaceTouched(area) }
            }
            override fun onRelease(data: FaceTouchData?) {}
        }
        faceTouchCallback = cb
        try { BuddySDK.UI.addFaceTouchListener(cb) } catch (e: Exception) { Log.w(TAG, "addFaceTouchListener: ${e.message}") }
    }

    private fun onFaceTouched(area: FaceArea) {
        Log.d(TAG, "Face touched: $area")
        val cooldown = settings[Settings.TOUCH_COOLDOWN_MS]
        val touchOn = settings[Settings.TOUCH_ENABLED]
        when (area) {
            FaceArea.MOUTH -> onMouthTapped()
            FaceArea.LEFT_EYE -> if (touchOn) reactions.react("left eye",
                settings.reaction(Settings.LEFT_EYE_REACTION), settings[Settings.LEFT_EYE_PHRASE], cooldown)
            FaceArea.RIGHT_EYE -> if (touchOn) reactions.react("right eye",
                settings.reaction(Settings.RIGHT_EYE_REACTION), settings[Settings.RIGHT_EYE_PHRASE], cooldown)
            FaceArea.FACE -> if (touchOn) reactions.react("face",
                settings.reaction(Settings.FACE_REACTION), settings[Settings.FACE_PHRASE], cooldown)
            else -> {}  // TOP_LEFT_CORNER is BuddyOS's menu; NONE is outside the face
        }
    }

    private fun onMouthTapped() {
        val now = SystemClock.uptimeMillis()
        if (now - lastMouthTapMs < MOUTH_DEBOUNCE_MS) return  // one tap can report several touches
        lastMouthTapMs = now
        when (settings[Settings.MOUTH_ACTION]) {
            "ask_ai" -> chat.onMouthTapped()
            "teamchatbuddy" -> launchTeamChatBuddy()
            "reaction" -> reactions.react("mouth", settings.reaction(Settings.MOUTH_REACTION), "",
                settings[Settings.TOUCH_COOLDOWN_MS])
        }
        refreshStatus()
    }

    private fun onBodyTouched(zone: SensorWatcher.TouchZone) {
        val cooldown = settings[Settings.TOUCH_COOLDOWN_MS]
        when (zone) {
            SensorWatcher.TouchZone.HEAD_TOP -> reactions.react("head top",
                settings.reaction(Settings.HEAD_TOP_REACTION), settings[Settings.HEAD_TOP_PHRASE], cooldown)
            SensorWatcher.TouchZone.HEAD_LEFT, SensorWatcher.TouchZone.HEAD_RIGHT -> reactions.react("head side",
                settings.reaction(Settings.HEAD_SIDE_REACTION), settings[Settings.HEAD_SIDE_PHRASE], cooldown)
            else -> reactions.react("body",
                settings.reaction(Settings.BODY_REACTION), settings[Settings.BODY_PHRASE], cooldown)
        }
    }

    // ── Control loop ────────────────────────────────────────────────────────

    private fun tick() {
        if (tvAxes.visibility == View.VISIBLE) tvAxes.text = gamepad.describe()
        if (!sdkReady) return
        val now = SystemClock.uptimeMillis()

        // Touch sensors on head and body.
        if (settings[Settings.TOUCH_ENABLED]) sensors.pollTouch { onBodyTouched(it) }
        else sensors.pollTouch {}

        // Proximity (IR time-of-flight + ultrasonic). Always read while wandering.
        val prox = if (settings[Settings.PROX_ENABLED] || wanderer.active)
            sensors.readProximity(settings[Settings.PROX_USE_US]) else null
        if (prox != null && settings[Settings.PROX_ENABLED]) handleProximity(prox)

        if (now - lastMotorLogMs >= MOTOR_LOG_MS) {
            lastMotorLogMs = now
            Log.d(TAG, "motors: ${sensors.describeMotorSafety()}  armed=$armed wheelsEnabled=${motion.wheelsEnabled}")
        }
        checkWanderHold(now)
        updateWake(now)
        if (wanderer.active) strobe(now)

        // Head: right stick wins (only while armed); otherwise visual tracking after the idle delay.
        val dz = settings[Settings.DEAD_ZONE]
        val maxHead = settings[Settings.MAX_HEAD_SPEED]
        val stickYaw = if (armed) shapeAxis(gamepad.rightX, dz) * maxHead else 0f
        val stickPitch = if (armed) shapeAxis(-gamepad.rightY, dz) * maxHead else 0f
        if (stickYaw != 0f || stickPitch != 0f) lastHeadInputMs = now

        var trackText = ""
        if (motion.headEnabled) {
            val idleFor = now - lastHeadInputMs
            if (tracker.running && idleFor >= settings[Settings.TRACK_IDLE_MS]) {
                when (val cmd = tracker.headCommand(headYaw(), headPitch())) {
                    is HeadTracker.Command.Move -> motion.moveHead(cmd.yaw, cmd.pitch)
                    HeadTracker.Command.Recenter -> motion.centerHead()
                    HeadTracker.Command.Hold -> motion.moveHead(0f, 0f)
                }
                trackText = tracker.describe()
            } else {
                motion.moveHead(stickYaw, stickPitch)
                trackText = if (tracker.running) "track: paused (stick)" else tracker.describe()
            }
        } else {
            trackText = tracker.describe()
        }

        updateSensorText(prox, trackText)
        if (!armed) return

        if (wanderer.active && prox != null) { wanderTick(now, prox); return }

        val scale = SPEED_LEVELS[speedLevel - 1] * when {
            precision -> settings[Settings.PRECISION]
            turbo -> settings[Settings.TURBO]
            else -> 1f
        }
        val linLimit = settings[Settings.LINEAR_LIMIT]
        val angLimit = settings[Settings.ANGULAR_LIMIT]
        var linear = (shapeAxis(-gamepad.leftY, dz) * settings[Settings.MAX_LINEAR] * scale).coerceIn(-linLimit, linLimit)
        val angular = (shapeAxis(-gamepad.leftX, dz) * settings[Settings.MAX_ANGULAR] * scale).coerceIn(-angLimit, angLimit)
        if (linear != 0f || angular != 0f) lastDriveInputMs = now

        linear = blockObstacles(linear, prox, force = false)
        motion.drive(linear, angular)
    }

    /** Obstacle assist: refuse to drive toward something close; turning in place stays allowed. */
    private fun blockObstacles(linear: Float, prox: SensorWatcher.Proximity?, force: Boolean): Float {
        obstacleMessage = ""
        if (prox == null || !(force || settings[Settings.PROX_BLOCK_DRIVE])) return linear
        if (linear > 0f && prox.front != null && prox.front < settings[Settings.PROX_FRONT_STOP_MM]) {
            obstacleMessage = "Obstacle ahead (${prox.front} mm)"; return 0f
        }
        if (linear < 0f && prox.back != null && prox.back < settings[Settings.PROX_BACK_STOP_MM]) {
            obstacleMessage = "Obstacle behind (${prox.back} mm)"; return 0f
        }
        return linear
    }

    // ── Wander ──────────────────────────────────────────────────────────────

    private fun checkWanderHold(now: Long) {
        if (wanderHoldSinceMs == 0L || wanderer.active) return
        val held = now - wanderHoldSinceMs
        if (held >= WANDER_HOLD_MS) {
            wanderHoldSinceMs = 0L
            wanderHoldConsumed = true
            startWander()
        } else {
            setStatus("Hold D-pad → for wander… %.1f s".format((WANDER_HOLD_MS - held) / 1000f))
        }
    }

    private fun startWander() {
        when {
            !settings[Settings.WANDER_ENABLED] -> { setStatus("Wander mode is turned off in Settings"); return }
            !sdkReady -> { setStatus("SDK not ready yet"); return }
            gamepadId == null -> { setStatus("Wander needs a connected controller (handler)"); return }
            !sensors.enabled -> { setStatus("Wander needs the sensors, which aren't enabled"); return }
        }
        if (!armed) arm()
        if (!armed) return
        chat.cancel("Wander started")
        wanderer.start(SystemClock.uptimeMillis())
        lastStrobeMs = 0L
        wanderBanner.visibility = View.VISIBLE
        val bannerMs = settings[Settings.WANDER_BANNER_MS]
        bannerHideAtMs = if (bannerMs > 0) SystemClock.uptimeMillis() + bannerMs else 0L
        Log.i(TAG, "Wander started")
        val announce = settings.text(Settings.WANDER_ANNOUNCE)
        if (announce.isNotBlank()) reactions.say(announce)
        updateTracking()
        setStatus("Wander mode ON")
    }

    private fun stopWander(reason: String) {
        if (!wanderer.active) return
        wanderer.stop()
        Log.i(TAG, "Wander stopped: $reason")
        if (sdkReady) motion.drive(0f, 0f)
        wanderBanner.visibility = View.GONE
        if (sdkReady) setLeds(if (armed) armedColor() else disarmedColor())
        updateTracking()
        setStatus(reason)
    }

    private fun wanderTick(now: Long, prox: SensorWatcher.Proximity) {
        if (prox.cliff && settings[Settings.WANDER_CLIFF_STOP]) {
            emergencyStop()
            setStatus("CLIFF detected — wander stopped")
            return
        }
        val params = Wanderer.Params(
            speed = settings[Settings.WANDER_SPEED],
            turnRate = settings[Settings.WANDER_TURN],
            avoidMm = settings[Settings.WANDER_AVOID_MM],
            backStopMm = settings[Settings.PROX_BACK_STOP_MM],
            maxMs = settings[Settings.WANDER_MAX_MIN] * 60_000L,
            engageMs = settings[Settings.WANDER_ENGAGE_MS].toLong(),
            reengageMs = settings[Settings.WANDER_REENGAGE_MS].toLong(),
        )
        val target = tracker.latest
        val personSeen = target != null && now - target.timeMs < PERSON_FRESH_MS
        val busy = !chat.isIdle || reactions.isSpeaking()
        val step = wanderer.step(now, params, prox.front, prox.back, personSeen, busy)
        if (step.timedOut) {
            stopWander("Wander time limit reached")
            return
        }
        if (step.engageStarted) greetPerson()
        // Front/back stops always apply in wander, whatever the driving setting says.
        motion.drive(blockObstacles(step.linear, prox, force = true), step.angular)
    }

    private fun greetPerson() {
        Log.i(TAG, "Wander: greeting a person")
        reactions.play(Reaction.HAPPY)
        val greeting = settings.text(Settings.WANDER_GREETING)
        val listen = settings[Settings.WANDER_ENGAGE_CHAT]
        if (greeting.isNotBlank()) {
            reactions.say(greeting) { if (listen && wanderer.active) chat.startListening(sayPrompt = false) }
        } else if (listen) {
            chat.startListening(sayPrompt = false)
        }
    }

    /** Alternates the LEDs and the on-screen banner while wandering. */
    private fun strobe(now: Long) {
        val half = settings[Settings.WANDER_STROBE_MS] / 2
        if (now - lastStrobeMs < half) return
        lastStrobeMs = now
        strobePhase = !strobePhase
        val a = validColor(settings[Settings.WANDER_STROBE_A], Settings.WANDER_STROBE_A.default)
        val b = validColor(settings[Settings.WANDER_STROBE_B], Settings.WANDER_STROBE_B.default)
        setLeds(if (strobePhase) a else b)
        if (bannerHideAtMs > 0 && now >= bannerHideAtMs) wanderBanner.visibility = View.GONE
        if (wanderBanner.visibility == View.VISIBLE) wanderBanner.setBackgroundColor(if (strobePhase) BANNER_A else BANNER_B)
    }

    // ── Wake phrase ─────────────────────────────────────────────────────────

    private fun updateWake(now: Long) {
        if (!settings[Settings.WAKE_ENABLED]) { wake.update(false); return }
        val driving = armed && !wanderer.active && now - lastDriveInputMs < DRIVING_GRACE_MS
        val allowed = resumed && chat.isIdle && !micPanel.isOpen &&
            now - chat.lastFinishedMs >= settings[Settings.WAKE_COOLDOWN_MS] &&
            now - reactions.lastSpeechEndMs >= SPEECH_GRACE_MS && !reactions.isSpeaking() &&
            (settings[Settings.WAKE_WHILE_DRIVING] || !driving)
        wake.update(allowed)
    }

    private fun onWakePhrase(remainder: String) {
        if (!chat.isIdle) return
        val words = remainder.split(' ').count { it.isNotBlank() }
        if (words >= 2) chat.ask(remainder) else chat.startListening(settings[Settings.WAKE_SAY_PROMPT])
    }

    private fun toggleWake() {
        val on = !settings[Settings.WAKE_ENABLED]
        settings.set(Settings.WAKE_ENABLED, on)
        if (!on) wake.stop()
        setStatus(if (on) "Wake phrase ON" else "Wake phrase OFF")
        if (sdkReady) reactions.play(if (on) Reaction.SMILE else Reaction.BLINK)
    }

    private fun requestStorageIfNeeded() {
        if (!settings[Settings.KNOW_ENABLED] && settings[Settings.AI_PROVIDER] != "teamchatbuddy") return
        val needed = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), REQ_STORAGE)
    }

    private fun handleProximity(prox: SensorWatcher.Proximity) {
        if (prox.cliff && armed && settings[Settings.CLIFF_STOP]) {
            motion.emergencyStop()
            disarm("CLIFF detected — stopped")
            return
        }
        // React when something comes close (far → near), not continuously while parked by a wall.
        val react = settings[Settings.PROX_REACT_MM]
        val close = (prox.front != null && prox.front < react) || (prox.back != null && prox.back < react)
        if (close && !wasClose) reactions.react("proximity", settings.reaction(Settings.PROX_REACTION),
            settings[Settings.PROX_PHRASE], settings[Settings.PROX_COOLDOWN_MS])
        // Small hysteresis so a reading hovering at the threshold doesn't retrigger.
        wasClose = close || (wasClose && !(prox.front.isFarFrom(react) && prox.back.isFarFrom(react)))
    }

    private fun Int?.isFarFrom(threshold: Int) = this == null || this > threshold + PROX_HYSTERESIS_MM

    private fun headYaw(): Int? = try { BuddySDK.Actuators.noPosition } catch (e: Exception) { null }
    private fun headPitch(): Int? = try { BuddySDK.Actuators.yesPosition } catch (e: Exception) { null }

    // ── Tracking on/off ─────────────────────────────────────────────────────

    /** Starts or stops tracking to match the current settings and arm state. */
    private fun updateTracking() {
        if (!::tracker.isInitialized) return
        val wanted = sdkReady && resumed && !estopLatched &&
            ((settings[Settings.TRACK_ENABLED] && (armed || settings[Settings.TRACK_WHILE_DISARMED])) ||
                (wanderer.active && armed))
        if (wanted) {
            if (!armed && !motion.headEnabled) motion.enableHead()
            tracker.start()
        } else {
            tracker.stop()
        }
    }

    // ── Actions ─────────────────────────────────────────────────────────────

    private fun arm() {
        if (!sdkReady) { setStatus("SDK not ready yet"); return }
        if (gamepadId == null) { setStatus("No controller connected"); return }
        estopLatched = false
        motion.enableAll()
        armed = true
        setLeds(armedColor())
        updateTracking()
        refreshStatus()
    }

    private fun disarm(reason: String) {
        if (wanderer.active) {
            wanderer.stop()
            wanderBanner.visibility = View.GONE
        }
        val keepHead = sdkReady && resumed && !estopLatched && settings[Settings.TRACK_ENABLED] &&
            settings[Settings.TRACK_WHILE_DISARMED]
        if (sdkReady && (armed || motion.wheelsEnabled || motion.headEnabled)) {
            if (keepHead) motion.disableWheelsOnly() else motion.disableAll()
        }
        val wasArmed = armed
        armed = false
        if (sdkReady && wasArmed) setLeds(disarmedColor())
        if (wasArmed) {
            Log.i(TAG, "Disarmed: $reason")
            lastMessage = reason
        }
        updateTracking()
        refreshStatus()
    }

    private fun emergencyStop() {
        if (!sdkReady) return
        estopLatched = true
        tracker.stop()
        motion.emergencyStop()
        disarm("EMERGENCY STOP")
    }

    private fun changeSpeedLevel(delta: Int) {
        speedLevel = (speedLevel + delta).coerceIn(1, SPEED_LEVELS.size)
        refreshStatus()
    }

    private fun nextExpression() {
        if (!sdkReady) return
        val expressions = FacialExpression.values()
        expressionIndex = (expressionIndex + 1) % expressions.size
        BuddySDK.UI.setFacialExpression(expressions[expressionIndex])
        setStatus("Face: ${expressions[expressionIndex]}")
    }

    private fun speak() {
        if (!sdkReady) return
        val phrases = settings.phrases()
        if (phrases.isEmpty()) { setStatus("No phrases set"); return }
        phraseIndex %= phrases.size
        reactions.say(phrases[phraseIndex])
        phraseIndex = (phraseIndex + 1) % phrases.size
    }

    private fun launchTeamChatBuddy() {
        val intent = packageManager.getLaunchIntentForPackage(TeamChatBuddyConfig.PACKAGE)
        if (intent == null) { setStatus("TeamChatBuddy is not installed"); return }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            setStatus("Can't open TeamChatBuddy: ${e.message}")
        }
    }

    private fun openSettings(search: Boolean = false) {
        disarm("settings opened")
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SEARCH, search),
            REQ_SETTINGS)
    }

    /** Applies the saved body-mic gain (Settings.BODY_MIC_GAIN; 0 = leave the board as it is). */
    private fun applyMicGain() {
        val gain = settings[Settings.BODY_MIC_GAIN]
        if (gain <= 0 || gain == appliedMicGain) return
        appliedMicGain = gain
        AudioBoard.setGain(gain) { readBack, error ->
            Log.i(TAG, "Body mic gain: wanted $gain, board reports ${readBack ?: "?"}${error?.let { " ($it)" } ?: ""}")
            if (readBack == null) appliedMicGain = 0
        }
    }

    /** Mic panel text: which microphone is in use. */
    private fun micDescription(): String {
        val mic = AudioInputs.active(this) ?: return "No microphone found"
        return when (mic.kind) {
            AudioInputs.Kind.EXTERNAL -> "External: ${mic.name}"
            AudioInputs.Kind.BODY_ARRAY -> "Body microphone array"
            else -> mic.name
        }
    }

    /** An external mic or the body array was plugged in or removed. */
    private fun onMicChanged(mic: AudioInputs.Mic, plugged: Boolean) {
        micText = AudioInputs.describeActive(this)
        Log.i(TAG, "Mic ${if (plugged) "connected" else "removed"}: ${mic.name} (${mic.kind}) -> $micText")
        if (mic.kind != AudioInputs.Kind.EXTERNAL) return  // the body array toggles as a side effect
        val message = if (plugged) "External mic connected: ${mic.name}. Speech now uses it."
            else "External mic unplugged. Back to the body microphones."
        setStatus(message)
        // Our recognizers may still be bound to the old route; let them restart on the new one.
        if (chat.isIdle) { wake.stop(); wake.resetBackoff() }
        if (sdkReady && settings[Settings.MIC_ANNOUNCE] && chat.isIdle) {
            reactions.say(if (plugged) "External microphone connected." else "External microphone unplugged.")
        }
    }

    /** Resets everything on our side of the speech input: recognizers, wake listener, sensor module, TTS. */
    private fun restartSpeechInput() {
        Log.i(TAG, "Restarting speech input")
        chat.cancel("Restarting speech input")
        wake.stop()
        wake.resetBackoff()
        try { BuddySDK.Speech.stopListening() } catch (e: Exception) {}
        try { BuddySDK.Speech.stopListeningGSpeech() } catch (e: Exception) {}
        try { BuddySDK.UI.stopListenAnimation() } catch (e: Exception) {}
        if (sdkReady) {
            sensors.enable()
            try { BuddySDK.Speech.loadReadSpeaker() } catch (e: Exception) {}
        }
        setStatus("Speech input restarted")
    }

    // ── Captions ────────────────────────────────────────────────────────────

    private fun showCaption(kind: ChatAssistant.Caption, text: String) {
        loopHandler.removeCallbacks(hideCaption)
        if (!settings[Settings.SHOW_TRANSCRIPT] || kind == ChatAssistant.Caption.CLEAR) {
            if (kind == ChatAssistant.Caption.CLEAR) loopHandler.postDelayed(hideCaption, settings[Settings.TRANSCRIPT_SECONDS] * 1000L)
            else tvCaption.visibility = View.GONE
            return
        }
        tvCaption.text = when (kind) {
            ChatAssistant.Caption.LISTENING -> if (text.isEmpty()) "🎤 Listening…" else "🎤 $text"
            ChatAssistant.Caption.HEARD -> "You: $text"
            ChatAssistant.Caption.ANSWER -> "${tvCaption.text}\n${settings.fill("{name}")}: $text"
            else -> text
        }
        tvCaption.visibility = View.VISIBLE
        if (kind != ChatAssistant.Caption.LISTENING) {
            loopHandler.postDelayed(hideCaption, settings[Settings.TRANSCRIPT_SECONDS] * 1000L)
        }
    }

    private fun setLeds(color: String) {
        BuddySDK.USB.updateAllLed(color, object : IUsbCommadRsp.Stub() {
            override fun onSuccess(result: String?) {}
            override fun onFailed(error: String?) { Log.w(TAG, "updateAllLed failed: $error") }
        })
    }

    private fun armedColor() = validColor(settings[Settings.ARMED_COLOR], Settings.ARMED_COLOR.default)
    private fun disarmedColor() = validColor(settings[Settings.DISARMED_COLOR], Settings.DISARMED_COLOR.default)

    private fun validColor(value: String, fallback: String) =
        try { Color.parseColor(value.trim()); value.trim() } catch (e: Exception) { fallback }

    // ── Display ─────────────────────────────────────────────────────────────

    private fun applyDisplaySettings() {
        debugPanel.visibility = if (settings[Settings.DEBUG_VISIBLE]) View.VISIBLE else View.GONE
        (debugPanel.layoutParams as FrameLayout.LayoutParams).gravity = gravityFor(settings[Settings.DEBUG_POSITION])
        val size = settings[Settings.DEBUG_TEXT_SP].toFloat()
        tvStatus.textSize = size
        tvSensors.textSize = size * 0.85f
        tvAxes.textSize = size * 0.85f
        tvSensors.visibility = if (settings[Settings.DEBUG_SENSORS]) View.VISIBLE else View.GONE

        btnSettings.visibility = if (settings[Settings.SETTINGS_BUTTON]) View.VISIBLE else View.GONE
        (btnSettings.layoutParams as FrameLayout.LayoutParams).gravity =
            gravityFor(settings[Settings.SETTINGS_BUTTON_POSITION])
        debugPanel.requestLayout()
        btnSettings.requestLayout()

        btnSearch.visibility = if (settings[Settings.SEARCH_BUTTON]) View.VISIBLE else View.GONE
        (btnSearch.layoutParams as FrameLayout.LayoutParams).gravity = gravityFor(settings[Settings.SEARCH_BUTTON_POSITION])
        btnSearch.requestLayout()
        (tvCaption.layoutParams as FrameLayout.LayoutParams).gravity = gravityFor(settings[Settings.TRANSCRIPT_POSITION])
        tvCaption.textSize = settings[Settings.TRANSCRIPT_TEXT_SP].toFloat()
        tvCaption.requestLayout()
    }

    private fun gravityFor(position: String): Int {
        val vertical = if (position.startsWith("bottom")) Gravity.BOTTOM else Gravity.TOP
        val horizontal = when {
            position.endsWith("start") -> Gravity.START
            position.endsWith("center") -> Gravity.CENTER_HORIZONTAL
            else -> Gravity.END
        }
        return vertical or horizontal
    }

    private fun updateSensorText(prox: SensorWatcher.Proximity?, trackText: String) {
        if (tvSensors.visibility != View.VISIBLE || debugPanel.visibility != View.VISIBLE) return
        val head = "head yaw ${headYaw() ?: "?"}° pitch ${headPitch() ?: "?"}°"
        tvSensors.text = listOf(prox?.detail ?: "proximity: off", sensors.describeMotorSafety(), "$trackText   $head",
            "chat: ${chat.state}   ${wake.describe()}   $micText")
            .joinToString("\n")
    }

    private fun setStatus(message: String) {
        lastMessage = message
        runOnUiThread { refreshStatus() }
    }

    private fun refreshStatus() {
        if (!::tvStatus.isInitialized) return
        val levels = SPEED_LEVELS.size
        val state = when {
            !sdkReady -> "Connecting to BuddyCore…"
            gamepadId == null -> "No controller — pair Xbox controller in Bluetooth settings"
            wanderer.active -> "WANDER (${wanderer.state}) — any button takes control, B = stop"
            armed -> "ARMED   speed $speedLevel/$levels"
            estopLatched -> "E-STOP — press START to re-arm   speed $speedLevel/$levels"
            else -> "DISARMED — press START   speed $speedLevel/$levels"
        }
        tvStatus.text = listOf(state, obstacleMessage, lastMessage).filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun findGamepad(): Int? =
        inputManager.inputDeviceIds.firstOrNull { GamepadState.isGamepad(inputManager.getInputDevice(it)) }

    private fun isGamepadKey(keyCode: Int) =
        KeyEvent.isGamepadButton(keyCode) || keyCode == KeyEvent.KEYCODE_BACK ||
            keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT

    companion object {
        private const val TAG = "BuddyXbox"
        private const val LOOP_PERIOD_MS = 100L
        private const val VIEW_HOLD_MS = 1000L
        private const val MOUTH_DEBOUNCE_MS = 800L
        private const val PROX_HYSTERESIS_MM = 80
        private const val WANDER_HOLD_MS = 2000L
        private const val TAKEOVER_THRESHOLD = 0.5f
        private const val PERSON_FRESH_MS = 800L
        private const val DRIVING_GRACE_MS = 2000L
        private const val SPEECH_GRACE_MS = 1200L
        private const val REQ_STORAGE = 42
        private const val REQ_SETTINGS = 43
        private const val MOTOR_LOG_MS = 10_000L
        private val BANNER_A = Color.parseColor("#E6D50000")
        private val BANNER_B = Color.parseColor("#E6FF6F00")
        private val SPEED_LEVELS = floatArrayOf(0.2f, 0.4f, 0.6f, 0.8f, 1.0f)
    }
}
