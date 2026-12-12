package kr.dot.relay

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import javax.net.ssl.SSLProtocolException
import javax.net.ssl.SSLHandshakeException

class AdbRecoveryTest {
    @Test fun certificateRejectionIsPairingRequiredEvenNested() {
        val e = IOException("Connection failed", SSLProtocolException("SSLV3_ALERT_CERTIFICATE_UNKNOWN"))
        assertEquals(AuthFailure.PAIRING_REQUIRED, AdbRecovery.classify(e))
    }
    @Test fun protocolFailureIsNotAutomaticallyPairingFailure() {
        assertEquals(AuthFailure.TLS_FAILURE, AdbRecovery.classify(SSLHandshakeException("protocol error")))
        assertEquals(AuthFailure.TRANSPORT_FAILURE, AdbRecovery.classify(IOException("TCP timeout")))
    }
    @Test fun pairingRequestNeverPrintsItsCode() {
        val p = PairingRequest(Endpoint.parse("127.0.0.1","30200"), "545321")
        assertEquals(30200,p.endpoint.port)
        assertFalse(p.toString().contains("545321"))
        assertThrows(IllegalArgumentException::class.java) { PairingRequest(p.endpoint,"12345") }
    }
}
