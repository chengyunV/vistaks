package com.vistaks.tv.diagnostics

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Display
import androidx.webkit.WebViewCompat
import com.vistaks.tv.BuildConfig

/**
 * The shell's diagnostic log (ADR-0105 §E, phase 3): [DiagnosticStore] (a memory ring of 200 and
 * `filesDir/diagnostics.jsonl`, 128 KB rotation keeping 2) driven from one background HandlerThread. Logcat is
 * unchanged; this is a second, sanitized record next to it.
 *
 * A capture point calls [record] from any thread: it takes the time, builds a small input and posts it; the
 * sanitizing, the ring and the file all happen on the log's own thread, never on the main thread. The page reads it
 * through `VistaksTvHost.diagnosticEnvironment()` / `diagnosticsSince(seq)` (docs/spec/shell-bridge-contract.md
 * §6), which only read @Volatile snapshots; the native error screen reads [latest].
 *
 * Only what the catalog lists is ever recorded: codes, enum values, numbers and booleans. The shell records no video
 * id — [record] takes a provider only and the store cuts any loaded line to it — because it cannot tell a hidden
 * video from another one and is never told of an unpairing (the page records its own decisions with the video). It
 * records no msg, no URL, no exception message from a library, no user-set device name, no serial number and no
 * account.
 */
internal object DiagnosticLog {
    private const val TAG = "VistaksDiagnostics"

    private val lock = Any()
    @Volatile private var handler: Handler? = null
    @Volatile private var store: DiagnosticStore? = null
    private val pending = ArrayList<DiagnosticInput>()
    private var flushPostedFor: Long? = null
    private var failuresLogged = 0

    @Volatile private var environment: Map<String, Any> = emptyMap()

