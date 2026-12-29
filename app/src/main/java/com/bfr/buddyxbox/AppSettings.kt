package com.bfr.buddyxbox

import android.content.Context
import android.content.SharedPreferences

/**
 * Every tunable in the app, declared once. [SettingsActivity] builds its form from [Settings.ALL],
 * so adding a setting here is enough to make it editable on the robot.
 */
sealed class Setting<T>(
    val key: String,
    val label: String,
    val section: String,
    val default: T,
    val help: String,
) {
    abstract fun read(prefs: SharedPreferences): T
    abstract fun write(editor: SharedPreferences.Editor, value: T)
}

class BoolSetting(key: String, label: String, section: String, default: Boolean, help: String = "") :
    Setting<Boolean>(key, label, section, default, help) {
    override fun read(prefs: SharedPreferences) = prefs.getBoolean(key, default)
    override fun write(editor: SharedPreferences.Editor, value: Boolean) { editor.putBoolean(key, value) }
}

class IntSetting(
    key: String, label: String, section: String, default: Int,
    val min: Int, val max: Int, help: String = "",
) : Setting<Int>(key, label, section, default, help) {
    override fun read(prefs: SharedPreferences) = prefs.getInt(key, default).coerceIn(min, max)
    override fun write(editor: SharedPreferences.Editor, value: Int) { editor.putInt(key, value.coerceIn(min, max)) }
}

class FloatSetting(
    key: String, label: String, section: String, default: Float,
    val min: Float, val max: Float, help: String = "",
) : Setting<Float>(key, label, section, default, help) {
    override fun read(prefs: SharedPreferences) = prefs.getFloat(key, default).coerceIn(min, max)
    override fun write(editor: SharedPreferences.Editor, value: Float) { editor.putFloat(key, value.coerceIn(min, max)) }
}

/** Mark API keys and passwords [secret]: [AppSettings] then encrypts them through [SecretStore]. */
class TextSetting(
    key: String, label: String, section: String, default: String,
    val multiline: Boolean = false, val secret: Boolean = false, help: String = "",
) : Setting<String>(key, label, section, default, help) {
    override fun read(prefs: SharedPreferences): String {
        check(!secret) { "$key is secret; use AppSettings" }
        return prefs.getString(key, default) ?: default
    }
    override fun write(editor: SharedPreferences.Editor, value: String) {
        check(!secret) { "$key is secret; use AppSettings" }
        editor.putString(key, value)
    }
}

/** A drop-down. Stored as the option id; [options] maps id → label shown in the GUI. */
class ChoiceSetting(
    key: String, label: String, section: String, default: String,
    val options: List<Pair<String, String>>, help: String = "",
) : Setting<String>(key, label, section, default, help) {
    override fun read(prefs: SharedPreferences): String {
        val value = prefs.getString(key, default) ?: default
        return if (options.any { it.first == value }) value else default
    }
    override fun write(editor: SharedPreferences.Editor, value: String) { editor.putString(key, value) }
}

/** Face reactions selectable for touch / proximity events. */
enum class Reaction(val label: String) {
    NONE("None"),
    HAPPY("Happy"), LOVE("Love"), SURPRISED("Surprised"), ANGRY("Angry"), GRUMPY("Grumpy"),
    SAD("Sad"), SCARED("Scared"), TIRED("Tired"), THINKING("Thinking"),
    SMILE("Smile (event)"), BLINK("Blink (event)"), WINK_LEFT("Wink left (event)"),
    WINK_RIGHT("Wink right (event)"), WHAT("What? (event)"), TEASE("Tease (event)"), YAWN("Yawn (event)");

    companion object {
        val OPTIONS = values().map { it.name to it.label }
        fun of(id: String) = values().firstOrNull { it.name == id } ?: NONE
    }
}

object Settings {
    private const val DRIVE = "Driving"
    private const val TRACK = "Visual tracking"
    private const val TOUCH = "Touch reactions"
    private const val AI = "Mouth tap / AI chat"
    private const val PROX = "Proximity (IR / ultrasonic)"
    private const val DEBUG = "Debug overlay & display"
    private const val SPEECH = "Speech"
    private const val GENERAL = "Robot"
    private const val WAKE = "Wake phrase (\"Hey Knowi\")"
    private const val KNOW = "Knowledge folder (SD card)"
    private const val WANDER = "Wander mode (supervised)"
    private const val LISTEN = "Listening & conversation"

