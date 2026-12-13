package dev.camx.remote

import dev.camx.remote.protocol.BEACON_MAX_BYTES
import dev.camx.remote.protocol.Beacon
import dev.camx.remote.protocol.VALID_PORT_RANGE
import dev.camx.remote.protocol.parseBeacon
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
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
    fun appliesDefaultsWhenOptionalFieldsAreOmitted() {
        val minimal = """{"camx":1,"id":"a1b2c3d4e5f6","http":80}"""
        assertEquals(
            Beacon(
                id = "a1b2c3d4e5f6",
                name = "CAMX",
                model = "CAMX",
                firmware = "",
                host = "192.168.1.40",
                httpPort = 80,
            ),
            parse(minimal),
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
    fun acceptsExactMaxBytesAndRejectsOneByteOver() {
        val prefix = """{"camx":1,"id":"a1b2c3d4e5f6","http":80,"pad":""""
        val suffix = """"}"""
        val exactPayload = prefix + "x".repeat(BEACON_MAX_BYTES - prefix.length - suffix.length) + suffix
        assertEquals(BEACON_MAX_BYTES, exactPayload.encodeToByteArray().size)
        assertNotNull(parse(exactPayload))

        val overPayload = prefix + "x".repeat(BEACON_MAX_BYTES + 1 - prefix.length - suffix.length) + suffix
        assertEquals(BEACON_MAX_BYTES + 1, overPayload.encodeToByteArray().size)
        assertNull(parse(overPayload))
    }

    @Test
    fun usesTheDatagramSourceAndHttpPort() {
        val beacon = parseBeacon(valid.replace("\"http\":80", "\"http\":8080").encodeToByteArray(), "10.0.0.9")
        assertEquals("10.0.0.9", beacon?.host)
        assertEquals(8080, beacon?.httpPort)
    }

    @Test
    fun rejectsBlankHostUnsupportedApiAndUnsafeTextFields() {
        assertEquals(1..65535, VALID_PORT_RANGE)
        assertNull(parseBeacon(valid.encodeToByteArray(), ""))
        assertNull(parseBeacon(valid.encodeToByteArray(), "   "))
        assertNotNull(parse(valid.replace("\"api\":1,", "")))
        assertNull(parse(valid.replace("\"api\":1", "\"api\":0")))
        assertNull(parse(valid.replace("\"api\":1", "\"api\":2")))
        assertNull(parse(valid.replace("\"api\":1", "\"api\":\"1\"")))
        assertNull(parse(valid.replace("\"camx-mini\"", "\"camx\\nmini\"")))
        assertNull(parse(valid.replace("\"camx-mini\"", "\"camx\\u0007mini\"")))
        assertNull(parse(valid.replace("\"camx-mini\"", "\"camx\\u202emini\"")))
        assertNull(parse(valid.replace("\"CAMX Mini\"", "\"CAMX\\u007fMini\"")))
        assertNull(parse(valid.replace("\"camx-mini-1.1.0\"", "\"fw\\t1.1.0\"")))
        assertNull(parse(valid.replace("\"camx-mini\"", "\"${"a".repeat(65)}\"")))
        assertNotNull(parse(valid.replace("\"camx-mini\"", "\"${"a".repeat(64)}\"")))
    }

    @Test
    fun validatesSourceHostForIpv4AndCleanBracketlessIpv6() {
        val validHosts = listOf(
            "192.168.1.40",
            "0.0.0.0",
            "255.255.255.255",
            "::1",
            "fe80::1",
            "2001:db8::1",
            "2001:0db8:85a3:0000:0000:8a2e:0370:7334",
            "FE80::ABCD",
        )
        for (host in validHosts) {
            val beacon = assertNotNull(parseBeacon(valid.encodeToByteArray(), host), "expected valid host: $host")
            assertEquals(host, beacon.host)
        }

        val invalidHosts = listOf(
            "",
            "   ",
            "192.168.1.256",
            "01.0.0.1",
            "camx.local",
            "192.168.1.40/evil",
            "192.168.1.40?token=1",
            "192.168.1.40#frag",
            "user@192.168.1.40",
            "192.168.1.40:80",
            " 192.168.1.40",
            "192.168.1.40\n",
            "[fe80::1]",
            "fe80::1%eth0",
            "fe80::1/64",
            "fe80::g",
            ":",
            ":::",
            "1::2::3",
            "1:2:3:4:5:6:7:8:9",
            "12345::1",
        )
        for (host in invalidHosts) {
            assertNull(parseBeacon(valid.encodeToByteArray(), host), "expected rejected host: $host")
        }
    }

    @Test
    fun fallsBackToDefaultWhenNameOrModelIsBlankButRejectsUnsafeBlankText() {
        val emptyName = assertNotNull(parse(valid.replace("\"camx-mini\"", "\"\"")))
        assertEquals("CAMX", emptyName.name)

        val spacesName = assertNotNull(parse(valid.replace("\"camx-mini\"", "\"   \"")))
        assertEquals("CAMX", spacesName.name)

        val emptyModel = assertNotNull(parse(valid.replace("\"CAMX Mini\"", "\"\"")))
        assertEquals("CAMX", emptyModel.model)

        val spacesModel = assertNotNull(parse(valid.replace("\"CAMX Mini\"", "\"  \"")))
        assertEquals("CAMX", spacesModel.model)

        assertNull(parse(valid.replace("\"camx-mini\"", "\"\\t\"")))
        assertNull(parse(valid.replace("\"camx-mini\"", "\"\\n\"")))
        assertNull(parse(valid.replace("\"camx-mini\"", "\"${" ".repeat(65)}\"")))
    }

    @Test
    fun enforcesBeaconConstructorInvariants() {
        val base = Beacon(
            id = "a1b2c3d4e5f6",
            name = "n".repeat(64),
            model = "m".repeat(64),
            firmware = "",
            host = "fe80::1",
            httpPort = 1,
        )
        assertEquals(64, base.name.length)
        assertEquals(65535, base.copy(httpPort = 65535, host = "192.168.1.40", firmware = "f".repeat(64)).httpPort)

        assertFailsWith<IllegalArgumentException> { base.copy(id = "") }
        assertFailsWith<IllegalArgumentException> { base.copy(id = "A1B2C3D4E5F6") }
        assertFailsWith<IllegalArgumentException> { base.copy(id = "a1b2c3") }
        assertFailsWith<IllegalArgumentException> { base.copy(id = "a1b2c3d4e5f60") }
        assertFailsWith<IllegalArgumentException> { base.copy(id = "g1b2c3d4e5f6") }

        assertFailsWith<IllegalArgumentException> { base.copy(name = "") }
        assertFailsWith<IllegalArgumentException> { base.copy(name = "   ") }
        assertFailsWith<IllegalArgumentException> { base.copy(name = "n".repeat(65)) }
        assertFailsWith<IllegalArgumentException> { base.copy(name = "cam\n1") }
        assertFailsWith<IllegalArgumentException> { base.copy(name = "cam\u202e1") }
        assertFailsWith<IllegalArgumentException> { base.copy(name = "caf\u00e9") }

        assertFailsWith<IllegalArgumentException> { base.copy(model = "") }
        assertFailsWith<IllegalArgumentException> { base.copy(model = "  ") }
        assertFailsWith<IllegalArgumentException> { base.copy(model = "m".repeat(65)) }
        assertFailsWith<IllegalArgumentException> { base.copy(model = "CAMX\u007f") }

        assertFailsWith<IllegalArgumentException> { base.copy(firmware = "f".repeat(65)) }
        assertFailsWith<IllegalArgumentException> { base.copy(firmware = "fw\t1.0") }
        assertFailsWith<IllegalArgumentException> { base.copy(firmware = "fw\u00e9") }

        assertFailsWith<IllegalArgumentException> { base.copy(host = "") }
        assertFailsWith<IllegalArgumentException> { base.copy(host = "camx.local") }
        assertFailsWith<IllegalArgumentException> { base.copy(host = "192.168.1.256") }
        assertFailsWith<IllegalArgumentException> { base.copy(host = "01.0.0.1") }
        assertFailsWith<IllegalArgumentException> { base.copy(host = "[fe80::1]") }
        assertFailsWith<IllegalArgumentException> { base.copy(host = "fe80::1%eth0") }
        assertFailsWith<IllegalArgumentException> { base.copy(host = "192.168.1.40:80") }
        assertFailsWith<IllegalArgumentException> { base.copy(host = "192.168.1.40/evil") }

        assertFailsWith<IllegalArgumentException> { base.copy(httpPort = 0) }
        assertFailsWith<IllegalArgumentException> { base.copy(httpPort = -1) }
        assertFailsWith<IllegalArgumentException> { base.copy(httpPort = 65536) }
    }
}
