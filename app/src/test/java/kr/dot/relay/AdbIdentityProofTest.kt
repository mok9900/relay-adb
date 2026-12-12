package kr.dot.relay

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.cert.CertificateExpiredException
import java.security.interfaces.RSAPrivateCrtKey
import java.util.Date

class AdbIdentityProofTest {
    companion object {
        private val first = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        private val second = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    }
    private fun cert(pair: KeyPair, serial: Int = 1, expired: Boolean = false) =
        JcaX509CertificateConverter().getCertificate(JcaX509v3CertificateBuilder(
            X500Name("CN=Local fixture"), BigInteger.valueOf(serial.toLong()),
            Date(System.currentTimeMillis()-86_400_000),
            Date(System.currentTimeMillis()+if (expired) -1_000L else 86_400_000L),
            X500Name("CN=Local fixture"), pair.public
        ).build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private)))

    @Test fun roundTripWireUsesAospLittleEndianLayout() {
        val key = first.private as RSAPrivateCrtKey
        val encoded = AdbIdentityProof.adbPublicKeyBytes(key)
        assertEquals(524,encoded.size)
        val wire = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(64,wire.int)
        val n0 = wire.int.toLong() and 0xffff_ffffL
        val modulus = BigInteger(1,ByteArray(256).also { wire.get(it) }.reversedArray())
        val rr = BigInteger(1,ByteArray(256).also { wire.get(it) }.reversedArray())
        val exponent = wire.int.toLong() and 0xffff_ffffL
        assertEquals(key.modulus,modulus)
        assertEquals(key.publicExponent,BigInteger.valueOf(exponent))
        assertEquals(BigInteger.ONE.shiftLeft(4096).mod(modulus),rr)
        val mask = BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE)
        assertEquals(mask,modulus.multiply(BigInteger.valueOf(n0)).and(mask))
    }

    @Test fun changingCertificateWithoutChangingKeyDoesNotChangeAdbFingerprint() {
        val one = AdbIdentityProof.verify(first.private,cert(first,1))
        val two = AdbIdentityProof.verify(first.private,cert(first,2))
        assertEquals(64,one.adbPublicKeySha256.length)
        assertEquals(one.adbPublicKeySha256,two.adbPublicKeySha256)
        assertEquals(one.subjectPublicKeySha256,two.subjectPublicKeySha256)
        assertNotEquals(one.certificateSha256,two.certificateSha256)
        assertArrayEquals(AdbIdentityProof.adbPublicKeyBytes(first.private),AdbIdentityProof.adbPublicKeyBytes(first.private))
    }

    @Test fun certificateFromDifferentPrivateKeyIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { AdbIdentityProof.verify(first.private,cert(second)) }
    }

    @Test fun expiredCertificateAndWrongModulusSizeAreRefused() {
        assertThrows(CertificateExpiredException::class.java) { AdbIdentityProof.verify(first.private,cert(first,expired=true)) }
        val small = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        assertThrows(IllegalArgumentException::class.java) { AdbIdentityProof.adbPublicKeyBytes(small.private) }
    }
}