    // ── Robot ──────────────────────────────────────────────────────────────
    val ROBOT_NAME = TextSetting("robotName", "Robot name", GENERAL, "Knowi",
        help = "Replaces {name} in phrases, prompts and wake phrases.")
    // ── Driving ────────────────────────────────────────────────────────────
    val MAX_LINEAR = FloatSetting("maxLinear", "Max forward speed (m/s)", DRIVE, 0.5f, 0.05f, 0.7f,
        "Full stick at speed level 5, before turbo.")
    val MAX_ANGULAR = FloatSetting("maxAngular", "Max turn rate (°/s)", DRIVE, 90f, 10f, 120f)
    val LINEAR_LIMIT = FloatSetting("linearLimit", "Hard cap forward speed (m/s)", DRIVE, 0.7f, 0.05f, 0.7f,
        "Applied after turbo.")
    val ANGULAR_LIMIT = FloatSetting("angularLimit", "Hard cap turn rate (°/s)", DRIVE, 120f, 10f, 120f)
    val DEFAULT_SPEED_LEVEL = IntSetting("defaultSpeedLevel", "Speed level at start (1–5)", DRIVE, 2, 1, 5)
    val TURBO = FloatSetting("turbo", "Turbo multiplier (RB)", DRIVE, 1.5f, 1f, 3f)
    val PRECISION = FloatSetting("precision", "Precision multiplier (LB)", DRIVE, 0.4f, 0.1f, 1f)
    val DEAD_ZONE = FloatSetting("deadZone", "Stick dead zone (0–0.5)", DRIVE, 0.15f, 0f, 0.5f)
    val MAX_HEAD_SPEED = FloatSetting("maxHeadSpeed", "Head speed, right stick (°/s)", DRIVE, 45f, 5f, 90f)

    // ── Visual tracking ─────────────────────────────────────────────────────
    val TRACK_ENABLED = BoolSetting("trackEnabled", "Enable visual tracking", TRACK, true,
        "Buddy's head follows a face or person while the right stick is idle.")
    val TRACK_TARGET = ChoiceSetting("trackTarget", "Track", TRACK, "face",
        listOf("face" to "Faces", "person" to "People (body)", "face_then_person" to "Face, else person"))
    val TRACK_IDLE_MS = IntSetting("trackIdleMs", "Start after right stick idle (ms)", TRACK, 1500, 0, 30000)
    val TRACK_WHILE_DISARMED = BoolSetting("trackWhileDisarmed", "Track while disarmed", TRACK, false,
        "Enables only the head motors when disarmed. The wheels stay off.")
    val TRACK_RATE_HZ = IntSetting("trackRateHz", "Detection rate (per second)", TRACK, 5, 1, 15)
    val TRACK_MIN_SCORE = FloatSetting("trackMinScore", "Minimum detection score (0–1)", TRACK, 0.5f, 0f, 1f)
    val TRACK_GAIN = FloatSetting("trackGain", "Head speed at image edge (°/s)", TRACK, 50f, 5f, 90f)
    val TRACK_DEAD_BAND = FloatSetting("trackDeadBand", "Centered dead band (0–0.4)", TRACK, 0.08f, 0f, 0.4f,
        "Fraction of the image around the center where the head holds still.")
    val TRACK_INVERT_X = BoolSetting("trackInvertX", "Invert left/right", TRACK, false,
        "Turn on if the head turns away from the target.")
    val TRACK_INVERT_Y = BoolSetting("trackInvertY", "Invert up/down", TRACK, false)
    val TRACK_YAW_LIMIT = IntSetting("trackYawLimit", "Yaw limit while tracking (°, 0 = none)", TRACK, 70, 0, 90)
    val TRACK_PITCH_MIN = IntSetting("trackPitchMin", "Pitch min while tracking (°)", TRACK, -10, -35, 0)
    val TRACK_PITCH_MAX = IntSetting("trackPitchMax", "Pitch max while tracking (°)", TRACK, 35, 0, 45)
    val TRACK_LOST_RECENTER_MS = IntSetting("trackLostRecenterMs", "Re-center after target lost (ms, 0 = never)",
        TRACK, 5000, 0, 60000)
    val TRACK_EYES = BoolSetting("trackEyes", "Eyes look toward target", TRACK, true)

