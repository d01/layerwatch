package app.layerwatch.monitor

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import app.layerwatch.LayerwatchApp
import app.layerwatch.printer.printerModelName
import app.layerwatch.camera.Snapshot
import app.layerwatch.history.Outcome
import app.layerwatch.job.JobLoad
import app.layerwatch.protocol.JobState
import app.layerwatch.protocol.PrinterStatus
import app.layerwatch.protocol.job.FilamentForecast
import app.layerwatch.protocol.job.JobFile
import app.layerwatch.protocol.job.ProgressMarkers
import app.layerwatch.protocol.PrintEvent
import app.layerwatch.protocol.LinkState
import app.layerwatch.protocol.PrintEventDetector
import app.layerwatch.widget.WidgetStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import java.io.IOException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Follows one print with the app closed.
 *
 * Lifecycle: started by the app when it's open and sees a print in
 * progress; holds the printer connection so progress and alerts stay live; stops itself
 * once the print ends, after posting the finished/failed alert. Nothing runs between
 * prints — the next one is picked up the next time the app is opened during it.
 *
 * A `connectedDevice` foreground service: no daily time cap, fits a networked printer.
 * While printing the connection costs ~26 MB/h.
 */
class PrintMonitorService : Service() {
    // One thread: the coroutines below share `hold`.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private lateinit var notes: MonitorNotifications
    private var hold: (() -> Unit)? = null
    private val alertJobs = mutableListOf<Job>()

