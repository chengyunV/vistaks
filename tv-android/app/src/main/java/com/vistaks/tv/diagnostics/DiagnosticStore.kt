package com.vistaks.tv.diagnostics

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** What a capture point hands the log: nothing sanitized yet, the time taken where it happened. There is no msg and
    no video id to hand: the shell never stores either (see [DiagnosticStore]). */
internal class DiagnosticInput(
    val level: String,
    val cat: String,
    val code: String,
    val data: Map<String, Any?>?,
    /** The video's provider only. */
    val videoProvider: String?,
    /** Only its stack frames are kept (file:line fn), never its message: a library's message can quote a title. */
    val stackOf: Throwable?,
    val atMillis: Long,
)

/**
 * The TV shell's diagnostic log (ADR-0105 §E): a memory ring of the newest storage['tv-shell'].memoryRing events and
 * `<dir>/diagnostics.jsonl`, rotated at rotateBytes keeping keepFiles files (the live one counted). Pure Java I/O:
 * DiagnosticLog calls every method on its one background thread; only [snapshot] is read from other threads.
 *
 * - seq grows across launches (the next one continues from the files) and starts at 1, so `diagnosticsSince(0)`
 *   answers everything.
 * - The same event within coalesceSeconds is one event whose count grows: the same catalog coalesceKey (env, cat,
 *   code, level, video and the enum / boolean data values; DiagnosticSanitizer.coalesceKey, as every other writer):
 *   a different outcome — another `failure`, `composition`, `modeResult`, `planned` — is its own event;
 *   numbers do not split it, the first occurrence's numbers stay. The event keeps its seq; the ring has the new count at once, and the file gets the updated line once, when the event's minute is
 *   over ([flushMerged]; on load the last line of a seq wins). A repeat never writes a line of its own, so one hot
 *   event cannot rotate the history away. The page sees the same seq again with a larger count
 *   (docs/spec/shell-bridge-contract.md §6).
 * - At most eventsPerMinute new events a minute; the rest are counted and the window's end writes one
 *   `diagnostics/dropped` with that count.
 * - No msg and no video id, ever: an event names its video's provider only (the page cannot tell the shell about the
 *   privacy lock or an unpairing, so the shell keeps nothing it would have to forget); a loaded line is cut to that.
 * - Loading keeps retentionDays; a line that is not a sanitized tv-shell event is skipped, and so is a seq above
 *   [SEQ_CEILING] (a corrupt or edited file: continuing from it would pass Number.MAX_SAFE_INTEGER, which the
 *   sanitizer refuses, and every later event would be lost on reload).
 * - A last line cut off by a short write (a full disk, power loss) is closed with a newline before the next append,
 *   so the next event is not glued onto the fragment.
 * - Nothing here throws on I/O: a failed write is counted in [writeFailures] and the ring keeps the event.
 */
internal class DiagnosticStore(private val dir: File) {
    private val ring = ArrayDeque<DiagnosticEvent>()

    /** The ring, oldest first; replaced (never mutated) after every change. */
    @Volatile var snapshot: List<DiagnosticEvent> = emptyList()
        private set

    var writeFailures = 0
        private set

    private var nextSeq = 1L

    /** Coalescing: key -> (seq, time of the event's first occurrence). */
    private val recent = HashMap<String, Pair<Long, Long>>()

    /** Merged events whose new count is not in the file yet: seq -> (when it is due, the event as it stands). */
    private val unwritten = LinkedHashMap<Long, Pair<Long, DiagnosticEvent>>()

    /** False until the live file's last byte has been checked (and again after a failed write). */
    private var tailChecked = false

    private var windowStart = Long.MIN_VALUE
    private var windowCount = 0
    private var dropped = 0

    /** When the current rate window ends while events were dropped in it (DiagnosticLog schedules a flush). */
    val droppedFlushAt: Long? get() = if (dropped > 0) windowStart + WINDOW_MS else null

