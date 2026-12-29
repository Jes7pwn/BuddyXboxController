package com.bfr.buddyxbox

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.ln

/**
 * A folder of text files on the SD card used as Knowi's database.
 *
 *  - [search]: keyword search (TF-IDF over ~800-character chunks), used to add matching notes to each question.
 *  - [tools] / [runTool]: read-only list/search/read functions for the AI (OpenAI tool calling), sandboxed to
 *    the folder: paths are canonicalized and anything outside the root is refused.
 *
 * The index is rebuilt lazily when the folder's contents change. Thread-safe.
 */
class KnowledgeBase(private val rootProvider: () -> File, private val maxReadProvider: () -> Int = { 6000 }) {

    data class Chunk(val file: String, val text: String, val terms: Map<String, Int>)
    data class Hit(val file: String, val text: String, val score: Double)

    private var signature = ""
    private var chunks: List<Chunk> = emptyList()
    private var docFreq: Map<String, Int> = emptyMap()

    val root: File get() = rootProvider()

    @Synchronized
    fun status(): String {
        val dir = root
        if (!dir.isDirectory) return "Folder ${dir.path} not found"
        if (!dir.canRead()) return "Can't read ${dir.path} (storage permission?)"
        refresh()
        return "${files().size} files, ${chunks.size} sections in ${dir.path}"
    }

    /** Rebuilds the index if files were added, removed or changed. */
    @Synchronized
    fun refresh(force: Boolean = false) {
        val list = files()
        val sig = list.joinToString("|") { "${it.path}:${it.length()}:${it.lastModified()}" }
        if (!force && sig == signature) return
        signature = sig
        val built = ArrayList<Chunk>()
        for (f in list) {
            val text = try { f.readText(Charsets.UTF_8) } catch (e: Exception) { continue }
            for (piece in chunk(text)) built.add(Chunk(relative(f), piece, termCounts(piece)))
        }
        chunks = built
        val df = HashMap<String, Int>()
        for (c in built) for (t in c.terms.keys) df[t] = (df[t] ?: 0) + 1
        docFreq = df
    }

    @Synchronized
    fun search(query: String, k: Int): List<Hit> {
        refresh()
        val q = tokenize(query).filter { it !in STOP_WORDS }.toSet()
        if (q.isEmpty() || chunks.isEmpty()) return emptyList()
        val n = chunks.size.toDouble()
        return chunks.map { c ->
            var score = 0.0
            for (t in q) {
                val tf = c.terms[t] ?: continue
                score += (1 + ln(tf.toDouble())) * ln(1 + n / (docFreq[t] ?: 1))
            }
            Hit(c.file, c.text, score)
        }.filter { it.score > 0 }.sortedByDescending { it.score }.take(k)
    }

    // ── AI tools ────────────────────────────────────────────────────────────

    /** OpenAI "tools" array describing the read-only functions. */
    fun tools(): JSONArray = JSONArray()
        .put(tool("list_knowledge_files", "List the files in Knowi's knowledge folder (or a subfolder).",
            JSONObject().put("folder", JSONObject().put("type", "string")
                .put("description", "Subfolder relative to the knowledge folder; empty for the top level."))))
        .put(tool("search_knowledge", "Keyword search across all knowledge files. Returns the best matching passages.",
            JSONObject().put("query", JSONObject().put("type", "string")), required = "query"))
        .put(tool("read_knowledge_file", "Read a text file from the knowledge folder.",
            JSONObject()
                .put("path", JSONObject().put("type", "string").put("description", "Path relative to the knowledge folder"))
                .put("offset", JSONObject().put("type", "integer").put("description", "Character offset to start from")),
            required = "path"))

    /** Runs one tool call; always returns text for the model (errors included). */
    fun runTool(name: String, argsJson: String): String = try {
        val args = if (argsJson.isBlank()) JSONObject() else JSONObject(argsJson)
        when (name) {
            "list_knowledge_files" -> listFiles(args.optString("folder", ""))
            "search_knowledge" -> search(args.optString("query"), 5).joinToString("\n\n") { "[${it.file}]\n${it.text}" }
                .ifEmpty { "No matches." }
            "read_knowledge_file" -> readFile(args.optString("path"), args.optInt("offset", 0))
            else -> "Unknown tool $name"
        }
    } catch (e: Exception) {
        "Error: ${e.message}"
    }

