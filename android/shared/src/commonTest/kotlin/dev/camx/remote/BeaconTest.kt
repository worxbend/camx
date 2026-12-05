package dev.camx.remote

import dev.camx.remote.protocol.Beacon
import dev.camx.remote.protocol.parseBeacon
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BeaconTest {
    private val valid =
        """{"camx":1,"model":"CAMX Mini","name":"camx-mini","id":"a1b2c3d4e5f6","fw":"camx-mini-1.1.0","api":1,"api_minor":1,"http":80}"""

    private fun parse(text: String) = parseBeacon(text.encodeToByteArray(), "192.168.1.40")

    @Test
    fun parsesTheFirmwareBeacon() {
        assertEquals(
            Beacon("a1b2c3d4e5f6", "camx-mini", "CAMX Mini", "camx-mini-1.1.0", "192.168.1.40", 80),
            parse(valid),
        )
    }

    @Test
    fun rejectsOtherBeaconVersions() {
        assertNull(parse(valid.replace("\"camx\":1", "\"camx\":2")))
        assertNull(parse(valid.replace("\"camx\":1", "\"camx\":\"1\"")))
        assertNull(parse(valid.replace("\"camx\":1,", "")))
    }

    @Test
    fun rejectsGarbage() {
        assertNull(parse(""))
        assertNull(parse("hello"))
        assertNull(parse("[1,2,3]"))
        assertNull(parse("""{"camx":1"""))
        assertNull(parseBeacon(byteArrayOf(0xff.toByte(), 0x00, 0x7b), "10.0.0.1"))
    }

    @Test
    fun rejectsBadIdOrPort() {
        assertNull(parse(valid.replace("a1b2c3d4e5f6", "A1B2C3D4E5F6")))
        assertNull(parse(valid.replace("a1b2c3d4e5f6", "a1b2c3")))
        assertNull(parse(valid.replace("\"http\":80", "\"http\":0")))
        assertNull(parse(valid.replace("\"http\":80", "\"http\":70000")))
    }

    @Test
    fun rejectsOversizePayload() {
        val big = valid.replace("camx-mini\"", "camx-mini" + "x".repeat(200) + "\"")
        assertEquals(true, big.length > 256)
        assertNull(parse(big))
    }

    @Test
    fun usesTheDatagramSourceAndHttpPort() {
        val beacon = parseBeacon(valid.replace("\"http\":80", "\"http\":8080").encodeToByteArray(), "10.0.0.9")
        assertEquals("10.0.0.9", beacon?.host)
        assertEquals(8080, beacon?.httpPort)
    }
}
