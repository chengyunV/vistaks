package com.vistaks.tv.diagnostics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** The compiled DiagnosticCatalog equals the repository's app/src/diagnostics/catalog.json, field by field. */
class DiagnosticCatalogTest {
    private val json by lazy { RepoFixtures.catalog() }

    private fun spec(value: DiagnosticDataSpec): Map<String, Any?> = when (value) {
        DiagnosticDataSpec.Number -> mapOf("type" to "number")
        DiagnosticDataSpec.Bool -> mapOf("type" to "boolean")
        is DiagnosticDataSpec.Enum -> mapOf("type" to "enum", "values" to value.values)
    }

    @Test
    fun equalsTheJson() {
        val compiled = linkedMapOf<String, Any?>(
            "version" to DiagnosticCatalog.VERSION,
            "codePattern" to DiagnosticCatalog.CODE_PATTERN,
            "dataKeyPattern" to DiagnosticCatalog.DATA_KEY_PATTERN,
            "envs" to DiagnosticCatalog.ENVS,
            "levels" to DiagnosticCatalog.LEVELS,
            "videoProviders" to DiagnosticCatalog.VIDEO_PROVIDERS,
            "videoIdPatterns" to DiagnosticCatalog.VIDEO_ID_PATTERNS,
            "urlHosts" to DiagnosticCatalog.URL_HOSTS,
            "limits" to DiagnosticCatalog.LIMITS,
            "coalesceKey" to mapOf("fields" to DiagnosticCatalog.COALESCE_KEY_FIELDS, "dataTypes" to DiagnosticCatalog.COALESCE_KEY_DATA_TYPES),
            "storage" to DiagnosticCatalog.STORAGE,
            "tvShellEnvironmentKeys" to DiagnosticCatalog.TV_SHELL_ENVIRONMENT_KEYS,
            "categories" to DiagnosticCatalog.CATEGORIES.mapValues { (_, category) ->
                mapOf("codes" to category.codes, "data" to category.data.mapValues { spec(it.value) })
            },
        )
        assertEquals(RepoFixtures.plain(json), RepoFixtures.plain(compiled))
    }

    @Test
    fun theNamedConstantsAreTheLimits() {
        val limits = json.getJSONObject("limits")
        assertEquals(limits.getInt("msgMax"), DiagnosticCatalog.MSG_MAX)
        assertEquals(limits.getInt("stringValueMax"), DiagnosticCatalog.STRING_VALUE_MAX)
        assertEquals(limits.getInt("stackMax"), DiagnosticCatalog.STACK_MAX)
        assertEquals(limits.getInt("coalesceSeconds"), DiagnosticCatalog.COALESCE_SECONDS)
        assertEquals(limits.getInt("eventsPerMinute"), DiagnosticCatalog.EVENTS_PER_MINUTE)
        assertEquals(limits.getInt("retentionDays"), DiagnosticCatalog.RETENTION_DAYS)
        assertEquals(limits.getInt("tvShellErrorScreenEvents"), DiagnosticCatalog.TV_SHELL_ERROR_SCREEN_EVENTS)
        val shell: JSONObject = json.getJSONObject("storage").getJSONObject("tv-shell")
        assertEquals(shell.getString("file"), DiagnosticCatalog.TV_SHELL_FILE)
        assertEquals(shell.getInt("rotateBytes"), DiagnosticCatalog.TV_SHELL_ROTATE_BYTES)
        assertEquals(shell.getInt("keepFiles"), DiagnosticCatalog.TV_SHELL_KEEP_FILES)
        assertEquals(shell.getInt("memoryRing"), DiagnosticCatalog.TV_SHELL_MEMORY_RING)
    }
}