    /** The earliest time a merged count is due in the file, or null. */
    val mergedFlushAt: Long? get() = unwritten.values.minOfOrNull { it.first }

    /** The earlier of [droppedFlushAt] and [mergedFlushAt]: when DiagnosticLog calls [flush] next. */
    val nextFlushAt: Long? get() = listOfNotNull(droppedFlushAt, mergedFlushAt).minOrNull()

    private fun file(index: Int): File = File(dir, if (index == 0) DiagnosticCatalog.TV_SHELL_FILE else DiagnosticCatalog.TV_SHELL_FILE.replace(".jsonl", ".$index.jsonl"))

    /** Reads the files (oldest first), keeps what is within retention, continues seq. */
    fun load(now: Long) {
        val bySeq = LinkedHashMap<Long, DiagnosticEvent>()
        var maxSeq = 0L
        for (index in DiagnosticCatalog.TV_SHELL_KEEP_FILES - 1 downTo 0) {
            val lines = try {
                val f = file(index)
                if (f.isFile) f.readLines(Charsets.UTF_8) else emptyList()
            } catch (_: Exception) {
                emptyList()
            }
            for (line in lines) {
                if (line.isBlank()) continue
                val event = try {
                    DiagnosticSanitizer.sanitizeEvent(JSONObject(line))
                } catch (_: Exception) {
                    null
                } ?: continue
                if (event.env != ENV || event.seq > SEQ_CEILING) continue
                maxSeq = maxOf(maxSeq, event.seq)
                bySeq[event.seq] = kept(event)
            }
        }
        val oldest = now - DiagnosticCatalog.RETENTION_DAYS * DAY_MS
        val kept = bySeq.values
            .filter { event -> (try { Instant.parse(event.at).toEpochMilli() } catch (_: Exception) { Long.MIN_VALUE }) >= oldest }
            .sortedBy { it.seq }
            .takeLast(DiagnosticCatalog.TV_SHELL_MEMORY_RING)
        ring.clear()
        ring.addAll(kept)
        nextSeq = maxOf(nextSeq, maxSeq + 1)
        publish()
    }

    /** Records [input] (or merges it into the same event of the last minute); the event as it stands now, or null
        when the catalog refuses it or the rate limit dropped it. */
    fun record(input: DiagnosticInput): DiagnosticEvent? {
        val now = input.atMillis
        val raw = LinkedHashMap<String, Any?>()
        raw["seq"] = 0L
        raw["at"] = formatAt(now)
        raw["env"] = ENV
        raw["level"] = input.level
        raw["cat"] = input.cat
        raw["code"] = input.code
        raw["data"] = input.data
        raw["video"] = input.videoProvider?.let { mapOf("provider" to it) }
        raw["stack"] = input.stackOf
        val checked = DiagnosticSanitizer.sanitizeEvent(raw) ?: return null
        val key = DiagnosticSanitizer.coalesceKey(checked)

        val earlier = recent[key]
        if (earlier != null && now - earlier.second in 0 until COALESCE_MS) {
            val index = ring.indexOfFirst { it.seq == earlier.first }
            if (index >= 0) {
                val old = ring[index]
                val merged = old.copy(count = (old.count ?: 1L) + 1L)
                ring[index] = merged
                unwritten[merged.seq] = (earlier.second + COALESCE_MS) to merged
                publish()
                return merged
            }
        }

        flushMerged(now)
        rollWindow(now)
        if (windowCount >= DiagnosticCatalog.EVENTS_PER_MINUTE) {
            dropped += 1
            return null
        }
        windowCount += 1
        val event = checked.copy(seq = nextSeq++)
        add(event)
        if (recent.size > RECENT_MAX) recent.entries.removeAll { now - it.value.second >= COALESCE_MS }
        recent[key] = event.seq to now
        return event
    }

    /** What is due at [now]: the merged counts whose minute is over, then a finished window's `diagnostics/dropped`. */
    fun flush(now: Long) {
        flushMerged(now)
        flushDropped(now)
    }

