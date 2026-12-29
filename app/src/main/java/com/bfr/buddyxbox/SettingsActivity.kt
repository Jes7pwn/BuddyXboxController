package com.bfr.buddyxbox

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.Executors

/**
 * Editor for every entry in [Settings.ALL], grouped by section. Built in code so new settings
 * appear automatically. Nothing is stored until "Save".
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: AppSettings
    private val fields = LinkedHashMap<Setting<*>, Field>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var pendingImport = false

    /** One editable control bound to one setting. */
    private interface Field {
        val view: View
        fun load(value: Any?)
        /** @return the parsed value, or null with an error shown */
        fun read(): Any?
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }
        root.addView(toolbar())
        root.addView(searchBar())

        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(48))
        }
        var section = ""
        var header: TextView? = null
        for (setting in Settings.ALL) {
            if (setting.section != section) {
                section = setting.section
                header = sectionHeader(section).also { form.addView(it) }
            }
            val rowView = row(setting)
            form.addView(rowView)
            searchRows.add(SearchRow(rowView, header!!, "${setting.label} ${setting.help} ${setting.section}".lowercase()))
        }
        toolsHeader = sectionHeader("Tools").also { form.addView(it) }
        toolsView = toolButtons().also { form.addView(it) }
        form.addView(noMatches)

        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(form)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        loadAll()

        if (intent.getBooleanExtra(EXTRA_SEARCH, false)) {
            searchEdit.requestFocus()
            window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
    }

    // ── Search ──────────────────────────────────────────────────────────────

    private class SearchRow(val view: View, val header: TextView, val text: String)

    private val searchRows = ArrayList<SearchRow>()
    private lateinit var searchEdit: EditText
    private lateinit var scroll: ScrollView
    private lateinit var toolsHeader: View
    private lateinit var toolsView: View
    private val noMatches by lazy {
        TextView(this).apply {
            text = "No settings match."
            setTextColor(HINT)
            textSize = 16f
            setPadding(0, dp(24), 0, 0)
            visibility = View.GONE
        }
    }

    private fun searchBar() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(BAR)
        setPadding(dp(24), 0, dp(24), dp(8))
        searchEdit = styledEdit().apply {
            hint = "🔍  Search settings (e.g. wake, speed, microphone)"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) = filter(s?.toString().orEmpty())
            })
        }
        addView(searchEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(button("Clear") { searchEdit.setText("") })
    }

    /** Shows only rows whose label/help/section contain every word typed; headers follow their rows. */
    private fun filter(query: String) {
        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
        val visibleHeaders = HashSet<TextView>()
        var any = false
        for (r in searchRows) {
            val match = words.all { r.text.contains(it) }
            r.view.visibility = if (match) View.VISIBLE else View.GONE
            if (match) { visibleHeaders.add(r.header); any = true }
        }
        for (h in searchRows.map { it.header }.toSet()) h.visibility = if (h in visibleHeaders) View.VISIBLE else View.GONE
        val toolsMatch = words.isEmpty() || words.all { TOOLS_TEXT.contains(it) }
        toolsHeader.visibility = if (toolsMatch) View.VISIBLE else View.GONE
        toolsView.visibility = if (toolsMatch) View.VISIBLE else View.GONE
        noMatches.visibility = if (any || toolsMatch) View.GONE else View.VISIBLE
        scroll.scrollTo(0, 0)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    // ── Layout ──────────────────────────────────────────────────────────────

    private fun toolbar() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(BAR)
        // Keep clear of BuddyOS's floating menu (top-left) and close (top-right) buttons.
        setPadding(dp(128), dp(10), dp(128), dp(10))
        addView(TextView(context).apply {
            text = "Settings"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(button("Cancel") { finish() })
        addView(button("Save") { if (saveAll()) finish() })
    }

    private fun sectionHeader(title: String) = TextView(this).apply {
        text = title
        setTextColor(ACCENT)
        textSize = 19f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(24), 0, dp(6))
    }

    private fun row(setting: Setting<*>): View {
        val field = createField(setting)
        fields[setting] = field
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line.addView(TextView(this).apply {
            text = setting.label
            setTextColor(TEXT)
            textSize = 16f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.45f))
        val multiline = setting is TextSetting && setting.multiline
        if (!multiline) {
            line.addView(field.view, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.55f))
            row.addView(line)
        } else {
            row.addView(line)
            row.addView(field.view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val help = buildString {
            append(setting.help)
            when (setting) {
                is IntSetting -> append(sep(this)).append("Range ${setting.min}–${setting.max}. Default ${setting.default}.")
                is FloatSetting -> append(sep(this)).append("Range ${setting.min}–${setting.max}. Default ${setting.default}.")
                else -> {}
            }
        }
        if (help.isNotBlank()) row.addView(TextView(this).apply {
            text = help
            setTextColor(HINT)
            textSize = 13f
        })
        return row
    }

    private fun sep(sb: StringBuilder) = if (sb.isEmpty()) "" else " "

    private fun toolButtons() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button("Import from TeamChatBuddy") { importTeamChatBuddy() })
            addView(button("Test AI") { testAi() })
            addView(button("Reset all to defaults") { confirmReset() })
        })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button("Check knowledge folder") { checkKnowledge() })
            addView(button("Add files to knowledge folder…") { pickKnowledgeFiles() })
        })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button("🎤 Microphone test / restart speech input") {
                if (saveAll()) { setResult(RESULT_MIC_PANEL); finish() }
            })
        })
    }

    // ── Knowledge folder ────────────────────────────────────────────────────

    private fun knowledgeDir() = java.io.File(
        (fields[Settings.KNOW_DIR]?.read() as? String)?.trim().orEmpty().ifEmpty { Settings.KNOW_DIR.default })

    private fun hasStorage(): Boolean {
        val perms = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return true
        requestPermissions(missing.toTypedArray(), REQ_STORAGE_KNOW)
        toast("Allow storage access, then tap the button again")
        return false
    }

    private fun checkKnowledge() {
        if (!hasStorage()) return
        val dir = knowledgeDir()
        worker.execute {
            val made = !dir.exists() && dir.mkdirs()
            val kb = KnowledgeBase({ dir })
            val status = kb.status()
            val listing = if (dir.isDirectory) kb.listFiles("") else ""
            main.post {
                if (isFinishing) return@post
                AlertDialog.Builder(this)
                    .setTitle("Knowledge folder")
                    .setMessage((if (made) "Created ${dir.path}\n\n" else "") + status + "\n\n" + listing.take(3000))
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun pickKnowledgeFiles() {
        if (!hasStorage()) return
        val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK)
        } catch (e: Exception) {
            toast("No file picker on this device. Copy files with: adb push <file> ${knowledgeDir().path}/")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<android.net.Uri>()
        data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri) }
        data.data?.let { if (uris.isEmpty()) uris.add(it) }
        val dir = knowledgeDir()
        worker.execute {
            dir.mkdirs()
            val copied = ArrayList<String>()
            val skipped = ArrayList<String>()
            for (uri in uris) {
                val name = displayName(uri) ?: "file_${System.currentTimeMillis()}.txt"
                val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                val target = java.io.File(dir, safe)
                if (!KnowledgeBase.isText(target)) { skipped.add(name); continue }
                try {
                    contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { input.copyTo(it) } }
                    copied.add(safe)
                } catch (e: Exception) {
                    skipped.add("$name (${e.message})")
                }
            }
            main.post {
                toast("Copied ${copied.size} file(s) to ${dir.path}" +
                    if (skipped.isNotEmpty()) ". Skipped (not text): ${skipped.joinToString()}" else "")
            }
        }
    }

    private fun displayName(uri: android.net.Uri): String? = try {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) { null }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        setOnClickListener { onClick() }
    }

    // ── Fields ──────────────────────────────────────────────────────────────

    private fun createField(setting: Setting<*>): Field = when (setting) {
        is BoolSetting -> object : Field {
            val sw = Switch(this@SettingsActivity).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
            override val view: View = sw
            override fun load(value: Any?) { sw.isChecked = value as Boolean }
            override fun read() = sw.isChecked
        }
        is ChoiceSetting -> object : Field {
            val spinner = Spinner(this@SettingsActivity).apply {
                adapter = ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_dropdown_item,
                    setting.options.map { it.second })
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                        (v as? TextView)?.setTextColor(TEXT)
                    }
                    override fun onNothingSelected(p: AdapterView<*>?) {}
                }
            }
            override val view: View = spinner
            override fun load(value: Any?) {
                spinner.setSelection(setting.options.indexOfFirst { it.first == value }.coerceAtLeast(0))
            }
            override fun read() = setting.options[spinner.selectedItemPosition.coerceAtLeast(0)].first
        }
        is IntSetting -> numberField(false) { text ->
            text.toIntOrNull()?.takeIf { it in setting.min..setting.max }
        }
        is FloatSetting -> numberField(true) { text ->
            text.toFloatOrNull()?.takeIf { it >= setting.min && it <= setting.max }
        }
        is TextSetting -> textField(setting)
    }

    private fun numberField(decimal: Boolean, parse: (String) -> Any?) = object : Field {
        val edit = styledEdit().apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or
                (if (decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0)
        }
        override val view: View = edit
        override fun load(value: Any?) { edit.setText(value.toString()); edit.error = null }
        override fun read(): Any? {
            val v = parse(edit.text.toString().trim())
            edit.error = if (v == null) "Out of range" else null
            return v
        }
    }

    private fun textField(setting: TextSetting): Field {
        val edit = styledEdit().apply {
            inputType = when {
                setting.multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                setting.secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            if (setting.multiline) { minLines = 3; gravity = Gravity.TOP or Gravity.START }
        }
        val container: View = if (!setting.secret) edit else LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(CheckBox(context).apply {
                text = "Show"
                setTextColor(HINT)
                setOnCheckedChangeListener { _, show ->
                    edit.inputType = InputType.TYPE_CLASS_TEXT or
                        if (show) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
                    edit.setSelection(edit.text.length)
                }
            })
        }
        return object : Field {
            override val view = container
            override fun load(value: Any?) {
                edit.setText(value as String)
                edit.hint = if (settings.isUnreadable(setting)) "Can't read the saved key. Enter it again." else null
            }
            override fun read() = edit.text.toString().let { if (setting.multiline) it.trim() else it.trim() }
        }
    }

    private fun styledEdit() = EditText(this).apply {
        // Keep the settings visible while typing (landscape keyboards default to full-screen).
        imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
        setTextColor(TEXT)
        setHintTextColor(HINT)
        textSize = 16f
        setSingleLine(false)
    }

    // ── Load / save ─────────────────────────────────────────────────────────

    private fun loadAll() {
        for ((setting, field) in fields) field.load(settings[setting])
        val unreadable = fields.keys.filter { settings.isUnreadable(it) }
        if (unreadable.isNotEmpty()) toast("Can't read the saved ${labels(unreadable)}. Enter it again, then tap Save.")
    }

    private fun labels(settings: List<Setting<*>>) = settings.joinToString(" and ") { it.label }

    private fun saveAll(): Boolean {
        val values = HashMap<Setting<*>, Any>()
        var firstBad: Setting<*>? = null
        for ((setting, field) in fields) {
            val v = field.read()
            if (v == null) { if (firstBad == null) firstBad = setting } else values[setting] = v
        }
        if (firstBad != null) {
            toast("Fix \"${firstBad.label}\" first")
            fields[firstBad]?.view?.requestFocus()
            return false
        }
        val failed = settings.save(values)
        if (failed.isNotEmpty()) {
            toast("Couldn't encrypt the ${labels(failed)}, so it wasn't saved. Other settings were. Tap Save to try again.")
            fields[failed.first()]?.view?.requestFocus()
            return false
        }
        toast("Settings saved")
        return true
    }

    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle("Reset all settings?")
            .setMessage("Every setting, including API keys, goes back to its default.")
            .setPositiveButton("Reset") { _, _ ->
                settings.resetAll()
                loadAll()
                toast("Defaults restored")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Tools ───────────────────────────────────────────────────────────────

    private fun importTeamChatBuddy() {
        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingImport = true
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), REQ_STORAGE)
            return
        }
        val tcb = try {
            TeamChatBuddyConfig.load()
        } catch (e: Exception) {
            toast("Import failed: ${e.message}")
            return
        }
        val base = tcb.baseUrl.trimEnd('/')
        val isOpenAi = base.isBlank() || base.contains("api.openai.com")
        if (isOpenAi) {
            fields[Settings.AI_PROVIDER]?.load("openai")
            if (tcb.apiKey.isNotBlank()) fields[Settings.OPENAI_KEY]?.load(tcb.apiKey)
            if (tcb.model.isNotBlank()) fields[Settings.OPENAI_MODEL]?.load(tcb.model)
        } else {
            fields[Settings.AI_PROVIDER]?.load("litellm")
            fields[Settings.LITELLM_URL]?.load(base)
            if (tcb.apiKey.isNotBlank()) fields[Settings.LITELLM_KEY]?.load(tcb.apiKey)
            if (tcb.model.isNotBlank()) fields[Settings.LITELLM_MODEL]?.load(tcb.model)
        }
        tcb.temperature?.let { fields[Settings.TEMPERATURE]?.load(it.coerceIn(0f, 2f)) }
        fields[Settings.CHAT_PATH]?.load(tcb.chatPath(Settings.CHAT_PATH.default))
        val keyNote = if (tcb.apiKey.length > 4) "key …${tcb.apiKey.takeLast(4)}" else "no key"
        toast("Imported ${tcb.model.ifBlank { "model?" }}, $keyNote. Tap Save to keep.")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE && pendingImport) {
            pendingImport = false
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) importTeamChatBuddy()
            else toast("Storage permission is needed to read TeamChatBuddy's file")
        }
    }

    private fun testAi() {
        if (!saveAll()) return
        val dialog = AlertDialog.Builder(this)
            .setTitle("Testing AI…")
            .setMessage("Sending a test question.")
            .setPositiveButton("OK", null)
            .show()
        worker.execute {
            val result = runCatching {
                val config = LlmConfig.from(settings)
                val reply = LlmClient.complete(config, emptyList(), "Say hello in one short sentence.")
                "${config.providerLabel} · ${config.model}\n${config.url}\n\nReply: $reply"
            }
            main.post {
                if (isFinishing) return@post
                dialog.setTitle(if (result.isSuccess) "AI works" else "AI test failed")
                dialog.setMessage(result.getOrElse { it.message ?: it.javaClass.simpleName })
            }
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        const val EXTRA_SEARCH = "focus_search"
        /** Result asking MainActivity to open the microphone panel. */
        const val RESULT_MIC_PANEL = 7
        private const val TOOLS_TEXT = "tools import teamchatbuddy test ai reset defaults knowledge folder files add " +
            "microphone mic test restart speech input listening troubleshoot"
        private const val REQ_STORAGE = 41
        private const val REQ_STORAGE_KNOW = 43
        private const val REQ_PICK = 44
        private val BG = Color.parseColor("#FF14171C")
        private val BAR = Color.parseColor("#FF1F2630")
        private val TEXT = Color.parseColor("#FFECEFF4")
        private val HINT = Color.parseColor("#FF98A2B3")
        private val ACCENT = Color.parseColor("#FF4FC3F7")
    }
}
