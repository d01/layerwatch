package app.layerwatch

import android.app.Application
import app.layerwatch.config.AppSettings
import app.layerwatch.config.PrinterConfigStore
import app.layerwatch.history.Outcome
import app.layerwatch.history.PrintHistory
import app.layerwatch.history.PrintRuns
import app.layerwatch.history.Timelapses
import app.layerwatch.job.JobRepository
import app.layerwatch.printer.NetworkMonitor
import app.layerwatch.printer.PrinterRepository
import app.layerwatch.printer.PrinterTls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import app.layerwatch.widget.WidgetState
import app.layerwatch.widget.WidgetStore
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import java.io.File

class LayerwatchApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val configStore by lazy { PrinterConfigStore(this) }
    val settings by lazy { AppSettings(this) }
    val history by lazy { PrintHistory(File(filesDir, "history")) }
    /** Which print is which; everything per print is filed under its run id. */
    val runs by lazy {
        PrintRuns(File(filesDir, "history")) { taskId ->
            history.records.value.firstOrNull { it.key == "task-$taskId" && it.outcome == Outcome.InProgress }?.key
        }
    }
    val jobs by lazy { JobRepository(appScope, printer, tls, runs.current, File(cacheDir, "jobs"), assets) }
    val timelapses by lazy { Timelapses(printer, tls, File(filesDir, "history"), File(cacheDir, "timelapse")) }
    val tls by lazy { PrinterTls(this) }
    val printer by lazy { PrinterRepository(appScope, configStore, tls, NetworkMonitor(this)) }

    override fun onCreate() {
        super.onCreate()
        // The one place reports become runs, in order.
        appScope.launch { printer.status.collect { s -> if (s != null) runs.observe(s, System.currentTimeMillis()) } }
        jobs // start following the running job's file
        // Drop timelapse start lists that no running print needs. Done as the process starts,
        // long before the monitor could reach a print's end and be waiting on one.
        appScope.launch(Dispatchers.IO) {
            timelapses.dropStaleBeforeLists(
                inProgress = history.records.value.filter { it.outcome == Outcome.InProgress }.mapTo(HashSet()) { it.key },
            )
        }
        // Close history entries whose print ended while nothing was watching.
        appScope.launch {
            runs.current.collect { run ->
                if (run == null) return@collect
                history.reconcile(activeKey = run.id.takeIf { run.isActive }, reportedKey = run.id, reportedOutcome = run.end, nowMs = System.currentTimeMillis())
            }
        }
        // Mirror printer state to the home-screen widget whenever reports flow (app open
        // or monitor running). WidgetStore skips writes the widget wouldn't show. With no
        // printer (forgotten, or never set up) the widget is emptied: here, in the same
        // ordered stream, so no late report of the forgotten printer can write it back.
        appScope.launch {
            // The run too: a new print's first reports can come before the tracker names it.
            combine(printer.configLoad, printer.status, printer.lastReportAtMs, runs.current) { load, s, at, run ->
                val cfg = load?.config
                when {
                    load == null -> null // not read yet
                    cfg == null -> WidgetUpdate.Clear
                    s != null && at != null -> WidgetUpdate.Show(WidgetState.from(cfg.serial, s, at, run))
                    else -> null
                }
            }.filterNotNull().distinctUntilChanged().collect { u ->
                when (u) {
                    WidgetUpdate.Clear -> WidgetStore.clear(this@LayerwatchApp)
                    is WidgetUpdate.Show -> WidgetStore.push(this@LayerwatchApp, u.state)
                }
            }
        }
    }
}

private sealed interface WidgetUpdate {
    data object Clear : WidgetUpdate
    data class Show(val state: WidgetState) : WidgetUpdate
}
