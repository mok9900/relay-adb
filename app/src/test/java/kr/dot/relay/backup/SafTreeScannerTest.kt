package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class SafTreeScannerTest {
    private fun dir(id: String, name: String) = TreeNode(id, name, "vnd.android.document/directory", null, 20)
    private fun file(id: String, name: String = "photo.jpg", length: Long? = 3) =
        TreeNode(id, name, "image/jpeg", length, 21)
    private class FakeAccess(val rows: Map<String,List<TreeNode>>, val denied: Set<String> = emptySet(),
                             val invalid: Set<Pair<String,String>> = emptySet()): SafTreeAccess {
        val queried = mutableListOf<String>()
        var opens = 0
        override fun children(parentId: String): List<TreeNode> {
            queried += parentId
            if (parentId in denied) throw IOException("denied")
            return rows[parentId].orEmpty()
        }
        override fun isChild(parentId: String, childId: String) = (parentId to childId) !in invalid &&
            rows[parentId].orEmpty().any { it.id == childId }
        override fun open(parentId: String, node: TreeNode) =
            ByteArrayInputStream(byteArrayOf(1,2,3)).also { opens++ }
    }

    @Test fun safePathsAndEmptyDirectories() {
        val access = FakeAccess(mapOf("r" to listOf(dir("d","Camera"), dir("e","Empty")),
            "d" to listOf(file("f","사진.jpg"))))
        val result = SafTreeWalker.scan(dir("r","Pictures"), "files/tree", access)
        assertTrue(result.completeForIncremental)
        assertEquals(0, access.opens)
        assertEquals("files/tree/Camera/사진.jpg", result.files.single().path)
        assertEquals(21L, result.files.single().modifiedMillis)
        assertEquals(true,result.directories.single { it.path.endsWith("/Empty") }.observedEmpty)
        assertEquals(listOf("r","d","e"), access.queried)
        result.files.single().open().use { assertArrayEquals(byteArrayOf(1,2,3), it.readBytes()) }
        assertEquals(1, access.opens)
    }

    @Test fun protectedTreeAndAmbiguousNamesExcluded() {
        val access = FakeAccess(mapOf("r" to listOf(
            dir("p","Android"), dir("q","private"), dir("h",".hidden"), dir("auth","credentials"),
            file("bad","../escape.jpg"), file("bad2","Ａｕｔｈ.jpg"), file("good","photo.jpg"),
            file("archive","archive.zip"), file("unknown",length = null))))
        val result = SafTreeWalker.scan(dir("r","Pictures"), "files/tree", access)
        assertFalse(result.completeForIncremental)
        assertEquals(listOf("r"),access.queried)
        assertEquals(1,result.files.size)
        assertEquals(8,result.skips.size)
        assertThrows(IllegalArgumentException::class.java) {
            SafTreeWalker.scan(dir("r","Android"), "files/tree", access)
        }
        listOf("files/../bad","apps/tree","files/CON","files/hidden/..").forEach {
            assertThrows(IllegalArgumentException::class.java) { SafTreePolicy.requirePrefix(it) }
        }
    }

    @Test fun duplicateIdsPathsCyclesAndUnconfirmedChildrenMarkIncomplete() {
        val access = FakeAccess(
            mapOf("r" to listOf(dir("d","Camera"),file("a","Photo.jpg"),file("b","photo.jpg"),file("c","valid.jpg"),
                file("a","alias.jpg")),
                "d" to listOf(dir("r","Cycle"))),
            invalid = setOf("r" to "c"))
        val result = SafTreeWalker.scan(dir("r","Pictures"), "files/tree", access)
        assertFalse(result.completeForIncremental)
        assertEquals(listOf("r","d"),access.queried)
        assertEquals(1,result.files.size)
        assertEquals(4,result.skips.size)
    }

    @Test fun deniedDirectoryIsNotMisrepresentedAsEmpty() {
        val access = FakeAccess(mapOf("r" to listOf(dir("d","Camera"))), denied = setOf("d"))
        val result = SafTreeWalker.scan(dir("r","Pictures"), "files/tree", access)
        assertFalse(result.completeForIncremental)
        assertNull(result.directories.single { it.path.endsWith("/Camera") }.observedEmpty)
    }

    @Test fun explicitCancellationDoesNotProduceSuccessfulIndex() {
        val access = FakeAccess(emptyMap())
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            SafTreeWalker.scan(dir("r","Pictures"), "files/tree", access) { true }
        }
        assertTrue(access.queried.isEmpty())
    }
}