    // ── Touch reactions ─────────────────────────────────────────────────────
    val TOUCH_ENABLED = BoolSetting("touchEnabled", "Enable touch reactions", TOUCH, true)
    val TOUCH_COOLDOWN_MS = IntSetting("touchCooldownMs", "Cooldown between reactions (ms)", TOUCH, 1500, 0, 30000)
    val REACTION_MS = IntSetting("reactionMs", "Hold reaction face for (ms)", TOUCH, 3000, 500, 30000)
    val LEFT_EYE_REACTION = ChoiceSetting("leftEyeReaction", "Left eye tapped", TOUCH, Reaction.SURPRISED.name, Reaction.OPTIONS)
    val LEFT_EYE_PHRASE = TextSetting("leftEyePhrase", "Left eye phrase", TOUCH, "Ouch! That's my eye!")
    val RIGHT_EYE_REACTION = ChoiceSetting("rightEyeReaction", "Right eye tapped", TOUCH, Reaction.SURPRISED.name, Reaction.OPTIONS)
    val RIGHT_EYE_PHRASE = TextSetting("rightEyePhrase", "Right eye phrase", TOUCH, "Hey, careful with my eye!")
    val FACE_REACTION = ChoiceSetting("faceReaction", "Face tapped (not eyes/mouth)", TOUCH, Reaction.SMILE.name, Reaction.OPTIONS)
    val FACE_PHRASE = TextSetting("facePhrase", "Face phrase", TOUCH, "")
    val HEAD_TOP_REACTION = ChoiceSetting("headTopReaction", "Top of head touched", TOUCH, Reaction.LOVE.name, Reaction.OPTIONS)
    val HEAD_TOP_PHRASE = TextSetting("headTopPhrase", "Top of head phrase", TOUCH, "Mmm, that feels nice.")
    val HEAD_SIDE_REACTION = ChoiceSetting("headSideReaction", "Side of head touched", TOUCH, Reaction.HAPPY.name, Reaction.OPTIONS)
    val HEAD_SIDE_PHRASE = TextSetting("headSidePhrase", "Side of head phrase", TOUCH, "Hee hee, that tickles!")
    val BODY_REACTION = ChoiceSetting("bodyReaction", "Body / shoulders touched", TOUCH, Reaction.HAPPY.name, Reaction.OPTIONS)
    val BODY_PHRASE = TextSetting("bodyPhrase", "Body phrase", TOUCH, "Hello there!")

