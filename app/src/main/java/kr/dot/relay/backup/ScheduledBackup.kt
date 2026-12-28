package kr.dot.relay.backup

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.ContentResolver
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.*
import java.security.KeyStore
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class ScheduledFrequency(val millis: Long) { DAILY(86_400_000L), WEEKLY(604_800_000L) }

data class ScheduledBackupPolicy(val frequency: ScheduledFrequency, val wifiOnly: Boolean,
    val chargingOnly: Boolean, val maxBytes: Long) {
    init { require(maxBytes > 0) }
    fun networkAllowed(wifi: Boolean, unmetered: Boolean): Boolean = !wifiOnly || (wifi && unmetered)
}

enum class ScheduledBackupState { OFF, WAITING, RUNNING, VERIFIED, RETRY, GRANT_REQUIRED, FAILED }
data class ScheduledBackupStatus(val state: ScheduledBackupState, val updatedMillis: Long)

object ScheduledBackup {
    private const val JOB_ID = 0x52424b
    private const val KEY_ALIAS = "relay-backup-schedule-v1"
    private const val MAX_CONFIG = 2*1024*1024
    private const val MAX_SOURCES = 4096
    private val lock = Any()
    @Volatile private var currentGeneration: UUID? = null
    private val aad = "relay-schedule-config-v1".toByteArray(Charsets.UTF_8)
    private fun config(context: Context) = AtomicFile(File(context.noBackupFilesDir,"scheduled-backup.v1"))
    private fun state(context: Context) = AtomicFile(File(context.noBackupFilesDir,"scheduled-backup-status.v1"))
    private fun scheduler(context: Context): JobScheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
    private data class Spec(val id: UUID,val policy: ScheduledBackupPolicy,val sources: List<Uri>,
        val tree: Uri,val password: CharArray)

