package kr.dot.relay.backup

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.text.Normalizer
import java.util.Locale

/** A selected document tree is a scope, not proof that its contents contain no secrets. */
internal object SafTreePolicy {
    private val sensitive = Regex("credential|password|passphrase|passwd|keystore|keychain|private.?key|token|cookie|session|secret|auth|recovery|login|backup|암호|비밀번호|인증|토큰|쿠키|보안키|복구키", RegexOption.IGNORE_CASE)
    private val privateNames = setOf("android", "data", "obb", "private", "secure", "secrets", "credentials")
    private val invalid = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    private val reserved = Regex("^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?$", RegexOption.IGNORE_CASE)
    private val fileExts = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "tiff", "dng",
        "mp4", "m4v", "mov", "webm", "mkv", "avi", "3gp",
        "mp3", "wav", "m4a", "aac", "ogg", "opus", "flac", "amr",
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "txt", "csv", "md", "srt"
    )
    fun collisionKey(path: String): String = Normalizer.normalize(path, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    fun safeName(name: String): Boolean {
        val n = Normalizer.normalize(name, Normalizer.Form.NFKC)
        return n.length in 1..255 && n == n.trim() && !n.startsWith(".") && !n.endsWith(".") &&
            n.none { it in invalid || Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() } &&
            name.none { it in invalid || Character.isISOControl(it) } && n.lowercase(Locale.ROOT) !in privateNames &&
            !sensitive.containsMatchIn(n) && !reserved.matches(n)
    }
    fun safeFile(name: String, mime: String): Boolean {
        if (!safeName(name) || name.substringAfterLast('.', "").lowercase(Locale.ROOT) !in fileExts) return false
        return mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/") ||
            mime in setOf("application/pdf", "application/msword", "application/vnd.ms-excel",
                "application/vnd.ms-powerpoint", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                "application/vnd.oasis.opendocument.text", "application/vnd.oasis.opendocument.spreadsheet",
                "application/vnd.oasis.opendocument.presentation", "text/plain", "text/csv", "text/markdown")
    }
    fun requirePrefix(path: String) {
        val parts = path.split('/')
        require(parts.size in 1..4 && parts.first() == "files" && parts.all(::safeName))
    }
    fun validPath(path: String) = path.length in 1..1024 && path.split('/').size <= 32
}

internal data class TreeNode(
    val id: String, val name: String, val mime: String, val length: Long?,
    val modified: Long?, val unsupported: Boolean = false
) {
    val directory get() = mime == "vnd.android.document/directory"
}

internal interface SafTreeAccess {
    fun children(parentId: String): List<TreeNode>
    fun isChild(parentId: String, childId: String): Boolean
    fun open(parentId: String, node: TreeNode): InputStream
}

data class SafTreeFile(
    val path: String, val length: Long, val mimeType: String, val modifiedMillis: Long?,
    private val opener: () -> InputStream
) { fun open() = opener() }

data class SafTreeDirectory(val path: String, val observedEmpty: Boolean?)
data class SafTreeSkip(val parentPath: String, val reason: String)

data class SafTreeScan(
    val files: List<SafTreeFile>, val directories: List<SafTreeDirectory>, val skips: List<SafTreeSkip>, val backend: String = "SAF"
) {
    /** False even for deliberate exclusions: never infer deletion tombstones from partial traversal. */
    val completeForIncremental get() = skips.isEmpty()
    fun sources() = files.map { file -> PortableBackup.Source(file.path, file.length, file::open) }
    /** Only encrypted package metadata; no document IDs/URI grant data in the manifest. */
    fun manifestJson() = JSONObject().put("schema", 1).put("scope", if(backend=="ADB") "user-selected-adb-tree" else "user-selected-saf-tree")
        .put("completeForIncremental", completeForIncremental)
        .put("files", JSONArray(files.map {
            JSONObject().put("path", it.path).put("size", it.length).put("mime", it.mimeType)
                .put("modifiedMillis", it.modifiedMillis ?: JSONObject.NULL).put("backend", backend)
        })).put("directories", JSONArray(directories.map {
            JSONObject().put("path", it.path).put("observedEmpty", it.observedEmpty ?: JSONObject.NULL)
        })).put("skips", JSONArray(skips.map {
            JSONObject().put("parentPath", it.parentPath).put("reason", it.reason)
        }))
}

internal object SafTreeWalker {
    // Defined by the existing portable-package format, not a limit on project work.
    const val MAX_ENTRIES = 100_000
    private const val MAX_PATH_CHARS = 8_000_000L

