package app.layerwatch.protocol.ftps

import app.layerwatch.protocol.closeOnFailure
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.logging.Logger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class FtpsException(val code: Int, message: String) : IOException(message)

/**
 * A real, normally connected socket that reports [reportedPort] as its remote port, so a
 * TLS layer over it keys its session cache like the control connection's.
 */
private class ControlPortSocket(private val reportedPort: Int) : Socket() {
    override fun getPort(): Int = if (isConnected) reportedPort else super.getPort()
}

/** One entry of a `LIST` reply. */
data class RemoteFile(val name: String, val size: Long, val isDirectory: Boolean, val listing: String)

/**
 * Minimal implicit-TLS FTP client for the printer's storage (port 990): login, LIST,
 * SIZE, RETR. Passive mode, binary, private data channel.
 *
 * The printer's server (vsftpd-style) rejects a data connection unless it *resumes the
 * control connection's TLS session*. TLS stacks (JDK and Android's Conscrypt alike)
 * look sessions up by host and the underlying socket's remote port, and the data port
 * differs, so the data connection is a [ControlPortSocket]: a normal connected socket
 * that reports the control port. The lookup then finds and resumes the control session.
 * Use the same [socketFactory] instance for the whole session.
 */
class FtpsClient private constructor(
    private val socketFactory: SSLSocketFactory,
    private val host: String,
    private val port: Int,
    private val timeoutMs: Int,
    private val control: SSLSocket,
    private val trace: (String) -> Unit,
) : Closeable {
    private val reader = BufferedReader(InputStreamReader(control.getInputStream(), Charsets.UTF_8))
    private val writer: OutputStream = control.getOutputStream()

    fun list(path: String): List<RemoteFile> {
        val text = dataCommand("LIST $path") { it.readBytes() }.toString(Charsets.UTF_8)
        return text.lineSequence().mapNotNull(::parseListLine).toList()
    }

    /** Size of [path] as `SIZE` reports it, or null if the server refuses (unsupported, or no such file). */
    fun size(path: String): Long? {
        val reply = optionalCommand("SIZE $path", 213) ?: return null
        return reply.substringAfter(' ').trim().toLongOrNull() ?: throw FtpsException(213, "Bad SIZE reply: $reply")
    }

    /** Last-modified time as `MDTM` reports it (`YYYYMMDDhhmmss`, UTC), or null if the server refuses. */
    fun modified(path: String): String? = optionalCommand("MDTM $path", 213)?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Streams [path] into [out]; returns bytes copied. [onProgress] gets running totals
     * (including [offset]). A non-zero [offset] resumes a partial download via REST.
     */
    fun retrieve(path: String, out: OutputStream, offset: Long = 0, onProgress: (Long) -> Unit = {}): Long =
        dataCommand("RETR $path", restAt = offset) { input ->
            val buf = ByteArray(64 * 1024)
            var total = offset
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
                onProgress(total)
            }
            total
        }

    /**
     * Says QUIT and closes the connection. A connection is often closed because it broke,
     * so failing to say goodbye is logged rather than thrown; the socket is closed either way.
     */
    override fun close() {
        if (control.isClosed) return
        try {
            control.use { send("QUIT") }
        } catch (e: IOException) {
            log.info("FTP connection closed uncleanly: ${e.message}")
        }
    }

    private fun <T> dataCommand(cmd: String, restAt: Long = 0, consume: (InputStream) -> T): T {
        val (dataHost, dataPort) = passive()
        if (restAt > 0) command("REST $restAt", 350)
        trace("data: connecting to $dataHost:$dataPort for '$cmd'")
        val raw = ControlPortSocket(port).apply {
            soTimeout = timeoutMs
            connect(InetSocketAddress(dataHost, dataPort), timeoutMs)
        }
        trace("data: connected")
        // Session reuse: present the *control* endpoint so the TLS cache resumes it.
        val data = socketFactory.createSocket(raw, host, port, true) as SSLSocket
        val result = data.use {
            send(cmd)
            expect(reply(), 125, 150)
            trace("data: 150 received, handshaking")
            data.startHandshake()
            trace("data: handshake done, resumed=${data.session.id.contentEquals(control.session.id)}")
            data.getInputStream().use(consume)
        }
        trace("data: transfer done")
        expect(reply(), 226, 250)
        return result
    }

    private fun passive(): Pair<String, Int> {
        val r = command("PASV", 227)
        val nums = Regex("""(\d+),(\d+),(\d+),(\d+),(\d+),(\d+)""").find(r)?.groupValues?.drop(1)
            ?.map { n -> n.toIntOrNull()?.takeIf { it in 0..255 } ?: throw FtpsException(227, "Unparseable PASV reply: $r") }
            ?: throw FtpsException(227, "Unparseable PASV reply: $r")
        // Use the control host: the printer may advertise an address that isn't reachable
        // from the phone (e.g. across a VPN or NAT).
        return host to (nums[4] * 256 + nums[5])
    }

    private fun command(cmd: String, vararg ok: Int): String {
        send(cmd)
        val (code, text) = reply()
        if (ok.isNotEmpty() && code !in ok) throw FtpsException(code, "${redact(cmd)} -> $code $text")
        return text
    }

    /**
     * [command] for one the server may not implement: null on a permanent refusal (5xx),
     * which leaves the session usable. Any other failure is thrown.
     */
    private fun optionalCommand(cmd: String, vararg ok: Int): String? = try {
        command(cmd, *ok)
    } catch (e: FtpsException) {
        if (e.code !in 500..599) throw e
        log.info("refused: ${e.message}")
        null
    }

    private fun send(cmd: String) {
        writer.write("$cmd\r\n".toByteArray(Charsets.UTF_8))
        writer.flush()
    }

    private fun expect(r: Pair<Int, String>, vararg ok: Int) {
        if (r.first !in ok) throw FtpsException(r.first, "${r.first} ${r.second}")
    }

    /** Reads one (possibly multi-line) reply. */
    private fun reply(): Pair<Int, String> {
        val first = reader.readLine() ?: throw IOException("FTP connection closed")
        val code = first.take(3).toIntOrNull() ?: throw IOException("Bad FTP reply: $first")
        if (first.getOrNull(3) == '-') {
            while (true) {
                val line = reader.readLine() ?: throw IOException("FTP connection closed")
                if (line.startsWith("$code ")) break
            }
        }
        return code to first.drop(4)
    }

    companion object {
        private val log = Logger.getLogger("layerwatch.ftps")

        fun connect(
            socketFactory: SSLSocketFactory,
            host: String,
            username: String,
            password: String,
            port: Int = 990,
            timeoutMs: Int = 15_000,
            trace: (String) -> Unit = {},
        ): FtpsClient {
            trace("control: connecting to $host:$port")
            val raw = Socket().apply {
                soTimeout = timeoutMs
                connect(InetSocketAddress(host, port), timeoutMs)
            }
            val control = socketFactory.createSocket(raw, host, port, true) as SSLSocket
            control.startHandshake()
            trace("control: TLS up (${control.session.protocol})")
            return FtpsClient(socketFactory, host, port, timeoutMs, control, trace).closeOnFailure { client ->
                client.expect(client.reply(), 220)
                client.command("USER $username", 331)
                client.command("PASS $password", 230)
                client.command("PBSZ 0", 200)
                client.command("PROT P", 200)
                client.command("TYPE I", 200)
                trace("control: logged in")
                client
            }
        }

        /**
         * [cmd] fit for messages, which end up in logs and on screen: PASS carries the
         * printer's access code.
         */
        internal fun redact(cmd: String): String = if (cmd.startsWith("PASS ", ignoreCase = true)) "PASS ****" else cmd

        /** Parses a Unix-style `ls -l` line; null for anything else. */
        internal fun parseListLine(line: String): RemoteFile? {
            val parts = line.trim().split(Regex("\\s+"), limit = 9)
            if (parts.size < 9) return null
            val size = parts[4].toLongOrNull() ?: return null
            return RemoteFile(name = parts[8], size = size, isDirectory = parts[0].startsWith("d"), listing = line)
        }
    }
}
