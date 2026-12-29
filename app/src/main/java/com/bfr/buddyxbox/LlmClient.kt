package com.bfr.buddyxbox

import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Properties

/** Where and how to send a chat request. Built from settings by [LlmConfig.from]. */
data class LlmConfig(
    val url: String,
    val apiKey: String,
    val model: String,
    val temperature: Float,
    val maxTokens: Int,
    val systemPrompt: String,
    val timeoutMs: Int,
    val providerLabel: String,
) {
    /** Leaves the key out, so logging a config can't leak it. */
    override fun toString() = "LlmConfig($providerLabel, $model, $url)"

    /** [text] without the key. Servers and the HTTP stack may quote it in errors, which get logged. */
    fun redact(text: String): String = if (apiKey.isBlank()) text else text.replace(apiKey, "[key]")

    /** Rejects a key that can't go in a header; Android's HTTP stack would throw an error quoting all of it. */
    fun checkKey() {
        if (apiKey.any { it !in '!'..'~' })
            throw IOException("The API key contains a space or unusual character — enter it again in Settings")
    }

    companion object {
        /** @throws IOException when the provider can't be configured (missing key/file). */
        fun from(settings: AppSettings): LlmConfig {
            val path = settings[Settings.CHAT_PATH]
            val timeout = settings[Settings.HTTP_TIMEOUT_S] * 1000
            val temperature = settings[Settings.TEMPERATURE]
            val maxTokens = settings[Settings.MAX_TOKENS]
            val prompt = settings.text(Settings.SYSTEM_PROMPT)
            return when (settings[Settings.AI_PROVIDER]) {
                "litellm" -> LlmConfig(
                    joinUrl(settings[Settings.LITELLM_URL], path), savedKey(settings, Settings.LITELLM_KEY),
                    settings[Settings.LITELLM_MODEL].trim(), temperature, maxTokens, prompt, timeout, "LiteLLM",
                )
                "teamchatbuddy" -> {
                    val tcb = TeamChatBuddyConfig.load()
                    if (tcb.apiKey.isBlank()) throw IOException("TeamChatBuddy config has no openAI_API_Key")
                    val lang = settings[Settings.LANGUAGE].substringBefore('-')
                    val tcbPrompt = if (settings[Settings.USE_TCB_PROMPT]) tcb.header(lang) else null
                    LlmConfig(
                        joinUrl(tcb.baseUrl.ifBlank { OPENAI_BASE }, tcb.chatPath(path)), tcb.apiKey,
                        tcb.model.ifBlank { "gpt-4o-mini" }, tcb.temperature ?: temperature, maxTokens,
                        tcbPrompt?.takeIf { it.isNotBlank() } ?: prompt, timeout, "TeamChatBuddy config",
                    )
                }
                else -> {
                    val key = savedKey(settings, Settings.OPENAI_KEY)
                    if (key.isBlank()) throw IOException("No OpenAI API key — set it in Settings")
                    LlmConfig(joinUrl(OPENAI_BASE, path), key, settings[Settings.OPENAI_MODEL].trim(),
                        temperature, maxTokens, prompt, timeout, "OpenAI")
                }
            }
        }

        private fun savedKey(settings: AppSettings, setting: TextSetting): String {
            if (settings.isUnreadable(setting))
                throw IOException("Can't read the saved ${setting.label} — enter it again in Settings")
            return settings[setting].trim()
        }

        const val OPENAI_BASE = "https://api.openai.com"

        fun joinUrl(base: String, path: String): String {
            val b = base.trim().trimEnd('/')
            val p = path.trim()
            if (p.isEmpty()) return b
            // Avoid ".../v1/v1/chat/completions" when the base already ends in /v1.
            if (b.endsWith("/v1") && p.startsWith("/v1/")) return b + p.removePrefix("/v1")
            return b + (if (p.startsWith("/")) p else "/$p")
        }
    }
}

/**
 * Minimal OpenAI-compatible Chat Completions client (OpenAI, LiteLLM, and most local servers).
 * Blocking; call it off the main thread.
 */
object LlmClient {

    /** Functions the model may call, e.g. [KnowledgeBase.tools]. */
    interface Tools {
        fun definitions(): JSONArray
        fun run(name: String, argsJson: String): String
    }