    /** Call ONLY after a separate explicit opt-in confirmation of exact files, Drive/provider account,
     * destination tree and recovery password. UI must already have persisted SAF read and read/write grants. */
    fun enable(context: Context, policy: ScheduledBackupPolicy, sourceUris: List<Uri>,
        destinationTree: Uri, password: CharArray) = synchronized(lock) {
        require(password.size in 12..256 && sourceUris.size in 1..MAX_SOURCES)
        require(sourceUris.toSet().size == sourceUris.size)
        require(sourceUris.none { it == destinationTree })
        grants(context,sourceUris,destinationTree)
        // Check types/sizes now; each future job validates them again.
        selected(context,sourceUris,policy.maxBytes)
        currentGeneration = null
        scheduler(context).cancel(JOB_ID)
        config(context).delete()
        val spec = Spec(UUID.randomUUID(),policy,sourceUris.toList(),destinationTree,password.copyOf())
        try {
            save(context,spec)
            currentGeneration=spec.id
            setState(context,ScheduledBackupState.WAITING)
            val job = JobInfo.Builder(JOB_ID,ComponentName(context,ScheduledBackupService::class.java))
                .setPeriodic(policy.frequency.millis)
                .setRequiresCharging(policy.chargingOnly)
                .setRequiredNetworkType(if(policy.wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_NONE)
                .setPersisted(true)
                .build()
            check(scheduler(context).schedule(job) == JobScheduler.RESULT_SUCCESS) { "Android rejected schedule" }
        } catch(e: Exception) {
            currentGeneration=null
            config(context).delete()
            scheduler(context).cancel(JOB_ID)
            setState(context,ScheduledBackupState.FAILED)
            throw e
        } finally { spec.password.fill('\u0000') }
    }

    /** OFF by default. Never unlink source files, remove earlier backups, or release grants owned by another feature. */
    fun disable(context: Context) = synchronized(lock) {
        currentGeneration=null
        config(context).delete()
        scheduler(context).cancel(JOB_ID)
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS) }
        setState(context,ScheduledBackupState.OFF)
    }
    fun isEnabled(context: Context): Boolean = synchronized(lock) {
        config(context).baseFile.exists() && scheduler(context).getPendingJob(JOB_ID) != null
    }
    fun status(context: Context): ScheduledBackupStatus = synchronized(lock) {
        try {
            DataInputStream(state(context).openRead()).use { i ->
                val s = ScheduledBackupState.valueOf(i.readUTF()); val t=i.readLong()
                require(i.read() == -1)
                ScheduledBackupStatus(s,t)
            }
        } catch (_: Exception) { ScheduledBackupStatus(if (config(context).baseFile.exists()) ScheduledBackupState.FAILED else ScheduledBackupState.OFF,0) }
    }

    private fun setState(context: Context, value: ScheduledBackupState) {
        val f=state(context); val raw=f.startWrite()
        try {
            DataOutputStream(raw).apply { writeUTF(value.name); writeLong(System.currentTimeMillis()); flush() }
            f.finishWrite(raw)
        } catch(e: Exception) { f.failWrite(raw); throw e }
    }
    private fun key(generate: Boolean): SecretKey {
        val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val old=store.getKey(KEY_ALIAS,null) as? SecretKey
        if(old != null) return old
        check(generate) { "Scheduled backup key unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }
    private class WipeBuffer : ByteArrayOutputStream() {
        fun wipe() { buf.fill(0); reset() }
    }
    private fun save(context: Context,s: Spec) {
        val buffer=WipeBuffer()
        DataOutputStream(buffer).use { o ->
            o.writeUTF(s.id.toString());o.writeUTF(s.policy.frequency.name)
            o.writeBoolean(s.policy.wifiOnly);o.writeBoolean(s.policy.chargingOnly);o.writeLong(s.policy.maxBytes)
            o.writeInt(s.sources.size);s.sources.forEach { o.writeUTF(it.toString()) };o.writeUTF(s.tree.toString())
            o.writeInt(s.password.size);s.password.forEach { o.writeChar(it.code) }
        }
        val plain=buffer.toByteArray()
        buffer.wipe()
        try {
            require(plain.size <= MAX_CONFIG)
            val c=Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE,key(true));c.updateAAD(aad)
            val encrypted=c.doFinal(plain)
            val f=config(context);val raw=f.startWrite()
            try {
                DataOutputStream(raw).apply { writeInt(c.iv.size);write(c.iv);writeInt(encrypted.size);write(encrypted);flush() }
                f.finishWrite(raw)
            } catch(e: Exception) { f.failWrite(raw);throw e }
        } finally { plain.fill(0) }
    }
    private fun load(context: Context): Spec? {
        if(!config(context).baseFile.exists()) return null
        val plain=DataInputStream(config(context).openRead()).use { i ->
            require(i.readInt()==12)
            val iv=ByteArray(12).also(i::readFully)
            val length=i.readInt();require(length in 16..(MAX_CONFIG+16))
            val encrypted=ByteArray(length).also(i::readFully);require(i.read()==-1)
            val c=Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,iv));c.updateAAD(aad)
            c.doFinal(encrypted)
        }
        try {
            return DataInputStream(plain.inputStream()).use { i ->
                val id=UUID.fromString(i.readUTF())
                val policy=ScheduledBackupPolicy(ScheduledFrequency.valueOf(i.readUTF()),i.readBoolean(),i.readBoolean(),i.readLong())
                val count=i.readInt();require(count in 1..MAX_SOURCES)
                val sources=List(count) { Uri.parse(i.readUTF()) }
                val tree=Uri.parse(i.readUTF());val len=i.readInt();require(len in 12..256)
                val password=CharArray(len){i.readChar()}
                try { require(i.read()==-1); Spec(id,policy,sources,tree,password) }
                catch(e:Exception) { password.fill('\u0000');throw e }
            }
        } finally { plain.fill(0) }
    }

    private fun grants(context: Context,sources:List<Uri>,tree:Uri) {
        val resolver=context.contentResolver
        val permissions=resolver.persistedUriPermissions
        require(tree.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(tree))
        if(!permissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission }) throw SecurityException("Destination grant required")
        if(!sources.all { uri ->
            uri.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isDocumentUri(context,uri) &&
                permissions.any { it.uri == uri && it.isReadPermission }
        }) throw SecurityException("Explicit persisted source grants required")
    }

    // Conservative allowlist: automatic collection is never general app-data traversal.
    private fun selected(context:Context,sources:List<Uri>,maxBytes:Long):List<PortableBackup.Source> {
        val resolver=context.contentResolver
        var total=0L
        return sources.mapIndexed { index,uri ->
            val type=resolver.getType(uri).orEmpty()
            require(type.startsWith("image/") || type.startsWith("video/") || type.startsWith("audio/") ||
                type in setOf("application/pdf","text/plain","application/msword","application/vnd.ms-excel",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")) { "Unsupported automatic backup data type" }
            val (name,length)=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE),null,null,null)
                ?.use { cursor ->
                    check(cursor.moveToFirst() && !cursor.isNull(0) && !cursor.isNull(1)) { "Cannot read document metadata" }
                    cursor.getString(0) to cursor.getLong(1)
                } ?: error("Document metadata unavailable")
            require(length >= 0 && length <= maxBytes-total) { "Approved byte limit exceeded" }
            total += length
            require(name.isNotBlank() && !Regex("(?i)(password|passwd|credential|cookie|token|secret|keystore|session|auth|비밀번호|인증)").containsMatchIn(name)) {
                "Sensitive-name document is excluded from automatic backup"
            }
            val safe=kr.dot.relay.BackupFileSelection.validate(name)
            val path="files/"+(index+1).toString().padStart(5,'0')+"-"+safe
            PortableBackup.Source(path,length){ resolver.openInputStream(uri) ?: error("Source unavailable") }
        }
    }
    private fun active(context:Context,id:UUID):Boolean {
        val existing=runCatching { load(context) }.getOrNull() ?: return false
        return try { existing.id == id } finally { existing.password.fill('\u0000') }
    }
    private fun canUseNetwork(context:Context,policy:ScheduledBackupPolicy):Boolean {
        if(!policy.wifiOnly) return true
        val cm=context.getSystemService(ConnectivityManager::class.java) ?: return false
        val info=cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        return policy.networkAllowed(info?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true,
            info?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)==true)
    }

    private fun checkRunning(context:Context,s:Spec,cancelled:AtomicBoolean) {
        if(cancelled.get() || Thread.currentThread().isInterrupted || !canUseNetwork(context,s.policy) ||
            currentGeneration != s.id) throw InterruptedIOException("Backup interrupted")
    }
    // Chunk checks allow bounded streaming and cooperative cancellation. A blocked remote provider
    // read/write is not guaranteed to interrupt immediately; never publish an unverified document.
    private fun checkedInput(input:InputStream,check:()->Unit) = object:FilterInputStream(input) {
        override fun read():Int {check();return super.read()}
        override fun read(b:ByteArray,off:Int,len:Int):Int {check();return super.read(b,off,len)}
    }
    private fun checkedOutput(output:OutputStream,check:()->Unit) = object:FilterOutputStream(output) {
        override fun write(b:Int){check();out.write(b)}
        override fun write(b:ByteArray,off:Int,len:Int){check();out.write(b,off,len)}
    }

    internal fun execute(context:Context,cancelled:AtomicBoolean):Boolean {
        // true causes a scheduler retry (subject to Android's backoff policy).
        val s=try { synchronized(lock){load(context)?.also { currentGeneration=it.id }} } catch(_:Exception) {
            synchronized(lock){setState(context,ScheduledBackupState.GRANT_REQUIRED)};return false
        } ?: return false
        var pending:Uri?=null
        var renameAttempted=false
        val resolver=context.contentResolver
        fun statusIfCurrent(value:ScheduledBackupState) = synchronized(lock) {
            if(currentGeneration==s.id && active(context,s.id))setState(context,value)
        }
        try {
            checkRunning(context,s,cancelled)
            grants(context,s.sources,s.tree)
            val files=selected(context,s.sources,s.policy.maxBytes)
            statusIfCurrent(ScheduledBackupState.RUNNING)
            val parent=DocumentsContract.buildDocumentUriUsingTree(s.tree,DocumentsContract.getTreeDocumentId(s.tree))
            val stem="Relay-Scheduled-"+Instant.now().toString().replace(':','-')+"-"+s.id.toString().take(8)+"-"+UUID.randomUUID()
            pending=DocumentsContract.createDocument(resolver,parent,"application/octet-stream",stem+".pending")
                ?: error("Destination could not create file")
            val doc=requireNotNull(pending)
            val check={checkRunning(context,s,cancelled)}
            fun json(path:String,value:org.json.JSONObject):PortableBackup.Source{val bytes=value.toString().toByteArray(Charsets.UTF_8);return PortableBackup.Source(path,bytes.size.toLong()){bytes.inputStream()}}
            val manifest=org.json.JSONObject().put("format",1).put("schema",1).put("restoreEngine",1).put("migration",0).put("sourceAppVersion",kr.dot.relay.BuildConfig.VERSION_NAME).put("scope","explicit-scheduled-file-selection").put("backupType","SCHEDULED").put("backupId",UUID.randomUUID().toString()).put("createdAt",Instant.now().toString()).put("appPrivateData","excluded").put("credentials","excluded")
            val metadata=listOf(json("manifest.json",manifest),json("environment.json",DeviceEnvironmentScanner.scan(context).toJson()),json("apps-index.json",org.json.JSONObject().put("apps",org.json.JSONArray()).put("scope","scheduled file selection only")))
            val inputs=(files+metadata).map { source -> source.copy(open={checkedInput(source.open(),check)}) }
            val plaintextLimit=inputs.fold(0L){sum,source->Math.addExact(sum,source.length)}
            val written=(resolver.openOutputStream(doc,"wt") ?: error("Destination unavailable")).use {
                PortableBackup.write(checkedOutput(it,check),s.password,inputs)
            }
            val verified=(resolver.openInputStream(doc) ?: error("Read-back unavailable")).use {
                PortableBackup.verify(checkedInput(it,check),s.password,plaintextLimit)
            }
            require(written == verified) { "Read-back mismatch" }
            val published=synchronized(lock) {
                check()
                require(active(context,s.id))
                renameAttempted=true
                DocumentsContract.renameDocument(resolver,doc,stem+".relaybackup")
                    ?: error("Provider did not confirm completed rename")
            }
            // Reopen final URI and compare after rename as well, without locking scheduler controls.
            val final=(resolver.openInputStream(published) ?: error("Published read-back unavailable")).use {
                PortableBackup.verify(checkedInput(it,check),s.password,plaintextLimit)
            }
            require(final==written) { "Published verification failed" }
            pending=null
            statusIfCurrent(ScheduledBackupState.VERIFIED)
            return false
        } catch(_:SecurityException) {
            statusIfCurrent(ScheduledBackupState.GRANT_REQUIRED);return false
        } catch(_:InterruptedIOException) {
            statusIfCurrent(ScheduledBackupState.RETRY);return true
        } catch(_:IOException) {
            statusIfCurrent(if(renameAttempted) ScheduledBackupState.FAILED else ScheduledBackupState.RETRY)
            return !renameAttempted
        } catch(_:Exception) {
            statusIfCurrent(ScheduledBackupState.FAILED);return false
        } finally {
            // Delete only this job's newly created incomplete temporary document. An uncertain rename
            // is never deleted; preserve provider data and let the operator inspect the pending/final file.
            if(!renameAttempted) pending?.let { runCatching { DocumentsContract.deleteDocument(resolver,it) } }
            s.password.fill('\u0000')
        }
    }
}

class ScheduledBackupService:JobService() {
    private val executor=Executors.newSingleThreadExecutor()
    private val main=Handler(Looper.getMainLooper())
    private data class Run(val params:JobParameters,val cancelled:AtomicBoolean=AtomicBoolean(false),var future:Future<*>?=null)
    private var active:Run?=null
    override fun onStartJob(params:JobParameters):Boolean {
        if(active != null) return false
        val run=Run(params);active=run
        run.future=executor.submit {
            val retry=try { ScheduledBackup.execute(applicationContext,run.cancelled) } catch(_:Exception){false}
            main.post {
                if(active === run) { active=null;jobFinished(run.params,retry) }
            }
        }
        return true
    }
    override fun onStopJob(params:JobParameters):Boolean {
        active?.takeIf {it.params === params || it.params.jobId == params.jobId}?.let {
            it.cancelled.set(true);it.future?.cancel(true);active=null
        }
        return ScheduledBackup.isEnabled(applicationContext)
    }
    override fun onDestroy() {
        active?.let {it.cancelled.set(true);it.future?.cancel(true)}
        active=null;executor.shutdownNow();super.onDestroy()
    }
}
