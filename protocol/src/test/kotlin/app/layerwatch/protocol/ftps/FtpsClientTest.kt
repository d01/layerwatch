package app.layerwatch.protocol.ftps

import org.junit.Assert.assertEquals
import org.junit.Test

class FtpsClientTest {
    /** A rejected login's message is logged and shown; it must not carry the access code. */
    @Test fun passwordIsRedactedFromMessages() {
        assertEquals("PASS ****", FtpsClient.redact("PASS 12345678"))
        assertEquals("PASS ****", FtpsClient.redact("pass 12345678"))
        assertEquals("USER bblp", FtpsClient.redact("USER bblp"))
        assertEquals("MDTM /a.gcode.3mf", FtpsClient.redact("MDTM /a.gcode.3mf"))
    }
}
