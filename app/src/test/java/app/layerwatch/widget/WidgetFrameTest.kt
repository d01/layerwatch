package app.layerwatch.widget

import app.layerwatch.history.PrintRuns
import app.layerwatch.protocol.PrinterStatus
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WidgetFrameTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun state(active: Boolean, runId: String?) =
        WidgetState("X1 Carbon", active, "Printing", "case", 40, 20, reportAtMs = 1, runId = runId)

    private fun report(state: String, job: String) = PrinterStatus.from(buildJsonObject {
        put("gcode_state", state)
        put("subtask_name", job)
        put("task_id", "1234")
    })

    @Test fun betweenPrintsTheLastPrintsFrameShows() {
        assertTrue(frameFits(state(active = false, runId = null), "run-1"))
        assertTrue(frameFits(state(active = false, runId = null), null))
        assertTrue(frameFits(null, "run-1"))
    }

    @Test fun duringAPrintOnlyItsOwnFrameShows() {
        val printing = state(active = true, runId = "run-2")
        assertTrue(frameFits(printing, "run-2"))
        assertFalse("the previous print's frame", frameFits(printing, "run-1"))
        assertFalse("a frame from before frames were tagged", frameFits(printing, null))
    }

    @Test fun aPrintNotYetNamedShowsNoFrame() {
        val printing = state(active = true, runId = null)
        assertFalse(frameFits(printing, null))
        assertFalse(frameFits(printing, "run-1"))
    }

    @Test fun theStateNamesOnlyTheRunItsReportIsOf() {
        val runs = PrintRuns(tmp.root)
        val running = report("RUNNING", "case")
        runs.observe(running, 1)
        val first = runs.current.value!!
        assertEquals(first.id, WidgetState.from("00M0TEST0000000", running, 1, first).runId)

        val finished = report("FINISH", "case")
        runs.observe(finished, 2)
        val ended = runs.current.value!!
        assertNull("not printing", WidgetState.from("00M0TEST0000000", finished, 2, ended).runId)

        // A new print's first report, before the tracker has seen it: the old run isn't it.
        assertNull(WidgetState.from("00M0TEST0000000", report("PREPARE", "lid"), 3, ended).runId)
        // An active run of another job isn't it either.
        assertNull(WidgetState.from("00M0TEST0000000", report("RUNNING", "lid"), 3, first).runId)
    }
}
