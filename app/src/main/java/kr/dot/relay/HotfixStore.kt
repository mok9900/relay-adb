package kr.dot.relay

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.time.Instant

@Suppress("DEPRECATION")
internal fun updateTarget(context: Context): UpdateTarget {
    val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
    return UpdateTarget(packageInfo.longVersionCode, Build.VERSION.SDK_INT, Build.MANUFACTURER, Build.MODEL)
}

internal class HotfixStore(context: Context) {
    private val app = context.applicationContext
    private val file = AtomicFile(File(app.noBackupFilesDir, "relay-updates-v1.bin"))
    private fun verifier() = UpdateVerifier(app.assets.open("updates/public-key.der").use { inStream ->
        val bytes = inStream.readBytes()
        require(bytes.size in 32..255) { "Invalid trusted update key." }
        UpdateVerifier.key(bytes)
    })
    fun hasTrustPin() = runCatching { verifier() }.isSuccess
    fun verify(bundle: SignedOffer, channel: UpdateChannel? = null): UpdateOffer =
        verifier().verify(bundle, channel,
            updateTarget(app).copy(build = currentBuildIdentity(app), integratedFixes = InstalledBuildIdentity.integratedFixes()),
            Instant.now())

    private data class State(
        val highest: Map<UpdateChannel,Long> = UpdateChannel.entries.associateWith { 0L },
        val active: SignedOffer? = null,
        val previous: SignedOffer? = null,
        val lastApplyMs: Long = 0L,
        val provisional: Boolean = false,
        val bootAttempts: Int = 0,
        val buildFloor: String = "",
        val revisionFloor: Map<UpdateChannel,UpdateRevision> = UpdateChannel.entries.associateWith { UpdateRevision(0,0) }
    )
    internal data class Status(val current: UpdateOffer?, val hasRollback: Boolean, val appliedAtMs: Long)
    fun status(): Status = synchronized(lock) {
        val state = read()
        Status(state.active?.let { runCatching { verify(it) }.getOrNull() },
            state.previous?.let { runCatching { verify(it) }.isSuccess } == true, state.lastApplyMs)
    }
    fun settings(): HotfixSettings = runCatching { status().current?.settings }.getOrNull() ?: HotfixSettings()
    fun checkOffer(bundle: SignedOffer, channel: UpdateChannel) = verify(bundle, channel)
    fun apply(bundle: SignedOffer, channel: UpdateChannel): UpdateOffer = synchronized(lock) {
        check(!UpdateCoordinator.hasPendingApk(app)) { "Android APK 설치 요청을 먼저 끝내 주세요." }
        val offer = verify(bundle, channel)
        require(offer.settings != null) { "설정 핫픽스가 없는 업데이트예요." }
        val state = read()
        UpdateVerifier.acceptSequence(offer.sequence, state.highest.getValue(channel))
        val build = currentBuildIdentity(app).apkSha256
        val previousRevisions = if (state.buildFloor == build) state.revisionFloor
            else UpdateChannel.entries.associateWith { UpdateRevision(0,0) }
        require(offer.revisionKey > previousRevisions.getValue(channel)) { "이 빌드의 이전 핫픽스 세대·리비전입니다." }
        val before = (if (state.provisional) state.previous else state.active)?.takeIf { prior ->
            runCatching { verify(prior).id !in offer.supersedes }.getOrDefault(false)
        }
        write(state.copy(highest = state.highest + (channel to offer.sequence), active = bundle,
            previous = before, lastApplyMs = System.currentTimeMillis(), provisional = true, bootAttempts = 0,
            buildFloor = build, revisionFloor = previousRevisions + (channel to offer.revisionKey)))
        offer
    }
    fun restorePrevious() = synchronized(lock) {
        check(!UpdateCoordinator.hasPendingApk(app)) { "Android APK 설치 요청을 먼저 끝내 주세요." }
        val state = read()
        val previous = state.previous ?: error("이전에 적용한 설정이 없어요.")
        val offer = verify(previous)
        // Only a previously installed, still signed and compatible payload. Never decrease the replay floor.
        require(offer.settings != null && offer.sequence <= state.highest.getValue(offer.channel))
        write(state.copy(active = previous, previous = null, lastApplyMs = System.currentTimeMillis(), provisional = false, bootAttempts = 0))
    }
    fun restoreDefaults() = synchronized(lock) {
        check(!UpdateCoordinator.hasPendingApk(app)) { "Android APK 설치 요청을 먼저 끝내 주세요." }
        val state = read()
        write(state.copy(active = null, previous = if (state.provisional) state.previous else state.active ?: state.previous,
            lastApplyMs = System.currentTimeMillis(), provisional = false, bootAttempts = 0))
    }