    fun scan(root: TreeNode, prefix: String, access: SafTreeAccess, cancelled: () -> Boolean = { false }): SafTreeScan {
        SafTreePolicy.requirePrefix(prefix)
        require(root.directory && SafTreePolicy.safeName(root.name) && !root.unsupported) { "Directory scope not allowed" }
        val files = mutableListOf<SafTreeFile>(); val dirs = mutableListOf<SafTreeDirectory>(); val skips = mutableListOf<SafTreeSkip>()
        val seenIds = hashSetOf(root.id)
        val paths = hashSetOf(SafTreePolicy.collisionKey(prefix))
        val queue = ArrayDeque<Pair<TreeNode,String>>().apply { add(root to prefix) }
        var inspected = 0
        var pathChars = prefix.length.toLong()
        fun skip(parent: String, reason: String) { skips.add(SafTreeSkip(parent, reason)) }
        while (queue.isNotEmpty()) {
            if (cancelled()) throw java.util.concurrent.CancellationException("Tree scan cancelled")
            val (parent, parentPath) = queue.removeFirst()
            val rows = try { access.children(parent.id) } catch (e: java.util.concurrent.CancellationException) { throw e }
                catch (_: Exception) {
                    skip(parentPath, "Directory query incomplete or denied")
                    dirs.add(SafTreeDirectory(parentPath, null))
                    continue
                }
            dirs.add(SafTreeDirectory(parentPath, rows.isEmpty()))
            for (row in rows) {
                if (cancelled()) throw java.util.concurrent.CancellationException("Tree scan cancelled")
                if (++inspected > MAX_ENTRIES) {
                    skip(parentPath, "Package entry limit reached; scan incomplete")
                    return SafTreeScan(files, dirs, skips)
                }
                if (!SafTreePolicy.safeName(row.name) || row.unsupported ||
                    (!row.directory && !SafTreePolicy.safeFile(row.name,row.mime))) {
                    skip(parentPath, "Hidden, protected, unsupported or credential-looking item excluded"); continue
                }
                val path = "$parentPath/${row.name}"
                if (!SafTreePolicy.validPath(path) || path.length > MAX_PATH_CHARS - pathChars) {
                    skip(parentPath, "Portable path limit exceeded"); continue
                }
                val confirmed = if(row.id.isBlank()) false else try { access.isChild(parent.id,row.id) }
                catch(e:java.util.concurrent.CancellationException){ throw e } catch(_:Exception){ false }
                if (cancelled()) throw java.util.concurrent.CancellationException("Tree scan cancelled")
                if (!confirmed) {
                    skip(parentPath, "Provider did not confirm child of selected tree"); continue
                }
                if (!seenIds.add(row.id)) { skip(parentPath, "Repeated document ID or cycle"); continue }
                if (!paths.add(SafTreePolicy.collisionKey(path))) { skip(parentPath, "Duplicate or ambiguous portable path"); continue }
                pathChars += path.length
                if (row.directory) { queue.add(row to path); continue }
                val len = row.length
                if (len == null || len < 0) { skip(parentPath, "Unknown file size"); continue }
                files += SafTreeFile(path, len, row.mime, row.modified?.takeIf { it >= 0 }) {
                    if (cancelled()) throw java.util.concurrent.CancellationException("File export cancelled")
                    access.open(parent.id, row)
                }
            }
        }
        return SafTreeScan(files, dirs, skips)
    }
}

/** Native adapter, invoked only after an explicit OpenDocumentTree result and user consent. */
class SafTreeScanner(private val context: Context) {
    fun scan(treeUri: Uri, archivePrefix: String = "files/tree", cancelled: () -> Boolean = { false }): SafTreeScan {
        if(cancelled()) throw java.util.concurrent.CancellationException("Tree scan cancelled")
        require(treeUri.scheme == "content" && DocumentsContract.isTreeUri(treeUri) &&
            treeUri.pathSegments.size == 2 && treeUri.pathSegments.first() == "tree") { "Expected selected tree URI" }
        require(context.checkUriPermission(treeUri, Process.myPid(), Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED) { "Tree grant unavailable" }
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        // ExternalStorageProvider's volume:path IDs are documented operational paths. Other
        // providers' IDs are opaque: never decode them as filesystem paths or attempt raw I/O.
        if (treeUri.authority == "com.android.externalstorage.documents") {
            val relative = rootId.substringAfter(':', "")
            require(relative.isNotBlank() && relative.split('/').all(SafTreePolicy::safeName)) {
                "External storage root or protected tree excluded"
            }
        }
        val access = NativeAccess(context, treeUri, rootId)
        return SafTreeWalker.scan(access.metadata(rootId), archivePrefix, access, cancelled)
    }

    private class NativeAccess(context: Context, private val tree: Uri, private val root: String): SafTreeAccess {
        private val resolver = context.contentResolver
        private val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
        private fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

        private fun query(target: Uri): List<TreeNode> {
            val cursor = resolver.query(target, projection, null, null, null) ?: throw IOException("Document query unavailable")
            return cursor.use { c ->
                if (c.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false))
                    throw IOException("Provider is still loading")
                val id = c.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                val name = c.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                val mime = c.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                val size = c.getColumnIndex(Document.COLUMN_SIZE)
                val modified = c.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
                val flags = c.getColumnIndex(Document.COLUMN_FLAGS)
                fun optionalLong(i: Int) = if (i < 0 || c.isNull(i)) null else c.getLong(i)
                val result = mutableListOf<TreeNode>()
                while (c.moveToNext()) {
                    if (result.size >= SafTreeWalker.MAX_ENTRIES) throw IOException("Directory too large for package index")
                    val f = optionalLong(flags) ?: 0
                    result.add(TreeNode(c.getString(id).orEmpty(), c.getString(name).orEmpty(), c.getString(mime).orEmpty(),
                        optionalLong(size), optionalLong(modified),
                        (f and (Document.FLAG_VIRTUAL_DOCUMENT or Document.FLAG_PARTIAL).toLong()) != 0L))
                }
                result
            }
        }
        fun metadata(id: String): TreeNode = query(uri(id)).single().also {
            require(it.id == id) { "Provider returned another document" }
        }
        override fun isChild(parentId: String, childId: String): Boolean =
            parentId != childId && childId != root &&
                DocumentsContract.isChildDocument(resolver, uri(root), uri(childId)) &&
                DocumentsContract.isChildDocument(resolver, uri(parentId), uri(childId))
        override fun children(parentId: String): List<TreeNode> {
            require(parentId == root || DocumentsContract.isChildDocument(resolver, uri(root), uri(parentId)))
            return query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId))
        }
        override fun open(parentId: String, node: TreeNode): InputStream {
            require(isChild(parentId, node.id))
            val current = metadata(node.id)
            require(current == node && !current.directory && !current.unsupported) { "Document changed since scan" }
            return resolver.openInputStream(uri(node.id)) ?: throw IOException("Document stream unavailable")
        }
    }
}
