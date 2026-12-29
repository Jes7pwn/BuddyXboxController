# BuddyXboxController

Drive Blue Frog Robotics' Buddy with an Xbox controller paired over Bluetooth directly to the robot.
Android handles the controller as a standard gamepad; the app maps sticks and buttons to BuddySDK 2.4 motor calls.

## Controls

| Input | Action |
|---|---|
| **START (≡)** | Arm / disarm. App starts **disarmed**; motors are enabled only while armed. LEDs: green armed, red disarmed |
| **B** | Emergency stop + disarm. Also stops tracking-while-disarmed until START is pressed again |
| Left stick | Arcade drive: ↑/↓ forward/back, ←/→ turn, blended (`setBuddySpeed`) |
| Right stick ←/→ | Head yaw ("no" motor). When idle, visual tracking takes over |
| Right stick ↑/↓ | Head pitch ("yes" motor) |
| RB (hold) | Turbo (default ×1.5) |
| LB (hold) | Precision (default ×0.4) |
| D-pad ↑/↓ | Speed level 1–5 |
| A | Say next phrase |
| X | Cycle facial expressions |
| Y | Center head |
| VIEW (⧉) tap | Toggle raw axis overlay (use to verify stick mapping) |
| VIEW (⧉) hold 1 s | Open settings |
| D-pad → hold 2 s | Start **wander mode** (supervised). Any button or stick takes control back; B = emergency stop |
| D-pad ← | Turn the wake phrase listener on/off |

Auto-stop: controller disconnect, opening settings, or the app going to background disarms and disables motors.

## Behaviours (v4)

- **🔍 Search**: a magnifier button (bottom-left by default; move or hide it under *Debug overlay & display*)
  opens Settings with the search bar focused. The search bar matches every word you type against setting names,
  help text and section names.
- **Wander banner**: shows for 1 s (*Show warning banner for*), then hides so the face is clear. The LEDs keep
  strobing for the whole wander. Set it to 0 to keep the banner up.
- **Listening & conversation**:
  - *Until I pause* (default): recognition runs in continuous mode and joins what you say until you've been
    quiet for 2 s, up to 45 s per turn. If the engine stops mid-turn, it restarts. The old single-phrase mode
    ended at your first pause; it's still available as *One phrase*.
  - *Conversation mode*: after answering, Knowi listens again for a follow-up (up to 10 turns). It ends when
    nobody speaks for 8 s or you say an end phrase ("goodbye", "that's all", "thank you Knowi"…).
  - *Captions*: what Knowi heard (and optionally its answer) appears on screen. Position, size and how long it
    stays are all settings.
- **🎤 Microphone panel** (Settings → Tools → *Microphone test / restart speech input*):
  - live body-mic data from BuddyCore: ambient level, sound direction and wake-word trigger score
  - *Test speech recognition*: one listen that shows exactly what was heard and the confidence
  - *Restart speech input*: stops all recognizers and the wake listener, then re-enables the sensor module and TTS
  - *Ask by typing*: a text question that goes through the same AI and voice path; works without the mic
  - *Test Android mic*: on Buddy this reports "in use by BuddyOS", which is normal. BuddyOS's speech service
    keeps one recording open for the always-on wake word and shares it with recognition.

## Behaviours (v3)

The robot is the school mascot **Knowi**; Buddy is Blue Frog's product name. *Robot name* in Settings
fills `{name}` in phrases, prompts and wake phrases.

- **Wander mode (handler must supervise)**: hold D-pad → for 2 s while a controller is connected.
  Knowi arms, then drives slowly (0.12 m/s) with gentle random curves, stopping now and then to look around.
  It turns away from anything closer than 50 cm and backs up if something is very close and the back is clear.
  When it sees a face or person, it stops, greets them (and can start listening), tracks them with its head,
  then turns away. It waits 30 s before greeting again.
  - While wandering, the LEDs strobe amber/blue and a flashing red/orange warning banner shows on screen.
  - **Any** controller button or a stick/trigger pushed past half-way ends wander and leaves you in manual
    control (still armed). **B** is the emergency stop. Losing the controller, opening settings or leaving the
    app also stops it. It stops by itself after 10 minutes.
  - Front/back obstacle stops are always on in wander. The cliff stop is on by default in wander.
- **Knowledge folder** (`/sdcard/Knowi`): text files (`.txt .md .csv .json .tsv .xml .html`) become Knowi's database.
  - The best matching passages are added to each question, so this works with any model.
  - The AI also gets read-only tools (`list_knowledge_files`, `search_knowledge`, `read_knowledge_file`),
    limited to that folder. Models without function calling fall back to passages only.
  - Add files with Settings → *Add files to knowledge folder…* (if Buddy has a file picker), or
    `adb push notes.txt /sdcard/Knowi/`. *Check knowledge folder* shows what was found. PDFs and Word files
    aren't read; save them as .txt first.
