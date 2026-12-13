package app.layerwatch.ui.details

import app.layerwatch.protocol.JobState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LayerProgressTest {
    @Test fun duringAPrint() {
        assertEquals("printed", layerProgress(4, printingLayer = 5))
        assertEquals("now printing", layerProgress(5, printingLayer = 5))
        assertEquals("to print", layerProgress(6, printingLayer = 5))
    }

    /** The printer reports layer 0 while it heats and levels: nothing is printing yet. */
    @Test fun whileWarmingUpTheFirstLayerIsUpNext() {
        assertEquals("up next", layerProgress(1, printingLayer = 0))
        assertEquals("to print", layerProgress(2, printingLayer = 0))
    }

    /** A past print, or one that has ended: a failed one never printed its later layers, so say nothing. */
    @Test fun noPrintNoProgress() = assertNull(layerProgress(5, printingLayer = null))

    @Test fun onlyAnActivePrintHasAPrintingLayer() {
        assertEquals(12, printingLayer(JobState.Running, 12))
        assertEquals(12, printingLayer(JobState.Paused, 12))
        assertEquals(0, printingLayer(JobState.Preparing, null))
        assertNull(printingLayer(JobState.Finished, 40))
        assertNull(printingLayer(JobState.Failed, 17))
        assertNull(printingLayer(null, null))
    }
}
