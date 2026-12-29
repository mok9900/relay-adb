package kr.dot.relay.backup

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.net.URLConnection
import java.nio.ByteOrder
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets


/** The root is an address, not a privilege change. LIST and RECV run as the paired user. */
internal data class SharedVolume(val path: String, val label: String, val user:Int = 0) {
    init {
        require(user >= 0 && (path == "/" || path.matches(Regex("""/storage/(emulated/[0-9]+|[0-9a-fA-F]{4}-[0-9a-fA-F]{4})"""))))
        require(SafTreePolicy.safeName(label))
    }
    fun absolute(relative: String): String {
        require(relative.isEmpty() || relative.split('/').all(::segment))
        val value = if (relative.isEmpty()) path else path.trimEnd('/') + "/" + relative
        require(value.toByteArray().size <= 1024)
        return value
    }
    fun location(address:String):String {
        require(path=="/" && address.startsWith("/")) { "절대 경로를 입력하세요." }
        val value=address.trimEnd('/').removePrefix("/")
        val relative=if(value=="sdcard" || value.startsWith("sdcard/"))
            "storage/emulated/$user"+value.removePrefix("sdcard") else value
        absolute(relative)
        require(browseReason(relative)==null) { "다른 사용자 경로입니다." }
        return relative
    }
    fun browseReason(relative:String):String? {
        val full = absolute(relative)
        val owner = Regex("^/storage/emulated/([0-9]+)(/|$)").find(full)?.groupValues?.get(1)
        if (owner!=null && owner!=user.toString()) return "다른 Android 사용자"
        return null
    }
    fun exportReason(relative:String):String? {
        browseReason(relative)?.let { return it }
        val full=absolute(relative).lowercase()
        val first=full.removePrefix("/").substringBefore('/')
        if(first in setOf("proc","sys","dev","acct","config","debug_ramdisk","linkerconfig","mnt","metadata","cache","data_mirror","apex","storage-self")) return "가상 파일·마운트 또는 중복 경로"
        if(first=="data" || first=="persist" || first=="efs" || first=="keydata" || first=="keystore" ||
            full.contains("/android/data/") || full.endsWith("/android/data") ||
            full.contains("/android/obb/") || full.endsWith("/android/obb")) return "앱 전용 또는 기기 보안 영역"
        if(full!="/" && relative.split('/').filter{it.isNotEmpty()}.any{ !SafTreePolicy.safeName(archiveName(it)) })
            return "숨김·비공개 또는 지원하지 않는 이름"
        return null
    }
    companion object {
        fun segment(name:String) = name.isNotBlank() && name!="." && name!=".." &&
            name.none { it=='/' || it=='\\' || it.isISOControl() || Character.getType(it)==Character.FORMAT.toInt() }
    }
}
internal data class AdbNode(val name: String, val mode: Int, val size: Long, val modified: Long) {
    val directory get() = (mode and 0xf000) == 0x4000
    val regular get() = (mode and 0xf000) == 0x8000
    val mime: String get() = when (name.substringAfterLast('.').lowercase()) {
        "txt","csv","md","srt" -> "text/plain"
        "heic","heif","webp","dng","jpg","jpeg","png","tiff","bmp","gif" -> "image/" + name.substringAfterLast('.').lowercase().replace("jpg","jpeg")
        "3gp","m4v","mkv","avi","webm","mp4","mov" -> "video/" + name.substringAfterLast('.').lowercase()
        "mp3","m4a","aac","ogg","opus","flac","wav","amr" -> "audio/" + name.substringAfterLast('.').lowercase()
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        else -> URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
    }
    val exclusion: String? get() = when {
        !regular && !directory -> "링크 또는 특수 항목"
        !SafTreePolicy.safeName(name) && !(directory && name.equals("Android",true)) -> "비공개·숨김 또는 지원하지 않는 이름"
        regular && !SafTreePolicy.safeFile(name,mime) -> "지원하지 않는 형식"
        else -> null
    }
}

