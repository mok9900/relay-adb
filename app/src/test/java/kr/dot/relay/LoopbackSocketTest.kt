package kr.dot.relay

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeNoException
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

class LoopbackSocketTest {
    @Test fun realIpv4Socket() = roundTrip("127.0.0.1")
    @Test fun realIpv6Socket() = roundTrip("::1")
    private fun roundTrip(host: String) {
        val listening = ServerSocket()
        listening.use { server ->
            val boundAddress = Endpoint.parse(host,"1").socketAddress()
            try { server.bind(InetSocketAddress(boundAddress,0)) }
            catch (e: IOException) { if (':' in host) assumeNoException(e) else throw e }
            server.soTimeout = 1500
            val ep = Endpoint.parse(host, server.localPort.toString())
            Socket().use { client ->
                client.connect(InetSocketAddress(ep.socketAddress(),ep.port),1500)
                server.accept().use { peer ->
                    peer.soTimeout = 1500
                    client.getOutputStream().write(0x42)
                    assertEquals(0x42, peer.getInputStream().read())
                }
            }
        }
    }
}