    /** Writes the merged counts due at [now] (every one when [all]); how many lines it wrote. */
    fun flushMerged(now: Long, all: Boolean = false): Int {
        val due = unwritten.entries.filter { all || it.value.first <= now }.map { it.key to it.value.second }
        for ((seq, event) in due) {
            unwritten.remove(seq)
            append(event.json)
        }
        return due.size
    }

    /** The window [droppedFlushAt] named is over: writes its `diagnostics/dropped`. Null when nothing was dropped. */
    fun flushDropped(now: Long): DiagnosticEvent? {
        val flushAt = droppedFlushAt ?: return null
        if (now < flushAt) return null
        return rollWindow(now)
    }

    /** A new minute: the previous one's drop count becomes an event (not itself rate limited). */
    private fun rollWindow(now: Long): DiagnosticEvent? {
        if (windowStart != Long.MIN_VALUE && now - windowStart < WINDOW_MS) return null
        var event: DiagnosticEvent? = null
        if (dropped > 0) {
            val data = linkedMapOf<String, Any>("dropped" to dropped.toLong(), "windowSeconds" to WINDOW_MS / 1000)
            event = DiagnosticEvent(nextSeq++, formatAt(now), ENV, "warn", "diagnostics", "dropped", data = data)
            add(event)
            dropped = 0
        }
        windowStart = now
        windowCount = 0
        return event
    }

    private fun add(event: DiagnosticEvent) {
        ring.addLast(event)
        while (ring.size > DiagnosticCatalog.TV_SHELL_MEMORY_RING) ring.removeFirst()
        append(event.json)
        publish()
    }

    private fun publish() {
        snapshot = ring.toList()
    }

    private fun append(line: String) {
        try {
            if (!dir.isDirectory) dir.mkdirs()
            val live = file(0)
            val closeFragment = !tailChecked && endsWithoutNewline(live)
            val bytes = ((if (closeFragment) "\n" else "") + line + "\n").toByteArray(Charsets.UTF_8)
            if (live.length() > 0 && live.length() + bytes.size > DiagnosticCatalog.TV_SHELL_ROTATE_BYTES) rotate()
            FileOutputStream(live, true).use { it.write(bytes) }
            tailChecked = true
        } catch (_: Exception) {
            writeFailures += 1
            tailChecked = false
        }
    }

    private fun endsWithoutNewline(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        return RandomAccessFile(file, "r").use { raf ->
            raf.seek(raf.length() - 1)
            raf.read() != '\n'.code
        }
    }

    /** What the shell keeps of an event: never a msg, and a video by its provider only. The shell cannot know the
        page's privacy lock or an unpairing (ADR-0105 預設定案 4), so it holds no id to forget; a line read back from a
        file (an edited one, an older build) is brought to the same shape. */
    private fun kept(event: DiagnosticEvent): DiagnosticEvent =
        if (event.msg == null && event.video?.id == null && event.video?.hidden != true) event
        else event.copy(msg = null, video = event.video?.let { DiagnosticVideo(it.provider) })

    /** diagnostics.jsonl -> diagnostics.1.jsonl -> …; the oldest beyond keepFiles goes. */
    private fun rotate() {
        val keep = DiagnosticCatalog.TV_SHELL_KEEP_FILES
        if (keep <= 1) {
            file(0).delete()
            return
        }
        file(keep - 1).delete()
        for (index in keep - 2 downTo 0) {
            val from = file(index)
            if (from.exists()) from.renameTo(file(index + 1))
        }
    }

    companion object {
        const val ENV = "tv-shell"
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val WINDOW_MS = 60_000L
        private const val COALESCE_MS = DiagnosticCatalog.COALESCE_SECONDS * 1000L
        private const val RECENT_MAX = 64

        /** No real log comes near this (60 events a minute for 35,000 years); a larger seq in a file is corruption. */
        const val SEQ_CEILING = 1L shl 40

        private val AT_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

        fun formatAt(millis: Long): String = AT_FORMAT.format(Instant.ofEpochMilli(millis))
    }
}