    private val app get() = application as LayerwatchApp
    private val repo get() = app.printer

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notes = MonitorNotifications(this)
        startForeground(
            MonitorNotifications.ID_ONGOING,
            notes.ongoing(model(), repo.status.value, repo.link.value, repo.lastReportAtMs.value, null, System.currentTimeMillis()),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        hold = repo.acquire()
        scope.launch { followPrint() }
        scope.launch { watchLostContact() }
        scope.launch { updateOngoing() }
        scope.launch { stopWhenDisabled() }
        scope.launch { stopWhenForgotten() }
        scope.launch { refreshWidgetFrame() }
        Log.i(TAG, "monitor started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        hold?.invoke()
        hold = null
        scope.cancel()
        Log.i(TAG, "monitor stopped")
        super.onDestroy()
    }

    /**
     * Turns reports into alerts, and ends the service when the job is over. One collector
     * so the final alert is always posted before stopping.
     */
    private suspend fun followPrint() {
        val detector = PrintEventDetector()
        val history = app.history
        var key: String? = null
        var over = false
        repo.status.filterNotNull().collect { s ->
            if (over) return@collect
            if (s.jobState.isActive && key == null) {
                // The app's run tracker sees this report too; wait for it to name the run.
                val run = withTimeoutOrNull(RUN_WAIT_MS) { app.runs.current.first { it != null && it.isActive && it.matches(s) } }
                if (run != null) {
                    key = run.id
                    history.begin(run.id, s.jobName, s.totalLayers, System.currentTimeMillis(), demo = repo.config.value?.isDemo == true)
                    // Note which timelapses already exist, so the one this print adds can be found.
                    scope.launch {
                        try {
                            app.timelapses.snapshotBefore(run.id)
                        } catch (e: IOException) {
                            // Its timelapse is then told apart by a list taken as it ends.
                            Log.w(TAG, "couldn't list timelapses as ${run.id} started", e)
                        }
                    }
                }
            }
            // When it was last seen running is what dates its end if the end itself goes unseen.
            if (s.jobState.isActive) key?.let { history.seen(it, System.currentTimeMillis()) }
            detector.update(s).forEach { e ->
                Log.i(TAG, "event: $e")
                val recordKey = key
                val outcome = when (e) {
                    is PrintEvent.Finished -> Outcome.Finished
                    is PrintEvent.Failed -> Outcome.Failed
                    is PrintEvent.Stopped -> Outcome.Stopped
                    else -> null
                }
                if (outcome != null && recordKey != null) {
                    history.finish(recordKey, outcome, (e as? PrintEvent.Failed)?.printError, System.currentTimeMillis())
                }
                // Off the collector so the snapshot never delays the next report.
                alertJobs += scope.launch {
                    val picture = postAlertWithSnapshot(this@PrintMonitorService, notes, e)
                    val run = recordKey ?: app.runs.current.value?.id
                    if (picture != null && run != null) WidgetStore.pushFrame(this@PrintMonitorService, picture, run)
                    if (picture != null && outcome != null && recordKey != null) history.attachSnapshot(recordKey, picture)
                }
                alertJobs.removeAll { it.isCompleted }
            }
            if (s.jobState != JobState.Unknown && !s.jobState.isActive) {
                // Ended without a finished/failed transition we saw (e.g. stopped to idle).
                over = true
                key?.let { history.finish(it, Outcome.Unknown, s.printError, System.currentTimeMillis()) }
                Log.i(TAG, "print over (${s.jobState}); stopping once alerts are out and the timelapse is written")
                // The printer writes the timelapse only now; seeing it appear is what ties it to this print.
                val lapse = key?.let { k ->
                    scope.launch {
                        withTimeoutOrNull(TIMELAPSE_WAIT_MS) { app.timelapses.awaitNew(k) }?.let { history.attachTimelapse(k, it) }
                    }
                }
                // The "finished" snapshot is the one people most want; let it land.
                withTimeoutOrNull(SNAPSHOT_GRACE_MS) { alertJobs.joinAll() }
                // Once another print has started, stop waiting on the old one's file.
                val nextPrint = lapse?.let { l -> scope.launch { repo.status.first { it?.jobState?.isActive == true }; l.cancel() } }
                lapse?.join()
                nextPrint?.cancel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    /**
     * Alert once if the print goes unheard-from for [LOST_AFTER_MS]; clear on recovery.
     * Judged by the age of the last report, not link transitions, which flap
     * Waiting <-> Connecting on every retry.
     */
    private suspend fun watchLostContact() {
        var alerted = false
        while (true) {
            val last = repo.lastReportAtMs.value
            val silentFor = last?.let { System.currentTimeMillis() - it } ?: 0L
            when {
                repo.link.value is LinkState.Online -> if (alerted) { notes.clearLostContact(); alerted = false }
                last != null && silentFor >= LOST_AFTER_MS && !alerted -> {
                    notes.lostContact(model(), last)
                    alerted = true
                }
            }
            delay(15_000)
        }
    }

    /**
     * Refresh the foreground notification on change, at most every [NOTIFY_MIN_MS].
     * Conflated, not collectLatest: a new value must wait out the delay, not cancel it.
     */
    private suspend fun updateOngoing() {
        var markersFor: JobFile? = null
        var markers: ProgressMarkers? = null
        combine(repo.status, repo.link, repo.lastReportAtMs, app.jobs.state) { s, link, last, load -> Quad(s, link, last, load) }
            .conflate()
            .collect { (s, link, last, load) ->
                if (s?.jobState?.isActive == false) return@collect // stopping; don't repost
                val job = (load as? JobLoad.Ready)?.job
                if (job !== markersFor) {
                    markersFor = job
                    markers = job?.gcode?.let(ProgressMarkers::from)
                }
                notes.postOngoing(
                    notes.ongoing(
                        model(), s, link, last, s?.chamberLightOn, System.currentTimeMillis(),
                        markers = markers, toolColor = { tool -> filamentColor(job, s, tool) },
                    )
                )
                if (s != null && job?.gcode != null) warnFilamentChange(s, job)
                delay(NOTIFY_MIN_MS)
            }
    }

    private val warnedChanges = mutableSetOf<Int>()

    /** Heads-up ~[CHANGE_WARN_MIN] minutes before each AMS filament change, once per change. */
    private fun warnFilamentChange(s: PrinterStatus, job: JobFile) {
        val model = job.gcode ?: return
        val (change, minutes) = ProgressMarkers.minutesToNextChange(model, s.layer ?: return) ?: return
        if (minutes > CHANGE_WARN_MIN || !warnedChanges.add(change.layer)) return
        val filament = job.slice?.filaments?.firstOrNull { it.id == change.toTool + 1 }
        val trays = s.ams.flatMap { it.trays }.associateBy { it.slot }
        val need = FilamentForecast.compute(model, job.settings, s.layer ?: 0, s.amsMapping, trays).firstOrNull { it.tool == change.toTool }
        val tray = need?.amsSlot?.let { trays[it] }
        val what = listOfNotNull(tray?.name ?: filament?.type, need?.amsSlot?.let { "slot ${it % 4 + 1}" }).joinToString(" · ").ifBlank { "filament ${change.toTool + 1}" }
        val detail = need?.let { n -> "%.0f g needed".format(n.neededG) + (n.availableG?.let { ", ~%.0f g on spool".format(it) } ?: "") }
        notes.filamentChangeSoon(model(), minutes, change.layer, what, detail)
    }

    /** ARGB for a slicer filament slot: the slicer's colour, else the mapped AMS spool's. */
    private fun filamentColor(job: JobFile?, s: PrinterStatus?, tool: Int): Int? {
        val hex = job?.slice?.filaments?.firstOrNull { it.id == tool + 1 }?.colorHex?.removePrefix("#")
            ?: s?.let { st ->
                val usedTools = job?.gcode?.layers?.flatMap { it.extrudedMmByTool.keys }?.toSortedSet()?.toList().orEmpty()
                FilamentForecast.amsSlot(tool, usedTools, st.amsMapping)?.let { slot -> st.ams.flatMap { it.trays }.firstOrNull { it.slot == slot }?.colorHex }
            }
        return hex?.take(6)?.toLongOrNull(16)?.let { (0xFF000000 or it).toInt() }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    /**
     * A fresh chamber frame for the home-screen widget every [WIDGET_FRAME_MS] (~0.5 MB each).
     * The widget hides frames from other prints, so a new print has none until this grabs
     * one: while it can't (offline, the run not yet named, the camera on screen still
     * connecting) it looks again every [WIDGET_RECHECK_MS] rather than waiting out the whole
     * interval. A grab that fails on its own (the printer's camera unreachable) waits it out.
     */
    private suspend fun refreshWidgetFrame() {
        while (true) {
            val cfg = repo.config.value
            val run = app.runs.current.value?.takeIf { it.isActive }
            if (cfg == null || run == null || repo.link.value !is LinkState.Online) {
                delay(WIDGET_RECHECK_MS)
                continue
            }
            val fromScreen = Snapshot.cameraOnScreen
            val frame = Snapshot.grab(this, app.tls, cfg)
            if (frame != null) WidgetStore.pushFrame(this, frame, run.id)
            delay(if (frame == null && fromScreen) WIDGET_RECHECK_MS else WIDGET_FRAME_MS)
        }
    }

    private suspend fun stopWhenDisabled() {
        app.settings.watchInBackground.first { !it }
        Log.i(TAG, "background watching turned off")
        stopSelf()
    }

    /**
     * Forgetting the printer ends the watch. Its reports stop, so the print would never be seen
     * to end, and with no report time the lost-contact alert never fires either: the service
     * would run on with a stale notification. configLoad, not config: config is null until loaded.
     */
    private suspend fun stopWhenForgotten() {
        repo.configLoad.first { it != null && it.config == null }
        Log.i(TAG, "printer forgotten")
        stopSelf()
    }

    private fun model() = repo.config.value?.serial?.let(::printerModelName) ?: "printer"

    companion object {
        private const val TAG = "layerwatch.monitor"
        private const val LOST_AFTER_MS = 2 * 60_000L
        private const val NOTIFY_MIN_MS = 2_000L
        private const val SNAPSHOT_GRACE_MS = 15_000L
        private const val RUN_WAIT_MS = 5_000L
        /** Seen: the file is there within a minute or two of the print finishing. */
        private const val TIMELAPSE_WAIT_MS = 6 * 60_000L
        private const val WIDGET_FRAME_MS = 10 * 60_000L
        private const val WIDGET_RECHECK_MS = 30_000L
        private const val CHANGE_WARN_MIN = 2

        /**
         * Only legal while the app is visible, which is the only time it's called; it may
         * have just gone to the background, and then the next visit starts it.
         */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, PrintMonitorService::class.java))
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "couldn't start monitor: app not visible", e)
            }
        }

        fun stop(context: Context) = context.stopService(Intent(context, PrintMonitorService::class.java))
    }
}