    fun listFiles(folder: String): String {
        val dir = resolve(folder) ?: return "Not allowed: outside the knowledge folder."
        if (!dir.isDirectory) return "No such folder."
        val entries = dir.listFiles()?.sortedBy { it.name.lowercase() } ?: return "Can't read the folder."
        return entries.take(MAX_LIST).joinToString("\n") {
            if (it.isDirectory) "${relative(it)}/" else "${relative(it)}  (${it.length()} bytes)"
        }.ifEmpty { "The folder is empty." }
    }

    fun readFile(path: String, offset: Int): String {
        val f = resolve(path) ?: return "Not allowed: outside the knowledge folder."
        if (!f.isFile) return "No such file."
        if (!isText(f)) return "Only text files can be read."
        val text = f.readText(Charsets.UTF_8)
        val start = offset.coerceIn(0, text.length)
        val end = (start + maxReadProvider()).coerceAtMost(text.length)
        val more = if (end < text.length) "\n…[${text.length - end} more characters; read again with offset=$end]" else ""
        return text.substring(start, end) + more
    }

    /** Resolves [path] under the root, or null if it escapes the root. */
    fun resolve(path: String): File? {
        val base = root.canonicalFile
        val target = File(base, path.trim().trimStart('/', '\\')).canonicalFile
        return if (target == base || target.path.startsWith(base.path + File.separator)) target else null
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private fun files(): List<File> {
        val dir = root
        if (!dir.isDirectory) return emptyList()
        return dir.walkTopDown().maxDepth(4)
            .filter { it.isFile && isText(it) && it.length() <= MAX_FILE_BYTES && !it.name.startsWith(".") }
            .take(MAX_FILES).toList()
    }

    private fun relative(f: File) = f.canonicalFile.relativeTo(root.canonicalFile).path.replace('\\', '/')

    private fun tool(name: String, description: String, props: JSONObject, required: String? = null): JSONObject {
        val params = JSONObject().put("type", "object").put("properties", props)
        if (required != null) params.put("required", JSONArray().put(required))
        return JSONObject().put("type", "function").put("function",
            JSONObject().put("name", name).put("description", description).put("parameters", params))
    }

    companion object {
        private const val MAX_FILES = 300
        private const val MAX_FILE_BYTES = 2_000_000L
        private const val MAX_LIST = 200
        private const val CHUNK_CHARS = 800
        val TEXT_EXTENSIONS = setOf("txt", "md", "csv", "tsv", "json", "xml", "html", "htm", "log", "properties")
        private val STOP_WORDS = setOf(
            "the", "a", "an", "and", "or", "of", "to", "in", "on", "for", "is", "are", "was", "were", "be", "it",
            "what", "who", "when", "where", "how", "why", "which", "do", "does", "did", "can", "you", "me", "my",
            "your", "i", "we", "us", "our", "about", "tell", "please", "with", "at", "by", "from", "this", "that",
            "there", "is", "has", "have",
        )

        fun isText(f: File) = f.extension.lowercase() in TEXT_EXTENSIONS

        fun tokenize(text: String): List<String> =
            Regex("[\\p{L}\\p{N}]+").findAll(text.lowercase()).map { it.value }.filter { it.length > 1 }.toList()

        fun termCounts(text: String): Map<String, Int> {
            val m = HashMap<String, Int>()
            for (t in tokenize(text)) if (t !in STOP_WORDS) m[t] = (m[t] ?: 0) + 1
            return m
        }

        /** Splits on blank lines and packs paragraphs into ~[CHUNK_CHARS] pieces; long paragraphs are cut. */
        fun chunk(text: String): List<String> {
            val out = ArrayList<String>()
            val sb = StringBuilder()
            for (para in text.split(Regex("\\n\\s*\\n"))) {
                var p = para.trim()
                if (p.isEmpty()) continue
                while (p.length > CHUNK_CHARS) {
                    if (sb.isNotEmpty()) { out.add(sb.toString()); sb.clear() }
                    out.add(p.substring(0, CHUNK_CHARS))
                    p = p.substring(CHUNK_CHARS)
                }
                if (sb.length + p.length > CHUNK_CHARS && sb.isNotEmpty()) { out.add(sb.toString()); sb.clear() }
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append(p)
            }
            if (sb.isNotEmpty()) out.add(sb.toString())
            return out
        }
    }
}
