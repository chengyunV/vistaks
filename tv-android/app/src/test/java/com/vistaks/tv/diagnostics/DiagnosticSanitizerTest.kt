package com.vistaks.tv.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DiagnosticSanitizer against every case of the repository's scripts/fixtures/diagnostic_sanitize.json — the same
 * cases app/src/diagnostics/sanitize.ts, electron/diagnostics-sanitize.js and core/diagnostics.py pass.
 */
class DiagnosticSanitizerTest {
    private val fixture by lazy { RepoFixtures.sanitizeFixture() }

    private fun cases(section: String): List<JSONObject> {
        val list = fixture.getJSONArray(section)
        assertTrue("$section has cases", list.length() > 0)
        return (0 until list.length()).map { list.getJSONObject(it) }
    }

    private fun input(case: JSONObject): Any? = case.opt("input").let { if (it == JSONObject.NULL) null else it }

    @Test
    fun text() {
        val misses = cases("text").mapNotNull { case ->
            val max = if (case.has("max")) case.getInt("max") else DiagnosticCatalog.MSG_MAX
            val got = DiagnosticSanitizer.sanitizeText(input(case), max)
            if (got == case.getString("expect")) null else "${case.getString("name")}: expected <${case.getString("expect")}> got <$got>"
        }
        assertEquals("every text case of the repository fixture", "", misses.joinToString("\n"))
    }

    @Test
    fun error() {
        val misses = cases("error").mapNotNull { case ->
            val got = DiagnosticSanitizer.sanitizeErrorMessage(input(case))
            if (got == case.getString("expect")) null else "${case.getString("name")}: expected <${case.getString("expect")}> got <$got>"
        }
        assertEquals("every error case of the repository fixture", "", misses.joinToString("\n"))
    }

    @Test
    fun stack() {
        for (case in cases("stack")) {
            assertEquals(case.getString("name"), RepoFixtures.plain(case.getJSONArray("expect")), DiagnosticSanitizer.sanitizeStack(input(case)))
        }
    }

    @Test
    fun data() {
        for (case in cases("data")) {
            val result = DiagnosticSanitizer.sanitizeData(case.getString("cat"), input(case))
            assertEquals(case.getString("name"), RepoFixtures.plain(case.opt("expect")), RepoFixtures.plain(result))
        }
    }

    @Test
    fun video() {
        for (case in cases("video")) {
            val result = DiagnosticSanitizer.sanitizeVideo(input(case))?.let { video ->
                linkedMapOf<String, Any>("provider" to video.provider).apply {
                    video.id?.let { put("id", it) }
                    if (video.hidden) put("hidden", true)
                }
            }
            assertEquals(case.getString("name"), RepoFixtures.plain(case.opt("expect")), RepoFixtures.plain(result))
        }
    }

    @Test
    fun event() {
        val order = listOf("v", "seq", "at", "env", "level", "cat", "code", "msg", "data", "video", "count", "stack")
        for (case in cases("event")) {
            val name = case.getString("name")
            val result = DiagnosticSanitizer.sanitizeEvent(input(case))
            val expect = case.opt("expect")
            if (expect == JSONObject.NULL) {
                assertNull(name, result)
                continue
            }
            result!!
            assertEquals(name, RepoFixtures.plain(expect), RepoFixtures.plain(JSONObject(result.json)))
            val keys = RepoFixtures.topLevelKeys(result.json)
            assertEquals("$name: key order", order.filter { it in keys }, keys)
        }
    }

    @Test
    fun coalesce() {
        for (case in cases("coalesce")) {
            val name = case.getString("name")
            val a = DiagnosticSanitizer.sanitizeEvent(case.getJSONObject("a"))!!
            if (case.has("key")) assertEquals(name, case.getString("key"), DiagnosticSanitizer.coalesceKey(a))
            if (case.has("b")) {
                val b = DiagnosticSanitizer.sanitizeEvent(case.getJSONObject("b"))!!
                assertEquals(name, case.getBoolean("same"), DiagnosticSanitizer.coalesceKey(a) == DiagnosticSanitizer.coalesceKey(b))
            }
        }
    }

    @Test
    fun aThrowableKeepsItsFramesNotItsMessage() {
        val error = IllegalStateException("cannot open /storage/emulated/0/Movies/a title.mp4")
        val stack = DiagnosticSanitizer.sanitizeStack(error)
        assertTrue("frames are read from a Throwable", stack.isNotEmpty())
        assertTrue(stack.first(), stack.first().startsWith("DiagnosticSanitizerTest.kt:"))
        assertEquals("IllegalStateException: cannot open <path>", DiagnosticSanitizer.sanitizeErrorMessage(error))
    }

    @Test
    fun aThrowablesMessageLinesAndItsCausesMessagesNeverBecomeFrames() {
        val cause = IllegalArgumentException("KpopChannel:12 Some Song Title 2024\nmy.channel@host:1:2")
        val error = RuntimeException(
            "Could not get video\nNewJeans:7 Super Shy Official MV\nmy.channel@host:1:2\n  at Super Shy (youtube.com/watch:3:4)",
            cause,
        )
        val stack = DiagnosticSanitizer.sanitizeStack(error)
        assertTrue("frames are read", stack.isNotEmpty())
        val ownFrames = (error.stackTrace + cause.stackTrace).filter { it.fileName != null && it.lineNumber >= 0 }.size
        assertEquals(minOf(ownFrames, DiagnosticCatalog.STACK_MAX), stack.size)
        for (frame in stack) {
            assertTrue(frame, frame.matches(Regex("^[A-Za-z0-9._$-]+\\.(?:kt|java):[0-9]+ [A-Za-z0-9_$<>.-]+…?$")))
            for (word in listOf("NewJeans", "Super Shy", "KpopChannel", "Song", "host", "watch")) assertTrue(frame, !frame.contains(word))
        }
        assertTrue(stack.first(), stack.first().startsWith("DiagnosticSanitizerTest.kt:"))
    }

    @Test
    fun aCauseFramesFollowWhenTheThrowableHasFewFrames() {
        val cause = IllegalStateException("x")
        val error = RuntimeException("y", cause)
        error.stackTrace = arrayOf(StackTraceElement("com.example.A", "run", "A.kt", 10), StackTraceElement("com.example.B", "go", null, 3))
        cause.stackTrace = arrayOf(StackTraceElement("com.example.C", "load", "C.kt", 22))
        assertEquals(listOf("A.kt:10 A.run", "C.kt:22 C.load"), DiagnosticSanitizer.sanitizeStack(error))
    }

    @Test
    fun aMapInputIsReadLikeAJsonObject() {
        val event = DiagnosticSanitizer.sanitizeEvent(
            linkedMapOf(
                "seq" to 3L, "at" to "2026-11-11T08:30:00.123Z", "env" to "tv-shell", "level" to "warn",
                "cat" to "native-player", "code" to "fallback",
                "data" to linkedMapOf("fallbackCode" to "http", "httpStatus" to 403, "title" to "x"),
                "video" to DiagnosticVideo("youtube", "NewJeans Super Shy"),
                "stack" to JSONArray(),
            ),
        )!!
        assertEquals(
            "{\"v\":1,\"seq\":3,\"at\":\"2026-11-11T08:30:00.123Z\",\"env\":\"tv-shell\",\"level\":\"warn\",\"cat\":\"native-player\",\"code\":\"fallback\",\"data\":{\"fallbackCode\":\"http\",\"httpStatus\":403},\"video\":{\"provider\":\"youtube\"}}",
            event.json,
        )
    }
}
