package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Test

class SafRestoreManifestTest {
    private val root = TreeRestoreDirectory("files/tree", false)
    private val child = TreeRestoreDirectory("files/tree/Camera",false)
    private val empty = TreeRestoreDirectory("files/tree/Empty",true)
    private val file = TreeRestoreFile("files/tree/Camera/photo.jpg",3,"image/jpeg")
    private fun entry(path: String, size: Long = 3) = PortableBackup.Entry(path,size,"a".repeat(64))
    @Test fun exactVerifiedTreeAndEmptyDirectoryAccepted(){
        TreeRestoreManifest.validate(listOf(file),listOf(root,child,empty),
            listOf(entry(file.path),entry("manifest.json"),entry("files/0-other.pdf")))
    }
    @Test fun rejectMissingParentOrDirectoryFileCollision(){
        assertThrows(IllegalArgumentException::class.java){
            TreeRestoreManifest.validate(listOf(file),listOf(root),listOf(entry(file.path)))
        }
        assertThrows(IllegalArgumentException::class.java){
            TreeRestoreManifest.validate(listOf(file),listOf(root,child,TreeRestoreDirectory(file.path,false)),listOf(entry(file.path)))
        }
        assertThrows(IllegalArgumentException::class.java){
            TreeRestoreManifest.validate(listOf(file),listOf(root,child,TreeRestoreDirectory("files/tree/camera",false)),listOf(entry(file.path)))
        }
    }
    @Test fun rejectUnexpectedRecordsAndLengthMismatch(){
        assertThrows(IllegalArgumentException::class.java){
            TreeRestoreManifest.validate(listOf(file),listOf(root,child),listOf(entry(file.path,4)))
        }
        assertThrows(IllegalArgumentException::class.java){
            TreeRestoreManifest.validate(listOf(file),listOf(root,child),listOf(entry(file.path),entry("files/tree/surprise.jpg")))
        }
    }
    @Test fun rejectUnsafeFilenameAndMime(){
        listOf(file.copy(path="files/tree/Camera/password.txt",mime="text/plain"),
            file.copy(path="files/tree/Camera/../a.jpg"),
            file.copy(mime="application/octet-stream")).forEach { wrong ->
            assertThrows(IllegalArgumentException::class.java){
                TreeRestoreManifest.validate(listOf(wrong),listOf(root,child),listOf(entry(wrong.path)))
            }
        }
    }
    @Test fun rejectObservedEmptyWithChildren(){
        assertThrows(IllegalArgumentException::class.java){
            TreeRestoreManifest.validate(listOf(file),listOf(root,child.copy(empty=true)),listOf(entry(file.path)))
        }
    }
}