- **Wake phrase** ("Hey Knowi", "Hello", …): off by default. Turn it on in Settings or with D-pad ←.
  Background speech recognition listens for the phrases, then Knowi listens for a question. A question said straight
  after the phrase ("Hey Knowi, when is the library open?") is asked directly. It pauses while Knowi speaks, during a
  chat and for 3 s after, and while being driven. Speech recognition may spell "Knowi" oddly, so the list
  includes a few spellings. "hello" on its own triggers easily; remove it if that happens too often.

## Behaviours (v2)

All of these can be switched off and tuned in **Settings**: the ⚙ button on screen, or hold VIEW.

- **Visual tracking**: when the right stick has been idle for 1.5 s, the head follows the largest face (or
  person) seen by the wide-angle head camera (`Vision.detectFace` / `detectPerson`, 5 Hz). The eyes
  look toward the target as well. After 5 s with no target, the head re-centres. By default tracking only runs
  while armed. *Track while disarmed* enables the head motors only.
- **Touch reactions**: taps on the left eye, right eye or face, and the head (top/sides) and body (torso/shoulders)
  touch sensors each play a face reaction and an optional phrase. A cooldown stops repeats.
- **Mouth tap**: Buddy says a prompt, listens (Google or Cerence STT), sends the question to an
  OpenAI-compatible Chat Completions endpoint, and speaks the answer. Tap the mouth again to cancel.
  - Providers: **OpenAI**, a **LiteLLM** proxy (`http://<host>:4000`), or **TeamChatBuddy's config file**
    (`/sdcard/TeamChatBuddy/TeamChatBuddy.properties`: `ChatGPT_url`, `Model`, `openAI_API_Key`, `Temperature`,
    and optionally `Chatgpt_Header_<lang>`).
  - Instead of the built-in chat, the mouth can **open the TeamChatBuddy app**, play a reaction, or do nothing.
  - Settings → *Import from TeamChatBuddy* copies its key and model into the form, and *Test AI* sends one question to check the setup.
- **Proximity**: Buddy's infrared time-of-flight sensors (front left/middle/right, back) and front ultrasonic
  sensors. When something comes closer than 250 mm, Buddy reacts. While armed, it refuses to drive forward
  if something is closer than 300 mm in front, or backward if something is closer than 200 mm behind. Turning in place still works. There is an optional
  cliff-sensor stop (experimental, off by default).
- **Debug panel**: show/hide, position (6 choices), text size, and a sensor line (ToF/US mm,
  tracking state, head angles, chat state). The ⚙ button can be hidden or moved too.

### How API keys are stored

Settings are kept in the app's private SharedPreferences. The API keys in that file are encrypted (AES-256-GCM) with
keys held by Android Keystore, so reading or copying the file doesn't reveal them.

```
Settings screen ──► encrypt ──► buddyxbox_settings.xml   (only scrambled text)
                       ▲
             Android Keystore key                        (can't be exported)
                       ▼
AI request     ◄── decrypt ◄── buddyxbox_settings.xml
```

- **Updating from v4.4 or earlier**: keys saved in plain text are encrypted the first time the new version starts, and
  the plain copies are then removed. If that fails, the key stays as it was, still works, and the app tries again
  at the next start.
- **If a saved key can't be decrypted**: the app keeps running, and Settings asks you to enter the key again. Until you
  do, AI requests with that provider fail with a message saying so. Leaving the box blank keeps the unreadable
  copy. To clear it, enter any text, save, then blank it and save again.
- **Adding a key setting in code** (for example for Claude): declare it as `TextSetting(..., secret = true)` and add it
  to `Settings.ALL`. Encryption is automatic. A unit test fails if a setting named like a key isn't marked secret.

What this does **not** protect against:

- **adb access to a debug build.** The steps below install a debug build, where `adb shell run-as com.bfr.buddyxbox`
  can run code as the app, and that code can ask Keystore to decrypt. The same goes for a rooted robot. Encryption
  stops someone reading the file, not someone controlling the app. Turn adb off when you don't need it.
- **Someone at the screen.** The *Show* box in Settings displays the key.
- **TeamChatBuddy's own file.** `/sdcard/TeamChatBuddy/TeamChatBuddy.properties` still holds its key in plain text on
  shared storage. This app only reads that file.
- **The network.** A LiteLLM address starting with `http://` sends its key unencrypted.
- **Old copies.** Keys saved by v4.4 or earlier were readable, and traces may remain in flash storage. If someone else
  may have had adb access, make a new key with your provider and delete the old one.

Uninstalling the app or clearing its data deletes the saved keys. `adb install -r` keeps them.

## Setup

1. **Credentials** — put your BlueFrog Maven username/password in `credentials.gradle` (git-ignored).
2. **Pair controller to Buddy** — on Buddy: Android Settings → Bluetooth → pair new device.
   On the controller hold the pair button (top, near USB port) until the Xbox logo flashes fast.
3. **Build & install** (Buddy on same Wi-Fi, adb enabled):

   ```bash
   adb connect <BUDDY_IP>:5555
   ./gradlew assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   adb shell am start -n com.bfr.buddyxbox/.MainActivity
   ```

   Or VS Code: `Ctrl+Shift+B` → **Build & Deploy to Buddy**.

