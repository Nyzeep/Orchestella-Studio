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
        for (bad in listOf("", ".git", ".ssh", ".env", "..", "x/..", "a\\b", "-x", "a.", "bad\n.txt", "a".repeat(61))) {
            assertThrows(IOException::class.java) { ProjectRules.checkName(bad) }
        }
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
