package io.github.nyzeep.orchestella

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ProjectWorkflowTest {
    private val sample: ProjectFiles = linkedMapOf(
        "src" to null, "src/note.txt" to "hi".toByteArray(), "empty" to null, "zero" to byteArrayOf(),
    )

    @Test fun fingerprintsAreOrderIndependentAndDistinguishEmptyFiles() {
        val original = ProjectRules.digest(sample)
        assertEquals(original, ProjectRules.digest(sample.entries.reversed().associate { it.toPair() }))
        assertNotEquals(original, ProjectRules.digest(sample + ("zero" to null)))
        assertNotEquals(original, ProjectRules.digest(sample + ("src/note.txt" to "ho".toByteArray())))
    }

    @Test fun directoryMustBeCompleteUnambiguousAndBounded() {
        val full = ByteArray(4 * 1024 * 1024)
        ProjectRules.check(mapOf("a" to full, "b" to full, "c" to null, "empty" to byteArrayOf()))
        ProjectRules.check(mapOf(".editorconfig" to full, ".gitignore" to byteArrayOf()))
        ProjectRules.check((0 until 192).associate { it.toString() to null })
        val multi = (0 until 8).associate { "part$it" to ByteArray(1024 * 1024) }
        assertNotEquals(ProjectRules.digest(multi), ProjectRules.digest(multi - "part7"))
        for (bad in listOf<ProjectFiles>(
            mapOf("orphan/file" to full), mapOf("a" to full, "a/b" to null),
            mapOf("a" to full, "A" to null), mapOf("a" to ByteArray(ProjectRules.EACH + 1)),
            mapOf("a" to full, "b" to full, "c" to null, "d" to byteArrayOf(1)),
            (0..192).associate { it.toString() to null },
            (1..7).associate { List(it) { "x" }.joinToString("/") to null },
        )) assertThrows(ProjectProblem::class.java) { ProjectRules.check(bad) }
        for (bad in listOf("", ".git", ".ssh", ".env", "..", "x/..", "a\\b", "-x", "a.", "bad\n.txt", "a".repeat(256),
            "界".repeat(85) + "a", "x\u0085", "文\u200D件", "x\u202e", "\uD800", "a\uDC00", "\u0301a", "a\u2028b")) {
            assertThrows(IOException::class.java) { ProjectRules.checkName(bad) }
        }
    }

    @Test fun utf8BoundariesOrderAndCanonicalCollisionsAreIndependent() {
        val name = "界".repeat(85)
        val paths = (1..6).associate { List(it) { name }.joinToString("/") to null }
        ProjectRules.check(paths)
        assertEquals(ProjectRules.PATH_BYTES, paths.keys.last().toByteArray().size)
        assertTrue(ProjectRules.order.compare("Ａ", "𠀀") < 0)
        assertNotEquals(ProjectRules.digest(mapOf("甲" to null)), ProjectRules.digest(mapOf("乙" to null)))
        for ((a, b) in listOf("É" to "e\u0301", "Straße" to "STRASSE", "音각" to "音\u1100\u1161\u11A8")) {
            assertThrows(ProjectProblem::class.java) { ProjectRules.check(mapOf(a to null, b to null)) }
            assertEquals(1, ProjectDiff.findCaseConflicts(listOf(a, b)).size)
            assertThrows(ProjectProblem::class.java) { ProjectRules.changes(mapOf(a to null), mapOf(b to null)) }
        }
        val base = mapOf(name to byteArrayOf(1))
        val combined = ProjectDiff.compare("p", "l", ProjectRules.digest(base), mapOf(name to byteArrayOf(2)),
            mapOf(name to byteArrayOf(3)), ProjectDiff.index(base)).combined!!
        assertArrayEquals(byteArrayOf(3), combined["界".repeat(83) + ".linux"])
    }

    @Test fun comparesBothSidesAndDoesNotPropagateDeletions() {
        run {
            assertEquals(ProjectRules.State.SAME, ProjectRules.compare("a", "b", "b"))
            assertEquals(ProjectRules.State.LINUX, ProjectRules.compare("a", "a", "b"))
            assertEquals(ProjectRules.State.PHONE, ProjectRules.compare("a", "b", "a"))
            assertEquals(ProjectRules.State.CONFLICT, ProjectRules.compare("a", "b", "c"))
        }
        assertThrows(ProjectProblem::class.java) { ProjectRules.changes(sample, sample - "empty") }
        assertThrows(ProjectProblem::class.java) { ProjectRules.changes(sample, sample + ("zero" to null)) }
        val changed = sample + mapOf("src/copy.txt" to byteArrayOf(1), "zero" to byteArrayOf(9))
        assertEquals(listOf("src/copy.txt", "zero"), ProjectRules.changes(sample, changed))
        assertTrue(ProjectRules.changes(sample, sample).isEmpty())
    }

    @Test fun threeWaySaveAsKeepsIndependentChangesAndBothConflictingVersions() {
        fun files(vararg entries: Pair<String, String>) = entries.associate { it.first to it.second.toByteArray() }
        val base = files("a" to "v1", "b" to "v1", "c" to "v1", "d" to "v1", "e" to "v1")
        val phone = files("a" to "new", "b" to "v1", "c" to "phone", "e" to "same", "c.linux" to "other")
        val linux = files("a" to "v1", "b" to "new", "c" to "linux", "d" to "rescue", "e" to "same")
        val diff = ProjectDiff.compare("phone", "copy", ProjectRules.digest(base), phone, linux, ProjectDiff.index(base))
        val merged = requireNotNull(diff.combined)
        assertEquals("new", merged.getValue("a")!!.decodeToString())
        assertEquals("new", merged.getValue("b")!!.decodeToString())
        assertEquals("phone", merged.getValue("c")!!.decodeToString())
        assertEquals("other", merged.getValue("c.linux")!!.decodeToString())
        assertEquals("linux", merged.getValue("c.linux-2")!!.decodeToString())
        assertEquals("rescue", merged.getValue("d")!!.decodeToString())
        assertEquals("same", merged.getValue("e")!!.decodeToString())
        assertTrue(diff.formatPreview().contains("双方改动 2"))
        assertTrue(diff.formatPreview().contains("c.linux-2"))
        assertTrue(diff.formatPreview().contains("只在手机"))
        assertEquals(null, ProjectDiff.compare("p", "l", ProjectRules.digest(base), phone, linux).combined)
        val aliased = phone + ("B" to byteArrayOf()) - "b"
        assertEquals(null, ProjectDiff.compare("p", "l", ProjectRules.digest(base), aliased, linux, ProjectDiff.index(base)).combined)
    }

    @Test fun templatesAreOfflineAndUseRestrictedServerDefaults() {
        val lite = ProjectTemplates.available(true)
        val server = ProjectTemplates.available(false)
        assertTrue(lite.any { it.name == "lua-lab" })
        assertTrue(lite.none { it.name == "docker-lab" })
        for (t in lite + server) {
            ProjectRules.checkRoot(t.name)
            ProjectRules.check(t.files)
            assertTrue(t.files.keys.containsAll(listOf("run.sh", "README.md")))
            val run = t.files.getValue("run.sh")!!.decodeToString()
            assertFalse("0.0.0.0" in run)
            if (t.name == "docker-lab") {
                for (flag in listOf("--pull=never", "--read-only", "--cap-drop ALL", "127.0.0.1:18081",
                    "no-new-privileges", "65534:65534", "io.orchestella.service=true")) assertTrue(flag in run)
            }
            if (t.name == "web-lab") assertTrue("--bind 127.0.0.1" in run)
        }
    }
}
