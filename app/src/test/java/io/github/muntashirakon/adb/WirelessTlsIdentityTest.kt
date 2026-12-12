package io.github.muntashirakon.adb

import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Real loopback TLS; uses JVM JSSE to exercise the same production RSA KeyManager in isolation. */
class WirelessTlsIdentityTest {
    private fun key(label: String): KeyPair {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val name = X500Name("CN=$label")
        val now = System.currentTimeMillis()
        val cert = JcaX509CertificateConverter().getCertificate(JcaX509v3CertificateBuilder(
            name, BigInteger(128,SecureRandom()).add(BigInteger.ONE), Date(now-1000L),
            Date(now+86400000L), name, keys.public)
            .build(JcaContentSignerBuilder("SHA256withRSA").build(keys.private)))
        return KeyPair(keys.private,cert)
    }

    private fun trust(expected: KeyPair) = object : X509TrustManager {
        private fun check(chain: Array<out X509Certificate>) {
            if (chain.firstOrNull()?.publicKey != expected.publicKey) throw CertificateException("Wrong peer key")
        }
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = check(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = check(chain)
    }
    private fun exchange(serverKey: KeyPair, clientKey: KeyPair) {
        // Use a server KeyManager only for the synthetic test server; production manager is client-only.
        val cert = serverKey.certificate
        val store = java.security.KeyStore.getInstance("PKCS12").apply {
            load(null)
            setKeyEntry("test",serverKey.privateKey,"fixture".toCharArray(),arrayOf(cert))
        }
        val km = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
        km.init(store,"fixture".toCharArray())
        val server = SSLContext.getInstance("TLSv1.3").apply { init(km.keyManagers,arrayOf(trust(clientKey)),null) }
        val client = SSLContext.getInstance("TLSv1.3").apply {
            init(arrayOf(SslUtils.getKeyManager(clientKey)),arrayOf(trust(serverKey)),null)
        }
        val pool = Executors.newSingleThreadExecutor()
        try {
            (server.serverSocketFactory.createServerSocket(0,1,InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { ss ->
                ss.needClientAuth = true; ss.enabledProtocols = arrayOf("TLSv1.3"); ss.soTimeout = 4000
                val peer = pool.submit<ByteArray> {
                    (ss.accept() as SSLSocket).use {
                        it.soTimeout = 4000
                        it.startHandshake()
                        assertEquals(12,it.inputStream.read())
                        it.session.peerCertificates[0].publicKey.encoded
                    }
                }
                (client.socketFactory.createSocket("127.0.0.1",ss.localPort) as SSLSocket).use { socket ->
                    socket.soTimeout = 4000; socket.enabledProtocols = arrayOf("TLSv1.3")
                    socket.startHandshake()
                    SslUtils.requirePresentedIdentity(socket,clientKey)
                    socket.outputStream.write(12)
                    assertEquals("TLSv1.3",socket.session.protocol)
                    assertArrayEquals(clientKey.publicKey.encoded,peer.get(5,TimeUnit.SECONDS))
                }
            }
        } finally { pool.shutdownNow() }
    }
    @Test fun actualTlsSessionsPresentTheirOwnClientKeys() {
        val server = key("server")
        exchange(server,key("first-client"))
        exchange(server,key("independent-client"))
    }
}
