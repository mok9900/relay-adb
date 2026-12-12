package kr.dot.relay

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class Credentials(context: Context) {
    private val alias = "relay-adb-keywrap-v1"
    private val file = AtomicFile(File(context.noBackupFilesDir, "adb-identity.v1"))
    private fun wrappingKey(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "Stored ADB identity can no longer be unlocked. Revoke the old pairing before clearing app data." }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    val storedAtMillis: Long get() = file.baseFile.lastModified()
    val identity: Pair<PrivateKey, Certificate> = synchronized(lock) {
        try { load() } catch (e: java.io.FileNotFoundException) {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            check(!file.baseFile.exists() && !ks.containsAlias(alias)) {
                "ADB identity is missing or cannot be read; refusing to rotate the existing pairing key."
            }
            create()
        }
    }
    private fun load(): Pair<PrivateKey, Certificate> = DataInputStream(file.openRead()).use { input ->
        fun chunk(max: Int): ByteArray {
            val length = input.readInt()
            require(length in 1..max) { "Invalid stored identity." }
            return ByteArray(length).also { input.readFully(it) }
        }
        val iv = chunk(32)
        val ciphertext = chunk(8192)
        val certificate = chunk(8192)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, wrappingKey(false), GCMParameterSpec(128, iv))
            updateAAD(certificate)
        }
        val pkcs8 = cipher.doFinal(ciphertext)
        try {
            val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certificate))
            key to cert
        } finally { pkcs8.fill(0) }
    }
    private fun create(): Pair<PrivateKey, Certificate> {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val name = X500Name("CN=Relay ADB")
        val now = System.currentTimeMillis()
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keys.private)
        val cert = JcaX509CertificateConverter().getCertificate(JcaX509v3CertificateBuilder(
            name, BigInteger(128, SecureRandom()).add(BigInteger.ONE), Date(now - 86400000L),
            Date(now + 3650L * 86400000), name, keys.public
        ).build(signer))
        val certificate = cert.encoded
        val enc = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, wrappingKey(true))
            updateAAD(certificate)
        }
        val bytes = keys.private.encoded
        val ciphertext = try { enc.doFinal(bytes) } finally { bytes.fill(0) }
        val raw = file.startWrite()
        try {
            val output = DataOutputStream(raw)
            listOf(enc.iv, ciphertext, certificate).forEach { output.writeInt(it.size); output.write(it) }
            output.flush()
            file.finishWrite(raw)
        } catch (e: Exception) {
            file.failWrite(raw)
            throw e
        }
        return keys.private to cert
    }
    companion object { private val lock = Any() }
}

internal class Transport(context: Context) : AbsAdbConnectionManager() {
    private val credentials = Credentials(context)
    private val identity = credentials.identity
    val savedIdentityAtMillis: Long get() = credentials.storedAtMillis
    val fingerprint = AdbIdentityProof.verify(identity.first, identity.second)
    val connectionTls: String? get() = adbConnection?.tlsProtocol
    val certificateCreatedAtMillis: Long get() = (identity.second as java.security.cert.X509Certificate).notBefore.time
    fun pairWireless(request: PairingRequest): Boolean =
        pair(request.endpoint.host, request.endpoint.port, request.code)
    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(8, TimeUnit.SECONDS)
        setThrowOnUnauthorised(true)
    }
    override fun getDeviceName() = "Relay-ADB"
    override fun getPrivateKey() = identity.first
    override fun getCertificate() = identity.second

    fun openPty(): AdbStream = openStream("shell:")
    fun run(command: String, timeoutSeconds: Long = 12): ShellResult {
        require(command.length <= 2048 && '\u0000' !in command)
        val connection = adbConnection ?: throw IOException("ADB transport is not connected.")
        val expired = java.util.concurrent.atomic.AtomicBoolean(false)
        val future = deadlines.schedule({
            // Hold this exact connection so a stalled OPEN cannot block access to it.
            expired.set(true)
            runCatching { connection.close() }
        }, timeoutSeconds, TimeUnit.SECONDS)
        try {
            return openStream("shell,v2,raw:$command").use { stream ->
                ShellV2.read(stream.openInputStream())
            }
        } catch (e: Exception) {
            if (expired.get()) throw IOException("Shell response timed out; session closed.", e)
            throw e
        } finally { future.cancel(false) }
    }
    companion object {
        private val deadlines = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "relay-shell-deadlines").apply { isDaemon = true }
        }
    }
}
