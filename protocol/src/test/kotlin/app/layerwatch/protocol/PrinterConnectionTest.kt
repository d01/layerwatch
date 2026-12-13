package app.layerwatch.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.net.SocketFactory

/** Runs [PrinterConnection] against [FakePrinter] over real loopback sockets. */
class PrinterConnectionTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val printer = FakePrinter(Fixtures.SERIAL, "secret", Fixtures.captureReports)
    private val fast = PrinterConnection.Timing(
        connectTimeoutMs = 2_000,
        pingIntervalMs = 200,
        deadAfterMs = 800,
        backoffBaseMs = 50,
        backoffMaxMs = 200,
    )

    private fun connection(code: String = "secret") = PrinterConnection(
        PrinterEndpoint("127.0.0.1", Fixtures.SERIAL, code),
        SocketFactory.getDefault(), scope, fast, port = printer.port,
    )

    @After fun tearDown() {
        scope.cancel()
        printer.close()
    }

    @Test fun connectsAndParsesStatus() = runBlocking {
        val c = connection()
        c.start()
        val status = withTimeout(5_000) { c.status.first { it != null } }!!
        assertEquals(JobState.Running, status.jobState)
        assertTrue(c.link.value is LinkState.Online)
        assertEquals(1, printer.pushalls.get())
        c.stop()
    }

    /** Stopping is final: no reconnecting afterwards, and the link stays Stopped. */
    @Test fun stopEndsTheConnectionForGood() = runBlocking {
        val c = connection()
        c.start()
        withTimeout(5_000) { c.link.first { it is LinkState.Online } }
        c.stop()
        Thread.sleep(1_500) // several backoff periods
        assertEquals(1, printer.connects.get())
        assertEquals(LinkState.Stopped, c.link.value)
    }

    /** Stopped mid-handshake: the session that opens afterwards is closed, not left running. */
    @Test fun stopWhileConnectingClosesTheNewSession() = runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        printer.connackGate = gate
        val c = connection()
        c.start()
        withTimeout(5_000) { while (printer.connects.get() == 0) kotlinx.coroutines.delay(10) }
        c.stop()
        gate.countDown() // the handshake completes after stop()
        withTimeout(5_000) { while (printer.disconnects.get() + printer.hangups.get() == 0) kotlinx.coroutines.delay(10) }
        assertEquals("no pushall from a stopped connection", 0, printer.pushalls.get())
        assertEquals(LinkState.Stopped, c.link.value)
    }

    /**
     * start() from several threads at once runs one supervisor. Two would open two sessions with
     * the same client id, and the printer would keep dropping one for the other.
     */
    @Test fun concurrentStartsOpenOneSession() = runBlocking {
        repeat(20) { round ->
            val before = printer.connects.get()
            val c = connection()
            val go = java.util.concurrent.CountDownLatch(1)
            val starters = List(8) { kotlin.concurrent.thread { go.await(); c.start() } }
            go.countDown()
            starters.forEach { it.join() }
            withTimeout(5_000) { c.link.first { it is LinkState.Online } }
            Thread.sleep(100) // time for a second supervisor's handshake, if there were one
            assertEquals("round $round", 1, printer.connects.get() - before)
            c.stop()
        }
    }

    /** A printing printer reports every second; the client must still ping, or the broker drops it. */
    @Test fun pingsEvenWhileReportsKeepArriving() = runBlocking {
        val c = connection()
        c.start()
        withTimeout(5_000) { c.status.first { it != null } }
        // Reports every 50 ms, well inside the 200 ms ping interval, so the read never times out.
        repeat(20) {
            printer.publishToAll(Fixtures.captureReports.last())
            kotlinx.coroutines.delay(50)
        }
        assertTrue("pings: ${printer.pings.get()}", printer.pings.get() >= 3)
        c.stop()
    }

    /** A malformed packet or report from the printer drops the session like a dead link, not the app. */
    @Test fun malformedInputReconnectsWithAReason() = runBlocking {
        val c = connection()
        c.start()
        withTimeout(5_000) { c.status.first { it != null } }
        printer.sendToAll(0x30, byteArrayOf(0, 50, 'x'.code.toByte())) // PUBLISH claiming a 50-byte topic
        val waiting = withTimeout(5_000) { c.link.first { it is LinkState.Waiting } } as LinkState.Waiting
        assertTrue(waiting.reason, waiting.reason.startsWith("Malformed PUBLISH"))
        withTimeout(5_000) { c.link.first { it is LinkState.Online } }

        printer.publishToAll("not json")
        val again = withTimeout(5_000) { c.link.first { it is LinkState.Waiting } } as LinkState.Waiting
        assertEquals("Printer sent a malformed report", again.reason)
        withTimeout(5_000) { c.link.first { it is LinkState.Online } }
        assertEquals(JobState.Running, c.status.value!!.jobState)
        c.stop()
    }

    @Test fun reconnectsAndRefreshesAfterDrop() = runBlocking {
        val c = connection()
        c.start()
        withTimeout(5_000) { c.status.first { it != null } }
        printer.dropClients()
        withTimeout(5_000) { c.link.first { it is LinkState.Waiting } }
        withTimeout(5_000) { c.link.first { it is LinkState.Online } }
        withTimeout(5_000) { while (printer.pushalls.get() < 2) kotlinx.coroutines.delay(20) }
        assertEquals(2, printer.connects.get())
        // Last known status survives the outage.
        assertEquals(JobState.Running, c.status.value!!.jobState)
        c.stop()
    }

    @Test fun silentPrinterIsDeclaredDead() = runBlocking {
        val c = connection()
        c.start()
        withTimeout(5_000) { c.status.first { it != null } }
        printer.silent = true // like a VPN tunnel that stops passing traffic
        val waiting = withTimeout(5_000) { c.link.first { it is LinkState.Waiting } } as LinkState.Waiting
        assertTrue(waiting.reason, waiting.reason.startsWith("No response from printer"))
        printer.silent = false
        withTimeout(5_000) { c.link.first { it is LinkState.Online } }
        c.stop()
    }

    @Test fun wrongAccessCodeStopsRetrying() = runBlocking {
        val c = connection(code = "wrong")
        c.start()
        withTimeout(5_000) { c.link.first { it is LinkState.AuthFailed } }
        Thread.sleep(500)
        assertEquals("no retry storm on bad credentials", 1, printer.connects.get())
        c.stop()
    }

    @Test fun reconnectNowSkipsBackoff() = runBlocking {
        val slow = PrinterConnection(
            PrinterEndpoint("127.0.0.1", Fixtures.SERIAL, "secret"),
            SocketFactory.getDefault(), scope,
            fast.copy(backoffBaseMs = 60_000, backoffMaxMs = 60_000), port = printer.port,
        )
        slow.start()
        withTimeout(5_000) { slow.status.first { it != null } }
        printer.dropClients()
        withTimeout(5_000) { slow.link.first { it is LinkState.Waiting } }
        slow.reconnectNow()
        withTimeout(2_000) { slow.link.first { it is LinkState.Online } }
        slow.stop()
    }

    @Test fun programmingErrorPropagatesToUncaughtHandler() = runBlocking {
        val uncaught = kotlinx.coroutines.CompletableDeferred<Throwable>()
        val handler = kotlinx.coroutines.CoroutineExceptionHandler { _, t -> uncaught.complete(t) }
        val guardedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
        val brokenFactory = object : SocketFactory() {
            override fun createSocket(): java.net.Socket = throw IllegalStateException("programming defect")
            override fun createSocket(host: String?, port: Int) = createSocket()
            override fun createSocket(host: String?, port: Int, localHost: java.net.InetAddress?, localPort: Int) = createSocket()
            override fun createSocket(host: java.net.InetAddress?, port: Int) = createSocket()
            override fun createSocket(address: java.net.InetAddress?, port: Int, localAddress: java.net.InetAddress?, localPort: Int) = createSocket()
        }
        val c = PrinterConnection(
            PrinterEndpoint("127.0.0.1", Fixtures.SERIAL, "secret"),
            brokenFactory, guardedScope, fast, port = printer.port,
        )
        try {
            c.start()
            val thrown = withTimeout(2_000) { uncaught.await() }
            assertTrue(thrown is IllegalStateException)
            assertEquals("programming defect", thrown.message)
        } finally {
            c.stop()
            guardedScope.cancel()
        }
    }
}