    // ── Mouth tap / AI chat ────────────────────────────────────────────────
    val MOUTH_ACTION = ChoiceSetting("mouthAction", "When the mouth is tapped", AI, "ask_ai", listOf(
        "ask_ai" to "Ask the AI a question (built in)",
        "teamchatbuddy" to "Open the TeamChatBuddy app",
        "reaction" to "Play a reaction",
        "none" to "Do nothing",
    ))
    val MOUTH_REACTION = ChoiceSetting("mouthReaction", "Mouth reaction (if 'Play a reaction')", AI, Reaction.TEASE.name, Reaction.OPTIONS)
    val AI_PROVIDER = ChoiceSetting("aiProvider", "AI provider", AI, "openai", listOf(
        "openai" to "OpenAI (ChatGPT)",
        "litellm" to "LiteLLM proxy",
        "teamchatbuddy" to "Use TeamChatBuddy's config file",
    ), "TeamChatBuddy option reads /sdcard/TeamChatBuddy/TeamChatBuddy.properties each time.")
    val OPENAI_KEY = TextSetting("openaiKey", "OpenAI API key", AI, "", secret = true)
    val OPENAI_MODEL = TextSetting("openaiModel", "OpenAI model", AI, "gpt-4o-mini")
    val LITELLM_URL = TextSetting("litellmUrl", "LiteLLM base URL", AI, "http://192.168.1.10:4000",
        help = "Address of the LiteLLM proxy, without /v1/…")
    val LITELLM_KEY = TextSetting("litellmKey", "LiteLLM key (optional)", AI, "", secret = true)
    val LITELLM_MODEL = TextSetting("litellmModel", "LiteLLM model name", AI, "gpt-4o-mini")
    val CHAT_PATH = TextSetting("chatPath", "Chat endpoint path", AI, "/v1/chat/completions",
        help = "OpenAI-compatible Chat Completions path.")
    val TEMPERATURE = FloatSetting("temperature", "Temperature", AI, 0.6f, 0f, 2f)
    val MAX_TOKENS = IntSetting("maxTokens", "Max reply tokens", AI, 250, 16, 4000)
    val MEMORY_TURNS = IntSetting("memoryTurns", "Remember last N exchanges", AI, 6, 0, 30)
    val SYSTEM_PROMPT = TextSetting("systemPrompt", "System prompt", AI,
        "You are {name}, the friendly robot mascot of the Southern California School of Interpretation. " +
            "You are a Buddy robot made by Blue Frog Robotics. Your answers are spoken aloud, so keep them " +
            "short (one to three sentences), warm and simple. No markdown, lists or emojis.",
        multiline = true, help = "{name} is replaced by the robot name.")
    val USE_TCB_PROMPT = BoolSetting("useTcbPrompt", "Use TeamChatBuddy's system prompt", AI, false,
        "Only with the TeamChatBuddy provider. Uses Chatgpt_Header_<lang> from its file.")
    val STT_ENGINE = ChoiceSetting("sttEngine", "Speech recognition", AI, "google",
        listOf("google" to "Google (online)", "cerence" to "Cerence free speech"))
    val LANGUAGE = ChoiceSetting("language", "Language", AI, "en-US", listOf(
        "en-US" to "English (US)", "en-GB" to "English (UK)", "fr-FR" to "French", "es-ES" to "Spanish",
        "de-DE" to "German", "it-IT" to "Italian",
    ))
    val LISTEN_PROMPT = TextSetting("listenPrompt", "Say before listening", AI, "Yes? What would you like to know?")
    val NO_ANSWER_PHRASE = TextSetting("noAnswerPhrase", "Say when the AI fails", AI, "Sorry, I couldn't get an answer right now.")
    val HTTP_TIMEOUT_S = IntSetting("httpTimeoutS", "AI request timeout (s)", AI, 30, 5, 120)

    // ── Proximity ──────────────────────────────────────────────────────────
    val PROX_ENABLED = BoolSetting("proxEnabled", "Enable proximity sensing", PROX, true,
        "Uses the infrared time-of-flight sensors (front ×3, back) and the front ultrasonic sensors.")
    val PROX_USE_US = BoolSetting("proxUseUs", "Also use ultrasonic sensors", PROX, true)
    val PROX_REACT_MM = IntSetting("proxReactMm", "React when closer than (mm)", PROX, 250, 50, 1500)
    val PROX_REACTION = ChoiceSetting("proxReaction", "Reaction", PROX, Reaction.SURPRISED.name, Reaction.OPTIONS)
    val PROX_PHRASE = TextSetting("proxPhrase", "Phrase", PROX, "Whoa! You're very close.")
    val PROX_COOLDOWN_MS = IntSetting("proxCooldownMs", "Cooldown between reactions (ms)", PROX, 6000, 0, 120000)
    val PROX_BLOCK_DRIVE = BoolSetting("proxBlockDrive", "Block driving into obstacles", PROX, true)
    val PROX_FRONT_STOP_MM = IntSetting("proxFrontStopMm", "Block forward below (mm)", PROX, 300, 50, 1500)
    val PROX_BACK_STOP_MM = IntSetting("proxBackStopMm", "Block reverse below (mm)", PROX, 200, 50, 1500)
    val CLIFF_STOP = BoolSetting("cliffStop", "Stop on cliff alarm (experimental)", PROX, false,
        "Disarms when any floor sensor reports a drop. Leave off while testing with the wheels lifted.")

