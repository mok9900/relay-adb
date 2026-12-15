package kr.dot.relay

import org.junit.Assert.*
import org.junit.Test

class MetadataScopeTest {
    @Test fun loopbackRemainsLocal() {
        assertTrue(MetadataScope.canReadDevice(Endpoint.parse("127.0.0.1","45555"), emptyList()))
        assertTrue(MetadataScope.canReadDevice(Endpoint.parse("::1","45555"), emptyList()))
    }
    @Test fun remoteIsNeverEnrichedEvenIfAddressIsNowLocal() {
        val host = "192.168.8.9"
        val remote = Endpoint.parse(host, "45555")
        assertEquals(AddressScope.MANUAL_LAN, remote.scope)
        assertFalse(MetadataScope.canReadDevice(remote, listOf(InterfaceAddress(host,"wlan0",true))))
    }
    @Test fun originalAddressAndInterfaceMustStillBeOwned() {
        val host = "11.22.55.90"
        val wifi = InterfaceAddress(host,"wlan0",true)
        val origin = Endpoint.parse(host, "45555", listOf(wifi))
        assertTrue(MetadataScope.canReadDevice(origin, listOf(wifi)))
        assertFalse(MetadataScope.canReadDevice(origin, listOf(wifi.copy(iface="wlan1"))))
        assertFalse(MetadataScope.canReadDevice(origin, emptyList()))
    }
    @Test fun userProbeRejectsOverflowAndNegativeValues() {
        assertEquals(1_000_000, MetadataScope.probeUid(10))
        assertEquals(0, MetadataScope.probeUid(0))
        assertNull(MetadataScope.probeUid(-1))
        assertNull(MetadataScope.probeUid(Int.MAX_VALUE))
    }
}
