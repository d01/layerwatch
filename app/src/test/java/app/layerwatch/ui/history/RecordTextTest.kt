package app.layerwatch.ui.history

import app.layerwatch.history.Outcome
import app.layerwatch.history.PrintRecord
import app.layerwatch.ui.components.Format
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecordTextTest {
    private val start = 1_800_000_000_000L
    private val minute = 60_000L

    private fun record(outcome: Outcome, ended: Long?, lastSeen: Long?) = PrintRecord(
        key = "run-1", jobName = "a", firstSeenAtMs = start, endedAtMs = ended, outcome = outcome,
        printError = null, totalLayers = null, snapshotFile = null, lastSeenAtMs = lastSeen,
    )

    @Test fun anEndSeenShowsHowLongItWasFollowed() {
        val r = record(Outcome.Finished, start + 130 * minute, start + 129 * minute)
        assertEquals("followed 2h 10m", followedSummary(r))
        assertEquals(
            listOf(
                "Followed" to Format.clockTime(start) + " – " + Format.clockTime(start + 130 * minute),
                "Duration followed" to "2h 10m",
            ),
            followedRows(r),
        )
    }

    @Test fun anEndUnseenShowsWhenItWasLastSeen() {
        val r = record(Outcome.Finished, ended = null, lastSeen = start + 45 * minute)
        assertEquals("end not seen", followedSummary(r))
        assertEquals(
            listOf(
                "Followed" to Format.clockTime(start) + " – last seen " + Format.clockTime(start + 45 * minute),
                "End" to "not seen",
                "Duration followed" to "45m",
            ),
            followedRows(r),
        )
    }

    /** Closed by an older version, or before last-seen times were kept: nothing to go on. */
    @Test fun anEndUnseenWithNoLastSightingClaimsNoDuration() {
        val r = record(Outcome.Unknown, ended = null, lastSeen = null)
        assertEquals("end not seen", followedSummary(r))
        assertEquals(listOf("Followed" to "from " + Format.clockTime(start), "End" to "not seen"), followedRows(r))
    }

    @Test fun inProgress() {
        val r = record(Outcome.InProgress, ended = null, lastSeen = start + 5 * minute)
        assertNull(followedSummary(r))
        assertEquals(listOf("Followed" to Format.clockTime(start) + " – …"), followedRows(r))
    }
}
