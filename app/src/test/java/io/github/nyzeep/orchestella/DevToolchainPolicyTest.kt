package io.github.nyzeep.orchestella

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DevToolchainPolicyTest {
    @Test fun catalogSuppliesCandidatesOnlyAndCannotInjectShellText() {
        val targets = listOf(
            Triple("ubuntu", "26.04.1", "apt-get"), Triple("debian", "13", "apt-get"),
            Triple("fedora", "45", "dnf5 dnf"), Triple("rocky", "9", "dnf"),
            Triple("almalinux", "9", "dnf"), Triple("opensuse", "16.1", "zypper"),
            Triple("alpine", "3.22", "apk"), Triple("arch", "rolling", "pacman"),
            Triple("archlinux", "rolling", "pacman"), Triple("void", "musl", "xbps-query"),
            Triple("ubuntu", "unexpected", ""), Triple("custom", "1", ""),
            Triple("void;exit 1", "evil", ""),
        )
        for ((distro, version, names) in targets) {
            val guide = DevToolchainPolicy.guide(distro, version)
            val tools = guide.command.substringAfter("for t in ").substringBefore("; do")
            assertEquals(distro, "cc c++ make git curl python3 $names".trimEnd(), tools)
            assertFalse(guide.command.contains('\n') || guide.command.contains("exit 1"))
            assertTrue(guide.description.contains("普通账号") && guide.description.contains("权限未知"))
            assertEquals(names.isEmpty(), guide.description.contains("包管理器未知"))
        }
    }

    @Test fun cardChecksTheCurrentShellWithoutPreparingAnInstall() {
        for (id in listOf("fedora", "void", "arch", "unknown")) {
            val command = DevToolchainCard.commandFor(id)
            assertTrue(id, command.contains("id -u"))
            assertTrue(id, command.contains("command -v"))
            assertFalse(id, command.contains("sudo") || command.contains(" install ") ||
                command.contains("--noconfirm") || command.contains(" -S"))
        }
    }
}
