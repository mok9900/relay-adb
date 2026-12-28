package kr.dot.relay.backup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.*
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** No OAuth tokens, display names, or recovery password in this record. */
class DriveDownloadRecord(val accountBinding: String, val folderId: String, val fileId: String,
                          val bytes: Long, val sha256: String, val stageName: String) {
    init {
        require(accountBinding.isNotBlank() && accountBinding.length <= 256)
        DriveProtocol.id(folderId); DriveProtocol.id(fileId)
        require(bytes > 0 && sha256.matches(Regex("[0-9a-f]{64}")))
        require(stageName.matches(Regex("relay-download-[a-f0-9-]{36}\\.relayenv")))
        DriveVaultCodec.stageName(stageName)
    }
    fun matches(account: String, folder: String, file: String, size: Long, sha: String): Boolean =
        accountBinding == account && folderId == folder && fileId == file && bytes == size && sha256 == sha
    override fun toString() = "DriveDownloadRecord(redacted)"
}
class PendingDriveDownload(val record: DriveDownloadRecord, val stage: File) {
    override fun toString() = "PendingDriveDownload(redacted)"
}
object DriveDownloadCodec {
    private const val MAX = 4096
    fun encode(record: DriveDownloadRecord): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(1)
            out.writeUTF(record.accountBinding);out.writeUTF(record.folderId);out.writeUTF(record.fileId)
            out.writeLong(record.bytes);out.writeUTF(record.sha256);out.writeUTF(record.stageName)
        }
        return buffer.toByteArray().also { require(it.size <= MAX) }
    }
    fun decode(bytes: ByteArray, root: File): PendingDriveDownload {
        require(bytes.size in 1..MAX)
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            require(input.readInt() == 1)
            val record = DriveDownloadRecord(input.readUTF(), input.readUTF(),input.readUTF(),input.readLong(),input.readUTF(),input.readUTF())
            require(input.read() < 0)
            PendingDriveDownload(record,DriveVaultCodec.resolve(root,record.stageName))
        }
    }
}
/** One independent download. Ciphertext stage stays in cache, encrypted metadata in noBackupFilesDir.
 * A new run must select the same authenticated account, exact folder and listed file; never auto-start.
 * A missing/oversize stage fails closed. Explicit discard only deletes stages inside the private root. */
class DriveDownloadVault(context: Context, stageRoot: File) {
    private val app = context.applicationContext
    private val root = stageRoot.canonicalFile
    private val state = AtomicFile(File(app.noBackupFilesDir,"drive-download-session.v1"))
    init { require(root.path.startsWith(app.cacheDir.canonicalPath + File.separator)) }
    @Synchronized fun save(record: DriveDownloadRecord, stage: File) {
        val safe = DriveVaultCodec.resolve(root,record.stageName)
        require(stage.canonicalFile == safe && safe.isFile && safe.length() in 0..record.bytes)
        val plain = DriveDownloadCodec.encode(record)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,key(true));cipher.updateAAD(MAGIC)
            val sealed = cipher.doFinal(plain)
            require(cipher.iv.size == 12)
            val output=state.startWrite()
            try {
                output.write(MAGIC);output.write(cipher.iv);output.write(sealed)
                state.finishWrite(output)
            } catch(e:Exception) { state.failWrite(output);throw e }
        } finally { plain.fill(0) }
    }
    @Synchronized fun load(): PendingDriveDownload? {
        if(!state.baseFile.exists() && !File(state.baseFile.path+".bak").exists()) return null
        return try {
            val encrypted=state.openRead().use { input ->
                val b=ByteArrayOutputStream()
                val chunk=ByteArray(512)
                while(true){val n=input.read(chunk);if(n<0)break;require(b.size()+n<=4128);b.write(chunk,0,n)}
                b.toByteArray()
            }
            require(encrypted.size>32 && encrypted.copyOfRange(0,4).contentEquals(MAGIC))
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,encrypted.copyOfRange(4,16)))
            cipher.updateAAD(MAGIC)
            val plain=cipher.doFinal(encrypted,16,encrypted.size-16)
            try {
                val pending=DriveDownloadCodec.decode(plain,root)
                require(pending.stage.isFile && pending.stage.length() in 0..pending.record.bytes)
                pending
            } finally { plain.fill(0) }
        } catch(_:Exception) { throw IOException("Saved download state is not valid; discard private partial explicitly") }
    }
    /** Only a validated stage from this vault's dedicated name namespace can be removed. */
    @Synchronized fun discard() {
        root.listFiles().orEmpty().forEach { file ->
            if(file.name.matches(Regex("relay-download-[a-f0-9-]{36}\\.relayenv"))) {
                val safe=runCatching { DriveVaultCodec.resolve(root,file.name) }.getOrNull()
                if(safe != null && safe.isFile && !safe.delete()) throw IOException("Cannot remove private download stage")
            }
        }
        state.delete()
    }
    private fun key(create:Boolean): SecretKey=synchronized(KEY_LOCK){
        val store=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
        val existing=store.getKey(ALIAS,null)
        if(existing!=null)return@synchronized existing as? SecretKey ?: throw IOException("Invalid download session key")
        if(!create)throw IOException("Download session key missing")
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply{
            init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }
    companion object {
        private const val ALIAS="relay.drive.download.session.v1"
        private val MAGIC=byteArrayOf(82,68,68,1)
        private val KEY_LOCK=Any()
    }
}
