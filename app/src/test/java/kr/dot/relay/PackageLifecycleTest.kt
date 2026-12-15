package kr.dot.relay

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PackageLifecycleTest {
    @Test fun encodesExactScopedOperations() {
        assertEquals("pm uninstall --user 12 com.example.app", PackageLifecycle.command(12, "com.example.app", PackageAction.REMOVE))
        assertEquals("pm uninstall -k --user 12 com.example.app", PackageLifecycle.command(12, "com.example.app", PackageAction.REMOVE, true))
        assertEquals("cmd package install-existing --user 12 com.example.app", PackageLifecycle.command(12, "com.example.app", PackageAction.RESTORE))
    }
    @Test fun rejectsInvalidTargets() {
        for (name in listOf("", "a;id", "a b", "a\n", "a\$x", "-all")) {
            assertThrows(IllegalArgumentException::class.java) { PackageLifecycle.command(0, name, PackageAction.REMOVE) }
        }
        assertThrows(IllegalArgumentException::class.java) { PackageLifecycle.command(-1, "a", PackageAction.REMOVE) }
    }
    @Test fun parsesOnlyReportedUserIds() {
        assertEquals(setOf(0, 10), PackageLifecycle.users("Users:\n  UserInfo{0:Owner:c13} running\n  UserInfo{10:Work:30}\nother 11"))
    }
    @Test fun distinguishesRemovedFromDisabled() {
        val s = PackageLifecycle.snapshot(12) {
            val out = when (it) {
                "pm list packages --user 12" -> "package:com.example.app"
                "pm list packages -s -u --user 12" -> "package:com.system.app"
                "pm list packages -d --user 12" -> "package:com.example.app"
                else -> error(it)
            }
            ShellResult(out, "", 0, false)
        }
        assertTrue(PackageLifecycle.isEligible(s, "com.system.app", PackageAction.RESTORE, false))
        assertFalse(PackageLifecycle.isEligible(s, "com.example.app", PackageAction.RESTORE, true))
        assertFalse(s.verification("com.example.app", PackageAction.REMOVE, false))
        assertTrue(s.verification("com.system.app", PackageAction.REMOVE, false))
    }
    @Test fun rejectsUnreliablePackageQueries() {
        assertThrows(IOException::class.java) {
            PackageLifecycle.snapshot(12) { ShellResult("Error: no access", "", 0, false) }
        }
        assertThrows(IOException::class.java) {
            PackageLifecycle.snapshot(12) { ShellResult("package:com.example.app", "", 0, true) }
        }
        assertThrows(IllegalStateException::class.java) {
            PackageLifecycle.snapshot(12) { ShellResult("", "", 0, false) }
        }
    }
    @Test fun verifiesCommandResponseSeparately() {
        val ok = ShellResult("Success\n", "", 0, false)
        assertTrue(PackageLifecycle.acknowledged(ok, PackageAction.REMOVE,"example",12))
        assertFalse(PackageLifecycle.acknowledged(ok.copy(stdout="Failure [DELETE_FAILED_OWNER_BLOCKED]"), PackageAction.REMOVE,"example",12))
        assertFalse(PackageLifecycle.acknowledged(ok.copy(exit=1), PackageAction.REMOVE,"example",12))
        val restored = ok.copy(stdout="Package example installed for user: 12")
        assertTrue(PackageLifecycle.acknowledged(restored, PackageAction.RESTORE,"example",12))
        assertFalse(PackageLifecycle.acknowledged(restored, PackageAction.RESTORE,"example",13))
    }
}

