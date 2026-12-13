package app.layerwatch.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.glance.appwidget.updateAll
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
) {
    companion object {
        fun from(serial: String, s: PrinterStatus, reportAtMs: Long) = WidgetState(
            model = printerModelName(serial),
            active = s.jobState.isActive,
            phase = if (s.jobState == app.layerwatch.protocol.JobState.Idle) "Ready" else Format.phase(s),
            jobName = s.jobName,
            percent = s.percent,
            remainingMinutes = s.remainingMinutes?.takeIf { s.jobState.isActive },
            reportAtMs = reportAtMs,
        )
    }
}

/**
 * The widget's persisted state: `widget.json` + `widget.jpg` in the app's files dir.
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
        }
        atomicWrite(File(dir(context), "widget.json")) { it.writeText(json.toString()) }
        lastWritten = state
        refresh(context)
    }

    /** Stores a camera frame for the widget, downscaled to keep RemoteViews light. */
    suspend fun pushFrame(context: Context, frame: Bitmap) {
        val w = 480
        val scaled = Bitmap.createScaledBitmap(frame, w, (frame.height * w.toFloat() / frame.width).toInt(), true)
        atomicWrite(File(dir(context), "widget.jpg")) { f -> f.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 80, it) } }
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
        )
    }

    fun readFrame(context: Context): Bitmap? =
        File(dir(context), "widget.jpg").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }

    private suspend fun refresh(context: Context) {
        runCatching { PrinterWidget().updateAll(context) }.onFailure { Log.w(TAG, "widget update failed: $it") }
    }

    private inline fun atomicWrite(target: File, write: (File) -> Unit) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        write(tmp)
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    /** Re-render at least this often so the "as of" age doesn't go stale on screen. */
    private const val STALE_REFRESH_MS = 60_000L
}
