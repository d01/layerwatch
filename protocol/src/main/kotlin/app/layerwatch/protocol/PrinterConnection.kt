package app.layerwatch.protocol

import app.layerwatch.protocol.mqtt.MqttAuthException
import app.layerwatch.protocol.mqtt.MqttPacket
import app.layerwatch.protocol.mqtt.MqttSession
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger
import javax.net.SocketFactory
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

data class PrinterEndpoint(val host: String, val serial: String, val accessCode: String)

sealed interface LinkState {
    data object Stopped : LinkState
    data class Connecting(val attempt: Int) : LinkState
    data class Online(val sinceMs: Long) : LinkState
    /** Disconnected; the next attempt starts at [retryAtMs] unless [PrinterConnection.reconnectNow] is called. */
    data class Waiting(val reason: String, val retryAtMs: Long, val attempt: Int) : LinkState
    /** The printer rejected the access code. No automatic retries until [PrinterConnection.reconnectNow]. */
    data class AuthFailed(val message: String) : LinkState
}

/**
 * Keeps an MQTT session to one printer alive and folds its reports into [status].
 *
 * Robustness rules, because printers often sit on weak WiFi and are reached over a VPN:
 * - A session with no inbound packet for [Timing.deadAfterMs] is declared dead, even if
 *   TCP hasn't noticed: the socket read times out every [Timing.pingIntervalMs], which
 *   sends a PINGREQ, and the PINGRESP counts as traffic.
 * - Reconnects back off exponentially with jitter, capped at [Timing.backoffMaxMs], and
 *   reset once a report actually arrives (not merely on TCP connect).
 * - [reconnectNow] skips the wait, for when the app learns the network changed.
 * - The last known [status] is kept while offline; [lastReportAtMs] says how old it is.
 */
