package kr.dot.relay

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.Locale

internal enum class UpdateChannel(val label: String, val tag: String) {
    STABLE("Stable", "update-stable"), BETA("Beta", "update-beta"),
    NIGHTLY("Nightly", "update-nightly"), EMERGENCY("Emergency Hotfix", "update-emergency")
}

internal data class HotfixSettings(
    val connectTimeoutSeconds: Int = 8,
    val discoveryMillis: Int = 5000,
    val preferIpv6: Boolean = false,
    val logLines: Int = 200
) {
    fun defaultsDigest(): String = UpdateVerifier.digest(
        ("connectTimeoutSeconds=$connectTimeoutSeconds\n" +
         "discoveryMillis=$discoveryMillis\n" +
         "preferIpv6=$preferIpv6\n" +
         "logLines=$logLines\n").toByteArray(Charsets.UTF_8)
    )
}

internal data class BuildIdentity(val buildId: String, val gitSha: String, val apkSha256: String,
    val certificateSha256: String, val adbEngine: String, val hotfixEngine: Int, val configSchema: Int,
    val databaseSchema: Int, val migration: Int, val defaultsSha256: String, val applicationId: String)
internal data class UpdateTarget(val appCode: Long, val api: Int, val manufacturer: String, val model: String,
    val build: BuildIdentity? = null, val integratedFixes: Set<String> = emptySet())
internal data class UpdateRevision(val generation: Long, val revision: Long) : Comparable<UpdateRevision> {
    override fun compareTo(other: UpdateRevision): Int = compareValuesBy(this, other, { it.generation }, { it.revision })
}
internal data class ApkOffer(val tag: String, val asset: String, val versionCode: Long, val versionName: String, val bytes: Long,
                            val sha256: String, val certificate: String)
internal data class UpdateOffer(val id: String, val sequence: Long, val channel: UpdateChannel,
    val published: Instant, val expires: Instant, val changes: String, val fixes: List<String>,
    val settings: HotfixSettings?, val apk: ApkOffer?, val requiresReconnect: Boolean,
    val generation: Long, val revision: Long, val supersedes: Set<String>) {
    val revisionKey: UpdateRevision get() = UpdateRevision(generation, revision)
}
internal data class SignedOffer(val body: ByteArray, val signature: ByteArray)

/** Uses a strict JSON subset (objects, arrays, strings, booleans, null and integral numbers).
 * No duplicate keys, comments, floating point values, or unbounded allocation. */
private class UpdateJson(private val input: String) {
    private var pos = 0
    private fun next() = input.getOrNull(pos)
    private fun ws() { while (next() in listOf(' ', '\n', '\r', '\t')) pos++ }
    private fun eat(c: Char): Boolean { ws(); if (next() != c) return false; pos++; return true }
    private fun needed(c: Char) { require(eat(c)) { "Invalid JSON near position $pos." } }
    fun root(): Map<String, Any?> {
        val result = value(0).jsonObject("manifest")
        ws(); require(pos == input.length) { "Trailing manifest data." }
        return result
    }
    private fun string(): String {
        needed('"')
        val out = StringBuilder()
        while (true) {
            val c = input.getOrNull(pos++) ?: error("Unterminated JSON string.")
            if (c == '"') return out.toString()
            require(c >= ' ') { "Unescaped control character." }
            if (c != '\\') { out.append(c); continue }
            when (val e = input.getOrNull(pos++) ?: error("Incomplete escape.")) {
                '"', '\\', '/' -> out.append(e)
                'b' -> out.append('\b')
                'f' -> out.append('\u000c')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'u' -> {
                    require(pos + 4 <= input.length) { "Incomplete Unicode escape." }
                    val hex = input.substring(pos, pos + 4)
                    require(hex.matches(Regex("[0-9A-Fa-f]{4}"))) { "Invalid Unicode escape." }
                    out.append(hex.toInt(16).toChar()); pos += 4
                }
                else -> error("Unknown JSON escape.")
            }
        }
    }
    private fun value(depth: Int): Any? {
        require(depth < 12) { "JSON nesting limit." }
        ws()
        return when (next()) {
            '{' -> {
                pos++; val map = linkedMapOf<String, Any?>()
                if (!eat('}')) {
                    do {
                        val key = string()
                        require(key !in map) { "Duplicate JSON field: $key." }
                        needed(':'); map[key] = value(depth + 1)
                        require(map.size <= 64) { "Too many JSON object properties." }
                    } while (eat(','))
                    needed('}')
                }; map
            }
            '[' -> {
                pos++; val values = mutableListOf<Any?>()
                if (!eat(']')) {
                    do {
                        values.add(value(depth + 1))
                        require(values.size <= 32) { "Too many JSON list entries." }
                    } while (eat(','))
                    needed(']')
                }; values
            }
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> {
                val start = pos
                if (next() == '-') pos++
                if (next() == '0') pos++ else {
                    require((next() ?: 'x') in '1'..'9') { "Expected a JSON value." }
                    while ((next() ?: 'x') in '0'..'9') pos++
                }
                input.substring(start, pos).toLong()
            }
        }
    }
    private fun literal(token: String, parsed: Any?): Any? {
        require(input.startsWith(token, pos)) { "Invalid JSON literal." }
        pos += token.length
        return parsed
    }
}