/** Legacy LIST sizes are unsigned 32-bit estimates. Export obtains exact 64-bit stamps. */
internal object AdbListProtocol {
    fun list(input: InputStream, output: OutputStream, directory: String): List<AdbNode> {
        val bytes = directory.toByteArray()
        require(bytes.size in 1..1024)
        val data = DataInputStream(input)
        output.write("LIST".toByteArray() + ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(bytes.size).array() + bytes)
        output.flush()
        val result = ArrayList<AdbNode>()
        val tag = ByteArray(4)
        // AdbInputStream.read() returns a signed byte on some libadb versions.
        // Bulk readFully also handles a DENT header split across remote writes.
        val header=ByteArray(16)
        val fields=ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        var budget = 8_000_000
        while (true) {
            data.readFully(tag)
            when (String(tag, StandardCharsets.US_ASCII)) {
                "DONE" -> { data.readFully(ByteArray(16)); return result }
                "DENT" -> {
                    data.readFully(header)
                    val mode = fields.getInt(0)
                    val size = fields.getInt(4).toLong() and 0xffffffffL
                    val time = fields.getInt(8).toLong() and 0xffffffffL
                    val length = fields.getInt(12)
                    require(length in 1..1024 && result.size < 100_000 && length <= budget) { "목록 형식 또는 용량 한도 초과" }
                    budget -= length
                    val raw = ByteArray(length)
                    data.readFully(raw)
                    val name = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString()
                    require('/' !in name && '\u0000' !in name)
                    if (name != "." && name != "..") result.add(AdbNode(name,mode,size,time))
                }
                "FAIL" -> throw IOException("폴더 접근이 거부되었습니다.")
                else -> throw IOException("잘못된 ADB 목록 응답입니다.")
            }
        }
    }
}