class PrinterConnection(
    private val endpoint: PrinterEndpoint,
    private val socketFactory: SocketFactory,
    private val scope: CoroutineScope,
    private val timing: Timing = Timing(),
    private val port: Int = 8883,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PrinterLink {
    data class Timing(
        val connectTimeoutMs: Int = 10_000,
        val pingIntervalMs: Int = 10_000,
        val deadAfterMs: Long = 25_000,
        val keepAliveSec: Int = 60,
        val backoffBaseMs: Long = 1_000,
        val backoffMaxMs: Long = 30_000,
    )

    private val _link = MutableStateFlow<LinkState>(LinkState.Stopped)
    override val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _status = MutableStateFlow<PrinterStatus?>(null)
    override val status: StateFlow<PrinterStatus?> = _status.asStateFlow()

    private val _lastReportAtMs = MutableStateFlow<Long?>(null)
    override val lastReportAtMs: StateFlow<Long?> = _lastReportAtMs.asStateFlow()

    /** The merged raw report, for fields not yet modelled in [PrinterStatus]. */
    val merger = ReportMerger()

    private val reportTopic = "device/${endpoint.serial}/report"
    private val requestTopic = "device/${endpoint.serial}/request"
    private val sequence = AtomicLong(1)
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private val clientId = "layerwatch-" + Random.nextInt(0, Int.MAX_VALUE).toString(36)

    @Volatile private var session: MqttSession? = null
    private val linkLock = Any()
    /** The supervisor; read and replaced only under [linkLock]. */
    private var job: Job? = null

    /**
     * Starts the supervisor unless it's running. Under [linkLock]: callers on different threads
     * would otherwise each see no job and launch one, and their sessions, sharing one client id,
     * would keep knocking each other off the printer.
     */
    override fun start() {
        synchronized(linkLock) {
            if (job?.isActive == true) return
            job = scope.launch(ioDispatcher) { superviseLoop() }
        }
    }

    override fun stop() {
        val current = synchronized(linkLock) {
            job?.cancel()
            job = null
            _link.value = LinkState.Stopped
            session.also { session = null }
        }
        current?.let(::closeInBackground)
    }

    /**
     * Sets the link state from the supervisor, unless [stop] has cancelled it: a loop still
     * unwinding from its closed session must not overwrite Stopped, or a newer loop's state.
     */
    private suspend fun setLink(state: LinkState) {
        val context = coroutineContext
        synchronized(linkLock) { if (context.isActive) _link.value = state }
    }

    /**
     * Makes [s] the current session, unless [stop] got in first. Under [linkLock], so either
     * stop() finds the session and closes it, or the loop finds itself cancelled; never neither.
     */
    private suspend fun adopt(s: MqttSession): Boolean {
        val context = coroutineContext
        synchronized(linkLock) {
            if (!context.isActive) return false
            session = s
            return true
        }
    }

    /** Clears [s] as the current session, unless stop() or a newer loop has replaced it. */
    private fun release(s: MqttSession) {
        synchronized(linkLock) { if (session === s) session = null }
    }

    /**
     * Drop the current session (if any) and connect immediately, resetting backoff.
     *
     * Takes the session before kicking: the kick can wake a waiting loop, which may open
     * and publish a new session before the next line runs, and that one must survive.
     */
    override fun reconnectNow() {
        val current = session
        kick.trySend(Unit)
        current?.let(::closeInBackground)
    }

    /**
     * Closes [s] so its blocked read fails and the supervisor moves on. On a thread of its
     * own: callers may be on the main thread, and closing TLS writes to the network.
     */
    private fun closeInBackground(s: MqttSession) {
        Thread(s::close, "mqtt-close").start()
    }

    /** Ask the printer for a full state dump. */
    fun requestFullStatus(): Boolean = send(PrinterCommands.pushAll(nextSequence()))

    override fun setChamberLight(on: Boolean): Boolean = send(PrinterCommands.chamberLight(nextSequence(), on))
    override fun pause(): Boolean = send(PrinterCommands.pause(nextSequence()))
    override fun resume(): Boolean = send(PrinterCommands.resume(nextSequence()))
    override fun stopPrint(): Boolean = send(PrinterCommands.stop(nextSequence()))
    override fun setSpeed(level: SpeedLevel): Boolean = send(PrinterCommands.speed(nextSequence(), level))
    override fun skipObjects(ids: List<Int>): Boolean = send(PrinterCommands.skipObjects(nextSequence(), ids))
    override fun startDrying(amsId: Int, settings: DryingSettings): Boolean = send(PrinterCommands.startDrying(nextSequence(), amsId, settings))
    override fun stopDrying(amsId: Int): Boolean = send(PrinterCommands.stopDrying(nextSequence(), amsId))

    private fun nextSequence() = sequence.getAndIncrement()

    /**
     * Publishes a raw command to the printer. Returns false if it couldn't be sent: offline,
     * or the session broke while sending, in which case it's dropped so the supervisor
     * reconnects now rather than at its next ping.
     */
    fun send(json: String): Boolean {
        val s = session ?: return false
        return try {
            s.publish(requestTopic, json.toByteArray())
            true
        } catch (e: IOException) {
            log.info("command not sent, dropping the session: ${e.message}")
            s.close()
            false
        }
    }

    private suspend fun superviseLoop() {
        var attempt = 0
        while (coroutineContext.isActive) {
            setLink(LinkState.Connecting(attempt))
            var reason: String
            try {
                // A plain call, not runInterruptible: sockets ignore interrupts, and if stop()
                // cancelled meanwhile, runInterruptible would drop the opened session unclosed.
                val s = MqttSession.open(
                    socketFactory, endpoint.host, port, clientId,
                    username = "bblp", password = endpoint.accessCode,
                    keepAliveSec = timing.keepAliveSec,
                    connectTimeoutMs = timing.connectTimeoutMs,
                    readTimeoutMs = timing.pingIntervalMs,
                )
                s.use {
                    if (!adopt(s)) return // stopped while connecting; use{} closes it
                    try {
                        s.subscribe(reportTopic)
                        requestFullStatus()
                        setLink(LinkState.Online(clock()))
                        runInterruptible { readLoop(s) { attempt = 0 } }
                    } finally {
                        release(s)
                    }
                }
                reason = "Connection ended"
            } catch (e: MqttAuthException) {
                setLink(LinkState.AuthFailed(e.message ?: "Access code rejected"))
                kick.receive() // wait for reconnectNow(), e.g. after the user fixes the code
                attempt = 0
                continue
            } catch (e: IOException) {
                reason = e.message ?: e.javaClass.simpleName
            }

            val delayMs = backoff(attempt++)
            setLink(LinkState.Waiting(reason, clock() + delayMs, attempt))
            if (withTimeoutOrNull(delayMs) { kick.receive() } != null) attempt = 0
        }
    }

    /**
     * Runs until the session dies. [onReport] fires after each accepted status report.
     *
     * Pings on a fixed schedule, not only when the printer goes quiet: while printing it
     * reports every second, so a silence-triggered ping never fires, and the printer drops
     * a client it hasn't heard from within 1.5 × keep-alive (seen as a reconnect every ~95 s).
     */
    private fun readLoop(s: MqttSession, onReport: () -> Unit) {
        var lastRx = clock()
        var lastPing = clock()
        while (true) {
            if (clock() - lastPing >= timing.pingIntervalMs) {
                s.ping()
                lastPing = clock()
            }
            val packet = try {
                s.readPacket()
            } catch (_: SocketTimeoutException) {
                val silent = clock() - lastRx
                if (silent >= timing.deadAfterMs) throw IOException("No response from printer for ${silent / 1000}s")
                continue
            }
            lastRx = clock()
            if (packet is MqttPacket.Publish && packet.topic == reportTopic) {
                if (merger.apply(packet.payload.decodeToString())) {
                    _status.value = PrinterStatus.from(merger.state)
                }
                _lastReportAtMs.value = lastRx
                onReport()
            }
        }
    }

    private fun backoff(attempt: Int): Long {
        val exp = timing.backoffBaseMs shl attempt.coerceAtMost(10)
        val capped = exp.coerceAtMost(timing.backoffMaxMs)
        return capped / 2 + Random.nextLong(capped / 2 + 1) // "equal jitter"
    }

    private companion object {
        val log: Logger = Logger.getLogger("layerwatch.mqtt")
    }
}
