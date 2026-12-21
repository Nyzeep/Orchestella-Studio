package io.github.nyzeep.orchestella

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NotesTemplateTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun limitedToFullLinuxWithLocalOnlyDefaults() {
        assertFalse(ProjectTemplates.available(true).any { it.name == "notes-api" })
        val files = ProjectTemplates.available(false).single { it.name == "notes-api" }.files
        ProjectRules.check(files)
        val server = files.getValue("server.py")!!.decodeToString()
        assertTrue(server.contains("HTTPServer((\"127.0.0.1\", PORT)"))
        assertTrue(server.contains("INSERT INTO notes(body) VALUES (?)"))
        assertTrue(server.contains("4096"))
        assertTrue(files.getValue("run.sh")!!.decodeToString().contains("umask 077"))
    }

    @Test(timeout = 30000) fun verifiesHttpAndReadsBackAfterRestart() {
        Assume.assumeTrue(File("/usr/bin/python3").canExecute() && File("/bin/sh").canExecute())
        val files = ProjectTemplates.available(false).single { it.name == "notes-api" }.files
        for ((name, data) in files) File(temp.root, name).writeBytes(requireNotNull(data))
        fun run(vararg args: String) = ProcessBuilder(*args).directory(temp.root).redirectErrorStream(true).start()
        repeat(2) { round ->
            val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort.toString() }
            val service = run("/bin/sh", "run.sh", port)
            try {
                val first = service.inputStream.bufferedReader().readLine().orEmpty()
                assertTrue(first, first.startsWith("Ready on http://127.0.0.1:$port/health"))
                val extra = if (round == 0) arrayOf("hello ' 中文") else emptyArray()
                val check = run("/usr/bin/python3", "-I", "check.py", port, *extra)
                assertTrue(check.waitFor(8, TimeUnit.SECONDS))
                val message = check.inputStream.bufferedReader().readText()
                assertEquals(message, 0, check.exitValue())
                assertTrue(message, message.contains("SQLite OK | recent: 1"))
            } finally {
                service.destroy()
                if (!service.waitFor(2, TimeUnit.SECONDS)) service.destroyForcibly()
            }
        }
    }
}
