package kr.dot.relay

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey

internal data class AdbIdentityFingerprint(
    val adbPublicKeySha256: String,
    val certificateSha256: String,
    val subjectPublicKeySha256: String,
    val androidSettingsFingerprint: String
)

/** Local consistency proof only; never contacts a peer or authenticates the device. */
internal object AdbIdentityProof {
    private const val WORDS = 64
    private const val RSA_BYTES = WORDS * 4
    private val word = BigInteger.ONE.shiftLeft(32)
    private val context = "Relay ADB stored identity proof v1".toByteArray(Charsets.US_ASCII)
    private val random = SecureRandom()

    fun verify(privateKey: PrivateKey, certificate: Certificate): AdbIdentityFingerprint {
        require(certificate is X509Certificate) { "Stored ADB certificate is not X.509." }
        certificate.checkValidity()
        val key = privateKey as? RSAPrivateCrtKey ?: error("Stored ADB private key is not an RSA CRT key.")
        val public = certificate.publicKey as? RSAPublicKey ?: error("Stored ADB certificate does not have an RSA key.")
        require(key.modulus == public.modulus && key.publicExponent == public.publicExponent) {
            "Stored ADB certificate key does not match the private key."
        }
        val wire = adbPublicKeyBytes(key)
        val nonce = ByteArray(32).also(random::nextBytes)
        val proof = Signature.getInstance("SHA256withRSA").run {
            initSign(key)
            update(context)
            update(nonce)
            sign()
        }
        try {
            val matches = Signature.getInstance("SHA256withRSA").run {
                initVerify(public)
                update(context)
                update(nonce)
                verify(proof)
            }
            require(matches) { "Stored ADB key failed local signing verification." }
        } finally {
            proof.fill(0)
            nonce.fill(0)
        }
        return AdbIdentityFingerprint(sha(wire), sha(certificate.encoded), sha(public.encoded), androidSettingsFingerprint(wire))
    }

    /** AOSP RSAPublicKey: 64 words, n0inv, n LE, R² mod n LE, uint32 e. */
    fun adbPublicKeyBytes(privateKey: PrivateKey): ByteArray {
        val key = privateKey as? RSAPrivateCrtKey ?: error("ADB requires an RSA CRT key.")
        val n = key.modulus
        val e = key.publicExponent
        require(n.signum() == 1 && n.bitLength() == RSA_BYTES*8 && n.testBit(0)) {
            "ADB requires a 2048-bit odd RSA modulus."
        }
        require(e > BigInteger.ONE && e.testBit(0) && e.bitLength() <= 32) { "Invalid ADB RSA public exponent." }
        val n0inv = n.mod(word).modInverse(word).negate().mod(word)
        val rr = BigInteger.ONE.shiftLeft(RSA_BYTES*16).mod(n)
        return ByteBuffer.allocate(2*RSA_BYTES + 12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(WORDS).putInt(n0inv.toInt()).put(littleEndian(n))
            .put(littleEndian(rr)).putInt(e.toInt()).array()
    }

    private fun littleEndian(value: BigInteger): ByteArray {
        require(value.signum() >= 0 && value.bitLength() <= RSA_BYTES*8)
        val encoded = value.toByteArray()
        return ByteArray(RSA_BYTES) { i -> encoded.getOrElse(encoded.lastIndex-i) { 0 } }
    }

    /** AOSP uses MD5 over the decoded ADB wire key for the display label only. Never for trust. */
    fun androidSettingsFingerprint(wire: ByteArray): String =
        java.security.MessageDigest.getInstance("MD5").digest(wire)
            .joinToString(":") { "%02X".format(java.util.Locale.ROOT, it.toInt() and 255) }

    private fun sha(bytes: ByteArray): String {
        val alphabet = "0123456789abcdef"
        return buildString(64) {
            for (b in MessageDigest.getInstance("SHA-256").digest(bytes)) {
                val octet = b.toInt() and 255
                append(alphabet[octet ushr 4])
                append(alphabet[octet and 15])
            }
        }
    }
}
