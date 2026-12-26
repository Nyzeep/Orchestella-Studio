package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.DistroInstanceCreator
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig
import io.github.nyzeep.orchestella.runtime.distro.DistroManifest
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig
import io.github.nyzeep.orchestella.runtime.network.download.DownloadProgressCallback
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.file.Files
import java.time.Clock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WizardDeploymentTest {
    @get:Rule val temp = TemporaryFolder()
    private val mirrors = listOf("https://example.invalid/rootfs.tar.xz", "https://backup.invalid/rootfs.tar.xz")
    private val progress = DownloadProgressCallback { _, _, _, _, _ -> }
    private val sha = "3bf1e764eb3dc04530ca105b0d8f6c99606367b96a65124154ce7e43d6ba22d4"

    @Test fun fedoraFollowsOnlyTheProjectReleaseAssetRedirectAndVerifiesBytes() {
        val manifest = io.github.nyzeep.orchestella.runtime.distro.OfficialFedoraCatalog.fedoraUmlFull()
        val pinned = manifest.source().toString()
        val target = temp.root.toPath().resolve(manifest.rootfsFileName())
        val body = "valid-debian".toByteArray()
        fun fetch(location: String) = WizardDeployment {}.download(
            listOf(pinned), target, sha, progress, 12L, pinned,
        ) { url ->
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = if (url.toExternalForm() == pinned) 302 else 200
                override fun getHeaderField(name: String?) = if (name == "Location") location else null
                override fun getContentLengthLong() = 12L
                override fun getInputStream() = ByteArrayInputStream(body)
            }
        }
        assertThrows(SecurityException::class.java) { fetch("https://example.invalid/other") }
        assertFalse(Files.exists(target))
        fetch("https://release-assets.githubusercontent.com/asset")
        assertArrayEquals(body, Files.readAllBytes(target))
    }

    @Test fun isolatedDownloadsStayOnDatedUrlsAndRecheckTheCache() {
        for (manifest in listOf(
            io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.ubuntu2604CloudImg(),
            io.github.nyzeep.orchestella.runtime.distro.OfficialVoidCatalog.musl(),
        )) {
            val pinned = manifest.source().toString()
            assertTrue(pinned.startsWith("https://"))
            assertFalse(pinned.contains("/release/") || pinned.contains("/current/"))
            val urls = io.github.nyzeep.orchestella.DistroMirrorCatalog.mirrorsFor(manifest)
            assertEquals(listOf(pinned), urls)
            val attempt = WizardDeployment {}
            val target = temp.root.toPath().resolve(manifest.rootfsFileName())
            val body = "valid-debian".toByteArray()
            var requests = 0
            fun fetch(redirect: Boolean) = attempt.download(urls, target, sha, progress, 12L, pinned) { url ->
                requests++
                assertEquals(pinned, url.toExternalForm())
                object : HttpURLConnection(url) {
                    override fun connect() = Unit
                    override fun disconnect() = Unit
                    override fun usingProxy() = false
                    override fun getResponseCode() = if (redirect) 302 else 200
                    override fun getHeaderField(name: String?) =
                        if (name == "Location") "https://example.invalid/other" else null
                    override fun getContentLengthLong() = 12L
                    override fun getInputStream() = ByteArrayInputStream(body)
                }
            }
            assertTrue(runCatching { fetch(true) }.exceptionOrNull() is SecurityException)
            assertFalse(Files.exists(target))
            fetch(false)
            fetch(false)
            assertEquals(2, requests)
            Files.write(target, ByteArray(12))
            fetch(false)
            assertEquals(3, requests)
            assertArrayEquals(body, Files.readAllBytes(target))
        }
    }

    @Test fun disconnectStopsBlockedConnectionWithoutRetryOrFailover() = runBlocking {
        val attempt = WizardDeployment { fail("unexpected commit") }
        val target = temp.root.toPath().resolve("cache")
        val opened = AtomicInteger()
        val connecting = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val worker = async(Dispatchers.IO) {
            runCatching {
                attempt.download(mirrors, target, sha, progress) { url ->
                    opened.incrementAndGet()
                    object : HttpURLConnection(url) {
                        override fun connect() = Unit
                        override fun disconnect() = closed.countDown()
                        override fun usingProxy() = false
                        override fun getResponseCode(): Int {
                            connecting.countDown()
                            check(closed.await(5, TimeUnit.SECONDS))
                            throw IOException("socket closed")
                        }
                    }
                }
            }.exceptionOrNull()
        }
        assertTrue(connecting.await(5, TimeUnit.SECONDS))
        assertTrue(attempt.requestStop())
        assertFalse(attempt.requestStop())
        attempt.disconnect()
        assertTrue(worker.await() is WizardDeployment.Stopped)
        assertEquals(1, opened.get())
        assertFalse(Files.exists(target))
    }

    @Test fun failoverAndRetryRemainVisibleAndStopInterruptsBackoff() {
        val attempt = WizardDeployment { fail("unexpected commit") }
        val events = mutableListOf<String>()
        val callbacks = object : DownloadProgressCallback by progress {
            override fun onMirrorFailover(failedMirror: String, nextMirror: String?, error: Throwable) {
                events.add("failover:$nextMirror")
            }
            override fun onRetry(currentMirror: String, retry: Int, backoffMillis: Long, error: Throwable) {
                events.add("retry:$retry")
                attempt.requestStop()
            }
        }
        val failure = runCatching {
            attempt.download(mirrors, temp.root.toPath().resolve("cache"), sha, callbacks) { url ->
                object : HttpURLConnection(url) {
                    override fun connect() = Unit
                    override fun disconnect() = Unit
                    override fun usingProxy() = false
                    override fun getResponseMessage() = "unavailable"
                    override fun getResponseCode() = if (url.host == "example.invalid") 404 else 500
                }
            }
        }.exceptionOrNull()
        assertTrue(failure is WizardDeployment.Stopped)
        assertEquals(listOf("failover:${mirrors[1]}", "retry:1"), events)
    }

    @Test fun stopDuringReadKeepsOnlyResumableBytesAndExistingCache() {
        val attempt = WizardDeployment { fail("unexpected commit") }
        val target = temp.newFile("rootfs").toPath()
        Files.write(target, "existing".toByteArray())
        val failure = runCatching {
            attempt.download(mirrors, target, sha, progress) { url ->
                object : HttpURLConnection(url) {
                    override fun connect() = Unit
                    override fun disconnect() = Unit
                    override fun usingProxy() = false
                    override fun getResponseCode() = 200
                    override fun getContentLengthLong() = 32_768L
                    override fun getInputStream() = object : ByteArrayInputStream(ByteArray(32_768)) {
                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            if (pos > 0) attempt.requestStop()
                            return super.read(buffer, offset, length)
                        }
                    }
                }
            }
        }.exceptionOrNull()
        assertTrue(failure is WizardDeployment.Stopped)
        assertArrayEquals("existing".toByteArray(), Files.readAllBytes(target))
        assertTrue(Files.size(target.resolveSibling("rootfs.part")) in 1L..32_767L)
    }

    @Test fun lastSafeStopProtectsExistingVolumeAndVerifiedArchiveOnBothProvisioningPaths() {
        val manifest = DistroManifest("debian", "13", "aarch64", mirrors.first(), "rootfs.tar.xz", sha, 12)
        val bytes = "valid-debian".toByteArray()
        for (staged in listOf(true, false)) {
            val root = temp.newFolder().toPath()
            val archive = Files.createDirectory(root.resolve("distro-inputs")).resolve(manifest.rootfsFileName())
            Files.write(archive, bytes)
            val volumes = Files.createDirectory(root.resolve("root-volumes"))
            Files.write(volumes.resolve("keep.raw"), byteArrayOf(42))
            val store = InstanceLifecycle.FileStore(root.resolve("instances"))
            val attempt = WizardDeployment { fail("stop won the commit race") }
            val creator = DistroInstanceCreator(
                manifest, InstanceLifecycle.Controller(store, Clock.systemUTC()), root,
                DistroInstanceCreator.DEFAULT_ROOT_VOLUME_BYTES, { attempt.requestStop(); Long.MAX_VALUE }, attempt,
            )
            val failure = runCatching {
                if (staged) {
                    creator.createFromStagedArchive(VmHardwareConfig.defaultConfig(), InstanceUserConfig.defaultRoot(),
                        null, null, null)
                } else {
                    creator.create(ByteArrayInputStream(bytes), bytes.size.toLong())
                }
            }.exceptionOrNull()
            assertTrue(failure is WizardDeployment.Stopped)
            assertTrue(store.list().isEmpty())
            assertArrayEquals(bytes, Files.readAllBytes(archive))
            assertArrayEquals(byteArrayOf(42), Files.readAllBytes(volumes.resolve("keep.raw")))
            assertEquals(1L, Files.list(volumes).use { it.count() })
        }
    }

    @Test fun stopAndCommitHaveExactlyOneWinner() = runBlocking {
        repeat(100) {
            var commits = 0
            val attempt = WizardDeployment { commits++ }
            val commit = async(Dispatchers.Default) { runCatching { attempt.beforeCommit() }.exceptionOrNull() }
            val stopped = attempt.requestStop()
            val failure = commit.await()
            if (stopped) assertTrue(failure is WizardDeployment.Stopped) else assertNull(failure)
            assertEquals(if (stopped) 0 else 1, commits)
            assertFalse(attempt.requestStop())
        }
        val committed = WizardDeployment { }
        committed.beforeCommit()
        assertFalse(committed.requestStop())
        assertTrue(committed.committing)
    }
}