    internal data class Startup(val recovered: Boolean, val provisionalDigest: String? = null)
    fun startupCheck(): Startup? = synchronized(lock) {
        val state = read()
        val candidate = state.active ?: return null
        val valid = runCatching { verify(candidate) }.getOrNull()
        if (valid == null || state.provisional && state.bootAttempts >= 2) {
            val good = state.previous?.takeIf { runCatching { verify(it) }.isSuccess }
            write(state.copy(active = good, previous = null, provisional = false, bootAttempts = 0,
                lastApplyMs = System.currentTimeMillis()))
            return Startup(recovered = true)
        }
        if (!state.provisional) return null
        write(state.copy(bootAttempts = state.bootAttempts + 1))
        Startup(recovered = false, provisionalDigest = UpdateVerifier.digest(candidate.body))
    }
    fun confirmHealthy(digest: String): Boolean = synchronized(lock) {
        val state = read()
        val candidate = state.active ?: return false
        if (!state.provisional || UpdateVerifier.digest(candidate.body) != digest ||
            runCatching { verify(candidate) }.isFailure) return false
        write(state.copy(provisional = false, bootAttempts = 0))
        true
    }

    private fun read(): State {
        val raw = try { file.openRead() } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            return State()
        }
        return DataInputStream(raw).use { input ->
            val header = input.readInt()
            require(header == FILE_HEADER || header == OLD_HEADER || header == MID_HEADER) { "설정 상태를 읽지 못해 내장 설정만 사용합니다." }
            val seq = UpdateChannel.entries.associateWith { input.readLong().also { x -> require(x >= 0) } }
            val appliedAt = input.readLong().also { require(it >= 0) }
            fun offer(): SignedOffer? {
                if (!input.readBoolean()) return null
                fun chunk(limit: Int): ByteArray {
                    val size = input.readInt()
                    require(size in 1..limit) { "저장된 업데이트 크기 오류." }
                    return ByteArray(size).also(input::readFully)
                }
                return SignedOffer(chunk(UpdateVerifier.MAX_MANIFEST), chunk(80))
            }
            val active = offer(); val previous = offer()
            val provisional = if (header != OLD_HEADER) input.readBoolean() else active != null
            val tries = if (header != OLD_HEADER) input.readInt().also { require(it in 0..2) } else 0
            val build = if (header == FILE_HEADER) input.readUTF().also {
                require(it.isEmpty() || it.matches(Regex("[0-9a-f]{64}")))
            } else ""
            val revisions = UpdateChannel.entries.associateWith {
                if (header == FILE_HEADER) UpdateRevision(input.readLong(), input.readLong()).also { r ->
                    require(r.generation >= 0L && r.revision >= 0L)
                } else UpdateRevision(0,0)
            }
            require(input.read() == -1) { "Invalid update state." }
            State(seq, active, previous, appliedAt, provisional, tries, build, revisions)
        }
    }
    private fun write(state: State) {
        val raw = file.startWrite()
        try {
            val out = DataOutputStream(raw)
            out.writeInt(FILE_HEADER)
            UpdateChannel.entries.forEach { out.writeLong(state.highest.getValue(it)) }
            out.writeLong(state.lastApplyMs)
            fun offer(value: SignedOffer?) {
                out.writeBoolean(value != null)
                if (value != null) listOf(value.body, value.signature).forEach { out.writeInt(it.size); out.write(it) }
            }
            offer(state.active); offer(state.previous)
            out.writeBoolean(state.provisional); out.writeInt(state.bootAttempts)
            out.writeUTF(state.buildFloor)
            UpdateChannel.entries.forEach { channel ->
                val floor = state.revisionFloor.getValue(channel)
                out.writeLong(floor.generation); out.writeLong(floor.revision)
            }
            out.flush(); file.finishWrite(raw)
        } catch (e: Exception) {
            file.failWrite(raw); throw e
        }
    }
    companion object {
        private const val FILE_HEADER = 0x524c5933
        private const val MID_HEADER = 0x524c5932
        private const val OLD_HEADER = 0x524c5931
        private val lock = Any()
    }
}
