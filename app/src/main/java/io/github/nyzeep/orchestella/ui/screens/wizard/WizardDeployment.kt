package io.github.nyzeep.orchestella.ui.screens.wizard

import io.github.nyzeep.orchestella.DistroInstanceCreator
import io.github.nyzeep.orchestella.runtime.network.download.DownloadProgressCallback
import io.github.nyzeep.orchestella.runtime.network.download.HttpConnectionFactory
import io.github.nyzeep.orchestella.runtime.network.download.MirrorHealthProbe
import io.github.nyzeep.orchestella.runtime.network.download.ResilientDownloadEngine
import io.github.nyzeep.orchestella.runtime.network.download.Sleeper
import java.net.HttpURLConnection
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible

/** One attempt only. Stopping never cancels the controller job that owns the durable receipt. */
internal class WizardDeployment(
    private val onCommitting: (WizardDeployment) -> Unit,
) : DistroInstanceCreator.CreationGuard {
    private enum class Stage { Preparing, Stopping, Committing }
    private val stage = AtomicReference(Stage.Preparing)
    private val stopSignal = CountDownLatch(1)
    private val activeConnection = AtomicReference<HttpURLConnection?>()
    private var probe: Job? = null // main-thread only

    val stopping get() = stage.get() == Stage.Stopping
    val committing get() = stage.get() == Stage.Committing

    fun requestStop(): Boolean {
        if (!stage.compareAndSet(Stage.Preparing, Stage.Stopping)) return false
        stopSignal.countDown()
        probe?.cancel()
        return true
    }

    // disconnect() can block in Android's HTTP implementation. Never call it on the UI thread.
    fun disconnect() {
        activeConnection.getAndSet(null)?.disconnect()
    }

    override fun checkpoint() {
        if (stopping) throw Stopped()
    }

    override fun beforeCommit() {
        if (!stage.compareAndSet(Stage.Preparing, Stage.Committing)) {
            checkpoint()
            error("Deployment already committed")
        }
        onCommitting(this)
    }

    suspend fun rankMirrors(mirrors: List<String>): List<String> = coroutineScope {
        checkpoint()
        val task = async(Dispatchers.IO) { runInterruptible { MirrorHealthProbe.rankMirrors(mirrors) } }
        probe = task
        try {
            task.join()
            checkpoint()
            task.await()
        } finally {
            probe = null
        }
    }

    fun download(
        mirrors: List<String>,
        destination: Path,
        sha256: String,
        progress: DownloadProgressCallback,
        expectedSize: Long? = null,
        publisherUrl: String? = null,
        connections: HttpConnectionFactory = HttpConnectionFactory.SYSTEM,
    ) {
        val fixedPublisher = publisherUrl == io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.UBUNTU_2604_CLOUDIMG_URL ||
            publisherUrl == io.github.nyzeep.orchestella.runtime.distro.OfficialVoidCatalog.musl().source().toString()
        val fedoraRelease = publisherUrl ==
            io.github.nyzeep.orchestella.runtime.distro.OfficialFedoraCatalog.fedoraUmlFull().source().toString()
        if (fedoraRelease && mirrors != listOf(publisherUrl)) throw SecurityException("Unexpected Fedora mirror")
        val engine = ResilientDownloadEngine(
            ResilientDownloadEngine.DEFAULT_CONNECT_TIMEOUT_MS,
            ResilientDownloadEngine.DEFAULT_READ_TIMEOUT_MS,
            ResilientDownloadEngine.DEFAULT_MAX_RETRIES,
            ResilientDownloadEngine.DEFAULT_BACKOFF_BASE_MS,
            Sleeper { delay ->
                stopSignal.await(delay, TimeUnit.MILLISECONDS)
                checkpoint()
            },
            HttpConnectionFactory { url ->
                checkpoint()
                if (fixedPublisher && url.toExternalForm() != publisherUrl) {
                    throw SecurityException("The pinned publisher URL changed")
                }
                if (fedoraRelease && url.toExternalForm() != publisherUrl &&
                    !(url.protocol == "https" && url.host == "release-assets.githubusercontent.com" &&
                        url.userInfo == null && url.port == -1)
                ) throw SecurityException("Unexpected Fedora release redirect")
                connections.open(url).also { connection ->
                    activeConnection.set(connection)
                    if (stopping) {
                        disconnect()
                        throw Stopped()
                    }
                }
            },
        )
        try {
            val guarded = object : DownloadProgressCallback by progress {
                override fun checkpoint() = this@WizardDeployment.checkpoint()

                // Kotlin delegation does not forward these Java default methods.
                override fun onRetry(currentMirror: String, attempt: Int, backoffMillis: Long, error: Throwable) =
                    progress.onRetry(currentMirror, attempt, backoffMillis, error)

                override fun onMirrorFailover(failedMirror: String, nextMirror: String?, error: Throwable) =
                    progress.onMirrorFailover(failedMirror, nextMirror, error)
            }
            if (expectedSize != null && publisherUrl != null) {
                engine.downloadPinned(mirrors, destination, sha256, expectedSize, publisherUrl, guarded)
            } else {
                engine.download(mirrors, destination, sha256, guarded)
            }
        } finally {
            activeConnection.set(null)
        }
    }

    class Stopped : RuntimeException("Deployment stopped before commit")
}
