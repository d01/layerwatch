package app.layerwatch.storage

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class JsonFileTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun missingFileIsNothingYet() = assertNull(JsonFile.read<JsonObject>(File(tmp.root, "none.json")))

    @Test fun writesAndReadsBack() {
        val f = File(tmp.root, "sub/state.json")
        JsonFile.write(f, """{"a":1}""")
        assertEquals("1", JsonFile.read<JsonObject>(f)!!["a"].toString())
        assertFalse(File(f.path + ".tmp").exists())
    }

    @Test fun corruptOrMistypedFileIsAnIOException() {
        val f = File(tmp.root, "state.json").apply { writeText("""{"a":""") }
        assertThrows(IOException::class.java) { JsonFile.read<JsonObject>(f) }
        f.writeText("""{"a":1}""")
        assertThrows(IOException::class.java) { JsonFile.read<JsonArray>(f) }
    }

    /** What makes starting afresh safe: the unreadable file is kept, not overwritten. */
    @Test fun setAsideKeepsTheContent() {
        val f = File(tmp.root, "history.json").apply { writeText("[{broken") }
        val aside = JsonFile.setAside(f)
        assertFalse(f.exists())
        assertEquals("[{broken", aside.readText())
        assertEquals(tmp.root, aside.parentFile)
    }
}
