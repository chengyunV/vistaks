package com.vistaks.tv.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.Locale
import java.util.regex.Pattern

/*
 * The diagnostic sanitizer (ADR-0105 §D 淨化規則), the TV shell's copy of four: app/src/diagnostics/sanitize.ts,
 * electron/diagnostics-sanitize.js and core/diagnostics.py follow the same rules, and all four are pinned by the
 * repository's scripts/fixtures/diagnostic_sanitize.json (DiagnosticSanitizerTest reads it).
 *
 * The sanitizer is the second line. The first is the catalog (DiagnosticCatalog, generated from
 * app/src/diagnostics/catalog.json): what an event may record at all. A title or a name that reads like ordinary
 * words passes through here unchanged, so such a value must never be handed to DiagnosticLog in the first place.
 *
 * Pure: no Android types, no I/O, deterministic. The patterns avoid \b, \w, \d and \s, whose meaning differs
 * between the JVM and Android's ICU regex engine (Unicode there, ASCII here and in JavaScript).
 */

/** A video an event is about: `{ provider, id?, hidden? }`. */
internal data class DiagnosticVideo(val provider: String, val id: String? = null, val hidden: Boolean = false)

/** One sanitized event (ADR-0105 §D); [json] is its one-line JSON, keys in the contract's order. */
internal data class DiagnosticEvent(
    val seq: Long,
    val at: String,
    val env: String,
    val level: String,
    val cat: String,
    val code: String,
    val msg: String? = null,
    val data: Map<String, Any>? = null,
    val video: DiagnosticVideo? = null,
    val count: Long? = null,
    val stack: List<String>? = null,
) {
    val json: String by lazy {
        val out = StringBuilder(160)
        out.append("{\"v\":1,\"seq\":").append(seq)
        out.append(",\"at\":").append(DiagnosticJson.quote(at))
        out.append(",\"env\":").append(DiagnosticJson.quote(env))
        out.append(",\"level\":").append(DiagnosticJson.quote(level))
        out.append(",\"cat\":").append(DiagnosticJson.quote(cat))
        out.append(",\"code\":").append(DiagnosticJson.quote(code))
        if (msg != null) out.append(",\"msg\":").append(DiagnosticJson.quote(msg))
        if (data != null) out.append(",\"data\":").append(DiagnosticJson.objectOf(data))
        if (video != null) {
            out.append(",\"video\":{\"provider\":").append(DiagnosticJson.quote(video.provider))
            if (video.id != null) out.append(",\"id\":").append(DiagnosticJson.quote(video.id))
            if (video.hidden) out.append(",\"hidden\":true")
            out.append('}')
        }
        if (count != null) out.append(",\"count\":").append(count)
        if (stack != null) out.append(",\"stack\":").append(stack.joinToString(",", "[", "]") { DiagnosticJson.quote(it) })
        out.append('}').toString()
    }
}

/** The few JSON writes the log needs, in a fixed key order (org.json's JVM build does not keep insertion order). */
internal object DiagnosticJson {
    fun quote(value: String): String {
        val out = StringBuilder(value.length + 2).append('"')
        for (char in value) {
            when {
                char == '"' -> out.append("\\\"")
                char == '\\' -> out.append("\\\\")
                char == '\n' -> out.append("\\n")
                char == '\r' -> out.append("\\r")
                char == '\t' -> out.append("\\t")
                char < ' ' || char == ' ' || char == ' ' -> out.append(String.format(Locale.ROOT, "\\u%04x", char.code))
                else -> out.append(char)
            }
        }
        return out.append('"').toString()
    }

    /** A finite number as JavaScript prints it for the integers we keep (no `.0`). */
    fun number(value: Number): String = when (value) {
        is Int, is Long, is Short, is Byte -> value.toLong().toString()
        else -> {
            val double = value.toDouble()
            if (double == Math.rint(double) && Math.abs(double) < 9.007199254740991E15) double.toLong().toString() else double.toString()
        }
    }

    fun value(value: Any): String = when (value) {
        is String -> quote(value)
        is Boolean -> value.toString()
        is Number -> number(value)
        else -> quote(value.toString())
    }

    fun objectOf(map: Map<String, Any>): String =
        map.entries.joinToString(",", "{", "}") { (key, value) -> quote(key) + ":" + value(value) }
}