    // ── Debug & display ────────────────────────────────────────────────────
    val DEBUG_VISIBLE = BoolSetting("debugVisible", "Show debug panel", DEBUG, true)
    val DEBUG_POSITION = ChoiceSetting("debugPosition", "Debug panel position", DEBUG, "top_end", POSITIONS)
    val DEBUG_TEXT_SP = IntSetting("debugTextSp", "Debug text size (sp)", DEBUG, 13, 8, 28)
    val DEBUG_SENSORS = BoolSetting("debugSensors", "Show sensors & tracking in panel", DEBUG, true)
    val SETTINGS_BUTTON = BoolSetting("settingsButton", "Show settings (⚙) button", DEBUG, true,
        "Settings also open by holding VIEW (⧉) on the controller for 1 second.")
    val SEARCH_BUTTON = BoolSetting("searchButton", "Show search (🔍) button", DEBUG, true,
        "Opens Settings with the search bar ready.")
    val SEARCH_BUTTON_POSITION = ChoiceSetting("searchButtonPosition", "Search button position", DEBUG,
        "bottom_start", POSITIONS)
    val SETTINGS_BUTTON_POSITION = ChoiceSetting("settingsButtonPosition", "Settings button position", DEBUG,
        "bottom_end", POSITIONS)
    val ARMED_COLOR = TextSetting("armedColor", "LED color armed", DEBUG, "#00C853")
    val DISARMED_COLOR = TextSetting("disarmedColor", "LED color disarmed", DEBUG, "#D50000")

    // ── Speech ─────────────────────────────────────────────────────────────
    val PHRASES = TextSetting("phrases", "Phrases for A button (one per line)", SPEECH,
        "Hello! I am {name}.\nBeep beep, coming through!\nNice to meet you!\nWhere should we go next?",
        multiline = true)

    // ── Wake phrase ────────────────────────────────────────────────────────
    val WAKE_ENABLED = BoolSetting("wakeEnabled", "Listen for wake phrases", WAKE, false,
        "Keeps speech recognition running in the background. Turn off to save bandwidth or avoid false " +
            "triggers. D-pad ← on the controller toggles it too.")
    val WAKE_PHRASES = TextSetting("wakePhrases", "Wake phrases (comma separated)", WAKE,
        "hey {name}, hello {name}, hey noey, hey nowie, hey knowy, hey nowy, hello",
        multiline = true, help = "Speech recognition may spell the name oddly, so list a few spellings. " +
            "Saying a question straight after the phrase (\"Hey Knowi, what time is it?\") asks it directly.")
    val WAKE_SAY_PROMPT = BoolSetting("wakeSayPrompt", "Say the listening prompt after a wake phrase", WAKE, true)
    val WAKE_COOLDOWN_MS = IntSetting("wakeCooldownMs", "Ignore wake phrases after a chat for (ms)", WAKE,
        3000, 0, 60000, "Stops Knowi from waking on its own voice or the tail of a conversation.")
    val WAKE_WHILE_DRIVING = BoolSetting("wakeWhileDriving", "Listen while being driven", WAKE, false,
        "Motor noise can cause false triggers.")

    // ── Knowledge folder ───────────────────────────────────────────────────
    val KNOW_ENABLED = BoolSetting("knowEnabled", "Use the knowledge folder", KNOW, true,
        "Text files (.txt .md .csv .json .tsv .xml .html) in this folder become a database for the AI.")
    val KNOW_DIR = TextSetting("knowDir", "Knowledge folder", KNOW, "/sdcard/Knowi",
        help = "Copy files here with Settings → Add files, or: adb push notes.txt /sdcard/Knowi/")
    val KNOW_AUTO_CONTEXT = BoolSetting("knowAutoContext", "Add matching notes to each question", KNOW, true,
        "Searches the folder for each question and gives the best matches to the AI.")
    val KNOW_TOP_K = IntSetting("knowTopK", "Matching notes to include", KNOW, 3, 1, 10)
    val KNOW_TOOLS = BoolSetting("knowTools", "Let the AI browse and read the folder", KNOW, true,
        "Gives the AI read-only list/search/read tools, limited to this folder. Needs a model with " +
            "function calling (OpenAI gpt-4o-mini and later; most LiteLLM backends).")
    val KNOW_MAX_READ = IntSetting("knowMaxRead", "Max characters per file read", KNOW, 6000, 500, 30000)

