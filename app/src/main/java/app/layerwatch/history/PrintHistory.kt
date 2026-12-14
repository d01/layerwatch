package app.layerwatch.history

import android.graphics.Bitmap
import android.util.Log
import app.layerwatch.storage.JsonFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class Outcome { InProgress, Finished, Failed, Stopped, Unknown }

/** One print the monitor followed. */
data class PrintRecord(
    /** The print's [PrintRun.id]; records from before runs existed use `task-<task id>`. */
    val key: String,
    val jobName: String?,
    /** When Layerwatch first saw it running — the print may have started earlier. */
    val firstSeenAtMs: Long,
    /** When its end was seen; null while it runs, or if nothing saw it end (see [endUnseen]). */
    val endedAtMs: Long?,
    val outcome: Outcome,
    val printError: String?,
    val totalLayers: Int?,
    /** Final chamber snapshot, relative to the history directory. */
    val snapshotFile: String?,
    /** This print's timelapse in the printer's /timelapse, seen being written as it ended. */
    val timelapse: String? = null,
    /** A simulated print of the demo printer, removed when the user leaves the demo. */
    val demo: Boolean = false,
    /** When the monitor last saw it running; up to [PrintHistory.SEEN_EVERY_MS] behind while it follows. */
    val lastSeenAtMs: Long? = null,
    /** Closed by [PrintHistory.reconcile], nothing having seen it end; the monitor's finish can still correct it. */
    val reconciled: Boolean = false,
) {
    /** Over, but nothing saw it end: it ended at some time after [lastSeenAtMs]. */
    val endUnseen get() = outcome != Outcome.InProgress && endedAtMs == null

    internal fun toJson() = buildJsonObject {
        put("key", key)
        jobName?.let { put("job", it) }
        put("seen", firstSeenAtMs)
        endedAtMs?.let { put("ended", it) }
        put("outcome", outcome.name)
        printError?.let { put("error", it) }
        totalLayers?.let { put("layers", it) }
        snapshotFile?.let { put("snapshot", it) }
        timelapse?.let { put("timelapse", it) }
        if (demo) put("demo", true)
        lastSeenAtMs?.let { put("lastSeen", it) }
        if (reconciled) put("reconciled", true)
    }

    companion object {
        internal fun fromJson(o: JsonObject): PrintRecord? {
            fun str(k: String) = (o[k] as? JsonPrimitive)?.content
            fun long(k: String) = (o[k] as? JsonPrimitive)?.longOrNull
            return PrintRecord(
                key = str("key") ?: return null,
                jobName = str("job"),
                firstSeenAtMs = long("seen") ?: return null,
                endedAtMs = long("ended"),
                outcome = str("outcome")?.let { name -> Outcome.entries.firstOrNull { it.name == name } } ?: Outcome.Unknown,
                printError = str("error"),
                totalLayers = long("layers")?.toInt(),
                snapshotFile = str("snapshot"),
                timelapse = str("timelapse"),
                demo = str("demo") == "true",
                lastSeenAtMs = long("lastSeen"),
                reconciled = str("reconciled") == "true",
            )
        }
    }
}

/**
 * Print history kept on the phone: `history.json` plus one JPEG per print in [dir].
 * Small by nature (one entry per print), so the whole list is held in memory and the
 * file rewritten atomically on change. Newest first, capped at [MAX_RECORDS].
 */
class PrintHistory(private val dir: File) {
    private val file = File(dir, "history.json")
    private val lock = Mutex()
    private val _records = MutableStateFlow(load())
    val records: StateFlow<List<PrintRecord>> = _records.asStateFlow()

    /** Start (or resume) the record for a print seen running. Idempotent per key. */
    suspend fun begin(key: String, jobName: String?, totalLayers: Int?, nowMs: Long, demo: Boolean = false) = edit { list ->
        if (list.any { it.key == key }) list
        else listOf(PrintRecord(key, jobName, nowMs, null, Outcome.InProgress, null, totalLayers, null, demo = demo, lastSeenAtMs = nowMs)) + list
    }

    /** Notes that [key]'s print was seen running at [nowMs]. Saved at most every [SEEN_EVERY_MS]. */
    suspend fun seen(key: String, nowMs: Long) {
        val r = _records.value.firstOrNull { it.key == key && it.outcome == Outcome.InProgress } ?: return
        if (r.lastSeenAtMs != null && nowMs - r.lastSeenAtMs < SEEN_EVERY_MS) return
        edit { list -> list.map { if (it.key == key && it.outcome == Outcome.InProgress) it.copy(lastSeenAtMs = nowMs) else it } }
    }

