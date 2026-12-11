package kr.dot.relay

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext

internal class UpdateRepository(context: Context, private val store: HotfixStore = HotfixStore(context)) {
    private val app = context.applicationContext
    data class Available(val signed: SignedOffer, val offer: UpdateOffer)
    class Missing : IOException("이 채널에 서명된 업데이트가 아직 없어요.")

    suspend fun check(channel: UpdateChannel): Available = withContext(Dispatchers.IO) {
        check(store.hasTrustPin()) { "이 빌드에는 업데이트를 검증할 신뢰 키가 없습니다." }
        val signed = UpdateFeed.decode(index(channel))
        val offer = store.checkOffer(signed, channel)
        Available(signed, offer)
    }
    private fun index(channel: UpdateChannel): ByteArray =
        request(UpdateFeed.url(channel, BuildConfig.RELAY_BUILD_ID)) { connection, stop ->
            val buffer = ByteArray(4096)
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                while (true) {
                    stop(); val n = input.read(buffer); if (n < 0) break
                    require(out.size() + n <= UpdateFeed.MAX_ENVELOPE) { "업데이트 인덱스 크기가 너무 커요." }
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
        }

    suspend fun download(available: Available, progress: suspend (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val current = store.verify(available.signed, available.offer.channel)
        val metadata = current.apk ?: error("다운로드할 APK가 없어요.")
        require(app.packageName == "kr.dot.relay") { "병행 테스트 앱은 정식 패키지 APK로 덮어쓸 수 없어요." }
        require(metadata.versionCode > updateTarget(app).appCode) { "이미 설치한 버전이거나 오래된 APK예요." }
        checkSigningIdentity(app, metadata)
        val dir = File(app.cacheDir,"verified-relay-apk").also { check(it.mkdirs() || it.isDirectory) }
        val staging = File.createTempFile("download-", ".apk", dir)
        val ensureActive = coroutineContext
        val deadline = System.nanoTime() + 600_000_000_000L
        try {
            var total = 0L
            val hash = MessageDigest.getInstance("SHA-256")
            var redirect = URL("https://github.com/mok9900/relay-adb/releases/download/${metadata.tag}/${metadata.asset}")
            var opened: HttpsURLConnection? = null
            for (i in 0..4) {
                ensureActive.ensureActive()
                val connection = open(redirect)
                try {
                    when(val status = connection.responseCode) {
                        200 -> { opened = connection; break }
                        301, 302, 303, 307, 308 -> redirect = redirected(redirect, connection)
                        404 -> throw Missing()
                        else -> throw IOException("APK 다운로드 HTTP $status.")
                    }
                } finally { if (opened !== connection) connection.disconnect() }
            }
            val connection = opened ?: throw IOException("업데이트 서버의 리디렉션이 너무 많아요.")
            try {
                var previousPercent = -1
                connection.inputStream.use { input ->
                    staging.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive.ensureActive()
                            if (System.nanoTime() > deadline) throw IOException("APK 다운로드 제한 시간을 넘었어요.")
                            val n = input.read(buffer); if (n < 0) break
                            total += n
                            require(total <= metadata.bytes) { "APK 크기 검증에 실패했어요." }
                            hash.update(buffer,0,n); output.write(buffer, 0, n)
                            val percent = (total * 100 / metadata.bytes).toInt()
                            if (percent != previousPercent) { previousPercent = percent; progress(percent) }
                        }
                    }
                }
            } finally { connection.disconnect() }
            require(total == metadata.bytes && UpdateVerifier.hex(hash.digest()) == metadata.sha256) {
                "APK 체크섬이 일치하지 않아요."
            }
            UpdateCoordinator.record(app,UpdateCoordinator.Phase.VERIFYING,"APK 체크섬 및 Android 인증서")
            checkArchive(app, staging, metadata)
            val output = File(dir, "relay-${metadata.versionCode}-${metadata.sha256}.apk")
            check(staging.renameTo(output)) { "검증된 APK를 저장하지 못했어요." }
            UpdateCoordinator.persistStage(app,available.signed)
            dir.listFiles().orEmpty().filter { it != output && it.name.startsWith("relay-") && it.name.endsWith(".apk") }.forEach { it.delete() }
            output
        } finally { staging.delete() }
    }

    private fun request(initial: URL, payload: (HttpsURLConnection, () -> Unit) -> ByteArray): ByteArray {
        val deadline = System.nanoTime() + 20_000_000_000L
        fun stop() {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Update check cancelled.")
            if (System.nanoTime() > deadline) throw IOException("업데이트 서버 응답 시간이 초과됐어요.")
        }
        var url = initial
        repeat(5) {
            stop()
            val conn = open(url)
            try {
                when(val status = conn.responseCode) {
                    200 -> return payload(conn, ::stop)
                    301, 302, 303, 307, 308 -> url = redirected(url,conn)
                    404 -> throw Missing()
                    else -> throw IOException("업데이트 확인 HTTP $status.")
                }
            } finally { conn.disconnect() }
        }
        throw IOException("업데이트 서버의 리디렉션이 너무 많아요.")
    }
    private fun open(url: URL): HttpsURLConnection {
        val hosts = setOf("github.com","release-assets.githubusercontent.com","objects.githubusercontent.com","github-releases.githubusercontent.com")
        require(UpdateFeed.isAllowed(url) || (url.protocol == "https" && url.host in hosts && url.userInfo == null &&
            (url.port == -1 || url.port == 443) &&
            (url.host != "github.com" || url.path.startsWith("/mok9900/relay-adb/releases/download/")))) {
            "신뢰할 수 없는 업데이트 다운로드 주소예요."
        }
        val binding = if (UpdatePolicy(app).wifi) {
            val manager = app.getSystemService(ConnectivityManager::class.java) ?: throw IOException("네트워크 정보가 없어요.")
            val network = manager.activeNetwork ?: throw IOException("Wi-Fi에 연결해 주세요.")
            val caps = manager.getNetworkCapabilities(network)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) throw IOException("Wi-Fi에 연결해 주세요.")
            network
        } else null
        return ((binding?.openConnection(url) ?: url.openConnection()) as HttpsURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 8000
            readTimeout = 8000
            useCaches = false
            setRequestProperty("Accept-Encoding", "identity")
        }
    }
    private fun redirected(current: URL, conn: HttpsURLConnection): URL =
        URL(current, conn.getHeaderField("Location") ?: throw IOException("업데이트 이동 주소가 없어요."))
}
