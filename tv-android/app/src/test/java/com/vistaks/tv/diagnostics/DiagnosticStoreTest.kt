package com.vistaks.tv.diagnostics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.time.ZoneOffset

/** The shell's ring and file (ADR-0105 §E): seq, coalescing, the rate limit, rotation, retention, reload. */
class DiagnosticStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val t0 = Instant.parse("2026-11-11T08:00:00.000Z").toEpochMilli()

    private fun input(
        code: String = "fallback",
        at: Long = t0,
        cat: String = "native-player",
        data: Map<String, Any?>? = mapOf("fallbackCode" to "extraction-timeout"),
        video: String? = "youtube",
        level: String = "error",
    ) = DiagnosticInput(level, cat, code, data, video, null, at)

    private val failures = (DiagnosticCatalog.CATEGORIES.getValue("update").data.getValue("failure") as DiagnosticDataSpec.Enum).values
    private val phases = (DiagnosticCatalog.CATEGORIES.getValue("update").data.getValue("phase") as DiagnosticDataSpec.Enum).values

    /** The [i]th of failures x phases distinct update/failed events (another enum value is another event). */
    private fun distinct(i: Int, at: Long) =
        input(cat = "update", code = "failed", data = mapOf("failure" to failures[i % failures.size], "phase" to phases[(i / failures.size) % phases.size]), video = null, at = at)

    private fun lines(dir: File, name: String): List<String> = File(dir, name).let { if (it.isFile) it.readLines() else emptyList() }

    @Test
    fun seqStartsAtOneAndContinuesAcrossLaunches() {
        val dir = folder.newFolder()
        val first = DiagnosticStore(dir).apply { load(t0) }
        assertEquals(1L, first.record(input())!!.seq)
        assertEquals(2L, first.record(input(code = "decoder", data = mapOf("errorCodeName" to "ERROR_CODE_DECODING_FAILED")))!!.seq)
        val second = DiagnosticStore(dir).apply { load(t0 + 1000) }
        assertEquals(listOf(1L, 2L), second.snapshot.map { it.seq })
        assertEquals(3L, second.record(input(cat = "tv-shell", code = "render-gone", data = mapOf("didCrash" to true)))!!.seq)
        val line = JSONObject(lines(dir, "diagnostics.jsonl").last())
        assertEquals("tv-shell", line.getString("env"))
        assertEquals(1, line.getInt("v"))
    }

    @Test
    fun theSameEventWithinAMinuteIsOneEventWithACount() {
        val dir = folder.newFolder()
        val store = DiagnosticStore(dir).apply { load(t0) }
        val a = store.record(input())!!
        val b = store.record(input(at = t0 + 30_000))!!
        assertEquals(a.seq, b.seq)
        assertEquals("the merged event keeps its first time (the page merges by env + seq + at)", a.at, b.at)
        assertEquals(2L, b.count)
        val other = store.record(input(at = t0 + 31_000, video = null))!!
        assertTrue("an event without a video is another event", other.seq > a.seq)
        val later = store.record(input(at = t0 + 61_000))!!
        assertTrue("past the minute it is a new event", later.seq > other.seq)
        assertNull(later.count)
        val reloaded = DiagnosticStore(dir).apply { load(t0 + 62_000) }
        assertEquals(2L, reloaded.snapshot.first { it.seq == a.seq }.count)
        assertEquals(3, reloaded.snapshot.size)
    }

    @Test
    fun aDifferentOutcomeOfTheSameCodeIsItsOwnEvent() {
        val store = DiagnosticStore(folder.newFolder()).apply { load(t0) }
        val gpu = store.record(input(cat = "tv-shell", code = "composer", data = mapOf("tegra" to true, "composition" to "gpu"), video = null, level = "info"))!!
        val contain = store.record(input(cat = "tv-shell", code = "composer", data = mapOf("tegra" to true, "composition" to "contain"), video = null, level = "warn", at = t0 + 5_000))!!
        assertTrue("composition contain is not merged into gpu", contain.seq > gpu.seq)
        assertEquals("contain", contain.data!!["composition"])
        assertNull(store.snapshot.first { it.seq == gpu.seq }.count)

        val network = store.record(input(cat = "update", code = "failed", data = mapOf("failure" to "network", "phase" to "idle", "automatic" to true), video = null, level = "warn", at = t0 + 6_000))!!
        val signature = store.record(input(cat = "update", code = "failed", data = mapOf("failure" to "signature", "phase" to "error"), video = null, level = "error", at = t0 + 7_000))!!
        assertTrue("an install failure after a quiet network one stays visible", signature.seq > network.seq)
        assertEquals("error", signature.level)
        assertEquals("signature", signature.data!!["failure"])

        val kept = store.record(input(cat = "tv-shell", code = "display-mode", data = mapOf("modeResult" to "kept"), video = null, level = "info", at = t0 + 8_000))!!
        val timeout = store.record(input(cat = "tv-shell", code = "display-mode", data = mapOf("modeResult" to "timeout", "waitedMs" to 4000), video = null, level = "warn", at = t0 + 9_000))!!
        assertTrue(timeout.seq > kept.seq)

        val again = store.record(input(cat = "tv-shell", code = "display-mode", data = mapOf("modeResult" to "timeout", "waitedMs" to 3900), video = null, level = "warn", at = t0 + 10_000))!!
        assertEquals("the same outcome with another number is still one event", timeout.seq, again.seq)
        assertEquals(2L, again.count)
    }

    @Test
    fun aStormOfOneEventDoesNotRotateTheHistoryAway() {
        val dir = folder.newFolder()
        val store = DiagnosticStore(dir).apply { load(t0) }
        store.record(input(cat = "tv-shell", code = "page-error", data = mapOf("errorCode" to -2), video = null, level = "warn"))
        store.record(input(cat = "tv-shell", code = "composer", data = mapOf("composition" to "gpu"), video = null, level = "info", at = t0 + 1))
        store.record(input(cat = "tv-shell", code = "render-gone", data = mapOf("didCrash" to true), video = null, level = "warn", at = t0 + 2))
        val decoder = mapOf("errorCodeName" to "ERROR_CODE_DECODING_FAILED")
        var last: DiagnosticEvent? = null
        for (i in 0 until 3000) last = store.record(input(code = "decoder", data = decoder, at = t0 + 10 + i * 19L))
        assertEquals(3000L, last!!.count)
        val written = lines(dir, "diagnostics.jsonl").size
        assertTrue("repeats write no line of their own ($written lines)", written <= 4)
        assertNotNull("the merged count is due when its minute ends", store.mergedFlushAt)
        store.flush(store.mergedFlushAt!!)
        assertNull(store.mergedFlushAt)
        assertEquals(written + 1, lines(dir, "diagnostics.jsonl").size)
        val reloaded = DiagnosticStore(dir).apply { load(t0 + 120_000) }
        assertEquals(listOf("page-error", "composer", "render-gone", "decoder"), reloaded.snapshot.map { it.code })
        assertEquals(3000L, reloaded.snapshot.last().count)
    }

    @Test
    fun aCutOffLastLineDoesNotSwallowTheNextLaunchsFirstEvent() {
        val dir = folder.newFolder()
        DiagnosticStore(dir).apply { load(t0) }.record(input())
        File(dir, "diagnostics.jsonl").appendText("{\"v\":1,\"seq\":2,\"at\":\"2026-11")
        val second = DiagnosticStore(dir).apply { load(t0 + 1000) }
        val start = second.record(input(cat = "tv-shell", code = "render-gone", data = mapOf("didCrash" to true), video = null, level = "warn", at = t0 + 1000))!!
        val third = DiagnosticStore(dir).apply { load(t0 + 2000) }
        assertEquals(listOf(1L, start.seq), third.snapshot.map { it.seq })
    }

    @Test
    fun anImplausiblyLargeSeqInTheFileIsIgnored() {
        val dir = folder.newFolder()
        val at = DiagnosticStore.formatAt(t0 - 60_000)
        File(dir, "diagnostics.jsonl").writeText(
            listOf(
                """{"v":1,"seq":4,"at":"$at","env":"tv-shell","level":"warn","cat":"tv-shell","code":"render-gone"}""",
                """{"v":1,"seq":9007199254740991,"at":"$at","env":"tv-shell","level":"warn","cat":"tv-shell","code":"render-gone"}""",
            ).joinToString("\n", postfix = "\n"),
        )
        val store = DiagnosticStore(dir).apply { load(t0) }
        assertEquals(listOf(4L), store.snapshot.map { it.seq })
        val event = store.record(input())!!
        assertEquals(5L, event.seq)
        val reloaded = DiagnosticStore(dir).apply { load(t0 + 1000) }
        assertEquals("the new event survives a reload", listOf(4L, 5L), reloaded.snapshot.map { it.seq })
    }

    @Test
    fun theRateLimitDropsAndCountsWhatItDropped() {
        val dir = folder.newFolder()
        val store = DiagnosticStore(dir).apply { load(t0) }
        var recorded = 0
        for (i in 0 until 70) {
            if (store.record(distinct(i, t0 + i * 100L)) != null) recorded += 1
        }
        assertEquals(DiagnosticCatalog.EVENTS_PER_MINUTE, recorded)
        val flushAt = store.droppedFlushAt
        assertNotNull(flushAt)
        assertNull("not before the window ends", store.flushDropped(flushAt!! - 1))
        val dropped = store.flushDropped(flushAt)!!
        assertEquals("diagnostics", dropped.cat)
        assertEquals("dropped", dropped.code)
        assertEquals(10L, dropped.data!!["dropped"])
        assertEquals(60L, dropped.data!!["windowSeconds"])
        assertNull(store.droppedFlushAt)
        assertNotNull("a new window records again", store.record(distinct(0, flushAt + 10)))
    }

    @Test
    fun rotatesAt128KbKeepingTwoFilesAndTheRingKeeps200() {
        val dir = folder.newFolder()
        val store = DiagnosticStore(dir).apply { load(t0) }
        var at = t0
        repeat(3000) { i ->
            at += 61_000 // past the coalescing minute and the rate window: every one is new
            store.record(input(at = at))
        }
        val names = dir.list()!!.sorted()
        assertEquals(listOf("diagnostics.1.jsonl", "diagnostics.jsonl"), names)
        for (name in names) assertTrue("$name is at most rotateBytes", File(dir, name).length() <= DiagnosticCatalog.TV_SHELL_ROTATE_BYTES)
        assertEquals(DiagnosticCatalog.TV_SHELL_MEMORY_RING, store.snapshot.size)
        assertEquals(3000L, store.snapshot.last().seq)
        val reloaded = DiagnosticStore(dir).apply { load(at) }
        assertEquals(store.snapshot.map { it.seq }, reloaded.snapshot.map { it.seq })
        assertEquals(3001L, reloaded.record(input(at = at + 61_000))!!.seq)
    }

    @Test
    fun loadingKeepsFourteenDaysAndOnlySanitizedShellEvents() {
        val dir = folder.newFolder()
        val old = DiagnosticStore.formatAt(t0 - 15L * 24 * 60 * 60 * 1000)
        val recent = DiagnosticStore.formatAt(t0 - 60_000)
        File(dir, "diagnostics.jsonl").writeText(
            listOf(
                """{"v":1,"seq":1,"at":"$old","env":"tv-shell","level":"error","cat":"tv-shell","code":"render-gone"}""",
                "not json",
                """{"v":1,"seq":2,"at":"$recent","env":"tv-page","level":"error","cat":"tv-shell","code":"render-gone"}""",
                """{"v":1,"seq":3,"at":"$recent","env":"tv-shell","level":"error","cat":"tv-shell","code":"no-such-code"}""",
                """{"v":1,"seq":4,"at":"$recent","env":"tv-shell","level":"warn","cat":"tv-shell","code":"page-error","msg":"https://vistaks.com/tv?x=1","data":{"errorCode":-2,"url":"x"}}""",
            ).joinToString("\n"),
        )
        val store = DiagnosticStore(dir).apply { load(t0) }
        assertEquals(listOf(4L), store.snapshot.map { it.seq })
        val event = store.snapshot.single()
        assertNull("a loaded line keeps no msg", event.msg)
        assertEquals(mapOf<String, Any>("errorCode" to -2L), event.data)
        assertEquals("seq continues past every line read", 5L, store.record(input())!!.seq)
    }

    @Test
    fun theShellNeverKeepsAVideoIdOrAMessage() {
        val dir = folder.newFolder()
        val recent = DiagnosticStore.formatAt(t0 - 60_000)
        File(dir, "diagnostics.jsonl").writeText(
            listOf(
                """{"v":1,"seq":1,"at":"$recent","env":"tv-shell","level":"error","cat":"native-player","code":"fallback","msg":"Super Shy","data":{"fallbackCode":"unavailable"},"video":{"provider":"youtube","id":"dQw4w9WgXcQ"}}""",
                """{"v":1,"seq":2,"at":"$recent","env":"tv-shell","level":"error","cat":"native-player","code":"decoder","video":{"provider":"youtube","hidden":true}}""",
            ).joinToString("\n"),
        )
        val store = DiagnosticStore(dir).apply { load(t0) }
        assertEquals(2, store.snapshot.size)
        for (event in store.snapshot) {
            assertEquals(DiagnosticVideo("youtube"), event.video)
            assertNull(event.msg)
            assertFalse(event.json, event.json.contains("dQw4w9WgXcQ") || event.json.contains("Super Shy") || event.json.contains("hidden"))
        }
        val recorded = store.record(input())!!
        assertEquals(DiagnosticVideo("youtube"), recorded.video)
    }

    @Test
    fun theCatalogRefusesWhatItDoesNotList() {
        val store = DiagnosticStore(folder.newFolder()).apply { load(t0) }
        assertNull(store.record(input(code = "no-such-code")))
        assertNull(store.record(input(level = "fatal")))
        val event = store.record(input(data = mapOf("fallbackCode" to "a title", "title" to "NewJeans", "httpStatus" to 403)))!!
        assertEquals(mapOf<String, Any>("httpStatus" to 403L), event.data)
        assertFalse(event.json.contains("NewJeans"))
    }

    @Test
    fun theErrorScreenTextIsTheSummaryThenTheNewestEventsFirst() {
        val store = DiagnosticStore(folder.newFolder()).apply { load(t0) }
        store.record(input(cat = "tv-shell", code = "render-gone", data = mapOf("didCrash" to true, "deaths" to 2), video = null, level = "warn"))
        store.record(input(at = t0 + 61_000))
        val text = DiagnosticScreenText.render(
            environment = listOf("shellVersion" to "0.2.1", "sdk" to 30L, "tegraComposer" to true),
            events = store.snapshot.asReversed(),
            notice = "notice",
            eventsHeader = "2 / 2",
            empty = "none",
            zone = ZoneOffset.UTC,
        )
        val expected = listOf(
            "notice",
            "",
            "shellVersion   0.2.1",
            "sdk            30",
            "tegraComposer  true",
            "",
            "--- 2 / 2 ---",
            "11-11 08:01:01  error  native-player/fallback",
            "    fallbackCode=extraction-timeout video=youtube",
            "11-11 08:00:00  warn   tv-shell/render-gone",
            "    didCrash=true deaths=2",
        ).joinToString("\n")
        assertEquals(expected, text)
    }
}