    /**
     * Closes [key]'s record as the monitor saw it end, correcting a [reconcile] that got there
     * first; a record already finished stays as it is. If the print hadn't been seen for over
     * [SEEN_GAP_MS] (the printer was out of reach), it ended at some unknown time since then,
     * so no end time is recorded.
     */
    suspend fun finish(key: String, outcome: Outcome, printError: String?, nowMs: Long) = edit { list ->
        list.map { r ->
            if (r.key != key || !(r.outcome == Outcome.InProgress || r.reconciled)) r
            else r.copy(
                outcome = outcome, printError = printError, reconciled = false,
                endedAtMs = nowMs.takeIf { r.lastSeenAtMs == null || it - r.lastSeenAtMs <= SEEN_GAP_MS },
            )
        }
    }

    suspend fun attachSnapshot(key: String, bitmap: Bitmap) {
        val name = "snap-" + fileSafe(key, 40) + ".jpg"
        val tmp = File(dir, "$name.tmp")
        tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        Files.move(tmp.toPath(), File(dir, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
        edit { list -> list.map { if (it.key == key) it.copy(snapshotFile = name) else it } }
    }

    suspend fun attachTimelapse(key: String, name: String) = edit { list ->
        list.map { if (it.key == key) it.copy(timelapse = name) else it }
    }

    /**
     * Closes records left "in progress" whose print is no longer running, e.g. because the
     * monitor wasn't alive when it ended. [activeKey] is the job the printer is running now
     * (null if none); [reportedKey]/[reportedOutcome] what it says about its last job.
     *
     * No end time: this can run weeks after the print ended, the first time the app hears
     * from the printer again. The record keeps when it was last seen running.
     */
    suspend fun reconcile(activeKey: String?, reportedKey: String?, reportedOutcome: Outcome?) = edit { list ->
        list.map { r ->
            if (r.outcome != Outcome.InProgress || r.key == activeKey) r
            else r.copy(
                outcome = if (r.key == reportedKey && reportedOutcome != null) reportedOutcome else Outcome.Unknown,
                endedAtMs = null,
                reconciled = true,
            )
        }
    }

    fun snapshot(record: PrintRecord): File? = record.snapshotFile?.let { File(dir, it) }?.takeIf { it.exists() }

    suspend fun deleteWhere(predicate: (PrintRecord) -> Boolean) = edit { list ->
        list.filter(predicate).forEach { snapshot(it)?.delete() }
        list.filterNot(predicate)
    }

    /**
     * Removes the demo printer's simulated prints. Those from before runs existed are keyed by
     * the demo's task id; later ones are marked [PrintRecord.demo]. Not by job name: a real
     * printer can print a job of the same name.
     */
    suspend fun deleteDemo() = deleteWhere { it.demo || it.key.startsWith("task-demo-") }

    suspend fun delete(key: String) = edit { list ->
        list.firstOrNull { it.key == key }?.let { snapshot(it)?.delete() }
        list.filterNot { it.key == key }
    }

    private suspend fun edit(change: (List<PrintRecord>) -> List<PrintRecord>) = lock.withLock {
        val next = change(_records.value).take(MAX_RECORDS)
        if (next == _records.value) return@withLock
        // Snapshots of records that fell off the end go with them.
        _records.value.filter { old -> next.none { it.key == old.key } }.forEach { snapshot(it)?.delete() }
        _records.value = next
        JsonFile.write(file, JsonArray(next.map { it.toJson() }).toString())
    }

    /** The saved history. One that can't be read is set aside, not lost to the next save. */
    private fun load(): List<PrintRecord> = try {
        JsonFile.read<JsonArray>(file).orEmpty().mapNotNull { (it as? JsonObject)?.let(PrintRecord::fromJson) }
    } catch (e: IOException) {
        val aside = JsonFile.setAside(file)
        Log.w(TAG, "${file.name} is unreadable; starting afresh, the old one kept as ${aside.name}", e)
        emptyList()
    }

    companion object {
        const val MAX_RECORDS = 200
        /** How often a running print's last-seen time is saved. */
        const val SEEN_EVERY_MS = 60_000L
        /** Unseen for longer than this, a print's end can't be dated by when it was seen over. */
        const val SEEN_GAP_MS = 3 * SEEN_EVERY_MS
        private const val TAG = "layerwatch.history"

        /**
         * [key] as a file name part of at most [max] characters. A longer key keeps its start
         * plus a hash of the whole, so keys that differ only at the end (same job name, other
         * time) never share a file; short keys map as they always have.
         */
        fun fileSafe(key: String, max: Int): String {
            val safe = key.filter { it.isLetterOrDigit() || it == '-' }
            return if (safe.length <= max) safe else safe.take(max - 9) + "-" + "%08x".format(key.hashCode())
        }
    }
}
