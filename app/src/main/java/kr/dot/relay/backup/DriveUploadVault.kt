package kr.dot.relay.backup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A resumable upload session contains a credential (the session URI). Never log it. */
class PendingDriveUpload(val session: DriveUploadSession, val stage: File) {
    override fun toString(): String = "PendingDriveUpload(redacted)"
}

/** Pure bounded validation and serialization for encrypted private job state. */
object DriveVaultCodec {
    private const val VERSION = 1
    private const val MAX = 8192
    fun stageName(name: String): String {
        require(name.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,190}\\.(relayenv|relaybackup)"))) { "Invalid private stage name" }
        require(!name.contains("..")) { "Invalid private stage name" }
        return name
    }
    fun resolve(root: File, name: String): File {
        stageName(name)
        val canonicalRoot = root.canonicalFile
        val raw = File(canonicalRoot,name)
        val resolved = raw.canonicalFile
        require(resolved == raw && resolved.parentFile == canonicalRoot) { "Invalid private stage location" }
        return resolved
    }
    fun encode(session: DriveUploadSession, name: String): ByteArray {
        val uri = session.uri.toASCIIString()
        require(uri.length <= 4096 && session.accountBinding.length <= 256)
        val result = ByteArrayOutputStream()
        DataOutputStream(result).use {
            it.writeInt(VERSION)
            it.writeUTF(uri)
            it.writeUTF(session.accountBinding)
            it.writeUTF(session.folderId)
            it.writeLong(session.bytes)
            it.writeUTF(session.sha256)
            it.writeUTF(stageName(name))
        }
        return result.toByteArray().also { require(it.size <= MAX) }
    }
    fun decode(bytes: ByteArray, root: File): PendingDriveUpload {
        require(bytes.size in 1..MAX) { "Invalid session state" }
        return DataInputStream(ByteArrayInputStream(bytes)).use {
            require(it.readInt() == VERSION)
            val uri = it.readUTF()
            val binding = it.readUTF()
            val folder = it.readUTF()
            val length = it.readLong()
            val checksum = it.readUTF()
            val name = it.readUTF()
            require(it.read() < 0 && uri.length <= 4096 && binding.length <= 256)
            val session = DriveUploadSession(java.net.URI(uri),binding,folder,length,checksum)
            PendingDriveUpload(session,resolve(root,name))
        }
    }
}

/** One pending upload per app. The stage root must be an app-private cache subdirectory.
 * Never persists access tokens, recovery passwords, source paths, or plaintext manifest data.
 * Call from Dispatchers.IO. Explicit clear() removes the session but not the encrypted stage file.
 * The caller must verify the stage's full authenticated package and retry with the same account. */
class DriveUploadVault(context: Context, stageRoot: File) {
    private val app = context.applicationContext
    private val root = stageRoot.canonicalFile
    private val vault = AtomicFile(File(app.noBackupFilesDir, "drive-upload-session.v1"))
    init {
        val cache = app.cacheDir.canonicalFile
        require(root.path.startsWith(cache.path + File.separator)) { "Stage root must be private cache subdirectory" }
    }
    @Synchronized fun save(session: DriveUploadSession, stage: File) {
        val safe = DriveVaultCodec.resolve(root,stage.name)
        require(stage.canonicalFile == safe && stage.isFile && stage.length() == session.bytes) { "Invalid stage file" }
        val plain = DriveVaultCodec.encode(session,stage.name)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,key(create=true))
            cipher.updateAAD(MAGIC)
            val sealed = cipher.doFinal(plain)
            require(cipher.iv.size == IV_BYTES)
            val output = vault.startWrite()
            try {
                output.write(MAGIC)
                output.write(cipher.iv)
                output.write(sealed)
                vault.finishWrite(output)
            } catch (e: Exception) {
                vault.failWrite(output); throw e
            }
        } finally { plain.fill(0) }
    }
    @Synchronized fun load(): PendingDriveUpload? {
        if (!vault.baseFile.exists() && !File(vault.baseFile.path + ".bak").exists()) return null
        try {
            val encrypted = vault.openRead().use { input ->
                val result = ByteArrayOutputStream()
                val buf = ByteArray(512)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    require(result.size() + n <= MAX_ENCRYPTED)
                    result.write(buf,0,n)
                }
                result.toByteArray()
            }
            require(encrypted.size > MAGIC.size + IV_BYTES + 16 && encrypted.copyOfRange(0,MAGIC.size).contentEquals(MAGIC))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key(create=false),GCMParameterSpec(128,encrypted.copyOfRange(MAGIC.size,MAGIC.size + IV_BYTES)))
            cipher.updateAAD(MAGIC)
            val plain = cipher.doFinal(encrypted,MAGIC.size + IV_BYTES,encrypted.size-MAGIC.size-IV_BYTES)
            try {
                val pending = DriveVaultCodec.decode(plain,root)
                require(pending.stage.isFile && pending.stage.length() == pending.session.bytes) { "Pending encrypted stage missing" }
                return pending
            } finally { plain.fill(0) }
        } catch (_: Exception) {
            // Do not reveal URI, file path, or account from malformed/encrypted data.
            throw IOException("Saved Drive upload cannot be authenticated or its encrypted stage is missing. Clear it explicitly before restarting.")
        }
    }
    @Synchronized fun clear() { vault.delete() }
    private fun key(create: Boolean): SecretKey = synchronized(KEY_LOCK) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(ALIAS,null)
        if (existing != null) return@synchronized existing as? SecretKey ?: throw IOException("Invalid session key")
        if (!create) throw IOException("Session key unavailable")
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build())
        }.generateKey()
    }
    companion object {
        private const val ALIAS = "relay.drive.upload.session.v1"
        private val MAGIC = byteArrayOf(82,68,86,1)
        private const val IV_BYTES = 12
        private const val MAX_ENCRYPTED = 8192 + 32
        private val KEY_LOCK = Any()
    }
}
