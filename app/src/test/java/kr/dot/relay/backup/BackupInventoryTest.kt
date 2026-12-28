package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Test

class BackupInventoryTest {
    @Test fun archiveNamesAreIndependentOfNativePath() {
        assertEquals("apps/com.example.app/base.apk", ApkExportPolicy.archivePath("com.example.app", 0))
        assertEquals("apps/com.example.app/split-2.apk", ApkExportPolicy.archivePath("com.example.app", 2))
        assertEquals("apps/android/base.apk", ApkExportPolicy.archivePath("android", 0))
        assertNotEquals(ApkExportPolicy.archivePath("com.example.app", 1),
            ApkExportPolicy.archivePath("com.example.app", 2))
    }

    @Test fun unsafePackageNamesReject() {
        listOf("../secret", "com.example/evil", "com..evil", "com.example\\evil", ".android", "a".repeat(256)).forEach {
            assertFalse(ApkExportPolicy.validPackage(it))
            assertThrows(IllegalArgumentException::class.java) { ApkExportPolicy.archivePath(it, 0) }
        }
        assertThrows(IllegalArgumentException::class.java) { ApkExportPolicy.archivePath("android", -1) }
    }

    @Test fun onlyKnownPublicApkRootsAllowed() {
        assertTrue(ApkExportPolicy.allowedCanonicalPath("/data/app/abc/base.apk"))
        assertTrue(ApkExportPolicy.allowedCanonicalPath("/system/priv-app/Foo/Foo.apk"))
        assertTrue(ApkExportPolicy.allowedCanonicalPath("/product/app/Foo/Foo.apk"))
        listOf("/data/user/0/com.example/private.apk", "/data/app-malicious/base.apk",
            "/data/app/../user/0/private.apk", "/data/app/abc/credentials.txt",
            "/storage/emulated/0/Downloads/test.apk").forEach {
            assertFalse(ApkExportPolicy.allowedCanonicalPath(it))
        }
    }

    @Test fun digestUsesPublicCertificateBytes() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ApkExportPolicy.signerDigest("abc".toByteArray()))
    }
}
