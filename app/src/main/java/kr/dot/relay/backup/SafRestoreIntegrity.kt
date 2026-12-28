package kr.dot.relay.backup

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException

internal data class TreeRestoreFile(val path: String, val size: Long, val mime: String)
internal data class TreeRestoreDirectory(val path: String, val empty: Boolean?)

internal object TreeRestoreManifest {
    private const val ROOT = "files/tree"
    fun validate(files: List<TreeRestoreFile>, dirs: List<TreeRestoreDirectory>, verified: List<PortableBackup.Entry>) {
        fun safe(path: String) = (path == ROOT || path.startsWith("$ROOT/")) &&
            SafTreePolicy.validPath(path) && path.split('/').all(SafTreePolicy::safeName)
        val directoryPaths = dirs.map { it.path }.toSet()
        require(ROOT in directoryPaths && directoryPaths.size == dirs.size)
        val all = dirs.map { it.path } + files.map { it.path }
        require(all.size == all.distinctBy(SafTreePolicy::collisionKey).size) { "Ambiguous tree file/directory path" }
        require(dirs.all { safe(it.path) && (it.path == ROOT || it.path.substringBeforeLast('/') in directoryPaths) })
        require(files.all { safe(it.path) && it.path.startsWith("$ROOT/") && it.size >= 0 &&
            it.path.substringBeforeLast('/') in directoryPaths && SafTreePolicy.safeFile(it.path.substringAfterLast('/'),it.mime) })
        val declared = files.associate { it.path to it.size }
        val actual = verified.filter { it.path == ROOT || it.path.startsWith("$ROOT/") }.associate { it.path to it.length }
        require(declared == actual) { "Tree manifest does not match verified file records" }
        val parents = all.filter { it != ROOT }.map { it.substringBeforeLast('/') }.toSet()
        require(dirs.none { it.empty == true && it.path in parents }) { "Observed-empty directory has children" }
    }
}

/** Only new documents under an explicitly selected writable tree; no existing destination overwrite. */
internal class SafRestoreDestination(context: Context, private val tree: Uri) {
    private val resolver = context.contentResolver
    private val rootId: String
    val root: Uri
    init {
        require(tree.scheme == "content" && DocumentsContract.isTreeUri(tree) &&
            tree.pathSegments.size == 2 && tree.pathSegments.first() == "tree")
        require(context.checkUriPermission(tree, Process.myPid(), Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            "Read and write tree grant required"
        }
        rootId = DocumentsContract.getTreeDocumentId(tree)
        root = uri(rootId)
    }
    private fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree,id)
    private fun id(doc: Uri): String {
        require(doc.scheme == "content" && doc.authority == tree.authority && DocumentsContract.isDocumentUri(
            // Caller may supply only normalized URI created by this class. URI syntax is checked separately below.
            contextForUri, doc))
        return DocumentsContract.getDocumentId(doc)
    }
    private val contextForUri = context.applicationContext
    private data class Child(val id: String, val name: String, val mime: String)
    private fun children(parentId: String): List<Child> {
        require(parentId == rootId || DocumentsContract.isChildDocument(resolver, root, uri(parentId)))
        val c = resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree,parentId),
            arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE),null,null,null)
            ?: throw IOException("Destination directory cannot be verified")
        return c.use {
            require(!it.extras.getBoolean(DocumentsContract.EXTRA_LOADING,false))
            val rows=mutableListOf<Child>()
            while(it.moveToNext()) {
                require(rows.size < SafTreeWalker.MAX_ENTRIES) { "Destination index exceeds supported verification scope" }
                rows.add(Child(it.getString(0).orEmpty(),it.getString(1).orEmpty(),it.getString(2).orEmpty()))
            }
            rows
        }
    }
    private val created = mutableMapOf<String,Pair<String,Child>>()
    fun create(parent: Uri,mime: String,name: String,rootFolder: Boolean=false): Uri {
        require((rootFolder && name.matches(Regex("Relay-Restore-[0-9a-f-]{36}"))) || SafTreePolicy.safeName(name))
        val parentId=id(parent)
        val before=children(parentId)
        require(before.none { SafTreePolicy.collisionKey(it.name)==SafTreePolicy.collisionKey(name) }) {
            "Destination already contains a matching name"
        }
        val returned = DocumentsContract.createDocument(resolver, parent, mime, name)
            ?: throw IOException("Destination creation failed")
        val newId=id(returned)
        require(newId != parentId && newId != rootId && newId !in created && before.none { it.id == newId }) {
            "Provider did not return a fresh document"
        }
        val result=uri(newId)
        require(DocumentsContract.isChildDocument(resolver,root,result) &&
            DocumentsContract.isChildDocument(resolver,parent,result))
        val actual=children(parentId).singleOrNull { it.id==newId }
        require(actual!=null && actual.name==name && actual.mime==mime) { "Provider did not preserve selected document name or type" }
        require(mime!=Document.MIME_TYPE_DIR || children(newId).isEmpty()) { "New folder is not empty" }
        created[newId]=parentId to actual
        return result
    }
    fun matchesCreated(doc: Uri):Boolean = runCatching {
        val (parentId,expected)=created[id(doc)] ?: return false
        children(parentId).singleOrNull { it.id==expected.id }==expected
    }.getOrDefault(false)
    /** Never delete an unknown or renamed document after a failed write. */
    fun deleteIncomplete(doc: Uri): Boolean = runCatching {
        val docId=id(doc)
        val (parentId, expected)=created[docId] ?: return false
        if(children(parentId).singleOrNull{it.id==docId}!=expected) return false
        DocumentsContract.deleteDocument(resolver,uri(docId))
    }.getOrDefault(false)
}
