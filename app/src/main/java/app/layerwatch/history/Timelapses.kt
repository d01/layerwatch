package app.layerwatch.history

import android.util.Log
import app.layerwatch.printer.PrinterRepository
import app.layerwatch.printer.PrinterTls
import app.layerwatch.protocol.ftps.FtpsClient
import app.layerwatch.protocol.ftps.RemoteFile
import app.layerwatch.storage.Partials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Where a timelapse download stands, app-wide (it outlives the screen that started it). */
sealed interface Download {
    data class Running(val bytes: Long, val total: Long) : Download
    /** [savedToMovies]: how the copy to Movies went, when the download was asked to make one. */
    data class Done(val file: File, val savedToMovies: Boolean? = null) : Download
    data class Failed(val message: String) : Download
}

/** A print's timelapse on the printer. */
data class TimelapseRef(val name: String, val size: Long) {
    val path get() = "$DIR/$name"
    val thumbnailPath get() = "$DIR/thumbnail/${name.removeSuffix(".mp4")}.jpg"

    companion object { const val DIR = "/timelapse" }
}

/**
 * Links each print to its timelapse by watching the printer write it. The printer puts no
 * job or task id in the file, its MQTT reports or the MP4, and its file names and times
 * come from clocks that drift by hours, so neither can be matched to a print later. What
 * is certain: the file appears only once the print is over, and no other print can run
 * meanwhile. So the existing names are recorded as a print starts, and as it ends the one
 * file added since is that print's; its name is stored on the history record. A print
 * whose end Layerwatch didn't see has no timelapse rather than a guessed one.
 */