4. Logs: `adb logcat -s BuddyXbox:V BuddySDK:V AndroidRuntime:E`

## Toolchain

Gradle 9.1 + AGP 8.13 + Kotlin 2.2 (runs on JDK 25). The BlueFrog examples' Gradle 7.0.2 needs JDK 11.

## First-run checks

Test with Buddy's wheels off the ground first. Verify:

- `setBuddySpeed(0, 0)` stops the wheels (falls back to `emergencyStopMotors` if BuddyCore rejects it).
- Negative speeds on `buddySayNoStraight` / `buddySayYesStraight` reverse head direction.
- Right stick shows on `AXIS_Z`/`AXIS_RZ` in the axis overlay. Older Xbox firmware on Android 9 may
  report it on other axes — update controller firmware via the Xbox Accessories app if so.

### v2 checks (not yet verified on hardware)

- **Tracking direction**: stand to one side of Buddy. If the head turns away from you, turn on *Invert left/right*
  (or *Invert up/down*) in Settings. The sensor line shows the target position (0–1) and the head angles.
- **Detection units**: the SDK doesn't document whether `Detections` coordinates are normalized or in pixels.
  The app handles both: values above 1 are divided by the camera frame size.
- **Head angle limits** use `Actuators.getNoPosition/getYesPosition`, which are assumed to be degrees. Compare the
  sensor line with the real head before you rely on the limits.
- **ToF / ultrasonic**: check that the numbers in the sensor line are millimetres and drop as you move a hand closer.
- **Mouth tap**: with *Test AI* passing, tap the mouth, wait for the prompt, then ask a question.
- Run unit tests: `./gradlew testDebugUnitTest`

### v3 checks

- Wander: test in an open space with the handler holding the controller. Check that a button press ends it
  immediately and that it turns before reaching walls (ToF readings show in the debug panel).
- Wake phrase: say "Hey Knowi" and watch the debug panel's `wake:` line, which shows the last thing heard. If the
  name is spelled differently, add that spelling to the wake phrases.
- Knowledge: put a small .txt file in `/sdcard/Knowi`, then ask a question only that file can answer.

### Wheels won't move ("Wheels refused by Buddy's motor board (NOK)")

Buddy's motor board refuses to enable the wheels when it thinks moving is unsafe; the head still works. The
debug panel's `motors:` line (also logged every 10 s under the `BuddyXbox` tag) shows why:
`batt 85%  wheels L:STOP R:STOP  cliff[1-7] 0000001 (mm 45,49,55,54,47,45,255)`.

- **CHARGING**: take Buddy off the charger.
- **A cliff bit of 1**: that floor sensor sees a drop. Normal floor reads about 30–55 mm; **255** means it sees
  nothing at all. Check whether Buddy is at an edge or has been lifted, and look for a dark or black, very shiny or
  deep-pile floor under that sensor. Clean the sensor windows underneath (dust, lint, tape). If one sensor stays at
  255 on a normal floor, run BuddyDiag or contact Blue Frog support, because the sensor or its cable may be faulty.

### External microphone (v4.3)

Knowi's head mic doesn't work and the body mics are quiet, so you can plug in a USB mic or interface
(tested: **Shure MVX2U** XLR-to-USB). Android 9 keeps only one USB audio device active, so while it's plugged
in, BuddyOS's speech service records from it instead of the body array. That covers speech recognition, the
wake word and the mouth-tap chat, with nothing to configure in the app. Unplug it and the body mics come back.

- The Microphone panel and the debug panel show which mic is in use ("mic: Shure MVX2U (external)").
- Knowi says and shows when an external mic is plugged in or unplugged (*Announce when an external mic…* setting).
- Not affected: the sound-direction reading and the body-mic level in the panel, which still come from the body array
  through Buddy's motherboard.
- Mic gain is set on the interface itself (for the MVX2U, with Shure's MOTIV app); Android has no input-gain control.

### Body mic gain (v4.4)

Buddy's built-in mic array (STM32 audio board) has a gain value that BuddyOS's USB service can change but BuddySDK
doesn't expose. The factory gain is **64** on both robots checked, with MIC1 and MIC2 active and MIC3/MIC4 off.

- **Try it live:** Microphone panel → *Body mic gain* → `− 16` / `+ 16` / *Factory (64)*. Each change is read back from the
  board. Talk from where visitors stand, watch the level bar, then use *Test speech recognition*.
- **Keep it:** *Keep this gain* saves it as **Body mic gain** in Settings, and the app reapplies it each time it starts.
  0 means leave the board alone.
- Too much gain distorts and picks up motor/fan noise. Go up in steps.
- The gain only affects the built-in array. It does nothing while an external USB mic is plugged in, because Android
  turns the array off then. On Knowi's external port, USB mics can't capture at all (Qualcomm USB-audio offload only works
  on the controller the internal array uses).
