package app.layerwatch.ui.history

import app.layerwatch.history.Outcome
import app.layerwatch.history.PrintRecord
import app.layerwatch.ui.components.Format

private fun minutesBetween(fromMs: Long, toMs: Long) = Format.duration(((toMs - fromMs) / 60_000).toInt())

/** The history list's one-liner on how long a print was followed; null while it runs. */
internal fun followedSummary(r: PrintRecord): String? = when {
    r.outcome == Outcome.InProgress -> null
    r.endedAtMs != null -> "followed ${minutesBetween(r.firstSeenAtMs, r.endedAtMs)}"
    else -> "end not seen"
}

/**
 * The entry screen's rows on when the print was followed. A print whose end nothing saw
 * shows when it was last seen running instead of an end time it doesn't have.
 */
internal fun followedRows(r: PrintRecord): List<Pair<String, String>> {
    val from = Format.clockTime(r.firstSeenAtMs)
    return when {
        r.outcome == Outcome.InProgress -> listOf("Followed" to "$from – …")
        r.endedAtMs != null -> listOf(
            "Followed" to "$from – ${Format.clockTime(r.endedAtMs)}",
            "Duration followed" to minutesBetween(r.firstSeenAtMs, r.endedAtMs),
        )
        r.lastSeenAtMs != null -> listOf(
            "Followed" to "$from – last seen ${Format.clockTime(r.lastSeenAtMs)}",
            "End" to "not seen",
            "Duration followed" to minutesBetween(r.firstSeenAtMs, r.lastSeenAtMs),
        )
        else -> listOf("Followed" to "from $from", "End" to "not seen")
    }
}
