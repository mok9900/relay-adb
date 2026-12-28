package kr.dot.relay.backup

import android.app.Activity
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

/** Debug-only synthetic provider. It never exposes app/user files or arbitrary paths. */
class ScheduledFixtureProvider: DocumentsProvider() {
    companion object {
        const val TITLE="Relay isolated QA"
        const val SOURCE="source"
        const val DESTINATION="destination"
        const val ROOT="root"
        const val FIXTURE="relay-fixture.txt"
        val bytes="Relay scheduled synthetic fixture\n".toByteArray(Charsets.UTF_8)
        private val roots=arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID,DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_TITLE,DocumentsContract.Root.COLUMN_FLAGS,DocumentsContract.Root.COLUMN_MIME_TYPES)
        private val columns=arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_SIZE,DocumentsContract.Document.COLUMN_LAST_MODIFIED)
    }
    private val target get()=File(requireNotNull(context).cacheDir,"scheduled-qa-fixture-output")
    override fun onCreate():Boolean = true
    private fun file(id:String):File {
        if(!id.startsWith("destination/")) throw FileNotFoundException("Only QA destination")
        val name=id.removePrefix("destination/")
        if(!name.matches(Regex("Relay-Scheduled-[A-Za-z0-9._-]+\\.(pending|relaybackup)"))) throw FileNotFoundException("Invalid QA name")
        val base=target.canonicalFile
        if(!base.isDirectory && !base.mkdirs()) throw FileNotFoundException("QA folder unavailable")
        val result=File(base,name).canonicalFile
        if(result.parentFile!=base) throw FileNotFoundException("Path outside QA folder")
        return result
    }
    private fun row(cursor:MatrixCursor,id:String) {
        val dir=id in setOf(ROOT,SOURCE,DESTINATION)
        val f=if(!dir && id!="source/$FIXTURE") file(id) else null
        if(f!=null && !f.isFile)throw FileNotFoundException("Unknown QA file")
        val name=when(id){ROOT->TITLE;SOURCE->"QA Source";DESTINATION->"QA Destination";"source/$FIXTURE"->FIXTURE;else->requireNotNull(f).name}
        val flags=when {
            id==DESTINATION->DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
            f!=null->DocumentsContract.Document.FLAG_SUPPORTS_WRITE or DocumentsContract.Document.FLAG_SUPPORTS_RENAME or DocumentsContract.Document.FLAG_SUPPORTS_DELETE
            else->0
        }
        cursor.addRow(cursor.columnNames.map { column -> when(column) {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID->id
            DocumentsContract.Document.COLUMN_DISPLAY_NAME->name
            DocumentsContract.Document.COLUMN_MIME_TYPE->if(dir) DocumentsContract.Document.MIME_TYPE_DIR else if(f==null)"text/plain" else "application/octet-stream"
            DocumentsContract.Document.COLUMN_FLAGS->flags
            DocumentsContract.Document.COLUMN_SIZE->if(dir)null else f?.length()?:bytes.size.toLong()
            DocumentsContract.Document.COLUMN_LAST_MODIFIED->f?.lastModified()?:10000L
            else->null
        } }.toTypedArray())
    }
    override fun queryRoots(projection:Array<out String>?):Cursor {
        val c=MatrixCursor(projection?.map { it }?.toTypedArray()?:roots)
        c.addRow(c.columnNames.map { column -> when(column){
            DocumentsContract.Root.COLUMN_ROOT_ID->ROOT
            DocumentsContract.Root.COLUMN_DOCUMENT_ID->ROOT
            DocumentsContract.Root.COLUMN_TITLE->TITLE
            DocumentsContract.Root.COLUMN_FLAGS->DocumentsContract.Root.FLAG_LOCAL_ONLY or DocumentsContract.Root.FLAG_SUPPORTS_CREATE or DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD
            DocumentsContract.Root.COLUMN_MIME_TYPES->"*/*"
            else->null
        }}.toTypedArray())
        return c
    }
    override fun queryDocument(documentId:String,projection:Array<out String>?):Cursor =
        MatrixCursor(projection?.map { it }?.toTypedArray()?:columns).also{row(it,documentId)}
    override fun queryChildDocuments(parentDocumentId:String,projection:Array<out String>?,sortOrder:String?):Cursor {
        val c=MatrixCursor(projection?.map { it }?.toTypedArray()?:columns)
        when(parentDocumentId){
            ROOT-> {row(c,SOURCE); row(c,DESTINATION)}
            SOURCE->row(c,"source/$FIXTURE")
            DESTINATION->target.listFiles().orEmpty().filter{it.isFile}.forEach{row(c,"destination/"+it.name)}
            else->throw FileNotFoundException("Not a QA folder")
        }
        return c
    }
    override fun isChildDocument(parentDocumentId:String,documentId:String):Boolean =
        when(parentDocumentId){ROOT->documentId in setOf(SOURCE,DESTINATION)||documentId.startsWith("source/")||documentId.startsWith("destination/")
            SOURCE->documentId=="source/$FIXTURE"
            DESTINATION->documentId.startsWith("destination/")
            else->false}
    // DocumentsUI calls this API to resolve EXTRA_INITIAL_URI into a folder stack.
    override fun findDocumentPath(parentDocumentId:String?,childDocumentId:String):DocumentsContract.Path {
        val full=when(childDocumentId){
            ROOT->listOf(ROOT)
            SOURCE->listOf(ROOT,SOURCE)
            DESTINATION->listOf(ROOT,DESTINATION)
            "source/$FIXTURE"->listOf(ROOT,SOURCE,childDocumentId)
            else->{if(!file(childDocumentId).isFile)throw FileNotFoundException("Unknown QA output")
                listOf(ROOT,DESTINATION,childDocumentId)}
        }
        if(parentDocumentId==null)return DocumentsContract.Path(ROOT,full)
        val start=full.indexOf(parentDocumentId)
        if(start<0)throw FileNotFoundException("Not a QA descendant")
        return DocumentsContract.Path(null,full.subList(start,full.size))
    }
    override fun openDocument(documentId:String,mode:String,signal:CancellationSignal?):ParcelFileDescriptor {
        if(documentId=="source/$FIXTURE") {
            if(mode!="r") throw FileNotFoundException("Synthetic fixture read-only")
            // Fixed test data in a separate private file, never traverse the real filesystem.
            val f=File(requireNotNull(context).cacheDir,"scheduled-qa-source-fixture.txt")
            if(!f.exists())f.writeBytes(bytes)
            return ParcelFileDescriptor.open(f,ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val f=file(documentId)
        if(!f.isFile)throw FileNotFoundException("Unknown QA output")
        return ParcelFileDescriptor.open(f,ParcelFileDescriptor.parseMode(mode))
    }
    override fun createDocument(parentDocumentId:String,mimeType:String,displayName:String):String {
        if(parentDocumentId!=DESTINATION)throw FileNotFoundException("Not QA destination")
        val id="destination/$displayName"
        if(!file(id).createNewFile())throw FileNotFoundException("QA output collision")
        return id
    }
    override fun renameDocument(documentId:String,displayName:String):String {
        val newId="destination/$displayName"
        val from=file(documentId);val to=file(newId)
        if(to.exists()||!from.renameTo(to))throw FileNotFoundException("QA rename failed")
        return newId
    }
    override fun deleteDocument(documentId:String) {
        if(!file(documentId).delete())throw FileNotFoundException("QA output not removed")
    }
}

/** True DocumentsUI picker result lives in the target process; no synthetic permission grants. */
class ScheduledFixturePicker:Activity() {
    data class Pick(val uri:Uri,val flags:Int)
    companion object {
        @Volatile var result:Pick?=null
        @Volatile var finished=false
        @Volatile var error:String?=null
        const val EXTERNAL_AUTHORITY="com.android.externalstorage.documents"
        fun rootId(name:String):String {
            require(name.matches(Regex("RelayScheduleFixture-[0-9a-f-]{36}")))
            java.util.UUID.fromString(name.removePrefix("RelayScheduleFixture-"))
            return "primary:Download/"+name
        }
        fun folderId(name:String,tree:Boolean)=rootId(name)+(if(tree) "/QA Destination" else "/QA Source")
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        if(savedInstanceState!=null)return
        val tree=intent.getBooleanExtra("tree",false)
        val fixtureName=requireNotNull(intent.getStringExtra("fixtureName"))
        val initial=DocumentsContract.buildDocumentUri(EXTERNAL_AUTHORITY,folderId(fixtureName,tree))
        val picker=Intent(if(tree)Intent.ACTION_OPEN_DOCUMENT_TREE else Intent.ACTION_OPEN_DOCUMENT).apply{
            if(!tree){type="text/plain";addCategory(Intent.CATEGORY_OPENABLE)}
            putExtra(DocumentsContract.EXTRA_INITIAL_URI,initial)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            if(tree)addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        }
        startActivityForResult(picker,101)
    }
    @Deprecated("Test fixture for system Activity result")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==101){
            try{
                if(resultCode==RESULT_OK && data?.data!=null){
                    val uri=requireNotNull(data.data)
                    val tree=intent.getBooleanExtra("tree",false)
                    val fixtureName=requireNotNull(intent.getStringExtra("fixtureName"))
                    require(uri.authority==EXTERNAL_AUTHORITY)
                    require(if(tree)DocumentsContract.getTreeDocumentId(uri)==folderId(fixtureName,true)
                        else DocumentsContract.getDocumentId(uri)==folderId(fixtureName,false)+"/"+ScheduledFixtureProvider.FIXTURE)
                    val requested=Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        (if(tree)Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                    require((data.flags and requested)==requested)
                    // Persist the actual picker-granted URI while this receiving Activity is alive.
                    contentResolver.takePersistableUriPermission(uri,requested)
                    result=Pick(uri,data.flags)
                }
            }catch(e:Exception){error=e.javaClass.simpleName+": "+e.message}
            finished=true
            finish()
        }
    }
}
