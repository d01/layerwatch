package app.layerwatch.history

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrintHistoryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun beginIsIdempotentAndFinishRecordsOutcome() = runBlocking {
        val h = PrintHistory(tmp.root)
        h.begin("task-7", "sample_part", 502, 1_000)
        h.begin("task-7", "sample_part", 502, 2_000) // seen again after a restart
        h.finish("task-7", Outcome.Finished, null, 9_000)
        val r = h.records.value.single()
        assertEquals(1_000, r.firstSeenAtMs)
        assertEquals(Outcome.Finished, r.outcome)
        assertEquals(9_000L, r.endedAtMs)
    }

    @Test fun finishOnlyClosesAnOpenRecord() = runBlocking {
        val h = PrintHistory(tmp.root)
        h.begin("k", "a", null, 1)
        h.finish("k", Outcome.Failed, "0300_400C", 2)
        h.finish("k", Outcome.Finished, null, 3) // late duplicate must not overwrite
        assertEquals(Outcome.Failed, h.records.value.single().outcome)
        assertEquals("0300_400C", h.records.value.single().printError)
    }

    /** Leaving the demo removes its simulated prints, and only those, whatever their key. */
    @Test fun deleteDemoRemovesDemoPrintsOnly() = runBlocking {
        val h = PrintHistory(tmp.root)
        h.begin("task-demo-1700000000000", "bleed_rest", 120, 1) // from before runs existed
        h.begin("run-2", "bleed_rest", 120, 2) // a real print of a job with the demo's name
        h.begin("run-3", "bleed_rest", 120, 3, demo = true)
        assertTrue(PrintHistory(tmp.root).records.value.first { it.key == "run-3" }.demo) // survives reload
        h.deleteDemo()
        assertEquals(listOf("run-2"), h.records.value.map { it.key })
    }

    @Test fun survivesReload() = runBlocking {
        PrintHistory(tmp.root).apply {
            begin("a", "first", 10, 1)
            begin("b", "second", null, 2)
        }
        val reloaded = PrintHistory(tmp.root).records.value
        assertEquals(listOf("b", "a"), reloaded.map { it.key }) // newest first
        assertEquals(Outcome.InProgress, reloaded[0].outcome)
        assertNull(reloaded[0].totalLayers)
    }

    @Test fun timelapseLinkSurvivesReload() = runBlocking {
        PrintHistory(tmp.root).apply {
            begin("task-1234", "case", 81, 1)
            finish("task-1234", Outcome.Finished, null, 2)
            attachTimelapse("task-1234", "video_2026-01-01_08-00-00.mp4")
        }
        val r = PrintHistory(tmp.root).records.value.single()
        assertEquals("video_2026-01-01_08-00-00.mp4", r.timelapse)
        assertEquals(Outcome.Finished, r.outcome)
    }

    @Test fun longKeysStayDistinctAsFileNames() {
        val one = "job-Voron stealthburner main body v2-1729000000000"
        val two = "job-Voron stealthburner main body v2-1729000600000"
        val a = PrintHistory.fileSafe(one, 40)
        val b = PrintHistory.fileSafe(two, 40)
        assertTrue(a != b)
        assertTrue(a.length <= 40)
        assertEquals("task-7", PrintHistory.fileSafe("task-7", 40)) // existing files keep their names
    }

    @Test fun reconcileClosesEntriesWhosePrintEnded() = runBlocking {
        val h = PrintHistory(tmp.root)
        h.begin("task-7", "a", null, 1)
        h.begin("task-83", "b", null, 2)
        h.begin("task-84", "c", null, 3)
        // Printer now reports task-83 finished; task-84 is running.
        h.reconcile(activeKey = "task-84", reportedKey = "task-83", reportedOutcome = Outcome.Finished)
        val byKey = h.records.value.associateBy { it.key }
        assertEquals(Outcome.Unknown, byKey["task-7"]!!.outcome) // ended unseen
        assertEquals(Outcome.Finished, byKey["task-83"]!!.outcome)
        assertEquals(Outcome.InProgress, byKey["task-84"]!!.outcome)
        assertNull("its end wasn't seen, only reported later", byKey["task-83"]!!.endedAtMs)
    }

    /**
     * A print that ended while nothing watched is closed when the app next hears from the
     * printer, maybe weeks later. That moment isn't its end, or the print would seem
     * followed all that time.
     */
    @Test fun aPrintEndedUnseenKeepsWhenItWasLastSeen() = runBlocking {
        val h = PrintHistory(tmp.root)
        h.begin("run-1", "a", null, 1_000)
        h.seen("run-1", 1_000 + 2 * MINUTE)
        h.reconcile(activeKey = null, reportedKey = "run-1", reportedOutcome = Outcome.Finished)
        val r = PrintHistory(tmp.root).records.value.single() // and it survives reload
        assertEquals(Outcome.Finished, r.outcome)
        assertNull(r.endedAtMs)
        assertEquals(1_000 + 2 * MINUTE, r.lastSeenAtMs)
        assertTrue(r.endUnseen)
    }

    /** Reports come every second; the record is rewritten at most once a minute. */
    @Test fun seenIsThrottled() = runBlocking {
        val h = PrintHistory(tmp.root)
        h.begin("run-1", "a", null, 0)
        h.seen("run-1", 30_000)
        assertEquals(0L, h.records.value.single().lastSeenAtMs)
        h.seen("run-1", MINUTE)
        assertEquals(MINUTE, h.records.value.single().lastSeenAtMs)
    }

    /** Both see a live end; if the run tracker's reconcile gets there first, the monitor's finish still counts. */
    @Test fun finishCorrectsAReconcileThatRanFirst() = runBlocking {
        val h = PrintHistory(tmp.root)
        h.begin("run-1", "a", null, 0)
        h.seen("run-1", 10 * MINUTE)
        h.reconcile(activeKey = null, reportedKey = "run-1", reportedOutcome = Outcome.Failed)
        h.finish("run-1", Outcome.Failed, "0300_400C", 10 * MINUTE + 1_000)
        val r = h.records.value.single()
        assertEquals("0300_400C", r.printError)
        assertEquals(10 * MINUTE + 1_000, r.endedAtMs)
        assertTrue(!r.endUnseen)
    }

    /** The monitor lost the printer for an hour and saw it finished on reconnecting: when it ended isn't known. */
    @Test fun anEndSeenOnlyAfterAGapHasNoEndTime() = runBlocking {
        val h = PrintHistory(tmp.root)
        h.begin("run-1", "a", null, 0)
        h.seen("run-1", 20 * MINUTE)
        h.finish("run-1", Outcome.Finished, null, 20 * MINUTE + HOUR)
        h.finish("run-1", Outcome.Unknown, null, 20 * MINUTE + HOUR) // the "print over" path's late call
        val r = h.records.value.single()
        assertEquals(Outcome.Finished, r.outcome)
        assertNull(r.endedAtMs)
        assertEquals(20 * MINUTE, r.lastSeenAtMs)
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
