package app.layerwatch.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PartialsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val now = 1_800_000_000_000L
    private val day = 24 * 60 * 60 * 1000L

    private fun file(name: String, ageMs: Long) = File(tmp.root, name).apply {
        writeText("x")
        setLastModified(now - ageMs)
    }

    @Test fun deletesOnlyPartialsOlderThanTheLimit() {
        val stale = file("a.gcode.3mf.part", 2 * day)
        val fresh = file("b.gcode.3mf.part", 10 * 60 * 1000L) // a download that's still running
        val done = file("c.gcode.3mf", 30 * day)

        assertEquals(1, Partials.deleteStale(tmp.root, maxAgeMs = day, nowMs = now))

        assertFalse(stale.exists())
        assertTrue(fresh.exists())
        assertTrue("finished files aren't partials", done.exists())
    }

    @Test fun aMissingFolderHasNone() = assertEquals(0, Partials.deleteStale(File(tmp.root, "none"), day, now))
}
