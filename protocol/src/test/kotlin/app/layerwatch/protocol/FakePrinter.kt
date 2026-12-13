package app.layerwatch.protocol

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * An in-process MQTT broker that behaves like the X1C closely enough to test
 * [PrinterConnection]: answers CONNECT/SUBSCRIBE/PINGREQ, and replies to a pushall with
 * [reports]. Can reject credentials, drop clients, or go silent like a dead VPN tunnel.
 */
class FakePrinter(
    private val serial: String,
    private val accessCode: String,
    private val reports: List<String>,
) : AutoCloseable {
    private val server = ServerSocket(0)
    val port: Int get() = server.localPort

    val connects = AtomicInteger()
    val pushalls = AtomicInteger()
    val pings = AtomicInteger()
    val requests = CopyOnWriteArrayList<String>()
    /** Sessions that ended in an I/O error: the client hung up, or [dropClients] cut it off. */
    val hangups = AtomicInteger()
    /** Sessions the client ended cleanly with DISCONNECT. */
    val disconnects = AtomicInteger()
    @Volatile var silent = false
    /** While set, CONNACK waits for it to open, holding the client mid-handshake. */
    @Volatile var connackGate: CountDownLatch? = null
    private val clients = CopyOnWriteArrayList<Socket>()
    /** Anything else that broke one of the fake's threads; [close] rethrows the first, failing the test. */
    private val failures = CopyOnWriteArrayList<Throwable>()

    init {
        worker("fake-printer") {
            while (true) {
                val c = try {
                    server.accept()
                } catch (e: SocketException) {
                    if (server.isClosed) break // close() stops the server
                    throw e
                }
                clients += c
                worker("fake-printer-session") {
                    try {
                        c.use(::serve)
                    } catch (e: IOException) {
                        hangups.incrementAndGet()
                    }
                }
            }
        }
    }

    /** Abruptly drops every connected client (printer reboot, WiFi blip). */
    fun dropClients() = clients.forEach { it.close() }.also { clients.clear() }

    override fun close() {
        dropClients()
        server.close()
        failures.firstOrNull()?.let { throw AssertionError("FakePrinter failed", it) }
    }

    private fun worker(name: String, body: () -> Unit) = thread(isDaemon = true, name = name) {
        try {
            body()
        } catch (e: Throwable) { // exception-policy: worker-boundary (surfaced by close())
            failures += e
        }
    }

    private fun serve(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        while (true) {
            val header = input.read()
            if (header < 0) throw EOFException()
            val body = ByteArray(readLength(input)).also { input.readFully(it) }
            if (silent) continue // swallow everything, answer nothing
            when (header ushr 4) {
                1 -> { // CONNECT: password is the last string in the payload
                    connects.incrementAndGet()
                    connackGate?.let { check(it.await(5, TimeUnit.SECONDS)) { "CONNACK gate never opened" } }
                    val ok = String(body).endsWith(accessCode)
                    out.packet(0x20, byteArrayOf(0, if (ok) 0 else 5))
                    if (!ok) return
                }
                8 -> out.packet(0x90, byteArrayOf(body[0], body[1], 0)) // SUBACK
                3 -> { // PUBLISH from client = a command
                    val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                    val topic = String(body, 2, topicLen)
                    val payload = String(body, 2 + topicLen, body.size - 2 - topicLen)
                    check(topic == "device/$serial/request") { "unexpected topic $topic" }
                    requests += payload
                    if ("pushall" in payload) {
                        pushalls.incrementAndGet()
                        reports.forEach { out.publish("device/$serial/report", it) }
                    }
                }
                12 -> { pings.incrementAndGet(); out.packet(0xD0, ByteArray(0)) } // PINGRESP
                14 -> { disconnects.incrementAndGet(); return } // DISCONNECT
            }
        }
    }

    fun publishToAll(report: String) = clients.forEach { c ->
        try {
            c.getOutputStream().publish("device/$serial/report", report)
        } catch (e: IOException) {
            hangups.incrementAndGet() // that client is gone; the others still get it
        }
    }

    /** Sends a raw packet to every client, e.g. a malformed one. */
    fun sendToAll(header: Int, body: ByteArray) = clients.forEach { c -> c.getOutputStream().packet(header, body) }

    private fun OutputStream.publish(topic: String, payload: String) {
        val t = topic.toByteArray()
        val p = payload.toByteArray()
        packet(0x30, byteArrayOf((t.size ushr 8).toByte(), t.size.toByte()) + t + p)
    }

    private fun OutputStream.packet(header: Int, body: ByteArray) = synchronized(this) {
        write(header)
        var len = body.size
        do {
            var d = len % 128
            len /= 128
            if (len > 0) d = d or 0x80
            write(d)
        } while (len > 0)
        write(body)
        flush()
    }

    private fun readLength(input: DataInputStream): Int {
        var value = 0
        var mul = 1
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException()
            value += (b and 0x7F) * mul
            if (b and 0x80 == 0) return value
            mul *= 128
        }
    }
}
