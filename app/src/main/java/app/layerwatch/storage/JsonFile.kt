package app.layerwatch.storage

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** State the app keeps in small JSON files of its own. */
object JsonFile {
    /**
     * [file] parsed, or null if there is none yet.
     * @throws IOException if it can't be read, or isn't JSON of type [T]: the file is corrupt.
     */
    inline fun <reified T : JsonElement> read(file: File): T? {
        val parsed = parse(file) ?: return null
        return parsed as? T ?: throw IOException("${file.name} isn't a ${T::class.simpleName}")
    }

    fun parse(file: File): JsonElement? {
        if (!file.exists()) return null
        val text = file.readText()
        return try {
            Json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw IOException("${file.name} isn't valid JSON", e)
        }
    }

    /** Replaces [file] with [text] atomically, so a crash mid-write can't leave it half-written. */
    fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * Moves an unreadable [file] aside, so that starting afresh doesn't overwrite what may
     * still be recoverable. Returns where it went.
     */
    fun setAside(file: File): File {
        val aside = File(file.path + ".unreadable-" + System.currentTimeMillis())
        Files.move(file.toPath(), aside.toPath())
        return aside
    }
}
