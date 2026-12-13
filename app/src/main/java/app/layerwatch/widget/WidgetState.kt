package app.layerwatch.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.glance.appwidget.updateAll
import app.layerwatch.history.PrintRun
import app.layerwatch.printer.printerModelName
import app.layerwatch.protocol.PrinterStatus
import app.layerwatch.storage.JsonFile
import app.layerwatch.ui.components.Format
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** What the widget shows: a flattened, already-formatted copy of the printer's state. */
data class WidgetState(
    val model: String,
    val active: Boolean,
    val phase: String,
    val jobName: String?,
    val percent: Int?,
    val remainingMinutes: Int?,
    val reportAtMs: Long,
    /** The print [active] refers to, once the run tracker has named it; null otherwise. */
    val runId: String? = null,
) {
    companion object {
        fun from(serial: String, s: PrinterStatus, reportAtMs: Long, run: PrintRun?) = WidgetState(
            model = printerModelName(serial),
            active = s.jobState.isActive,
            phase = if (s.jobState == app.layerwatch.protocol.JobState.Idle) "Ready" else Format.phase(s),
            jobName = s.jobName,
            percent = s.percent,
            remainingMinutes = s.remainingMinutes?.takeIf { s.jobState.isActive },
            reportAtMs = reportAtMs,
            // A finished run, or one this report isn't of, would let another print's frame through.
            runId = run?.takeIf { s.jobState.isActive && it.isActive && it.matches(s) }?.id,
        )
    }
}

/**
 * Whether a frame taken during run [frameRun] may be shown with [state]. During a print,
 * only one of that print's own: a frame from an earlier print looks like this one gone
 * wrong. Between prints the last print's frame is the right picture.
 */
internal fun frameFits(state: WidgetState?, frameRun: String?): Boolean =
    state?.active != true || (state.runId != null && state.runId == frameRun)

/**
 * The widget's persisted state: `widget.json`, and `widget.jpg` with the id of the run it
 * was taken during in `widget.jpg.run`, in the app's files dir.
 * The widget reads only these, so it renders the last known state even when nothing
 * of Layerwatch is running.
 */
object WidgetStore {
    private const val TAG = "layerwatch.widget"
    private val lock = Mutex()
    private var lastWritten: WidgetState? = null

    private fun dir(context: Context) = File(context.filesDir, "widget").apply { mkdirs() }

    /** Writes [state] and refreshes widgets if it changed in a way the widget shows. */
    suspend fun push(context: Context, state: WidgetState) = lock.withLock {
        val prev = lastWritten
        val visibleChange = prev == null || prev.copy(reportAtMs = 0) != state.copy(reportAtMs = 0) ||
            state.reportAtMs - prev.reportAtMs > STALE_REFRESH_MS
        if (!visibleChange) return@withLock
        val json = buildJsonObject {
            put("model", state.model)
            put("active", state.active)
            put("phase", state.phase)
            state.jobName?.let { put("job", it) }
            state.percent?.let { put("pct", it) }
            state.remainingMinutes?.let { put("rem", it) }
            put("at", state.reportAtMs)
            state.runId?.let { put("run", it) }
        }
        atomicWrite(File(dir(context), "widget.json")) { it.writeText(json.toString()) }
        lastWritten = state
        refresh(context)
    }

    /** Stores a camera frame taken during run [runId] for the widget, downscaled to keep RemoteViews light. */
    suspend fun pushFrame(context: Context, frame: Bitmap, runId: String) {
        val w = 480
        val scaled = Bitmap.createScaledBitmap(frame, w, (frame.height * w.toFloat() / frame.width).toInt(), true)
        // Picture first: between the two writes the new picture carries the old run, which
        // hides it; the other order would show the old picture as this run's.
        atomicWrite(File(dir(context), "widget.jpg")) { f -> f.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 80, it) } }
        atomicWrite(File(dir(context), "widget.jpg.run")) { it.writeText(runId) }
        refresh(context)
    }

    /** Empties the widget, as when the printer is forgotten: its state and its chamber photo go. */
    suspend fun clear(context: Context) = lock.withLock {
        for (name in listOf("widget.json", "widget.jpg", "widget.jpg.run")) {
            val f = File(dir(context), name)
            if (f.exists() && !f.delete()) throw IOException("Couldn't delete ${f.path}")
        }
        lastWritten = null
        refresh(context)
    }

    /** The last state written; null before the first, or if the file is unreadable (the next push rewrites it). */
    fun read(context: Context): WidgetState? {
        val file = File(dir(context), "widget.json")
        val o = try {
            JsonFile.read<JsonObject>(file) ?: return null
        } catch (e: IOException) {
            Log.w(TAG, "${file.name} is unreadable; showing nothing until the next report", e)
            return null
        }
        fun str(k: String) = (o[k] as? JsonPrimitive)?.content
        fun long(k: String) = (o[k] as? JsonPrimitive)?.longOrNull
        return WidgetState(
            model = str("model") ?: "Printer",
            active = str("active") == "true",
            phase = str("phase") ?: "—",
            jobName = str("job"),
            percent = long("pct")?.toInt(),
            remainingMinutes = long("rem")?.toInt(),
            reportAtMs = long("at") ?: 0L,
            runId = str("run"),
        )
    }

    /** The stored frame, if it may be shown with [state] (see [frameFits]). */
    fun readFrame(context: Context, state: WidgetState?): Bitmap? {
        val jpg = File(dir(context), "widget.jpg")
        if (!jpg.exists()) return null
        // Frames from before runs were recorded have no run file: fine between prints, never during one.
        val frameRun = File(dir(context), "widget.jpg.run").takeIf { it.exists() }?.readText()
        return if (frameFits(state, frameRun)) BitmapFactory.decodeFile(jpg.path) else null
    }

    private suspend fun refresh(context: Context) {
        PrinterWidget().updateAll(context)
    }

    private inline fun atomicWrite(target: File, write: (File) -> Unit) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        write(tmp)
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    /** Re-render at least this often so the "as of" age doesn't go stale on screen. */
    private const val STALE_REFRESH_MS = 60_000L
}
