package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import io.github.nyzeep.orchestella.runtime.engineqemu.RuntimeArtifactManifest
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal enum class CatalogPayloadStatus { VERIFIED, MISSING, INVALID, UNKNOWN }

/** Read-only evidence about this installed APK, never device admission or a guest readiness probe. */
internal object CatalogPayloadFacts {
    private const val MIB = 1024L * 1024L
    private const val PIN_FILE = "assets/runtime-artifacts-v1.sha256"
    private data class Artifact(val pin: String, val locations: List<String>, val limit: Long)
    private val artifacts = listOf(
        Artifact("Image", listOf("assets/Image", "Image"), 256 * MIB),
        Artifact("initramfs.cpio.gz", listOf("initramfs.cpio.gz", "assets/initramfs.cpio.gz"), 256 * MIB),
        Artifact(RuntimeArtifactManifest.QEMU_ARTIFACT_PATH, listOf(RuntimeArtifactManifest.QEMU_ARTIFACT_PATH), 512 * MIB),
    ) + listOf("QEMU-BUILD-INPUTS", "QEMU-GPL-SOURCES.md", "LICENSE.GPL-2.0", "NOTICE.QEMU").map {
        Artifact(it, listOf("assets/$it"), 4 * MIB)
    }
    private val wanted = artifacts.flatMap { it.locations }.toSet() + PIN_FILE
    private val packageCache = Cache()

    internal class Cache {
        private var latest: Pair<List<File>, CatalogPayloadStatus>? = null

        @Synchronized fun read(identity: List<File>, scan: () -> CatalogPayloadStatus): CatalogPayloadStatus {
            latest?.takeIf { it.first == identity }?.let { return it.second }
            val result = scan()
            latest = if (result == CatalogPayloadStatus.UNKNOWN) null else identity.toList() to result
            return result
        }
    }

    // Invoked only by the serial background catalog channel, never at launch or for each row.
    fun installed(context: Context): CatalogPayloadStatus = try {
        val info = context.applicationInfo
        val base = info.sourceDir
        if (base.isNullOrBlank()) CatalogPayloadStatus.UNKNOWN else {
            val identity = listOf(File(base)) + info.splitSourceDirs.orEmpty().map { File(it) }
            packageCache.read(identity) { inspect(identity) }
        }
    } catch (_: SecurityException) {
        CatalogPayloadStatus.UNKNOWN
    }

    private data class Member(val archive: ZipFile, val entry: ZipEntry)

    internal fun inspect(installedArchives: List<File>): CatalogPayloadStatus {
        if (installedArchives.isEmpty() || installedArchives.size > 64) return CatalogPayloadStatus.UNKNOWN
        val opened = mutableListOf<ZipFile>()
        return try {
            val members = mutableMapOf<String, Member>()
            for (apk in installedArchives) {
                val zip = ZipFile(apk).also(opened::add)
                for (entry in zip.entries().asSequence()) {
                    if (entry.name !in wanted) continue
                    if (entry.isDirectory || members.put(entry.name, Member(zip, entry)) != null) {
                        return CatalogPayloadStatus.UNKNOWN
                    }
                }
            }
            val pins = members[PIN_FILE] ?: return CatalogPayloadStatus.MISSING
            // Resolve every artifact before hashing a large kernel that belongs to an incomplete APK.
            val selected = artifacts.map { artifact ->
                val matches = artifact.locations.mapNotNull(members::get)
                when (matches.size) {
                    0 -> return CatalogPayloadStatus.MISSING
                    1 -> artifact to matches.single()
                    else -> return CatalogPayloadStatus.UNKNOWN
                }
            }
            val manifest = bounded(pins, 64 * 1024L).use(RuntimeArtifactManifest::parse)
            for ((artifact, member) in selected) {
                bounded(member, artifact.limit).use { manifest.requireVerifiedPackagedAsset(artifact.pin, it) }
            }
            CatalogPayloadStatus.VERIFIED
        } catch (_: RuntimeArtifactManifest.IntegrityRejectedException) {
            CatalogPayloadStatus.INVALID
        } catch (_: IOException) {
            CatalogPayloadStatus.UNKNOWN
        } catch (_: SecurityException) {
            CatalogPayloadStatus.UNKNOWN
        } finally {
            for (zip in opened.asReversed()) try { zip.close() } catch (_: IOException) { /* read-only */ }
        }
    }

    private fun bounded(member: Member, limit: Long): InputStream {
        if (member.entry.size !in 0L..limit) throw IOException("unknown or oversized packaged member")
        return object : FilterInputStream(member.archive.getInputStream(member.entry)) {
            private var remaining = member.entry.size
            private fun counted(n: Int): Int {
                if (n < 0 && remaining != 0L) throw IOException("truncated packaged member")
                if (n > 0) {
                    remaining -= n.toLong()
                    if (remaining < 0) throw IOException("oversized packaged member")
                }
                return n
            }
            override fun read(): Int = super.read().also { counted(if (it < 0) -1 else 1) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = counted(super.read(b, off, len))
        }
    }

    data class Options(val qemu: Boolean, val uml: Boolean, val reason: String?) {
        val configurable: Boolean get() = qemu || uml
        // The DTO predates the native handoff. No catalog-only fact recommends a runtime.
        val recommended: String get() = ""
    }

    /** Keep QA eligibility out of ordinary packages without even consulting per-distro QA facts. */
    fun qaReviewAllowed(isolated: Boolean, bundled: Boolean, eligible: () -> Boolean): Boolean =
        isolated && bundled && eligible()

    fun options(status: CatalogPayloadStatus, qemuEligible: Boolean?, umlEligible: Boolean): Options {
        val qemu = status == CatalogPayloadStatus.VERIFIED && qemuEligible == true
        val reason = when {
            qemu || umlEligible -> null
            status == CatalogPayloadStatus.MISSING -> "当前安装包缺少 QEMU 组件。请使用包含完整组件的版本。"
            status == CatalogPayloadStatus.INVALID -> "QEMU 组件未通过校验。请使用来源可信的完整安装包。"
            status == CatalogPayloadStatus.UNKNOWN || qemuEligible == null -> "尚未核实当前安装包的 QEMU / UML 配置条件。请重新检查。"
            else -> "当前安装包未开放此发行版的 QEMU / UML 配置。可返回目录查看其他发行版。"
        }
        return Options(qemu, umlEligible, reason)
    }
}