class Timelapses(
    private val printer: PrinterRepository,
    private val tls: PrinterTls,
    private val historyDir: File,
    private val cacheDir: File,
) {
    private val _downloads = MutableStateFlow<Map<String, Download>>(emptyMap())
    /** By timelapse file name. Absent = not started (or cached from an earlier run: see [cachedFile]). */
    val downloads: StateFlow<Map<String, Download>> = _downloads.asStateFlow()

    fun cachedFile(ref: TimelapseRef): File? = File(cacheDir, ref.name).takeIf { it.exists() && it.length() == ref.size }

    internal fun report(name: String, d: Download) {
        _downloads.value = _downloads.value + (name to d)
    }

    private fun beforeFile(key: String) = File(historyDir, beforeName(key))

    /**
     * Deletes the start lists of prints not in progress. Run at startup, before the monitor
     * can be waiting on one: [awaitNew] deletes its own, so these are from prints that ended
     * while nothing was watching, or from waits the process didn't outlive.
     */
    fun dropStaleBeforeLists(inProgress: Set<String>) {
        historyDir.listFiles { f -> isStaleBeforeList(f.name, inProgress) }.orEmpty().forEach { f ->
            if (f.delete()) Log.i(TAG, "dropped ${f.name}") else Log.w(TAG, "couldn't delete ${f.name}")
        }
    }

    /**
     * Record the timelapse files that exist as [key] starts. Idempotent. Retries while the
     * printer's WiFi drops out: without this list the print's file can't be told apart.
     * @throws IOException from the last try if the printer stays unreachable throughout.
     */
    suspend fun snapshotBefore(key: String) = withContext(Dispatchers.IO) {
        if (printer.config.value?.isDemo == true) return@withContext
        val f = beforeFile(key)
        if (f.exists()) return@withContext
        val names = retrying("listing timelapses before $key", tries = SNAPSHOT_TRIES) { list() }.map { it.name }
        historyDir.mkdirs()
        val tmp = File(historyDir, f.name + ".tmp")
        tmp.writeText(names.joinToString("\n"))
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE)
        Log.i(TAG, "recorded ${names.size} existing timelapses before $key")
    }

    /**
     * Called as [key]'s print ends: waits for the printer to write that print's timelapse
     * and returns its name. Null if none appears (timelapse off, or the print never got
     * going) or if the file can't be singled out. The caller bounds the wait.
     */
    suspend fun awaitNew(key: String): String? = withContext(Dispatchers.IO) {
        if (printer.config.value?.isDemo == true) return@withContext null
        val before = beforeFile(key)
        try {
            // Without the start list, a list taken now does: the file isn't written yet.
            val baseline = before.takeIf { it.exists() }?.readLines()?.filter { it.isNotEmpty() }?.toSet()
                ?: retrying("listing timelapses as $key ends") { list() }.map { it.name }.toSet()
            var added: NewFile = NewFile.None
            while (added == NewFile.None) {
                delay(RETRY_MS)
                added = newFile(baseline, retrying("looking for $key's timelapse") { list() })
            }
            (added as? NewFile.One)?.name
                .also { Log.i(TAG, if (it != null) "timelapse of $key is $it" else "several new timelapses since $key started; not linking") }
        } finally {
            // Found, timed out, or given up for the next print: the list has served its purpose.
            before.delete()
        }
    }

    /** [name] on the printer now, with its size; null if it's been deleted there. */
    suspend fun find(name: String): TimelapseRef? = withContext(Dispatchers.IO) {
        if (printer.config.value?.isDemo == true) return@withContext null
        list().firstOrNull { it.name == name }?.let { TimelapseRef(it.name, it.size) }
    }

    /**
     * Runs [block] until it succeeds, waiting [RETRY_MS] after each I/O failure (the
     * printer's WiFi drops out). After [tries] failures the last one is thrown; by default
     * there's no limit, for callers that bound the wait themselves.
     */
    private suspend fun <T> retrying(what: String, tries: Int = Int.MAX_VALUE, block: () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return block()
            } catch (e: IOException) { // exception-policy: transient-retry
                if (attempt >= tries) throw e
                Log.w(TAG, "$what failed (try $attempt): $e")
                attempt++
            }
            delay(RETRY_MS)
        }
    }

    /** Small thumbnail the printer keeps for each timelapse; cached. Null if it can't be had. */
    suspend fun thumbnail(ref: TimelapseRef): File? = withContext(Dispatchers.IO) {
        val out = File(cacheDir, "thumb-${ref.name.removeSuffix(".mp4")}.jpg")
        if (out.exists() && out.length() > 0) return@withContext out
        try {
            download(ref.thumbnailPath, out) {}
            out
        } catch (e: IOException) {
            // Only a poster: the screen falls back to the print's final snapshot.
            Log.w(TAG, "no thumbnail for ${ref.name}: $e")
            null
        }
    }

    /**
     * Downloads the video into the cache, resuming a partial file from an earlier attempt.
     * Runs inside [TimelapseDownloadJob] so it survives the user leaving the app.
     */
    suspend fun download(ref: TimelapseRef, onProgress: (Long) -> Unit): File = withContext(Dispatchers.IO) {
        cachedFile(ref)?.let { return@withContext it }
        cacheDir.mkdirs()
        val out = File(cacheDir, ref.name)
        val part = File(cacheDir, ref.name + ".part")
        if (part.length() > ref.size) part.delete()
        val offset = part.length()
        client().use { ftp ->
            java.io.FileOutputStream(part, /* append = */ true).buffered().use { ftp.retrieve(ref.path, it, offset, onProgress) }
        }
        if (part.length() != ref.size) throw IOException("Download incomplete (${part.length()} of ${ref.size} bytes)")
        Files.move(part.toPath(), out.toPath(), StandardCopyOption.ATOMIC_MOVE)
        prune()
        out
    }

    private fun list(): List<RemoteFile> = client().use { ftp -> ftp.list(TimelapseRef.DIR).filter { !it.isDirectory && it.name.endsWith(".mp4") } }

    private fun download(path: String, out: File, onProgress: (Long) -> Unit) {
        cacheDir.mkdirs()
        // Unique per attempt: two screens can ask for the same thumbnail at once.
        val part = File.createTempFile(out.name + ".", ".part", out.parentFile)
        try {
            client().use { ftp -> part.outputStream().buffered().use { ftp.retrieve(path, it, onProgress = onProgress) } }
            Files.move(part.toPath(), out.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            part.delete() // doesn't resume; the failure still propagates
        }
    }

    /** @throws IOException if no printer is set up (it can be forgotten mid-print). */
    private fun client(): FtpsClient {
        val cfg = printer.config.value ?: throw IOException("No printer is set up")
        return FtpsClient.connect(tls.socketFactory(cfg.serial), cfg.host, "bblp", cfg.accessCode)
    }

    /**
     * Videos are 5–20 MB; keep the few most recently watched. A video's partial file is kept so
     * the download can resume, unless it has sat untouched for [STALE_PART_MS].
     */
    private fun prune() {
        Partials.deleteStale(cacheDir, STALE_PART_MS)
        cacheDir.listFiles { f -> f.name.endsWith(".mp4") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(4)
            ?.forEach { it.delete() }
    }

    internal sealed interface NewFile {
        data object None : NewFile
        data class One(val name: String) : NewFile
        data object Several : NewFile
    }

    internal companion object {
        private const val TAG = "layerwatch.timelapse"
        private const val RETRY_MS = 10_000L
        private const val SNAPSHOT_TRIES = 30
        private const val STALE_PART_MS = 7 * 24 * 60 * 60 * 1000L

        private const val BEFORE_PREFIX = "timelapse-before-"

        /** The file in the history folder listing the timelapses that existed as [key] started. */
        fun beforeName(key: String) = BEFORE_PREFIX + PrintHistory.fileSafe(key, 60)

        /** Whether [name] is a start list (or its unfinished temp file) of a print not in [inProgress]. */
        fun isStaleBeforeList(name: String, inProgress: Set<String>): Boolean =
            name.startsWith(BEFORE_PREFIX) && inProgress.none { name == beforeName(it) }

        /** What the printer added to [now] since [baseline]: a finished print adds exactly one file. */
        fun newFile(baseline: Set<String>, now: List<RemoteFile>): NewFile {
            val added = now.filter { it.name !in baseline }
            return when (added.size) {
                0 -> NewFile.None
                1 -> NewFile.One(added.single().name)
                else -> NewFile.Several
            }
        }
    }
}