    /**
     * @param history alternating (user, assistant) pairs, oldest first
     * @param context extra system text (e.g. matching notes), or null
     * @param tools   functions the model may call; up to [MAX_TOOL_ROUNDS] rounds
     * @param onTool  called (on this thread) before each tool runs, for status display
     */
    fun complete(
        config: LlmConfig,
        history: List<Pair<String, String>>,
        question: String,
        context: String? = null,
        tools: Tools? = null,
        onTool: (String) -> Unit = {},
    ): String {
        val messages = JSONArray()
        if (config.systemPrompt.isNotBlank()) messages.put(message("system", config.systemPrompt))
        if (!context.isNullOrBlank()) messages.put(message("system", context))
        for ((q, a) in history) {
            messages.put(message("user", q))
            messages.put(message("assistant", a))
        }
        messages.put(message("user", question))

        val body = JSONObject()
            .put("model", config.model)
            .put("messages", messages)
            .put("temperature", config.temperature.toDouble())
            .put("max_tokens", config.maxTokens)
        if (tools != null) body.put("tools", tools.definitions())

        for (round in 0..MAX_TOOL_ROUNDS) {
            if (round == MAX_TOOL_ROUNDS) body.remove("tools")  // force a final answer
            val reply = message(postWithFallback(config, body))
            val calls = reply.optJSONArray("tool_calls")
            if (calls == null || calls.length() == 0 || tools == null) {
                val content = reply.optString("content").takeUnless { reply.isNull("content") }.orEmpty()
                if (content.isBlank()) throw IOException("Empty reply")
                return forSpeech(content)
            }
            messages.put(reply)
            for (i in 0 until calls.length()) {
                val call = calls.getJSONObject(i)
                val fn = call.optJSONObject("function") ?: continue
                val name = fn.optString("name")
                onTool(name)
                val result = tools.run(name, fn.optString("arguments"))
                messages.put(JSONObject().put("role", "tool").put("tool_call_id", call.optString("id"))
                    .put("content", result.take(MAX_TOOL_RESULT)))
            }
        }
        throw IOException("No answer after tool calls")
    }

    /** Posts, retrying once with adjusted fields when the server rejects some of them. */
    private fun postWithFallback(config: LlmConfig, body: JSONObject): String {
        return try {
            post(config, body)
        } catch (e: HttpError) {
            if (e.code != 400) throw e
            var changed = false
            // Newer OpenAI models reject max_tokens / custom temperature; switch to the newer fields.
            if (e.body.contains("max_tokens") || e.body.contains("temperature")) {
                if (body.has("max_tokens")) {
                    body.remove("max_tokens")
                    body.put("max_completion_tokens", config.maxTokens)
                }
                body.remove("temperature")
                changed = true
            }
            // Models without function calling: drop the tools and answer from context only.
            if (body.has("tools") && (e.body.contains("tool", ignoreCase = true) || e.body.contains("function", ignoreCase = true))) {
                body.remove("tools")
                changed = true
            }
            if (!changed) throw e
            post(config, body)
        }
    }

    private const val MAX_TOOL_ROUNDS = 4
    private const val MAX_TOOL_RESULT = 12000

    class HttpError(val code: Int, val body: String) :
        IOException("HTTP $code: ${extractError(body)}")

    private fun message(role: String, content: String) = JSONObject().put("role", role).put("content", content)

    private fun post(config: LlmConfig, body: JSONObject): String {
        config.checkKey()
        val connection = URL(config.url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = config.timeoutMs
            connection.readTimeout = config.timeoutMs
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            if (config.apiKey.isNotBlank()) connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw HttpError(code, config.redact(text))
            return text
        } finally {
            connection.disconnect()
        }
    }

    /** The assistant message from a Chat Completions response. */
    private fun message(response: String): JSONObject {
        val choice = JSONObject(response).optJSONArray("choices")?.optJSONObject(0)
            ?: throw IOException("No choices in response")
        return choice.optJSONObject("message") ?: throw IOException("No message in response")
    }

    /** Strips markdown so TTS doesn't read out symbols. */
    fun forSpeech(text: String): String = text
        .replace(Regex("```[\\s\\S]*?```"), " ")
        .replace(Regex("[*_#`>]+"), "")
        .replace(Regex("^\\s*[-•]\\s+", RegexOption.MULTILINE), "")
        .replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
        .replace(Regex("\\s+"), " ")
        .trim()

    fun extractError(body: String): String = try {
        JSONObject(body).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: body.take(200)
    } catch (e: Exception) {
        body.take(200)
    }
}

/** Reads the chat settings out of TeamChatBuddy's own config file on the robot. */
class TeamChatBuddyConfig private constructor(private val props: Properties) {
    val baseUrl: String get() = props.getProperty("ChatGPT_url", "").trim()
    val apiEndpoint: String get() = props.getProperty("ChatGPT_ApiEndpoint", "").trim()
    val model: String get() = props.getProperty("Model", "").trim()
    val apiKey: String get() = props.getProperty("openAI_API_Key", "").trim()
    val temperature: Float? get() = props.getProperty("Temperature")?.trim()?.toFloatOrNull()

    fun header(lang: String): String? = props.getProperty("Chatgpt_Header_$lang")?.trim()

    /** This client speaks Chat Completions; TeamChatBuddy may be set to the Responses API. */
    fun chatPath(fallback: String): String =
        apiEndpoint.takeIf { it.endsWith("/chat/completions") } ?: fallback

    companion object {
        val FILE: File get() = File(Environment.getExternalStorageDirectory(), "TeamChatBuddy/TeamChatBuddy.properties")
        const val PACKAGE = "com.robotique.aevaweb.teamchatbuddy"

        fun load(): TeamChatBuddyConfig {
            val file = FILE
            if (!file.canRead()) throw IOException("Can't read ${file.path} (storage permission?)")
            val props = Properties()
            InputStreamReader(file.inputStream(), Charsets.UTF_8).use { props.load(it) }
            return TeamChatBuddyConfig(props)
        }
    }
}