internal object DiagnosticSanitizer {
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

    /** A message longer than this is cut before the rules run (the output is at most msgMax anyway). */
    private const val INPUT_MAX_CHARS = 8192

    /* ---- text ------------------------------------------------------------------------------------------------ */

    /** Line breaks and tabs become a space. */
    private val LINE_CONTROLS = Regex("[\\t\\n\\u000B\\f\\r\\u0085\\u2028\\u2029]")
    /** The other C0 / C1 controls, DEL, and the invisible format characters (zero-width, bidi overrides, BOM). */
    private val INVISIBLE = Regex("[\\u0000-\\u0008\\u000E-\\u001F\\u007F-\\u0084\\u0086-\\u009F\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2064\\u2066-\\u2069\\uFEFF]")
    private val SPACES = Regex(" {2,}")

    /** A value that begins right after one of these extends to the same quote again. */
    private const val QUOTES = "'\"`"
    /** Where an unquoted URI-like value ends. */
    private const val URI_END = " \"'<>`"
    /** Where an unquoted path ends: characters no Windows file name can hold. A space does not end it. */
    private const val PATH_END = "\"<>|?*:"
    /** Where an unquoted file: URL ends: as a path, but a drive letter's colon is part of it. */
    private const val FILE_URI_END = "\"<>|?*`"
    /** Where a query or fragment that a run carries ends, at the latest. */
    private const val QUERY_END = "\"'<>`"

    /** JavaScript's `iu` flags: case-insensitive with Unicode simple case folding. */
    private const val IU = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE

    /** V8's JSON.parse error repeats the text it could not parse: `…, "<the text>" is not valid JSON`. */
    private val JSON_ECHO = Regex("\"(?:[^\"\\\\]|\\\\.)*\"(\\.\\.\\.)? is not valid JSON")
    /** `data:`, `blob:` followed by something, and a browser partition: always `<path>`. */
    private val LOCAL_SCHEME = Pattern.compile("(?<![A-Za-z0-9+.-])(?:(?:data|blob):(?=[^ \"'<>`])|persist:vistaks-)", IU)
    /** `file:` followed by something: `<path>`, running past spaces like a drive path. */
    private val FILE_SCHEME = Pattern.compile("(?<![A-Za-z0-9+.-])file:(?=[^ \"'<>`])", IU)
    /** Any `scheme://`. */
    private val URL_SCHEME = Pattern.compile("(?<![A-Za-z0-9+.-])[A-Za-z][A-Za-z0-9+.-]{1,31}://")
    /** A Windows drive path (or a drive-relative `C:dir\x`), a UNC path (`\\` or `//`), a POSIX absolute path of two
        segments or more, a `~/` path, or a relative word that holds a backslash — each only where a path can begin. */
    private val PATH_START = Pattern.compile(
        "(?<![A-Za-z0-9])[A-Za-z]:[\\\\/]" +
            "|(?<![A-Za-z0-9])[A-Za-z]:(?=[^ \"'<>|?*:\\\\/`]+\\\\)" +
            "|(?<!\\\\)\\\\\\\\(?=[^\\\\ ])" +
            "|(?:^|(?<=[ '\"`(\\[=,;]))(?://[^/ \"'<>|?*:`]+/|/[^/ \"'<>|?*:`]+/|~[\\\\/]|[^ \"'<>|?*:\\\\`/]+\\\\(?=[^ \\\\]))",
    )
    /** A host without a scheme (a name with a top-level domain, an IPv4 address, localhost or a bracketed IPv6
        address), with or without a port, followed by a path, a query or a fragment: `youtube.com/@name`,
        `127.0.0.1:8791/api`, `www.example.org?q=`. */
    private val HOST_START = Pattern.compile(
        "(?<![A-Za-z0-9@._%+-])(?:(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,24}" +
            "|[0-9]{1,3}(?:\\.[0-9]{1,3}){3}|localhost|\\[[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*\\])(?::[0-9]{1,5})?(?=[/?#])",
    )
    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,24}")
    /** A local file's, a local folder's or a scene's unsalted id (sha1 of a path, 16 hex), and a saved scene's id
        (`scene:mvs-…`). */
    private val LOCAL_ID = Regex("(?<![A-Za-z0-9_])(?:(?:local-folder|local|scene):[0-9a-f]{16}|scene:mvs-[A-Za-z0-9]{1,40})(?![A-Za-z0-9_])")
    private val UUID = Regex("(?<![A-Za-z0-9_])[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}(?![A-Za-z0-9_])")
    private val JWT = Regex("(?<![A-Za-z0-9_])eyJ[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]*")
    private val TOKEN = Regex("(?<![A-Za-z0-9+/_=-])[A-Za-z0-9+/_-]{${DiagnosticCatalog.TOKEN_MIN_LENGTH},}={0,2}(?![A-Za-z0-9+/_=-])")
    private val HAS_LETTER = Regex("[A-Za-z]")
    private val HAS_DIGIT = Regex("[0-9]")
    /** A word that ends in a media, subtitle, image, data or archive extension is a file name: `<file>`. */
    private const val FILE_EXTENSIONS = "mp4|m4v|mkv|mov|avi|wmv|webm|flv|mpg|mpeg|m2ts|mts|ts|3gp|mp3|m4a|aac|flac|wav|ogg|oga|opus|wma|jpg|jpeg|png|gif|webp|bmp|heic|avif|srt|vtt|ass|ssa|json|jsonl|txt|csv|xml|nfo|db|sqlite|zip|7z|rar|exe|log"
    private val FILE_WORD = Pattern.compile("(?<![^ \"'`<>()\\[\\]{},;=:])[^ \"'`<>()\\[\\]{},;=:]+\\.(?:$FILE_EXTENSIONS)(?![A-Za-z0-9])", IU)
    /** A quoted part of the text (a double-quoted one may hold \" escapes, as a JSON echo does). */
    private val QUOTED = Regex("\"(?:[^\"\\\\]|\\\\.)*\"|`[^`]*`|(?<![A-Za-z0-9])'[^']*'(?![A-Za-z0-9])|「[^」]*」|『[^』]*』|“[^”]*”|《[^》]*》|(?<![A-Za-z0-9])‘[^’]*’(?![A-Za-z0-9])")
    private val PLACEHOLDER = Regex("^<(?:path|url(?::[a-z0-9.-]+)?|file|text|email|local-id|uuid|token)>\$")
    /** A space or anything outside printable ASCII. */
    private val NOT_PLAIN = Regex("[^!-~]")

    /** Where a query (`?…`) or fragment (`#…`) that an unquoted run holds, or that follows it right away, ends: at
        the first space, or past later spaces up to the last word holding `=` or `&` (an unencoded search string);
        never past a quote, < > or `. A run without one keeps its end. */
    private fun queryEnd(text: String, begin: Int, stop: Int): Int {
        var q = -1
        var i = begin
        while (i <= stop && i < text.length) {
            if (text[i] == '?' || text[i] == '#') {
                q = i
                break
            }
            i += 1
        }
        if (q < 0) return stop
        var limit = q
        while (limit < text.length && QUERY_END.indexOf(text[limit]) < 0) limit += 1
        var end = text.indexOf(' ', q)
        if (end < 0 || end > limit) end = limit
        var j = limit - 1
        while (j >= end) {
            if (text[j] == '=' || text[j] == '&') {
                end = text.indexOf(' ', j)
                if (end < 0 || end > limit) end = limit
                break
            }
            j -= 1
        }
        while (end > q && text[end - 1] == ' ') end -= 1
        return maxOf(stop, end)
    }

    /** Replace every run that [start] begins: to the closing quote when a quote opens it, else up to a character of
        [end] (trailing spaces given back), then through a query or fragment it carries. */
    /** A second drive or UNC path starts at [at] (right after a space): an unquoted run stops before it (round 18). */
    private fun opensAnotherPath(text: String, at: Int): Boolean {
        val a = text.getOrNull(at) ?: return false
        val b = text.getOrNull(at + 1)
        val c = text.getOrNull(at + 2)
        return ((a in 'A'..'Z' || a in 'a'..'z') && b == ':' && (c == '\\' || c == '/')) || (a == '\\' && b == '\\')
    }

    private fun replaceRuns(text: String, start: Pattern, end: String, placeholder: (String) -> String): String {
        val matcher = start.matcher(text)
        val out = StringBuilder(text.length)
        var from = 0
        var searchAt = 0
        while (searchAt <= text.length && matcher.find(searchAt)) {
            val begin = matcher.start()
            val opened = matcher.end() - begin
            val quote = if (begin > 0 && QUOTES.indexOf(text[begin - 1]) >= 0) text[begin - 1] else null
            var stop: Int
            if (quote != null) {
                val close = text.indexOf(quote, begin + opened)
                stop = if (close < 0) text.length else close
            } else {
                stop = begin + opened
                while (stop < text.length && end.indexOf(text[stop]) < 0 && !(text[stop] == ' ' && opensAnotherPath(text, stop + 1))) stop += 1
                while (stop > begin + opened && text[stop - 1] == ' ') stop -= 1
                stop = queryEnd(text, begin, stop)
            }
            out.append(text, from, begin).append(placeholder(text.substring(begin, stop)))
            from = stop
            searchAt = maxOf(stop, begin + 1)
        }
        return out.append(text, from, text.length).toString()
    }

    /** `<url:host>` for a whitelisted host or one of its subdomains, `<url>` for anything else. */
    private fun urlPlaceholder(host: String): String {
        val name = host.lowercase(Locale.ROOT).removeSuffix(".")
        val listed = DiagnosticCatalog.URL_HOSTS.firstOrNull { name == it || name.endsWith(".$it") }
        return if (listed != null) "<url:$listed>" else "<url>"
    }

    private fun schemeUrl(run: String): String {
        val rest = run.substring(run.indexOf("://") + 3)
        val cut = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (cut < 0) rest else rest.substring(0, cut)
        val hostPort = authority.substring(authority.lastIndexOf('@') + 1)
        val host = if (hostPort.startsWith("[")) hostPort else hostPort.substringBefore(':')
        return urlPlaceholder(host)
    }

    private fun bareHostUrl(run: String): String {
        if (run.startsWith("[")) return urlPlaceholder(run.substring(0, run.indexOf(']') + 1))
        val cut = run.indexOfFirst { it == ':' || it == '/' || it == '?' || it == '#' }
        return urlPlaceholder(if (cut < 0) run else run.substring(0, cut))
    }

    /** A quoted part: a double- or back-quoted one always goes; a single-quoted one when it holds a space or a
        character outside printable ASCII (an identifier such as 'title' stays). A placeholder already there stays. */
    private fun quotedPart(run: String): String {
        val quote = run[0]
        val close = run[run.length - 1]
        val inner = run.substring(1, run.length - 1)
        if (inner.isEmpty() || PLACEHOLDER.matches(inner)) return run
        if ((quote == '\'' || quote == '‘') && !NOT_PLAIN.containsMatchIn(inner)) return run
        return "$quote<text>$close"
    }

    /** Truncate to [max] code points, the last one `…`. */
    private fun truncate(text: String, max: Int): String {
        val points = text.codePointCount(0, text.length)
        if (points <= max) return text
        val keep = maxOf(0, max - 1)
        return text.substring(0, text.offsetByCodePoints(0, keep)).trimEnd(' ') + "…"
    }

    /** JavaScript's String(value) for the values a caller or a parsed line can hold. */
    private fun textOf(value: Any?): String = when (value) {
        null, JSONObject.NULL -> ""
        is String -> value
        is Number -> DiagnosticJson.number(value)
        else -> value.toString()
    }

    /** One string for `msg` or a free string value, in the fixture's order: controls, JSON echoes, local schemes,
        file: URLs, URLs, paths, bare-host URLs, e-mails, local ids, UUIDs, tokens, file names, quoted parts, then the
        length. */
    fun sanitizeText(value: Any?, max: Int = DiagnosticCatalog.MSG_MAX): String {
        var text = textOf(value)
        if (text.length > INPUT_MAX_CHARS) text = text.substring(0, INPUT_MAX_CHARS)
        text = LINE_CONTROLS.replace(text, " ")
        text = INVISIBLE.replace(text, "")
        text = SPACES.replace(text, " ").trim()
        if (text.isEmpty()) return ""
        text = JSON_ECHO.replace(text) { "\"<text>\"${it.groupValues[1]} is not valid JSON" }
        text = replaceRuns(text, LOCAL_SCHEME, URI_END) { "<path>" }
        text = replaceRuns(text, FILE_SCHEME, FILE_URI_END) { "<path>" }
        text = replaceRuns(text, URL_SCHEME, URI_END, ::schemeUrl)
        text = replaceRuns(text, PATH_START, PATH_END) { "<path>" }
        text = replaceRuns(text, HOST_START, URI_END, ::bareHostUrl)
        text = EMAIL.replace(text) { "<email>" }
        text = LOCAL_ID.replace(text) { "<local-id>" }
        text = UUID.replace(text) { "<uuid>" }
        text = JWT.replace(text) { "<token>" }
        text = TOKEN.replace(text) { if (HAS_LETTER.containsMatchIn(it.value) && HAS_DIGIT.containsMatchIn(it.value)) "<token>" else it.value }
        text = FILE_WORD.matcher(text).replaceAll("<file>")
        text = QUOTED.replace(text) { quotedPart(it.value) }
        return truncate(SPACES.replace(text, " ").trim(), max)
    }

    private val LINE_SPLIT = Regex("\r\n|\r|\n")

    private fun firstLine(text: String): String = text.split(LINE_SPLIT, 2)[0]

    /** An error's `msg`: the first line of `name: message`, sanitized. A Throwable's name is its simple class name. */
    fun sanitizeErrorMessage(error: Any?): String {
        val text = when (error) {
            is String -> error
            is Throwable -> nameAndMessage(error.javaClass.simpleName, error.message.orEmpty())
            is JSONObject -> nameAndMessage(error.opt("name"), error.opt("message"))
            is Map<*, *> -> nameAndMessage(error["name"], error["message"])
            else -> textOf(error)
        }
        return sanitizeText(firstLine(text), DiagnosticCatalog.MSG_MAX)
    }

    private fun nameAndMessage(rawName: Any?, rawMessage: Any?): String {
        val name = (rawName as? String)?.trim().orEmpty()
        val message = rawMessage as? String ?: ""
        val first = firstLine(message)
        return if (name.isNotEmpty() && first.isNotEmpty()) {
            if (first.startsWith("$name:")) first else "$name: $first"
        } else {
            name.ifEmpty { first }
        }
    }

    /* ---- stack ----------------------------------------------------------------------------------------------- */

    /** JavaScript's \s, spelled out (the JVM's \s is ASCII, Android's is Unicode). */
    private const val WS = "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF"
    private const val S = "[$WS]"
    private val PYTHON_FRAME = Pattern.compile("^$S*File \"(.+)\", line ([0-9]+)(?:, in (.+?))?$S*\$")
    private val JAVA_FRAME = Pattern.compile("^$S*at ([A-Za-z0-9_\$.<>/-]+)\\(([^():]+):([0-9]+)\\)$S*\$")
    private val V8_FRAME = Pattern.compile("^$S*at (?:(.+?) \\()?(.+?):([0-9]+):([0-9]+)\\)?$S*\$")
    private val GECKO_FRAME = Pattern.compile("^$S*([^@$WS]*)@(.+?):([0-9]+):([0-9]+)$S*\$")
    private val REDUCED_FRAME = Pattern.compile("^((?:assets/)?[^$WS:/\\\\]+):([0-9]+)(?::([0-9]+))?(?: (.+))?\$")
    private val SAFE_FILE = Regex("^(?:assets/)?[A-Za-z0-9._\$@<>-]{1,80}\$")
    private val QUERY_OR_FRAGMENT = Regex("[?#].*\$")
    private val ASSET = Regex("(?:^|[/\\\\])assets/([^/\\\\]+)\$")
    private val JS_TRIM = Regex("^[$WS]+|[$WS]+\$")

    /** A frame's location as `basename`, or `assets/<name>` for a bundled renderer asset; null when it is not a
        plain code file name. */
    private fun frameFile(location: String): String? {
        val bare = QUERY_OR_FRAGMENT.replace(JS_TRIM.replace(location, ""), "")
        val asset = ASSET.find(bare)
        val file = if (asset != null) "assets/${asset.groupValues[1]}" else bare.split('/', '\\').last()
        return if (SAFE_FILE.containsMatchIn(file)) file else null
    }

    private fun number(digits: String): String = digits.trimStart('0').ifEmpty { "0" }

    private fun frameLine(file: String?, line: String, column: String?, fn: String?): String? {
        if (file == null) return null
        val name = sanitizeText(fn ?: "", DiagnosticCatalog.STACK_FUNCTION_MAX)
        return "$file:${number(line)}${if (column == null) "" else ":${number(column)}"}${if (name.isNotEmpty()) " $name" else ""}"
    }

    /** Class.method of a JVM frame's qualified name. */
    private fun jvmFunction(qualified: String): String {
        val name = qualified.substring(qualified.lastIndexOf('/') + 1)
        return name.split('.').takeLast(2).joinToString(".")
    }

    /** A Throwable's frames from its StackTraceElements, then each cause's (no printed text is parsed, so neither its
        message nor a cause's can become a "frame"). A frame without a file name or a line (R8's "Unknown Source", a
        native method) is skipped, as the text path skips it. */
    private fun throwableFrames(error: Throwable): List<String> {
        val frames = ArrayList<String>()
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        while (current != null && seen.add(current) && frames.size < DiagnosticCatalog.STACK_MAX) {
            for (element in current.stackTrace) {
                if (frames.size >= DiagnosticCatalog.STACK_MAX) break
                val fileName = element.fileName ?: continue
                if (element.lineNumber < 0) continue
                frameLine(frameFile(fileName), element.lineNumber.toString(), null, jvmFunction("${element.className}.${element.methodName}"))?.let(frames::add)
            }
            current = current.cause
        }
        return frames
    }

    /** At most stackMax frames, innermost first, each `file:line:col fn` (`file:line fn` without a column).
        V8, SpiderMonkey / JavaScriptCore, JVM and Python traceback lines are read; a Python traceback is reversed;
        anything else is dropped, never kept as it was. A Throwable is read from its StackTraceElements and its
        causes', never from its printed text. */
    fun sanitizeStack(stack: Any?): List<String> {
        val text = when (stack) {
            is String -> stack
            is Throwable -> return throwableFrames(stack)
            is JSONArray -> (0 until stack.length()).mapNotNull { stack.opt(it) as? String }.joinToString("\n")
            is List<*> -> stack.filterIsInstance<String>().joinToString("\n")
            else -> ""
        }
        if (text.isEmpty()) return emptyList()
        val lines = text.split(LINE_SPLIT)
        val frames = ArrayList<String>()
        if (lines.any { PYTHON_FRAME.matcher(it).find() }) {
            for (line in lines) {
                val match = PYTHON_FRAME.matcher(line)
                if (!match.find()) continue
                frameLine(frameFile(match.group(1)!!), match.group(2)!!, null, match.group(3))?.let(frames::add)
            }
            frames.reverse()
        } else {
            for (line in lines) {
                var frame: String? = null
                val java = JAVA_FRAME.matcher(line)
                val v8 = V8_FRAME.matcher(line)
                val gecko = GECKO_FRAME.matcher(line)
                val reduced = REDUCED_FRAME.matcher(JS_TRIM.replace(line, ""))
                if (java.find()) frame = frameLine(frameFile(java.group(2)!!), java.group(3)!!, null, jvmFunction(java.group(1)!!))
                else if (v8.find()) frame = frameLine(frameFile(v8.group(2)!!), v8.group(3)!!, v8.group(4), v8.group(1))
                else if (gecko.find()) frame = frameLine(frameFile(gecko.group(2)!!), gecko.group(3)!!, gecko.group(4), gecko.group(1))
                else if (reduced.find()) frame = frameLine(frameFile(reduced.group(1)!!), reduced.group(2)!!, reduced.group(3), reduced.group(4))
                if (frame != null) frames.add(frame)
            }
        }
        return frames.take(DiagnosticCatalog.STACK_MAX)
    }

    /* ---- data, video, event ---------------------------------------------------------------------------------- */

    /** The entries of a JSON object or a map; null for anything else (an array included). */
    private fun entriesOf(value: Any?): List<Pair<String, Any?>>? = when (value) {
        is JSONObject -> value.keys().asSequence().map { key -> key to value.opt(key).let { if (it == JSONObject.NULL) null else it } }.toList()
        is Map<*, *> -> value.entries.mapNotNull { (key, inner) -> (key as? String)?.let { it to inner } }
        else -> null
    }

    private fun fieldOf(value: Any?, key: String): Any? = when (value) {
        is JSONObject -> value.opt(key).let { if (it == JSONObject.NULL) null else it }
        is Map<*, *> -> value[key]
        else -> null
    }

    /** A finite number, integers kept as Long (a Boolean is never a number). */
    private fun finiteNumber(value: Any?): Number? {
        if (value !is Number) return null
        return when (value) {
            is Int, is Long, is Short, is Byte -> value.toLong()
            is java.math.BigInteger -> if (value.bitLength() < 63) value.toLong() else value.toDouble()
            else -> value.toDouble().takeIf { it.isFinite() }?.let { if (it == Math.rint(it) && Math.abs(it) < 9.007199254740991E15) it.toLong() else it }
        }
    }

    /** Only the category's whitelisted keys, each with its own type; null when nothing is left. */
    fun sanitizeData(cat: String, data: Any?): Map<String, Any>? {
        val specs = DiagnosticCatalog.CATEGORIES[cat]?.data ?: return null
        val entries = entriesOf(data) ?: return null
        val out = LinkedHashMap<String, Any>()
        for ((key, value) in entries) {
            when (val spec = specs[key] ?: continue) {
                DiagnosticDataSpec.Number -> finiteNumber(value)?.let { out[key] = it }
                DiagnosticDataSpec.Bool -> if (value is Boolean) out[key] = value
                is DiagnosticDataSpec.Enum -> if (value is String && value in spec.values) out[key] = value
            }
        }
        return out.ifEmpty { null }
    }

    private val VIDEO_ID_PATTERNS: Map<String, Regex> = DiagnosticCatalog.VIDEO_ID_PATTERNS.mapValues { Regex(it.value) }

    /** A known provider (anything else is `other`); a hidden video never keeps an id; an id that does not match its
        provider's pattern is dropped — a raw `local:` / `scene:` id included. */
    fun sanitizeVideo(video: Any?): DiagnosticVideo? {
        val (rawProvider, rawId, rawHidden) = when (video) {
            is DiagnosticVideo -> Triple(video.provider, video.id, video.hidden)
            is JSONObject, is Map<*, *> -> Triple(fieldOf(video, "provider"), fieldOf(video, "id"), fieldOf(video, "hidden"))
            else -> return null
        }
        val provider = if (rawProvider is String && rawProvider in DiagnosticCatalog.VIDEO_PROVIDERS) rawProvider else "other"
        if (rawHidden == true) return DiagnosticVideo(provider, hidden = true)
        val pattern = VIDEO_ID_PATTERNS[provider]
        if (pattern != null && rawId is String && pattern.containsMatchIn(rawId)) return DiagnosticVideo(provider, rawId)
        return DiagnosticVideo(provider)
    }

    /** The coalescing key (catalog coalesceKey) of a sanitized event: env|cat|code|level|provider|id|hidden|the enum
        and boolean data values sorted by key. Numbers, msg and stack never split an event. The twin of sanitize.ts
        diagnosticCoalesceKey; the fixture's coalesce section pins it. */
    fun coalesceKey(event: DiagnosticEvent): String {
        val outcome = event.data?.entries
            ?.filter { it.value is String || it.value is Boolean }
            ?.sortedBy { it.key }
            ?.joinToString(",") { "${it.key}=${it.value}" }
            .orEmpty()
        val video = event.video
        return listOf(event.env, event.cat, event.code, event.level, video?.provider.orEmpty(), video?.id.orEmpty(), if (video?.hidden == true) "1" else "", outcome).joinToString("|")
    }

    /** The error name that opens an uncaught event's msg, and the messages it keeps after it (the fixture's
        `uncaught` rule): the engine's and the runtime's own shapes and code-like words; anything else is `<text>`. */
    private val UNCAUGHT_NAME = Regex("""^(?:Uncaught )?[A-Za-z_$][\w$.]{0,60}$""")
    private val UNCAUGHT_SAFE = Regex(
        """^(?:Cannot (?:read|set) properties of (?:undefined|null)(?: \((?:reading|setting) '[^' ]{1,60}'\))?""" +
            """|[A-Za-z_$][\w$.]{0,80}(?:\(\.\.\.\))? is not (?:a function|a constructor|iterable|defined|an object)""" +
            """|Maximum call stack size exceeded|Failed to fetch|Load failed|NetworkError when attempting to fetch resource\.""" +
            """|signal is aborted without reason|The operation was aborted\.|The user aborted a request\.""" +
            """|Assignment to constant variable\.|Invalid array length|Invalid time value|Out of memory""" +
            """|ResizeObserver loop (?:limit exceeded|completed with undelivered notifications\.)""" +
            """|Minified React error #\d{1,4}(?:;.*)?""" +
            """|Unexpected (?:end of JSON input|token '[^']{0,8}'(?:, "<text>"(?:\.\.\.)? is not valid JSON)?)""" +
            """|[A-Za-z0-9_.:/-]*[_:./0-9][A-Za-z0-9_.:/-]*(?: → (?:HTTP \d{3}|invalid request|no data|[a-z0-9_]+))?)$""",
    )

    /** An uncaught event's msg (already through the text rules): its name, then the message only when safe. */
    fun sanitizeUncaughtMessage(msg: String): String {
        if (msg.isEmpty()) return msg
        val colon = msg.indexOf(": ")
        val name = if (colon > 0) msg.substring(0, colon) else ""
        if (colon > 0 && UNCAUGHT_NAME.matches(name)) {
            val rest = msg.substring(colon + 2)
            return "$name: ${if (UNCAUGHT_SAFE.matches(rest)) rest else "<text>"}"
        }
        if (UNCAUGHT_NAME.matches(msg) || UNCAUGHT_SAFE.matches(msg)) return msg
        return "<text>"
    }

    private val AT_PATTERN = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z\$")
    private val CODE = Regex(DiagnosticCatalog.CODE_PATTERN)

    /** A non-negative safe integer, or null. */
    private fun seqOf(value: Any?): Long? {
        val number = finiteNumber(value) ?: return null
        if (number !is Long) return null
        return number.takeIf { it in 0..MAX_SAFE_INTEGER }
    }

    fun validAt(at: Any?): Boolean {
        if (at !is String || !AT_PATTERN.matches(at)) return false
        return try {
            Instant.parse(at)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun isCode(cat: String, code: Any?): Boolean =
        code is String && CODE.matches(code) && DiagnosticCatalog.CATEGORIES[cat]?.codes?.contains(code) == true

    /** A whole event checked against the catalog and sanitized, or null when its env, level, cat, code, seq or at
        is not one the catalog allows. [input] is a JSON object (a parsed line) or a map. */
    fun sanitizeEvent(input: Any?): DiagnosticEvent? {
        if (input !is JSONObject && input !is Map<*, *>) return null
        val seq = seqOf(fieldOf(input, "seq")) ?: return null
        val at = fieldOf(input, "at")
        if (!validAt(at)) return null
        val env = fieldOf(input, "env") as? String ?: return null
        val level = fieldOf(input, "level") as? String ?: return null
        val cat = fieldOf(input, "cat") as? String ?: return null
        val code = fieldOf(input, "code")
        if (env !in DiagnosticCatalog.ENVS || level !in DiagnosticCatalog.LEVELS || !DiagnosticCatalog.CATEGORIES.containsKey(cat) || !isCode(cat, code)) return null
        val text = sanitizeText(fieldOf(input, "msg"), DiagnosticCatalog.MSG_MAX)
        val msg = (if (cat == "uncaught") sanitizeUncaughtMessage(text) else text).ifEmpty { null }
        val data = sanitizeData(cat, fieldOf(input, "data"))
        val video = sanitizeVideo(fieldOf(input, "video"))
        val count = (finiteNumber(fieldOf(input, "count")) as? Long)?.takeIf { it in 2..MAX_SAFE_INTEGER }
        val stack = sanitizeStack(fieldOf(input, "stack")).ifEmpty { null }
        return DiagnosticEvent(seq, at as String, env, level, cat, code as String, msg, data, video, count, stack)
    }
}