    // ── Wander ─────────────────────────────────────────────────────────────
    val WANDER_ENABLED = BoolSetting("wanderEnabled", "Allow wander mode", WANDER, true,
        "Start: hold D-pad → for 2 s while a controller is connected. Any button or stick takes back " +
            "control; B is the emergency stop. A handler must supervise at all times.")
    val WANDER_SPEED = FloatSetting("wanderSpeed", "Wander speed (m/s)", WANDER, 0.12f, 0.05f, 0.3f)
    val WANDER_TURN = FloatSetting("wanderTurn", "Wander turn rate (°/s)", WANDER, 40f, 10f, 90f)
    val WANDER_AVOID_MM = IntSetting("wanderAvoidMm", "Turn away from obstacles closer than (mm)", WANDER,
        500, 200, 1500)
    val WANDER_MAX_MIN = IntSetting("wanderMaxMin", "Stop wandering after (minutes)", WANDER, 10, 1, 120)
    val WANDER_GREETING = TextSetting("wanderGreeting", "Greeting when it meets someone", WANDER,
        "Hi there! I'm {name}. Tap my mouth if you'd like to ask me something.")
    val WANDER_ENGAGE_CHAT = BoolSetting("wanderEngageChat", "Start listening after the greeting", WANDER, false)
    val WANDER_ENGAGE_MS = IntSetting("wanderEngageMs", "Stay with a person for (ms)", WANDER, 12000, 2000, 120000)
    val WANDER_REENGAGE_MS = IntSetting("wanderReengageMs", "Wait before greeting again (ms)", WANDER,
        30000, 0, 600000)
    val WANDER_ANNOUNCE = TextSetting("wanderAnnounce", "Say when wander starts", WANDER,
        "Wander mode on. Please keep an eye on me.")
    val WANDER_CLIFF_STOP = BoolSetting("wanderCliffStop", "Stop wandering on cliff alarm", WANDER, true)
    val WANDER_STROBE_A = TextSetting("wanderStrobeA", "Strobe color 1", WANDER, "#FFAB00")
    val WANDER_STROBE_B = TextSetting("wanderStrobeB", "Strobe color 2", WANDER, "#2962FF")
    val WANDER_STROBE_MS = IntSetting("wanderStrobeMs", "Strobe period (ms)", WANDER, 500, 200, 3000)
    val WANDER_BANNER_MS = IntSetting("wanderBannerMs", "Show warning banner for (ms, 0 = always)", WANDER,
        1000, 0, 60000, "The LEDs keep strobing after the banner hides, so the face stays clear.")

    // ── Listening & conversation ───────────────────────────────────────────
    val LISTEN_MODE = ChoiceSetting("listenMode", "How Knowi listens", LISTEN, "continuous", listOf(
        "continuous" to "Until I pause (longer sentences)",
        "single" to "One phrase (engine decides the end)",
    ), "'Until I pause' keeps listening and joins what you say until you stop talking for the pause time below.")
    val LISTEN_END_SILENCE_MS = IntSetting("listenEndSilenceMs", "Pause that ends your turn (ms)", LISTEN,
        2000, 500, 8000)
    val LISTEN_START_TIMEOUT_S = IntSetting("listenStartTimeoutS", "Give up if nobody speaks for (s)", LISTEN, 8, 3, 60)
    val LISTEN_MAX_S = IntSetting("listenMaxS", "Longest turn (s)", LISTEN, 45, 5, 180)
    val CONVO_MODE = BoolSetting("convoMode", "Conversation mode", LISTEN, true,
        "After answering, Knowi listens again for a follow-up, so you can keep talking without tapping.")
    val CONVO_MAX_TURNS = IntSetting("convoMaxTurns", "Most follow-ups per conversation", LISTEN, 10, 1, 50)
    val CONVO_END_PHRASES = TextSetting("convoEndPhrases", "Phrases that end the conversation", LISTEN,
        "goodbye, bye, bye bye, stop, that's all, never mind, thank you {name}, thanks {name}", multiline = true)
    val CONVO_BYE = TextSetting("convoBye", "Say when the conversation ends", LISTEN, "Okay! Talk to you later.")
    val BODY_MIC_GAIN = IntSetting("bodyMicGain", "Body mic gain (0 = leave at factory 64)", LISTEN, 0, 0, 255,
        "Gain of the built-in mic array, applied each time the app starts. Higher picks up quieter or farther voices, " +
            "but too high distorts and picks up motor noise. Try it live in the Microphone panel first.")
    val MIC_ANNOUNCE = BoolSetting("micAnnounce", "Announce when an external mic is plugged in or out", LISTEN, true,
        "An external USB mic (e.g. Shure MVX2U) replaces the body mics for speech recognition while it's plugged in.")
    val SHOW_TRANSCRIPT = BoolSetting("showTranscript", "Show what Knowi heard on screen", LISTEN, true)
    val SHOW_ANSWER_TEXT = BoolSetting("showAnswerText", "Also show Knowi's answer as text", LISTEN, false)
    val TRANSCRIPT_POSITION = ChoiceSetting("transcriptPosition", "Caption position", LISTEN, "bottom_center", POSITIONS)
    val TRANSCRIPT_SECONDS = IntSetting("transcriptSeconds", "Hide caption after (s)", LISTEN, 6, 1, 60)
    val TRANSCRIPT_TEXT_SP = IntSetting("transcriptTextSp", "Caption text size (sp)", LISTEN, 22, 12, 48)