/** Longest ancestor wins, so a checked directory can contain unchecked subtrees. */
internal object AdbSelection {
    fun child(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"
    fun below(path: String, parent: String) = parent.isEmpty() || path == parent || path.startsWith("$parent/")
    fun selected(path: String, rules: Map<String,Boolean>): Boolean {
        var p = path
        while (true) {
            rules[p]?.let { return it }
            if (p.isEmpty()) return false
            p = p.substringBeforeLast('/',"")
        }
    }
    fun change(rules: Map<String,Boolean>, path: String, checked: Boolean): Map<String,Boolean> {
        val remaining = rules.filterKeys { !below(it, path) }
        return if (selected(path,remaining) == checked) remaining else remaining + (path to checked)
    }
}
internal data class FileStamp(val length: Long, val modified: Long, val inode: String)
internal interface AdbReadAccess {
    fun list(relative: String): List<AdbNode>
    fun stamp(relative: String): FileStamp
    fun open(relative: String, expected: FileStamp): InputStream
    fun check()
}
internal class SourceDenied : IOException("접근 거부 또는 원본 변경")
internal class SourceChanged : IOException("ADB 기기, 사용자 또는 연결이 바뀌었습니다. 다시 연결하고 선택하세요.")

// Android is a reserved directory for SAF restore. Never recreate it as a live app path.
internal fun archiveName(name:String) = if(name.equals("Android",true)) "$name (ADB)" else name

internal fun scanAdbTree(volume: SharedVolume, rules: Map<String,Boolean>, access: AdbReadAccess,
                         onDirectory:(String)->Unit = {}, progress: (Int,Long)->Unit = {_,_->}): SafTreeScan {
    require(rules.values.any { it })
    val files = mutableListOf<SafTreeFile>()
    val dirs = mutableListOf(SafTreeDirectory("files/tree",false))
    val skips = mutableListOf<SafTreeSkip>()
    val paths = hashSetOf<String>()
    val queue = ArrayDeque<String>().apply { add("") }
    var foundSelection=false
    var interrupted:AdbQueryInterrupted?=null
    val unseen = rules.filterValues { it }.keys.toMutableSet()
    val prefix = "files/tree/" + volume.label
    val includes = mutableSetOf<String>()
    val mountOnly=unseen.all { it.matches(Regex("""storage/(?:emulated/[0-9]+|[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4})(/.*)?""")) }
    for (key in unseen) {
        var p = key
        while (p.isNotEmpty()) { p = p.substringBeforeLast('/',""); includes += p }
    }
    var total = 0L
    var visited = 0
    var budget = 7_500_000L
    fun skip(path: String, why: String) { skips += SafTreeSkip(path,why) }
    while (queue.isNotEmpty()) {
        access.check()
        val parent = queue.removeFirst()
        val dir = AdbSelection.child(prefix, parent.split('/').joinToString("/") { archiveName(it) }).trimEnd('/')
        val reason=volume.exportReason(parent)
        if(reason!=null) {skip(dir,reason);continue}
        onDirectory(parent)
        val rows = try {
            // Do not require read permission on traversal-only parents of a known storage root.
            if (!AdbSelection.selected(parent,rules) && parent in setOf("","storage","storage/emulated") &&
                mountOnly) {
                rules.filterValues { it }.keys.filter { AdbSelection.below(it,parent) && it!=parent }
                    .map { it.removePrefix(if(parent.isEmpty()) "" else "$parent/").substringBefore('/') }.distinct()
                    .map { AdbNode(it,0x4000,0,0) }
            } else access.list(parent)
        } catch (e: AdbQueryInterrupted) {
            // Keep siblings readable but never publish partial rows for this folder.
            access.check()
            if (parent.isEmpty()) throw e
            interrupted=e
            unseen.remove(parent)
            skip(dir,"ADB 응답 중단 · 다시 분석 필요")
            continue
        } catch (e: SourceDenied) {
            if (parent.isEmpty()) throw e
            skip(dir,"폴더 읽기 거부")
            // Some builds allow searching an intermediate folder but block its enumeration.
            if(volume.path=="/" && parent=="storage/emulated") listOf(AdbNode(volume.user.toString(),0x4000,0,0))
            else continue
        }
        if(unseen.remove(parent))foundSelection=true
        dirs += SafTreeDirectory(dir,rows.isEmpty())
        for (row in rows) {
            access.check()
            val relative = AdbSelection.child(parent,row.name)
            if (!AdbSelection.selected(relative,rules) && relative !in includes) {
                if (rules[relative]==false) skip("$dir/${archiveName(row.name)}","직접 제외")
                continue
            }
            require(++visited < SafTreeWalker.MAX_ENTRIES - 12) { "항목이 너무 많습니다. 폴더별로 나누어 선택하세요." }
            val path = "$dir/${archiveName(row.name)}"
            budget -= path.length
            require(budget >= 0) { "목록이 너무 큽니다. 폴더별로 나누어 선택하세요." }
            val rejection = row.exclusion ?: runCatching { volume.exportReason(relative) }.getOrElse { "지원하지 않는 경로" }
            if (rejection != null) { skip(dir,rejection); continue }
            if (!SafTreePolicy.validPath(path) || runCatching { volume.absolute(relative) }.isFailure) { skip(dir,"경로 길이 초과"); continue }
            if (!paths.add(SafTreePolicy.collisionKey(path))) { skip(dir,"이름 충돌"); continue }
            if (row.directory) { queue.addLast(relative); continue }
            if (!AdbSelection.selected(relative,rules)) continue
            val stamp = try {
                access.stamp(relative)
            } catch (e: AdbQueryInterrupted) {
                access.check()
                interrupted=e
                unseen.remove(relative)
                skip(path,"ADB 응답 중단 · 다시 분석 필요")
                continue
            } catch (e: SourceDenied) { skip(path,"파일 읽기 거부 또는 변경"); continue }
            unseen.remove(relative)
            total = Math.addExact(total,stamp.length)
            files += SafTreeFile(path,stamp.length,row.mime,stamp.modified) { access.open(relative,stamp) }
            if (files.size % 20 == 0 || files.size == 1) progress(files.size,total)
        }
    }
    unseen.forEach { skip(prefix,"선택 항목이 없어졌거나 접근 불가") }
    access.check()
    progress(files.size,total)
    if(files.isEmpty() && interrupted!=null) throw interrupted
    require(files.isNotEmpty() || (foundSelection && dirs.any { it.observedEmpty==true })) { "읽을 수 있는 항목이 없습니다. 선택과 접근 권한을 확인하세요." }
    return SafTreeScan(files,dirs,skips, "ADB")
}
