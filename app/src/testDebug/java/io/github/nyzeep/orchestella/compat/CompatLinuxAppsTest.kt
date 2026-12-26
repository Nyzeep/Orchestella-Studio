// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.compat

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class CompatLinuxAppsTest {
    @Test fun commandsPreserveSqlOperatorsAndOnlyPipeBytesBetweenPackagedTools() {
        val sql = "select 'a|b', 9 > 4, 2 < 3"
        assertEquals(sql, LinuxRequest.parse("sql $sql", "/home")?.text)
        val home = CompatFiles.HOME
        val request = requireNotNull(LinuxRequest.parse("gunzip < '中文 file.gz' | json | crc32 > ../sum", "$home/p"))
        assertEquals(listOf("gunzip", "json", "crc32"), request.stages.map { it.command })
        assertEquals("$home/p/中文 file.gz", request.input)
        assertEquals("$home/sum", request.output)
        assertNull(request.text)
        for (line in listOf("gzip < a", "gzip < a >> b", "gunzip < f | sh", "sql < /etc/a",
            "crc32 < a | ../sql", "json < p | crc32 x", "json < p > $home/p", "gunzip < a > x;id",
            "gunzip < a > ./a", "crc32 < a |", "gunzip < ../secret", "./gzip < a > b", "ldd /tmp/a",
            "csvsql < sales.csv", "gunzip < sales.csv.gz | csvsql", "csvsql 'select * from data' < sales.csv")) {
            assertNull(line, LinuxRequest.parse(line, "/home"))
        }
    }

    @Test fun csvFilesSuggestAReadOnlyPreviewAndCompleteThePackagedCommand() {
        val file = "${CompatFiles.HOME}/sales.CSV"
        assertTrue(CompatFiles.instructions(file, 42).contains("csvsql 'select * from data limit 5' < $file"))
        val editor = CompatLineEditor()
        editor.feed("csv".toByteArray())
        editor.feed(byteArrayOf(9))
        assertEquals("csvsql ", editor.text)
        assertEquals(setOf(LinuxApp.QUERY, LinuxApp.CSVSQL), LinuxApp.entries.filter { it.needsQuery }.toSet())
    }

    @Test fun manifestAndUpstreamCliParsingEnforceTrustAndOverwriteBoundaries() {
        assertEquals("orchestella.compat.manifest/v1", CompatAppManifest.SCHEMA)
        assertEquals("bundled-immutable", CompatAppManifest.LIFECYCLE)
        assertTrue(CompatAppManifest.formatManifest().contains("动态下载执行: 已禁用"))
        assertTrue(CompatAppManifest.formatInfo("lua54").contains("unmodified-upstream"))
        assertTrue(CompatAppManifest.formatInfo("minigzip").contains("zlibio"))
        assertTrue(CompatAppManifest.sampleProjectGuide().contains("minigzip"))

        val home = CompatFiles.HOME
        val lua = requireNotNull(UpstreamCliRequest.parse("lua54 -e 'print(1|2)' < in.lua > out.txt", "$home/p"))
        assertEquals(1, lua.stages.size)
        assertEquals("$home/p/in.lua", lua.input)
        assertEquals("$home/p/out.txt", lua.output)
        assertEquals(listOf("-e", "print(1|2)"), (lua.stages[0] as RequestStage.Cli).args)

        val pipe = requireNotNull(UpstreamCliRequest.parse("minigzip < a.txt | minigzip -d | sha3sum > a.sum", home))
        assertEquals(3, pipe.stages.size)
        assertTrue(pipe.stages[0] is RequestStage.Cli)
        assertTrue(pipe.stages[1] is RequestStage.Cli)
        assertEquals(LinuxApp.SHA3SUM, (pipe.stages[2] as RequestStage.Framed).app)

        assertTrue(CompatAppManifest.formatInfo("md2html").contains("md4c"))
        val mdPipe = requireNotNull(UpstreamCliRequest.parse("md2html --github < note.md | sha3sum > note.sum", home))
        assertEquals(2, mdPipe.stages.size)
        assertEquals(UpstreamCliApp.MD2HTML, (mdPipe.stages[0] as RequestStage.Cli).app)
        assertEquals(listOf("--github"), (mdPipe.stages[0] as RequestStage.Cli).args)
        assertEquals(LinuxApp.SHA3SUM, (mdPipe.stages[1] as RequestStage.Framed).app)
        assertEquals("$home/note.md", mdPipe.input)
        assertEquals("$home/note.sum", mdPipe.output)
        assertEquals(
            Triple(
                emptyList<String>(),
                "# Hi\n".toByteArray(Charsets.UTF_8).toList(),
                "<h1>Hi</h1>\n".toByteArray(Charsets.UTF_8).toList(),
            ),
            UpstreamCliApp.MD2HTML.probe().let { Triple(it.first, it.second.toList(), it.third.toList()) },
        )

        for (bad in listOf(
            "minigzip < a.txt",
            "minigzip < a.txt >> b.gz",
            "lua54 -e 'print(1)' >> out.txt",
            "lua54 -e 'print(1)' < /etc/passwd",
            "lua54 -e 'print(1)' > ../escape",
            "lua54 -e 'print(1)' ; id",
            "lua54 -e 'print(1)' | sh",
            "lua54 -e 'print(1)' | query 'select ?1'",
            "./evil",
            "$home/evil",
            "minigzip < a.txt > a.txt",
        )) {
            assertNull(bad, UpstreamCliRequest.parse(bad, home))
        }
    }

    @Test fun syntheticElfChecksRejectBadInterpRpathTextrelAlignmentAndNeededTraversal() {
        fun buildElf(
            soname: String = "liborchestella_wlclient.so",
            interp: String? = "/lib/ld-musl-aarch64.so.1",
            needed: List<String> = listOf("libc.so"),
            rpath: String? = null,
            textrel: Boolean = false,
            align: Long = 16384L,
            osAbi: Byte = 0,
            entry: Long = 0x1000L,
        ): ByteArray {
            val str = java.io.ByteArrayOutputStream()
            str.write(0)
            fun addStr(s: String): Long {
                val off = str.size().toLong()
                str.write(s.toByteArray(Charsets.US_ASCII))
                str.write(0)
                return off
            }
            val soOff = addStr(soname)
            val neededOffs = needed.map(::addStr)
            val rpathOff = rpath?.let(::addStr)
            val strBytes = str.toByteArray()
            val dynBuf = ByteBuffer.allocate(16 * 12).order(ByteOrder.LITTLE_ENDIAN)
            dynBuf.putLong(14).putLong(soOff)
            for (o in neededOffs) dynBuf.putLong(1).putLong(o)
            if (rpathOff != null) dynBuf.putLong(29).putLong(rpathOff)
            if (textrel) dynBuf.putLong(22).putLong(0)
            dynBuf.putLong(5).putLong(0x2000L)
            dynBuf.putLong(10).putLong(strBytes.size.toLong())
            dynBuf.putLong(0).putLong(0)
            val dynBytes = dynBuf.array()
            val interpBytes = interp?.let { (it + "\u0000").toByteArray(Charsets.US_ASCII) }
            val phCount = 2 + if (interpBytes != null) 1 else 0
            val out = ByteArray(0x3000)
            val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(0x464c457f).put(2).put(1).put(1).put(osAbi)
            buf.putShort(16, 3).putShort(18, 183).putInt(20, 1).putLong(24, entry)
            buf.putLong(32, 64L).putShort(52, 64).putShort(54, 56).putShort(56, phCount.toShort())
            // PT_LOAD covering [0x0000, 0x3000)
            buf.position(64)
            buf.putInt(1).putInt(5).putLong(0).putLong(0).putLong(0).putLong(0x3000).putLong(0x3000).putLong(align)
            // PT_DYNAMIC at 0x1800
            buf.putInt(2).putInt(4).putLong(0x1800).putLong(0x1800).putLong(0x1800).putLong(dynBytes.size.toLong()).putLong(dynBytes.size.toLong()).putLong(8)
            if (interpBytes != null) {
                buf.putInt(3).putInt(4).putLong(0x1900).putLong(0x1900).putLong(0x1900).putLong(interpBytes.size.toLong()).putLong(interpBytes.size.toLong()).putLong(1)
                System.arraycopy(interpBytes, 0, out, 0x1900, interpBytes.size)
            }
            System.arraycopy(dynBytes, 0, out, 0x1800, dynBytes.size)
            System.arraycopy(strBytes, 0, out, 0x2000, strBytes.size)
            return out
        }

        val dir = Files.createTempDirectory("compat-elf-policy").toFile()
        try {
            val musl = File(dir, "liborchestella_musl.so")
            val wl = File(dir, "liborchestella_wlclient.so")
            musl.writeBytes(buildElf(soname = "libc.so", interp = null, needed = emptyList()))
            wl.writeBytes(buildElf())
            assertTrue(musl.setExecutable(true))
            assertTrue(wl.setExecutable(true))
            // On Linux, also enforce read-only check; on Windows skip directory permission check.
            assumeTrue(System.getProperty("os.name") == "Linux")
            musl.setWritable(false, false)
            wl.setWritable(false, false)
            dir.setWritable(false, false)
            assumeTrue(!dir.canWrite())

            val ok = CompatLinuxImages.inspectEntry(dir, "wlclient")
            assertEquals("/lib/ld-musl-aarch64.so.1", ok.ptInterp)
            assertEquals("origin-only", ok.rpathPolicy)
            assertEquals(16384L, ok.minPageAlign)

            fun rewriteWl(bytes: ByteArray): String {
                dir.setWritable(true); wl.setWritable(true)
                wl.writeBytes(bytes)
                wl.setExecutable(true); wl.setWritable(false, false); dir.setWritable(false, false)
                return assertThrows(IOException::class.java) { CompatLinuxImages.inspectEntry(dir, "wlclient") }.message ?: ""
            }
            assertTrue(rewriteWl(buildElf(interp = "/system/bin/linker64")).contains("PT_INTERP"))
            assertTrue(rewriteWl(buildElf(rpath = "/tmp")).contains("RPATH"))
            assertTrue(rewriteWl(buildElf(rpath = "\$ORIGIN/../evil")).contains("RPATH"))
            assertTrue(rewriteWl(buildElf(textrel = true)).contains("TEXTREL"))
            assertTrue(rewriteWl(buildElf(align = 4096L)).contains("16384"))
            assertTrue(rewriteWl(buildElf(needed = listOf("../evil.so"))).contains("非法路径"))
            assertTrue(rewriteWl(buildElf(osAbi = 9)).contains("OSABI"))
            // Literal $ORIGIN is allowed for wl-client-v1 / elf-cli-v1.
            dir.setWritable(true); wl.setWritable(true)
            wl.writeBytes(buildElf(rpath = "\$ORIGIN"))
            wl.setExecutable(true); wl.setWritable(false, false); dir.setWritable(false, false)
            assertEquals("origin-only", CompatLinuxImages.inspectEntry(dir, "wlclient").rpathPolicy)
        } finally {
            dir.setWritable(true)
            dir.deleteRecursively()
        }
    }

    @Test fun binaryFramesHaveNoCommandSyntaxAndDistinguishAnEmptyFileFromARead() {
        val name = "/tmp/测试.gz"
        for (data in listOf(null, byteArrayOf(), byteArrayOf(0, -1, 10, 59), ByteArray(65536))) {
            val input = DataInputStream(requireNotNull(LinuxRequest.frame(name, data)).inputStream())
            assertEquals(0x4f434231, input.readInt())
            assertEquals(name.toByteArray().size, input.readInt())
            assertEquals(data?.size ?: -1, input.readInt())
            assertArrayEquals(name.toByteArray(), ByteArray(name.toByteArray().size).also(input::readFully))
            assertArrayEquals(data ?: byteArrayOf(), input.readBytes())
        }
        assertNull(LinuxRequest.frame("/tmp/sub/../x", null))
        assertNull(LinuxRequest.frame(name, ByteArray(65537)))
    }

    @Test fun appsCheckSynchronizesTextExitCodeAndJsonAcrossRoundtripFailures() {
        val encFail = CompatCheckEvaluator.evaluateCli(
            id = "minigzip", command = "minigzip", dependencies = listOf("zlibio", "zlib", "musl"),
            ldCheckCode = 0, runCode = 0, runMessage = "", runMatched = true, deniedOk = true,
            roundtripRequired = true, compressCode = 1, compressValidGzip = false,
        )
        assertFalse(encFail.passed)
        assertFalse(encFail.statusText.contains("通过"))
        assertTrue(encFail.statusText.contains("往返压缩失败(1)"))
        assertEquals(CheckPhaseStatus.FAIL, encFail.roundtripCompressStatus)
        assertEquals(CheckPhaseStatus.NOT_RUN, encFail.roundtripDecompressStatus)
        val encReport = CompatCheckReport(listOf(encFail))
        assertEquals(1, encReport.exitCode)
        assertTrue(encReport.formatJson().contains("\"exit_code\":1"))
        assertTrue(encReport.formatJson().contains("\"ok\":false"))
        assertTrue(encReport.formatJson().contains("\"roundtrip_compress\":\"fail\""))
        assertFalse(encReport.formatText().contains("通过 (PT_INTERP"))

        val badMagic = CompatCheckEvaluator.evaluateCli(
            id = "minigzip", command = "minigzip", dependencies = listOf("zlibio", "zlib", "musl"),
            ldCheckCode = 0, runCode = 0, runMessage = "", runMatched = true, deniedOk = true,
            roundtripRequired = true, compressCode = 0, compressValidGzip = false,
        )
        assertFalse(badMagic.passed)
        assertTrue(badMagic.statusText.contains("非有效 gzip"))

        val decFail = CompatCheckEvaluator.evaluateCli(
            id = "minigzip", command = "minigzip", dependencies = listOf("zlibio", "zlib", "musl"),
            ldCheckCode = 0, runCode = 0, runMessage = "", runMatched = true, deniedOk = true,
            roundtripRequired = true, compressCode = 0, compressValidGzip = true,
            decompressCode = 2, decompressMatched = false,
        )
        assertFalse(decFail.passed)
        assertFalse(decFail.statusText.contains("通过"))
        assertTrue(decFail.statusText.contains("往返解压失败(2)"))
        assertEquals(CheckPhaseStatus.PASS, decFail.roundtripCompressStatus)
        assertEquals(CheckPhaseStatus.FAIL, decFail.roundtripDecompressStatus)

        val decMismatch = CompatCheckEvaluator.evaluateCli(
            id = "minigzip", command = "minigzip", dependencies = listOf("zlibio", "zlib", "musl"),
            ldCheckCode = 0, runCode = 0, runMessage = "", runMatched = true, deniedOk = true,
            roundtripRequired = true, compressCode = 0, compressValidGzip = true,
            decompressCode = 0, decompressMatched = false,
        )
        assertFalse(decMismatch.passed)
        assertTrue(decMismatch.statusText.contains("往返解压结果不符"))

        val wlPending = CompatCheckEvaluator.evaluateWayland("wlclient", "wlclient", listOf("musl"), 0)
        assertTrue(wlPending.passed)
        assertEquals(CheckPhaseStatus.PASS, wlPending.dependencyStatus)
        assertEquals(CheckPhaseStatus.NOT_RUN, wlPending.executionStatus)
        assertEquals(CheckPhaseStatus.PENDING_RUNTIME, wlPending.interactiveStatus)
        val okReport = CompatCheckReport(listOf(
            CompatCheckEvaluator.evaluateCli(
                id = "minigzip", command = "minigzip", dependencies = listOf("zlibio", "zlib", "musl"),
                ldCheckCode = 0, runCode = 0, runMessage = "", runMatched = true, deniedOk = true,
                roundtripRequired = true, compressCode = 0, compressValidGzip = true,
                decompressCode = 0, decompressMatched = true, allReaped = true,
            ),
            wlPending,
        ))
        assertEquals(0, okReport.exitCode)
        assertTrue(okReport.formatJson().contains("\"interactive_pending\":1"))
        assertTrue(okReport.formatJson().contains("\"execution\":\"not_run\""))
        assertTrue(okReport.formatJson().contains("\"output\":\"pass\""))
        assertTrue(okReport.formatJson().contains("\"reap\":\"pass\""))
        assertTrue(okReport.formatJson().contains("\"output_passed\":1"))
        assertTrue(okReport.formatJson().contains("\"reap_passed\":2"))
        assertTrue(okReport.formatText().contains("待交互验收 1"))
        assertTrue(okReport.formatText().contains("out=pass"))
        assertTrue(okReport.formatText().contains("reap=pass"))
    }

    @Test fun appsCheckReportsConsistentFailureAndExitCodeForMissingLibraryOutputMismatchAndReapFailure() {
        // 1. Missing library / dependency failure on md2html (e.g., liborchestella_md4c.so absent).
        val missingDir = Files.createTempDirectory("compat-missing-lib").toFile()
        try {
            val depErr = assertThrows(IOException::class.java) {
                CompatLinuxImages.inspectEntry(missingDir, "md2html")
            }
            val missingEntry = CompatCheckEvaluator.evaluateDependencyFailure(
                id = "md2html",
                command = "md2html",
                kind = LinuxAppKind.ELF_CLI_V1,
                message = depErr.message ?: "依赖不可用",
            )
            assertFalse(missingEntry.passed)
            assertEquals(CheckPhaseStatus.FAIL, missingEntry.dependencyStatus)
            assertEquals(CheckPhaseStatus.NOT_RUN, missingEntry.executionStatus)
            assertEquals(CheckPhaseStatus.NOT_RUN, missingEntry.outputStatus)
            assertEquals(CheckPhaseStatus.NOT_RUN, missingEntry.reapStatus)
            val missingReport = CompatCheckReport(listOf(missingEntry))
            assertEquals(1, missingReport.exitCode)
            assertTrue(missingReport.formatJson().contains("\"exit_code\":1"))
            assertTrue(missingReport.formatJson().contains("\"dependency\":\"fail\""))
            assertTrue(missingReport.formatJson().contains("\"execution\":\"not_run\""))
            assertTrue(missingReport.formatJson().contains("\"output\":\"not_run\""))
            assertTrue(missingReport.formatJson().contains("\"reap\":\"not_run\""))
            assertTrue(missingReport.formatText().contains("失败 1"))
            assertFalse(missingReport.formatText().contains("通过 ("))
        } finally {
            missingDir.deleteRecursively()
        }

        // 2. Output mismatch while process exited 0: execution=pass, output=fail, exitCode=1.
        val outMismatch = CompatCheckEvaluator.evaluateCli(
            id = "md2html", command = "md2html", dependencies = listOf("md4c", "musl"),
            ldCheckCode = 0, runCode = 0, runMessage = "", runMatched = false, deniedOk = true,
            allReaped = true,
        )
        assertFalse(outMismatch.passed)
        assertEquals(CheckPhaseStatus.PASS, outMismatch.dependencyStatus)
        assertEquals(CheckPhaseStatus.PASS, outMismatch.executionStatus)
        assertEquals(CheckPhaseStatus.FAIL, outMismatch.outputStatus)
        assertEquals(CheckPhaseStatus.PASS, outMismatch.reapStatus)
        assertEquals(1, CompatCheckReport(listOf(outMismatch)).exitCode)
        assertTrue(outMismatch.formatTextLine().contains("exec=pass out=fail"))

        // 3. Process failed to reap on framed, cli, and wayland entries -> reap=fail, exitCode=1.
        val framedUnreaped = CompatCheckEvaluator.evaluateFramed(
            id = "csvsql", command = "csvsql", dependencies = listOf("sqlfuncs", "sqlite", "musl"),
            responseExitCode = 0, responseMessage = "", outputMatched = true, childReaped = false,
        )
        assertFalse(framedUnreaped.passed)
        assertEquals(CheckPhaseStatus.FAIL, framedUnreaped.reapStatus)
        assertEquals(1, CompatCheckReport(listOf(framedUnreaped)).exitCode)
        assertTrue(framedUnreaped.formatTextLine().contains("reap=fail"))
        assertFalse(framedUnreaped.statusText.contains("通过"))

        val cliUnreaped = CompatCheckEvaluator.evaluateCli(
            id = "lua54cli", command = "lua54", dependencies = listOf("lua54", "musl"),
            ldCheckCode = 0, runCode = 0, runMessage = "", runMatched = true, deniedOk = true,
            allReaped = false,
        )
        assertFalse(cliUnreaped.passed)
        assertEquals(CheckPhaseStatus.FAIL, cliUnreaped.reapStatus)
        assertEquals(1, CompatCheckReport(listOf(cliUnreaped)).exitCode)
        assertTrue(cliUnreaped.formatTextLine().contains("reap=fail"))

        val wlUnreaped = CompatCheckEvaluator.evaluateWayland(
            id = "wlclient", command = "wlclient", dependencies = listOf("musl"),
            ldCheckCode = 0, childReaped = false,
        )
        assertFalse(wlUnreaped.passed)
        assertEquals(CheckPhaseStatus.FAIL, wlUnreaped.reapStatus)
        assertEquals(1, CompatCheckReport(listOf(wlUnreaped)).exitCode)
        assertTrue(wlUnreaped.formatTextLine().contains("reap=fail"))

        // 4. Loader check failure on wlclient -> dependency=fail, exitCode=1.
        val wlDepFail = CompatCheckEvaluator.evaluateWayland(
            id = "wlclient", command = "wlclient", dependencies = listOf("musl"),
            ldCheckCode = 122, childReaped = true,
        )
        assertFalse(wlDepFail.passed)
        assertEquals(CheckPhaseStatus.FAIL, wlDepFail.dependencyStatus)
        assertEquals(1, CompatCheckReport(listOf(wlDepFail)).exitCode)
    }

    @Test fun denialRequiresTheObservedToolResponseAndCannotPassWithAnUnrelatedFailure() {
        for ((app, code, text) in listOf(
            Triple(UpstreamCliApp.LUA54, 0, "DENIED\n"),
            Triple(UpstreamCliApp.MINIGZIP, 1, "/etc/passwd: Operation not permitted\n"),
            Triple(UpstreamCliApp.MD2HTML, 1, "Cannot open /etc/passwd.\n"),
        )) {
            assertTrue(app.matchesDenial(code, text.toByteArray()))
            for (status in listOf(122, 124, 137, 139)) {
                assertFalse(app.matchesDenial(status, text.toByteArray()))
            }
            assertFalse(app.matchesDenial(code, "Illegal option\n".toByteArray()))
            assertFalse(app.matchesDenial(code, byteArrayOf()))
        }
    }

    @Test fun noChildLaunchedIsNotAReapPass() {
        val entries = listOf(
            CompatCheckEvaluator.evaluateWayland("wlclient", "wlclient", listOf("musl"), 122, childReaped = null),
            CompatCheckEvaluator.evaluateCli("lua54cli", "lua54", listOf("musl"), 122, -1, "", false, false,
                allReaped = null),
            CompatCheckEvaluator.evaluateFramed("sql", "sql", listOf("sqlite"), 122, "加载器未启动", false,
                childReaped = null),
        )
        assertTrue(entries.all { it.reapStatus == CheckPhaseStatus.NOT_RUN && !it.passed })
        val report = CompatCheckReport(entries)
        assertEquals(1, report.exitCode)
        assertTrue(report.formatJson().contains("\"reap_passed\":0"))
    }

    @Test fun checkReportCanOnlyCreateARegularWorkspaceFile() {
        val project = "${CompatFiles.HOME}/study"
        assertEquals(CompatCheckRequest(true, "$project/check.json"),
            CompatCheckRequest.parse("apps --check --json > check.json", project))
        assertEquals(CompatCheckRequest(false, "/tmp/check.txt"),
            CompatCheckRequest.parse("apps --check > '/tmp/check.txt'", "/home"))
        assertEquals(CompatCheckRequest(true, null),
            CompatCheckRequest.parse("apps --check --json", "/home"))
        for (suffix in listOf(" >> out", " > ", " > ../other", " > /etc/probe", " > a > b", " | sql", "x")) {
            assertNull(CompatCheckRequest.parse("apps --check --json$suffix", "/home"))
        }
    }

    @Test fun sampleProjectGuideContainsOnlySupportedSingleCommands() {
        val guide = CompatAppManifest.sampleProjectGuide()
        assertTrue(guide.contains("md2html"))
        assertTrue(guide.contains("echo '# Quick Preview' | md2html --github"))
        assertTrue(guide.contains("会替换原文件"))
        val project = Regex("""mkdir (mdproj-[0-9a-f]{8})""").find(guide)!!.groupValues[1]
        assertFalse(CompatAppManifest.sampleProjectGuide().contains(project))
        assertFalse(guide.contains("mkdir -p"))
        assertFalse(guide.contains("mdproj/"))
        val commands = guide.lines()
            .filter { it.startsWith("   ") }
            .map { it.trim() }
        assertTrue(commands.isNotEmpty())
        fun hasUnquotedCompoundOperator(line: String): Boolean {
            var quote = '\u0000'
            for (i in line.indices) {
                val c = line[i]
                if (quote != '\u0000') {
                    if (c == quote) quote = '\u0000'
                    continue
                }
                if (c == '\'' || c == '"') { quote = c; continue }
                if (c == '&' || c == ';' || c == '`') return true
                if (c == '$' && i + 1 < line.length && line[i + 1] == '(') return true
            }
            return quote != '\u0000'
        }
        val shellCommands = setOf("mkdir", "printf", "echo", "cat", "rm", "rmdir", "csvsql", "wc", "wlclient")
        for (line in commands) {
            assertFalse(line.startsWith("rm ") || line.startsWith("rmdir "))
            if (line.contains(" > ")) {
                assertTrue(line.substringAfter(" > ").startsWith("$project/"))
                assertTrue(line.contains("| unbase64 >") || UpstreamCliApp.named(LinuxRequest.command(line)) != null)
            }
            assertFalse("unsupported shell operator in sample: $line", hasUnquotedCompoundOperator(line))
            val first = LinuxRequest.command(line)
            if (UpstreamCliApp.named(first) != null && !line.contains("| wc")) {
                assertNotNull("UpstreamCliRequest rejected sample: $line", UpstreamCliRequest.parse(line, "/home"))
            } else {
                assertTrue("unexpected sample command: $line", first in shellCommands || UpstreamCliApp.named(first) != null)
            }
        }
    }

    @Test fun installedElfGraphIsTransitiveAndIsolatedPerApplication() {
        val bin = System.getenv("ORCHESTELLA_COMPAT_BIN_DIR")
        assumeTrue(System.getProperty("os.name") == "Linux" && !bin.isNullOrBlank())
        val dir = Files.createTempDirectory("compat-elf").toFile()
        try {
            fun image(id: String) = File(dir, "liborchestella_$id.so")
            fun install(id: String) {
                val file = image(id)
                File(bin, file.name).copyTo(file)
                assertTrue(file.setExecutable(true))
                assertTrue(file.setWritable(false, false))
            }
            for (id in listOf("musl", "sqlite", "sqlfuncs", "gzstream", "zlib") +
                LinuxApp.entries.map { it.command }) install(id)
            fun inspect(app: LinuxApp) = CompatLinuxImages.inspect(dir, app).dependencies.toSet()
            assertThrows(IOException::class.java) { inspect(LinuxApp.JSON) }
            assertTrue(dir.setWritable(false, false))
            assumeTrue(!dir.canWrite())
            assertEquals(setOf("sqlite", "gzstream", "zlib", "musl"), inspect(LinuxApp.JSON))
            assertEquals(setOf("gzstream", "zlib", "musl"), inspect(LinuxApp.GZIP))
            assertEquals(setOf("gzstream", "zlib", "musl"), inspect(LinuxApp.GUNZIP))
            assertEquals(setOf("zlib", "musl"), inspect(LinuxApp.CRC32))
            for (tool in listOf(LinuxApp.SQL, LinuxApp.QUERY, LinuxApp.CSVSQL,
                LinuxApp.BASE64, LinuxApp.UNBASE64, LinuxApp.SHA3SUM))
                assertEquals(setOf("sqlfuncs", "sqlite", "musl"), inspect(tool))
            assertTrue(dir.setWritable(true))
            assertTrue(image("zlib").delete())
            assertTrue(dir.setWritable(false, false))
            assertTrue(assertThrows(IOException::class.java) { inspect(LinuxApp.JSON) }.message!!.contains("zlib"))
            assertEquals(setOf("sqlfuncs", "sqlite", "musl"), inspect(LinuxApp.SQL))
            assertTrue(dir.setWritable(true))
            Files.createSymbolicLink(image("zlib").toPath(), image("sqlite").toPath())
            assertTrue(dir.setWritable(false, false))
            assertThrows(IOException::class.java) { inspect(LinuxApp.CRC32) }
            assertTrue(dir.setWritable(true))
            assertTrue(image("zlib").delete())
            image("sqlite").copyTo(image("zlib"))
            assertTrue(image("zlib").setExecutable(true))
            assertTrue(image("zlib").setWritable(false, false))
            assertTrue(dir.setWritable(false, false))
            assertThrows(IOException::class.java) { inspect(LinuxApp.JSON) }
        } finally {
            dir.setWritable(true)
            dir.deleteRecursively()
        }
    }
}