    val ALL: List<Setting<*>> by lazy {
        listOf(
            ROBOT_NAME,
            MAX_LINEAR, MAX_ANGULAR, LINEAR_LIMIT, ANGULAR_LIMIT, DEFAULT_SPEED_LEVEL, TURBO, PRECISION,
            DEAD_ZONE, MAX_HEAD_SPEED,
            TRACK_ENABLED, TRACK_TARGET, TRACK_IDLE_MS, TRACK_WHILE_DISARMED, TRACK_RATE_HZ, TRACK_MIN_SCORE,
            TRACK_GAIN, TRACK_DEAD_BAND, TRACK_INVERT_X, TRACK_INVERT_Y, TRACK_YAW_LIMIT, TRACK_PITCH_MIN,
            TRACK_PITCH_MAX, TRACK_LOST_RECENTER_MS, TRACK_EYES,
            TOUCH_ENABLED, TOUCH_COOLDOWN_MS, REACTION_MS, LEFT_EYE_REACTION, LEFT_EYE_PHRASE,
            RIGHT_EYE_REACTION, RIGHT_EYE_PHRASE, FACE_REACTION, FACE_PHRASE, HEAD_TOP_REACTION, HEAD_TOP_PHRASE,
            HEAD_SIDE_REACTION, HEAD_SIDE_PHRASE, BODY_REACTION, BODY_PHRASE,
            MOUTH_ACTION, MOUTH_REACTION, AI_PROVIDER, OPENAI_KEY, OPENAI_MODEL, LITELLM_URL, LITELLM_KEY,
            LITELLM_MODEL, CHAT_PATH, TEMPERATURE, MAX_TOKENS, MEMORY_TURNS, SYSTEM_PROMPT, USE_TCB_PROMPT,
            STT_ENGINE, LANGUAGE, LISTEN_PROMPT, NO_ANSWER_PHRASE, HTTP_TIMEOUT_S,
            PROX_ENABLED, PROX_USE_US, PROX_REACT_MM, PROX_REACTION, PROX_PHRASE, PROX_COOLDOWN_MS,
            PROX_BLOCK_DRIVE, PROX_FRONT_STOP_MM, PROX_BACK_STOP_MM, CLIFF_STOP,
            DEBUG_VISIBLE, DEBUG_POSITION, DEBUG_TEXT_SP, DEBUG_SENSORS, SETTINGS_BUTTON,
            SETTINGS_BUTTON_POSITION, SEARCH_BUTTON, SEARCH_BUTTON_POSITION, ARMED_COLOR, DISARMED_COLOR,
            PHRASES,
            WAKE_ENABLED, WAKE_PHRASES, WAKE_SAY_PROMPT, WAKE_COOLDOWN_MS, WAKE_WHILE_DRIVING,
            KNOW_ENABLED, KNOW_DIR, KNOW_AUTO_CONTEXT, KNOW_TOP_K, KNOW_TOOLS, KNOW_MAX_READ,
            WANDER_ENABLED, WANDER_SPEED, WANDER_TURN, WANDER_AVOID_MM, WANDER_MAX_MIN, WANDER_GREETING,
            WANDER_ENGAGE_CHAT, WANDER_ENGAGE_MS, WANDER_REENGAGE_MS, WANDER_ANNOUNCE, WANDER_CLIFF_STOP,
            WANDER_STROBE_A, WANDER_STROBE_B, WANDER_STROBE_MS, WANDER_BANNER_MS,
            LISTEN_MODE, LISTEN_END_SILENCE_MS, LISTEN_START_TIMEOUT_S, LISTEN_MAX_S, CONVO_MODE, CONVO_MAX_TURNS,
            CONVO_END_PHRASES, CONVO_BYE, BODY_MIC_GAIN, MIC_ANNOUNCE, SHOW_TRANSCRIPT, SHOW_ANSWER_TEXT, TRANSCRIPT_POSITION, TRANSCRIPT_SECONDS,
            TRANSCRIPT_TEXT_SP,
        )
    }

