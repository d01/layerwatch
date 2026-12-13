package app.layerwatch.printer

import android.util.Log
import app.layerwatch.config.PrinterConfig
import app.layerwatch.config.PrinterConfigStore
import app.layerwatch.protocol.LinkState
import app.layerwatch.protocol.DemoPrinter
import app.layerwatch.protocol.PrinterConnection
import app.layerwatch.protocol.PrinterLink
import app.layerwatch.protocol.PrinterEndpoint
import app.layerwatch.protocol.PrinterStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * App-wide owner of the printer connection.
 *
 * The connection runs while anything holds demand ([acquire]): the visible UI today, the
 * print-monitoring service later. When demand drops to zero it lingers briefly so that
 * rotating, folding or a quick app switch doesn't tear the session down.
 */
class PrinterRepository(
    private val scope: CoroutineScope,
    configStore: PrinterConfigStore,
    private val tls: PrinterTls,
    val network: NetworkMonitor,
) {
    /** Null until the stored config has been read; then [Loaded], possibly with no printer. */
    val configLoad: StateFlow<Loaded?> = configStore.config
        .map { Loaded(it) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    val config: StateFlow<PrinterConfig?> = configLoad
        .map { it?.config }
        .stateIn(scope, SharingStarted.Eagerly, null)

    data class Loaded(val config: PrinterConfig?)

    private val _connection = MutableStateFlow<PrinterLink?>(null)
    val connection: StateFlow<PrinterLink?> = _connection

    val link: StateFlow<LinkState> = _connection
        .flatMapLatest { it?.link ?: flowOf(LinkState.Stopped) }
        .stateIn(scope, SharingStarted.Eagerly, LinkState.Stopped)
    val status: StateFlow<PrinterStatus?> = _connection
        .flatMapLatest { it?.status ?: flowOf(null) }
        .stateIn(scope, SharingStarted.Eagerly, null)
    val lastReportAtMs: StateFlow<Long?> = _connection
        .flatMapLatest { it?.lastReportAtMs ?: flowOf(null) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    // Guarded by this object's monitor, like every start() and stop() of the connection: the
    // config collector and the linger run on [scope]'s worker threads while acquire() and
    // releases come from the main thread.
    private var demand = 0
    private var lingerJob: Job? = null

    init {
        // Rebuild the connection whenever the config changes (setup, new access code).
        scope.launch { config.collect(::replaceConnection) }
        // A new default network means existing sockets are bound to a dead path.
        scope.launch {
            network.state.map { it.networkId }.distinctUntilChanged().drop(1).collect { id ->
                if (id != null) {
                    Log.i(TAG, "default network changed; reconnecting now")
                    _connection.value?.reconnectNow()
                }
            }
        }
    }

    /**
     * Swaps in the connection for [cfg]. The swap is synchronized with [acquire]: between
     * stopping the old connection and publishing the new one, an acquire() would restart the
     * old one, which nothing would ever stop again.
     */
    private fun replaceConnection(cfg: PrinterConfig?) {
        // Built before taking the lock: the TLS context is CPU work, and acquire() runs on the main thread.
        val next = cfg?.let {
            if (it.isDemo) DemoPrinter(scope)
            else PrinterConnection(
                PrinterEndpoint(it.host, it.serial, it.accessCode),
                tls.socketFactory(it.serial),
                scope,
            )
        }
        synchronized(this) {
            _connection.value?.stop()
            _connection.value = next
            if (demand > 0) next?.start()
        }
    }

    /**
     * Hold the connection open until the returned handle is released. After the last
     * release it lingers briefly so a fold, rotation or quick app switch is seamless.
     */
    @Synchronized
    fun acquire(): () -> Unit {
        demand++
        lingerJob?.cancel()
        _connection.value?.start()
        var released = false
        return {
            synchronized(this) {
                if (!released) {
                    released = true
                    demand--
                    if (demand == 0) {
                        lingerJob = scope.launch {
                            delay(LINGER_MS)
                            synchronized(this@PrinterRepository) {
                                // An acquire() just after the delay ended was too late for its
                                // cancel() to stop this coroutine, so check demand again here.
                                if (demand == 0) _connection.value?.stop()
                            }
                        }
                    }
                }
            }
        }
    }

    fun reconnectNow() = _connection.value?.reconnectNow()

    private companion object {
        const val TAG = "layerwatch.repo"
        const val LINGER_MS = 15_000L
    }
}
