package io.github.nyzeep.orchestella

import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectIdentityTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun sameMappingAndUuidSurviveColdCopyButDifferentVolumesDoNot() {
        val files = temporary.root.toPath().toRealPath()
        val path = files.resolve("disk.raw")
        val header = ByteArray(2048)
        header[1024 + 56] = 0x53
        header[1024 + 57] = 0xef.toByte()
        Files.write(path, header)
        assertThrows(IllegalArgumentException::class.java) { ProjectVolumes.identify("one", 42, files, path) }
        header[1024 + 104] = 1
        Files.write(path, header)
        val before = ProjectVolumes.identify("one", 42, files, path)
        val copy = Files.copy(path, files.resolve("other.raw"))
        assertNotEquals(before, ProjectVolumes.identify("one", 42, files, copy))
        Files.move(copy, path, REPLACE_EXISTING)
        assertEquals(before, ProjectVolumes.identify("one", 42, files, path))
        assertNotEquals(before, ProjectVolumes.identify("two", 42, files, path))
        assertNotEquals(before, ProjectVolumes.identify("one", 43, files, path))
        header[1024 + 119] = 2
        Files.write(path, header)
        assertNotEquals(before, ProjectVolumes.identify("one", 42, files, path))
        header[1024 + 56] = 0
        Files.write(path, header)
        assertThrows(IllegalArgumentException::class.java) { ProjectVolumes.identify("one", 42, files, path) }
    }
}
