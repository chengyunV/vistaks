package com.vistaks.tv.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import java.io.File
import java.math.BigDecimal

/**
 * The repository files the shell's diagnostics are pinned to (ADR-0105): app/src/diagnostics/catalog.json and
 * scripts/fixtures/diagnostic_sanitize.json. Found by walking up from the test's working directory; outside the
 * repository (a build from the published tv-android/ source bundle) the tests that need them are skipped.
 */
internal object RepoFixtures {
    private val root: File? by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "scripts/fixtures/diagnostic_sanitize.json").isFile && File(dir, "app/src/diagnostics/catalog.json").isFile) return@lazy dir
            dir = dir.parentFile
        }
        null
    }

    private fun read(relative: String): JSONObject {
        val base = root
        assumeTrue("not inside the Vistaks repository: $relative is not here", base != null)
        return JSONObject(File(base, relative).readText(Charsets.UTF_8))
    }

    fun catalog(): JSONObject = read("app/src/diagnostics/catalog.json")

    fun sanitizeFixture(): JSONObject = read("scripts/fixtures/diagnostic_sanitize.json")

    /** org.json values as plain Kotlin ones (maps, lists, BigDecimal numbers, null), so two can be compared. */
    fun plain(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> value.keys().asSequence().filter { it != "\$comment" }.associateWith { plain(value.opt(it)) }
        is JSONArray -> (0 until value.length()).map { plain(value.opt(it)) }
        is Map<*, *> -> value.entries.associate { (key, inner) -> key.toString() to plain(inner) }
        is List<*> -> value.map { plain(it) }
        is Boolean, is String -> value
        is Number -> BigDecimal(value.toString()).stripTrailingZeros()
        else -> value.toString()
    }

    /** The top-level keys of a JSON object text in the order they are written. */
    fun topLevelKeys(json: String): List<String> {
        val keys = ArrayList<String>()
        var depth = 0
        var index = 0
        var expectKey = false
        while (index < json.length) {
            val char = json[index]
            when {
                char == '"' -> {
                    val start = index + 1
                    index += 1
                    while (json[index] != '"') index += if (json[index] == '\\') 2 else 1
                    if (depth == 1 && expectKey) keys.add(json.substring(start, index))
                    expectKey = false
                }
                char == '{' || char == '[' -> {
                    depth += 1
                    expectKey = char == '{' && depth == 1
                }
                char == '}' || char == ']' -> depth -= 1
                char == ',' -> expectKey = depth == 1
            }
            index += 1
        }
        return keys
    }
}
