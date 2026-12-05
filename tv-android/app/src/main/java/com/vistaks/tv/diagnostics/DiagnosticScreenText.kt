package com.vistaks.tv.diagnostics

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The text of the native error screen's 「診斷紀錄」 view (ADR-0105 §F): the environment summary, then the shell's
 * newest events, newest first, one or two monospace lines each. Pure (JVM-testable); the view only sets it on a
 * TextView. Everything in it is already sanitized: codes, enum values, numbers and booleans.
 */
internal object DiagnosticScreenText {
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

    /**
     * [notice] is the one-line 「只含技術資訊…」, [eventsHeader] the line above the events (already formatted with
     * the counts), [empty] what shows with no event; [zone] the TV's time zone.
     */
    fun render(
        environment: List<Pair<String, Any>>,
        events: List<DiagnosticEvent>,
        notice: String,
        eventsHeader: String,
        empty: String,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val out = StringBuilder()
        out.append(notice).append('\n').append('\n')
        val width = environment.maxOfOrNull { it.first.length } ?: 0
        for ((key, value) in environment) out.append(key.padEnd(width)).append("  ").append(shown(value)).append('\n')
        out.append('\n').append("--- ").append(eventsHeader).append(" ---").append('\n')
        if (events.isEmpty()) out.append(empty).append('\n')
        for (event in events) {
            out.append(time(event.at, zone)).append("  ").append(event.level.padEnd(5)).append("  ")
                .append(event.cat).append('/').append(event.code)
            if (event.count != null) out.append("  x").append(event.count)
            out.append('\n')
            val details = ArrayList<String>()
            event.data?.forEach { (key, value) -> details.add("$key=${shown(value)}") }
            event.video?.let { video -> details.add("video=${video.provider}") }
            if (details.isNotEmpty()) out.append("    ").append(details.joinToString(" ")).append('\n')
            event.stack?.firstOrNull()?.let { out.append("    at ").append(it).append('\n') }
        }
        return out.toString().trimEnd('\n')
    }

    private fun time(at: String, zone: ZoneId): String = try {
        TIME.withZone(zone).format(Instant.parse(at))
    } catch (_: Exception) {
        at
    }

    /** A value as the summary prints it: strings bare, numbers without `.0`, booleans as words. */
    private fun shown(value: Any): String = when (value) {
        is Number -> DiagnosticJson.number(value)
        else -> value.toString()
    }
}
