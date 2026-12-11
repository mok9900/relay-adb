package kr.dot.relay
import org.junit.Assert.*
import org.junit.Test

class EndpointPolicyTest {
    private val assigned = InterfaceAddress("11.77.5.91", "wlan0", true)
    @Test fun reportedFixtureIsAcceptedOnlyWithCurrentAssignment() {
        assertThrows(IllegalArgumentException::class.java) { Endpoint.parse(assigned.host, "44500") }
        val live = Endpoint.parse(assigned.host, "44500", listOf(assigned))
        assertEquals(AddressScope.THIS_DEVICE, live.scope)
        assertEquals("wlan0", live.iface)
        assertThrows(IllegalArgumentException::class.java) { Endpoint.parse("11.77.5.92", "44500", listOf(assigned)) }
        assertThrows(IllegalArgumentException::class.java) { Endpoint.parse(live.host, "44500", emptyList(), false) }
    }
    @Test fun localhostSupportsBothFamilies() {
        assertEquals(AddressScope.LOOPBACK, Endpoint.parse("127.0.0.1", "17").scope)
        assertEquals(AddressScope.LOOPBACK, Endpoint.parse("[::1]", "17").scope)
        assertTrue(Endpoint.parse("::1", "17").toString().startsWith("["))
        assertThrows(IllegalArgumentException::class.java) { Endpoint.parse("::1%wlan0", "17") }
    }
    @Test fun globalIpv6MatchesByBytesAndNotByText() {
        val own = listOf(InterfaceAddress("2001:db8:0:0:0:0:0:35", "wlan0", true))
        assertEquals(AddressScope.THIS_DEVICE, Endpoint.parse("[2001:db8::35]", "1", own).scope)
        assertThrows(IllegalArgumentException::class.java) { Endpoint.parse("2001:db8::36", "1", own) }
    }
    @Test fun linkLocalRequiresMatchingInterfaceWithoutInterfaceGuessing() {
        val a = InterfaceAddress("fe80::1111", "wlan0", true)
        val b = InterfaceAddress("fe80::1111", "eth0", false)
        assertTrue(Endpoint.parse("fe80::1111", "1", listOf(a)).host.endsWith("%wlan0"))
        assertEquals("eth0", Endpoint.parse("[fe80::1111%eth0]", "1", listOf(a,b)).iface)
        assertThrows(IllegalArgumentException::class.java) { Endpoint.parse("fe80::1111", "1", listOf(a,b)) }
        assertThrows(IllegalArgumentException::class.java) { Endpoint.parse("fe80::1111%lo", "1", listOf(a,b)) }
    }
    @Test fun noDnsMulticastAnyOrMapped() {
        listOf("192.168.0.1@host", "some-device.local", "0.0.0.0", "::", "224.0.0.1", "255.255.255.255",
            "ff02::1", "::ffff:127.0.0.1", "[::1]:99", "127.000.0.1").forEach { host ->
            assertThrows(IllegalArgumentException::class.java) { Endpoint.parse(host, "4444") }
        }
    }
    @Test fun manualLanCannotBecomeAutomaticCandidate() {
        assertEquals(AddressScope.MANUAL_LAN, Endpoint.parse("192.168.2.1", "6000").scope)
        assertThrows(IllegalArgumentException::class.java) { Endpoint.parse("192.168.2.1", "6000", allowManualLan = false) }
    }
    @Test fun pairingPortCannotBeUsedForConnect() {
        val pair = Endpoint.parse("::1", "4444")
        val connect = Endpoint.parse("127.0.0.1", "4445")
        assertTrue(ConnectionPlan(pair, connect).eligible(connect))
        assertFalse(ConnectionPlan(pair, connect).eligible(Endpoint.parse("127.0.0.1", "4444")))
    }
}