@Suppress("UNCHECKED_CAST")
private fun Any?.jsonObject(field: String) = this as? Map<String, Any?> ?: error("Invalid object: $field.")
private class Fields(private val fields: Map<String, Any?>, vararg allowed: String) {
    init { require(fields.keys == allowed.toSet()) { "Unexpected or missing manifest properties." } }
    fun string(key: String, max: Int): String = (fields[key] as? String)
        ?.also { require(it.isNotBlank() && it.length <= max && it.none { c -> c == '\u0000' }) } ?: error("Invalid string: $key.")
    fun number(key: String, min: Long, max: Long): Long = (fields[key] as? Long)
        ?.also { require(it in min..max) { "Out of range: $key." } } ?: error("Invalid integer: $key.")
    fun bool(key: String): Boolean = fields[key] as? Boolean ?: error("Invalid boolean: $key.")
    fun nullable(key: String): Any? = fields[key]
    fun strings(key: String, max: Int = 128): List<String> = (fields[key] as? List<*>)
        ?.map { (it as? String)?.also { s -> require(s.isNotBlank() && s.length <= max && s.none(Char::isISOControl)) }
            ?: error("Invalid list item: $key.") } ?: error("Invalid list: $key.")
}

internal class UpdateVerifier(private val key: PublicKey) {
    fun verify(signed: SignedOffer, channel: UpdateChannel?, target: UpdateTarget, now: Instant): UpdateOffer {
        val bytes = signed.body
        require(bytes.size in 1..MAX_MANIFEST && signed.signature.size in 64..80) { "Update package size is invalid." }
        val verified = Signature.getInstance("SHA256withECDSA").run {
            initVerify(key); update(bytes); verify(signed.signature)
        }
        require(verified) { "업데이트 서명이 맞지 않아요 / Invalid update signature." }
        val raw = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        val f = Fields(UpdateJson(raw).root(), "schema", "id", "sequence", "channel", "published",
            "expires", "changes", "fixes", "compatibility", "requiresReconnect", "settings", "apk",
            "targetBuild", "generation", "revision", "supersedes")
        require(f.number("schema", 2, 2) == 2L)
        val id = f.identifier("id")
        val generation = f.number("generation", 1, Long.MAX_VALUE)
        val revision = f.number("revision", 1, Long.MAX_VALUE)
        val supersedesList = f.strings("supersedes", 80)
        val supersedes = supersedesList.toSet()
        require(supersedes.size == supersedesList.size && supersedes.all(ID::matches) && id !in supersedes) {
            "Invalid superseded update IDs."
        }
        val binding = build(f.nullable("targetBuild"))
        require(target.build != null && binding == target.build) {
            "설치된 빌드와 핫픽스 대상이 다릅니다 / Update targets a different APK build."
        }
        val seq = f.number("sequence",1,Long.MAX_VALUE)
        val chosen = UpdateChannel.valueOf(f.string("channel", 12))
        require(channel == null || channel == chosen) { "Update channel does not match." }
        val published = f.instant("published")
        val expires = f.instant("expires")
        require(!published.isAfter(now.plusSeconds(300)) && expires.isAfter(now) && expires.isAfter(published)
            && expires.isBefore(published.plusSeconds(366L * 86400))) { "Update expired, future-dated or too long-lived." }
        val c = Fields(f.nullable("compatibility").jsonObject("compatibility"), "minAppCode", "maxAppCode", "minApi",
            "maxApi", "manufacturers", "models", "oneUi")
        val minApp = c.number("minAppCode",1,Long.MAX_VALUE)
        val maxApp = c.number("maxAppCode",minApp,Long.MAX_VALUE)
        val minApi = c.number("minApi",30,1000)
        val maxApi = c.number("maxApi",minApi,1000)
        require(target.appCode in minApp..maxApp && target.api.toLong() in minApi..maxApi &&
            c.strings("manufacturers").matches(target.manufacturer) && c.strings("models").matches(target.model) &&
            c.nullable("oneUi") == null) { "Update not compatible with this Android device or app version." }
        val settings = f.nullable("settings")?.let { item ->
            val s = Fields(item.jsonObject("settings"), "connectTimeoutSeconds", "discoveryMillis", "preferIpv6", "logLines")
            HotfixSettings(s.number("connectTimeoutSeconds",4,30).toInt(), s.number("discoveryMillis",2000,20000).toInt(),
                s.bool("preferIpv6"), s.number("logLines",100,500).toInt())
        }
        val apk = f.nullable("apk")?.let { item ->
            val a = Fields(item.jsonObject("apk"), "tag", "asset", "versionCode", "versionName", "bytes", "sha256", "certificateSha256")
            val tag = a.string("tag", 80)
            require(tag.matches(Regex("v[0-9][0-9A-Za-z._-]{0,78}")) && ".." !in tag) { "Invalid APK release tag." }
            val asset = a.string("asset", 100)
            require(asset.matches(Regex("Relay-ADB(?:-[0-9A-Za-z._-]+)?\\.apk")) && ".." !in asset) { "Invalid APK asset name." }
            ApkOffer(tag, asset, a.number("versionCode", 1, Long.MAX_VALUE), a.string("versionName", 64),
                a.number("bytes", 1, 150L*1024*1024), a.digest("sha256"), a.digest("certificateSha256"))
        }
        require(settings != null || apk != null) { "Empty update offer." }
        val fixes = f.strings("fixes", 80)
        require(fixes.isNotEmpty() && fixes.size == fixes.toSet().size && fixes.all(ID::matches)) { "Invalid fix IDs." }
        require(settings == null || (id !in target.integratedFixes && fixes.none { it in target.integratedFixes })) {
            "이 빌드에 이미 적용된 수정입니다 / A named fix is already integrated into this APK."
        }
        require(apk == null || apk.versionCode > target.appCode && apk.certificate == binding.certificateSha256) {
            "The APK offer must advance version code and keep the installed signer."
        }
        return UpdateOffer(id, seq, chosen, published, expires, f.string("changes",3500), fixes,
            settings, apk, f.bool("requiresReconnect"), generation, revision, supersedes)
    }
    private fun build(value: Any?): BuildIdentity {
        val b = Fields(value.jsonObject("targetBuild"), "buildId", "gitSha", "apkSha256", "certificateSha256", "adbEngine",
            "hotfixEngine", "configSchema", "databaseSchema", "migration", "defaultsSha256", "applicationId")
        val buildId = b.identifier("buildId", 96)
        val gitSha = b.string("gitSha",40).also {
            require(it.matches(Regex("[0-9a-f]{40}")) && it.any { c -> c != '0' }) { "Invalid target Git hash." }
        }
        val engine = b.identifier("adbEngine")
        val applicationId = b.string("applicationId", 128).also {
            require(it.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+"))) { "Invalid application ID." }
        }
        return BuildIdentity(buildId, gitSha, b.digest("apkSha256"), b.digest("certificateSha256"), engine,
            b.number("hotfixEngine", 1, 1000).toInt(), b.number("configSchema", 1, 1000).toInt(),
            b.number("databaseSchema", 0, 1000).toInt(), b.number("migration", 1, 1000).toInt(), b.digest("defaultsSha256"), applicationId)
    }
    private fun Fields.identifier(k: String, max: Int = 80): String = string(k, max).also {
        require(it.matches(Regex("[a-z0-9][a-z0-9._-]{0,${max - 1}}"))) { "Invalid identifier: $k." }
    }
    private fun List<String>.matches(actual: String): Boolean = isEmpty() || any { it.equals(actual, ignoreCase = true) }
    private fun Fields.instant(k: String): Instant = Instant.parse(string(k,40))
    private fun Fields.digest(k: String): String = string(k,64).also {
        require(it.matches(Regex("[0-9a-f]{64}"))) { "Invalid digest: $k." }
    }
    companion object {
        const val MAX_MANIFEST = 16384
        private val ID = Regex("[a-z0-9][a-z0-9._-]{0,79}")
        fun key(encoded: ByteArray): PublicKey =
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))
        fun decodeSignature(encoded: String): ByteArray {
            require(encoded.length in 80..128)
            return Base64.getDecoder().decode(encoded)
        }
        fun digest(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
        fun acceptSequence(received: Long, high: Long) = require(received > high) {
            "이미 처리했거나 오래된 업데이트예요 / Update replay or downgrade."
        }
    }
}