    /** Starts the log thread and reads the files there (idempotent). [initial] goes into the environment summary. */
    fun init(context: Context, initial: Map<String, Any?> = emptyMap()) {
        initial.forEach { (key, value) -> putEnvironment(key, value) }
        val app = context.applicationContext
        synchronized(lock) {
            if (handler != null) return
            val thread = HandlerThread("VistaksDiagnostics", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
            val h = Handler(thread.looper)
            handler = h
            h.post {
                // The summary first: it needs no file, so a page that asks while the files are still being read
                // already gets the whole environment (the ring is empty until load finishes; §6 says so).
                collectEnvironment(app)
                val opened = DiagnosticStore(app.filesDir)
                opened.load(System.currentTimeMillis())
                store = opened
                val queued = synchronized(lock) { pending.toList().also { pending.clear() } }
                queued.forEach(::process)
            }
        }
    }

    /**
     * One event. [cat], [code] and every [data] key must be in the catalog (anything else is dropped there);
     * [stackOf] keeps only the Throwable's frames. Never throws, never blocks.
     */
    fun record(
        level: String,
        cat: String,
        code: String,
        data: Map<String, Any?>? = null,
        videoProvider: String? = null,
        stackOf: Throwable? = null,
    ) {
        try {
            val input = DiagnosticInput(level, cat, code, data, videoProvider, stackOf, System.currentTimeMillis())
            val h = handler ?: synchronized(lock) {
                handler ?: run {
                    if (pending.size < DiagnosticCatalog.TV_SHELL_MEMORY_RING) pending.add(input)
                    return
                }
            }
            h.post { process(input) }
        } catch (_: Throwable) {
            // The log never takes the app down.
        }
    }

    /** Log thread. */
    private fun process(input: DiagnosticInput) {
        val s = store ?: return
        try {
            s.record(input)
            scheduleFlush(s)
            if (s.writeFailures > failuresLogged && failuresLogged < 3) {
                failuresLogged = s.writeFailures
                Log.w(TAG, "diagnostics: a write failed (${s.writeFailures} so far); the memory ring keeps the events")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "diagnostics: an event was not recorded (${e.javaClass.simpleName})")
        }
    }

    /** Log thread: a flush at the store's next due time (a merged count, a dropped window), unless one is already
        posted for that time or earlier. */
    private fun scheduleFlush(s: DiagnosticStore) {
        val at = s.nextFlushAt ?: return
        val posted = flushPostedFor
        if (posted != null && posted <= at) return
        flushPostedFor = at
        val delay = (at - System.currentTimeMillis()).coerceAtLeast(0L)
        handler?.postDelayed({
            if (flushPostedFor == at) flushPostedFor = null
            s.flush(System.currentTimeMillis())
            scheduleFlush(s)
        }, delay + 50L)
    }

    /**
     * [value] when the catalog lists it for [cat]'s enum [key], else `other` when the list has it, else null: a
     * capture point hands a library's own names (an exception class, Media3's errorCodeName) through this.
     */
    fun choice(cat: String, key: String, value: String?): String? {
        val spec = DiagnosticCatalog.CATEGORIES[cat]?.data?.get(key) as? DiagnosticDataSpec.Enum ?: return null
        return when {
            value != null && value in spec.values -> value
            "other" in spec.values -> "other"
            else -> null
        }
    }

    /** A key of the catalog's tvShellEnvironmentKeys with a value of its type (strings sanitized, ≤64); else ignored. */
    fun putEnvironment(key: String, value: Any?) {
        val type = DiagnosticCatalog.TV_SHELL_ENVIRONMENT_KEYS[key] ?: return
        val checked: Any = when (type) {
            "string" -> (value as? String)?.let { DiagnosticSanitizer.sanitizeText(it, DiagnosticCatalog.STRING_VALUE_MAX) }?.ifEmpty { null }
            "number" -> (value as? Number)?.takeIf { it.toDouble().isFinite() }
            "boolean" -> value as? Boolean
            else -> null
        } ?: return
        synchronized(lock) {
            environment = LinkedHashMap(environment).apply { put(key, checked) }
        }
    }

    /** The environment summary as a JSON object, keys in the catalog's order. Any thread; no I/O. */
    fun environmentJson(): String {
        val current = environment
        val ordered = LinkedHashMap<String, Any>()
        for (key in DiagnosticCatalog.TV_SHELL_ENVIRONMENT_KEYS.keys) current[key]?.let { ordered[key] = it }
        return DiagnosticJson.objectOf(ordered)
    }

    /** The environment summary, keys in the catalog's order. */
    fun environmentEntries(): List<Pair<String, Any>> {
        val current = environment
        return DiagnosticCatalog.TV_SHELL_ENVIRONMENT_KEYS.keys.mapNotNull { key -> current[key]?.let { key to it } }
    }

    /** The ring's events with seq greater than [seq], oldest first, as a JSON array. Any thread; no I/O. */
    fun sinceJson(seq: Long): String {
        val events = store?.snapshot ?: return "[]"
        return events.asSequence()
            .filter { it.seq > seq }
            .toList()
            .takeLast(DiagnosticCatalog.TV_SHELL_MEMORY_RING)
            .joinToString(",", "[", "]") { it.json }
    }

    /** The newest [count] events, newest first. */
    fun latest(count: Int): List<DiagnosticEvent> = (store?.snapshot ?: emptyList()).takeLast(count).asReversed()

    /** How many events the ring holds now. */
    fun size(): Int = store?.snapshot?.size ?: 0

    /** Log thread: the facts of §D that need a context (the WebView package, the display). */
    private fun collectEnvironment(context: Context) {
        putEnvironment("shellVersion", BuildConfig.VERSION_NAME)
        putEnvironment("shellFlavor", BuildConfig.FLAVOR)
        putEnvironment("model", Build.MODEL)
        putEnvironment("manufacturer", Build.MANUFACTURER)
        putEnvironment("android", Build.VERSION.RELEASE)
        putEnvironment("sdk", Build.VERSION.SDK_INT)
        putEnvironment("hardware", Build.HARDWARE)
        putEnvironment("board", Build.BOARD)
        try {
            putEnvironment("webView", WebViewCompat.getCurrentWebViewPackage(context)?.versionName)
        } catch (_: Throwable) {}
        try {
            val display = (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                @Suppress("DEPRECATION") // Display.getHdrCapabilities: the per-mode list is API 34+.
                val types = display.hdrCapabilities?.supportedHdrTypes ?: IntArray(0)
                putEnvironment("hdr10", types.contains(Display.HdrCapabilities.HDR_TYPE_HDR10))
                putEnvironment("hdrTypes", types.sorted().joinToString(",") { hdrTypeName(it) }.ifEmpty { "none" })
                putEnvironment("displayModes", display.supportedModes.size)
            }
        } catch (_: Throwable) {}
    }

    private fun hdrTypeName(type: Int): String = when (type) {
        Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "dolby-vision"
        Display.HdrCapabilities.HDR_TYPE_HDR10 -> "hdr10"
        Display.HdrCapabilities.HDR_TYPE_HLG -> "hlg"
        Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "hdr10-plus"
        else -> "type-$type"
    }
}