    /** v1 defaults that v2 replaced; a stored value equal to one of these is reset to the new default. */
    val V1_DEFAULTS = mapOf(
        "systemPrompt" to "You are Buddy, a small, friendly companion robot. Your answers are spoken aloud, so keep them " +
            "short (one to three sentences), warm and simple. No markdown, lists or emojis.",
        "phrases" to "Hello! I am Buddy.\nBeep beep, coming through!\nNice to meet you!\nWhere should we go next?",
    )
}

/** Screen corners/edges for overlays; ids map to Gravity in [MainActivity]. */
val POSITIONS = listOf(
    "top_start" to "Top left", "top_center" to "Top center", "top_end" to "Top right",
    "bottom_start" to "Bottom left", "bottom_center" to "Bottom center", "bottom_end" to "Bottom right",
)

/** Typed access to the settings, backed by SharedPreferences. Secret ones are encrypted by [SecretStore]. */
class AppSettings(private val prefs: SharedPreferences, keys: SecretKeys) {
    constructor(context: Context) :
        this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), KeystoreSecretKeys)

    private val secrets = SecretStore(prefs, keys)

    init {
        migrate()
        secrets.migrate(Settings.ALL.filter { isSecret(it) }.map { it.key })
    }

    @Suppress("UNCHECKED_CAST")
    operator fun <T> get(setting: Setting<T>): T =
        if (isSecret(setting)) secrets.read(setting.key) as T else setting.read(prefs)

    /** True when a secret is saved but can't be decrypted. It reads as blank until it's entered again. */
    fun isUnreadable(setting: Setting<*>): Boolean = isSecret(setting) && secrets.isUnreadable(setting.key)

    private fun isSecret(setting: Setting<*>) = setting is TextSetting && setting.secret

    /** Text setting with {name} replaced by the robot name. */
    fun text(setting: TextSetting): String = fill(get(setting))

    fun fill(template: String): String = template.replace("{name}", get(Settings.ROBOT_NAME).trim().ifEmpty { "Knowi" })

    private fun migrate() {
        if (prefs.getInt(SCHEMA_KEY, 1) >= SCHEMA) return
        val editor = prefs.edit()
        for ((key, old) in Settings.V1_DEFAULTS) if (prefs.getString(key, null) == old) editor.remove(key)
        editor.putInt(SCHEMA_KEY, SCHEMA).apply()
    }

    fun <T : Any> set(setting: Setting<T>, value: T) { save(mapOf(setting to value)) }

    /**
     * Stores all [values] at once.
     * @return secrets that couldn't be encrypted and so were not saved; everything else is
     */
    @Suppress("UNCHECKED_CAST")
    fun save(values: Map<out Setting<*>, Any>): List<Setting<*>> {
        val editor = prefs.edit()
        val failed = ArrayList<Setting<*>>()
        for ((setting, value) in values) {
            if (!isSecret(setting)) (setting as Setting<Any>).write(editor, value)
            else if (!secrets.write(editor, setting.key, value as String)) failed.add(setting)
        }
        editor.apply()
        return failed
    }

    fun resetAll() { prefs.edit().clear().putInt(SCHEMA_KEY, SCHEMA).apply() }

    fun reaction(setting: ChoiceSetting) = Reaction.of(get(setting))

    fun phrases(): List<String> = text(Settings.PHRASES).lines().map { it.trim() }.filter { it.isNotEmpty() }

    companion object {
        const val PREFS_NAME = "buddyxbox_settings"
        private const val SCHEMA_KEY = "_schema"
        private const val SCHEMA = 2
    }
}
