package kr.dot.relay

import java.io.IOException

internal enum class PackageAction { TOGGLE, REMOVE, RESTORE }

internal data class PackageSnapshot(val installed: Set<String>, val system: Set<String>, val disabled: Set<String>) {
    fun verification(name: String, action: PackageAction, wasDisabled: Boolean): Boolean = when (action) {
        PackageAction.REMOVE -> name !in installed
        PackageAction.RESTORE -> name in installed
        PackageAction.TOGGLE -> name in installed && (name in disabled) != wasDisabled
    }
}

internal object PackageLifecycle {
    fun command(user: Int, name: String, action: PackageAction, keep: Boolean = false, wasDisabled: Boolean = false): String {
        require(user >= 0 && PackageOps.valid(name))
        require(!keep || action == PackageAction.REMOVE)
        return when (action) {
            PackageAction.TOGGLE -> PackageOps.setEnabled(user, name, wasDisabled)
            PackageAction.REMOVE -> "pm uninstall ${if (keep) "-k " else ""}--user $user $name"
            PackageAction.RESTORE -> "cmd package install-existing --user $user $name"
        }
    }
    fun users(out: String): Set<Int> = Regex("""(?m)^\s*UserInfo\{(\d+):""").findAll(out)
        .mapNotNull { it.groupValues[1].toIntOrNull() }.toSet()

    fun snapshot(user: Int, run: (String) -> ShellResult): PackageSnapshot {
        require(user >= 0)
        fun read(flags: String): Set<String> {
            val result = run("pm list packages ${flags}--user $user")
            if (result.exit != 0 || result.truncated ||
                result.stdout.lineSequence().any { it.isNotBlank() && (!it.startsWith("package:") || !PackageOps.valid(it.substringAfter(':').trim())) }) {
                throw IOException("패키지 목록 확인 실패 · exit=${result.exit} · ${(result.stderr + result.stdout).take(300)}")
            }
            return PackageOps.parse(result.stdout)
        }
        val installed = read("")
        check(installed.isNotEmpty()) { "빈 설치 목록은 제거 검증에 사용할 수 없습니다." }
        val system = read("-s -u ")
        val disabled = read("-d ")
        return PackageSnapshot(installed, system, disabled)
    }
    fun isEligible(snapshot: PackageSnapshot, name: String, action: PackageAction, wasDisabled: Boolean): Boolean =
        when (action) {
            PackageAction.REMOVE -> name in snapshot.installed
            PackageAction.RESTORE -> name !in snapshot.installed && name in snapshot.system
            PackageAction.TOGGLE -> name in snapshot.installed && (name in snapshot.disabled) == wasDisabled
        }

    fun acknowledged(result: ShellResult, action: PackageAction, name: String, user: Int): Boolean =
        result.exit == 0 && !result.truncated && result.stderr.isBlank() &&
            when (action) {
                PackageAction.REMOVE -> result.stdout.lineSequence().any { it.trim() == "Success" }
                PackageAction.RESTORE -> result.stdout.lineSequence().any { it.trim() == "Package $name installed for user: $user" || it.trim() == "Package $name installed for user $user" }
                PackageAction.TOGGLE -> true
            }
}

