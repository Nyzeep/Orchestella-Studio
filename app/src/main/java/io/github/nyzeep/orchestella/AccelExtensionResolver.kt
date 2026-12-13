package io.github.nyzeep.orchestella

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.util.Log
import java.io.InputStream
import io.github.nyzeep.orchestella.runtime.fastlane.capability.accelerator.PvmCompilerManifest

/**
 * Android shell around [AccelExtensionRules]: resolves the pVM payload shape
 * and folds manifest + version into one [Resolution].
 *
 * Two shapes, embedded first (2026-11-14 single-package round):
 *  1. **Embedded (complete package).** The APK carries its own payload: the
 *     compiler manifest lives in this app's own `assets/PVM-COMPILER-MANIFEST`
 *     and the payload libraries ride this APK's own `lib/arm64-v8a/`. The
 *     resolver reads the manifest from its own assets, the version lock is
 *     self-versus-self (trivially satisfied — the rules still evaluate it so
 *     the verdict keeps one shape), and `payloadApkPath` is this app's own
 *     `applicationInfo.sourceDir` — the path the virtualization service hands
 *     to `VirtualMachineConfig.Builder.setApkPath` (the platform reads the
 *     payload directly from the APK's stored, page-aligned entries).
 *  2. **Two-package (legacy split).** No own-asset manifest: the extension
 *     package (`<main>.accel`) is queried the way it always was —
 *     [PackageManager.getApplicationInfo] for presence/version and
 *     [Context.createPackageContext] with [Context.CONTEXT_IGNORE_SECURITY]
 *     for the manifest asset. Kept as the defense path so a two-package build
 *     still resolves and an embedded build that somehow lost its asset falls
 *     through to the honest EXTENSION_MISSING verdict instead of crashing.
 *
 * The extension's APK file itself is never read by this process — the payload
 * path is only carried for the virtualization service (see
 * PvmPayloadLaneStarter / FastLaneLaunchSpec.withPayloadApkPath).
 */
class AccelExtensionResolver(private val context: Context) {

    data class Resolution(
        val decision: AccelExtensionRules.Decision,
        val manifest: PvmCompilerManifest?,
        /** The APK the payload loads from, or null when none was resolved. */
        val payloadApkPath: String?,
        /** The payload package's versionCode, or null when not installed. */
        val extVersionCode: Long?,
    ) {
        val ok: Boolean get() = decision.status == AccelExtensionRules.Status.OK
    }

    fun resolve(): Resolution {
        val application = context.applicationContext
        val mainVersionCode = versionCodeOf(application.packageName)

        // Embedded first: the complete package carries the manifest in its own
        // assets. A stale two-package extension may also still be installed
        // next to it; the embedded payload wins — the APK's own manifest is
        // the bytes this build was assembled and verified against.
        val ownManifest = readOwnManifest()
        if (ownManifest != null) {
            val engine: String? = ownManifest.engine()
            return resolution(
                // Self-versus-self version lock: evaluate keeps the one verdict
                // shape, and the engine gate still refuses non-clang manifests.
                AccelExtensionRules.evaluate(true, mainVersionCode, mainVersionCode, engine),
                ownManifest,
                application.applicationInfo.sourceDir,
                mainVersionCode,
            )
        }

        val extPackage = AccelExtensionRules.extensionPackageName(application.packageName)
        val extInfo = try {
            application.packageManager.getApplicationInfo(extPackage, 0)
        } catch (absent: PackageManager.NameNotFoundException) {
            return resolution(
                AccelExtensionRules.evaluate(false, null, mainVersionCode, null),
                manifest = null,
                payloadApkPath = null,
                extVersionCode = null,
            )
        }
        // Version and engine describe compatibility, not who supplies the
        // compiler. Never forward source to a look-alike package.
        if (application.packageManager.checkSignatures(application.packageName, extPackage)
            != PackageManager.SIGNATURE_MATCH
        ) {
            return resolution(
                AccelExtensionRules.Decision(AccelExtensionRules.Status.UNTRUSTED, "扩展签名不匹配"),
                null, null, null,
            )
        }
        val extVersionCode = versionCodeOf(extPackage)
        val manifest = readExtensionManifest(extPackage)
        // Explicit engine() call: Kotlin would otherwise resolve `engine` to
        // the private Java field instead of the accessor method.
        val engine: String? = manifest?.engine()
        return resolution(
            AccelExtensionRules.evaluate(true, extVersionCode, mainVersionCode, engine),
            manifest,
            extInfo.sourceDir,
            extVersionCode,
        )
    }

    private fun resolution(
        decision: AccelExtensionRules.Decision,
        manifest: PvmCompilerManifest?,
        payloadApkPath: String?,
        extVersionCode: Long?,
    ) = Resolution(decision, manifest, payloadApkPath, extVersionCode)

    /**
     * Reads PVM-COMPILER-MANIFEST from this app's own assets (the embedded,
     * complete-package shape). Returns null when the asset is absent — that is
     * the two-package shape's signal, never an error.
     */
    private fun readOwnManifest(): PvmCompilerManifest? = try {
        context.assets.open(MANIFEST_ASSET).use { stream ->
            val bytes = readBounded(stream, MAX_MANIFEST_BYTES)
            if (bytes == null) {
                null
            } else {
                PvmCompilerManifest.parse(String(bytes, Charsets.UTF_8)).orElse(null)
            }
        }
    } catch (absent: java.io.FileNotFoundException) {
        // No embedded manifest: the two-package shape. Not logged — this is
        // the normal answer for a split build, not a defect.
        null
    } catch (failure: Exception) {
        Log.i(TAG, "embedded manifest unreadable: ${failure.javaClass.simpleName}")
        null
    }

    private fun versionCodeOf(packageName: String): Long = try {
        val info: PackageInfo = context.packageManager.getPackageInfo(packageName, 0)
        // longVersionCode is API 28+; the legacy int field is the same value
        // for every version code this app has ever shipped (well below 2^31).
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    } catch (absent: PackageManager.NameNotFoundException) {
        // The main package is always installed when this code runs; a failure
        // here means a broken PM state, which no decision can fix.
        0L
    }

    /**
     * Reads PVM-COMPILER-MANIFEST from the extension's assets. Returns null on
     * any absence or failure — the rules then say MANIFEST_UNREADABLE, never a
     * guessed verdict.
     */
    private fun readExtensionManifest(extPackage: String): PvmCompilerManifest? = try {
        val extensionContext =
            context.createPackageContext(extPackage, Context.CONTEXT_IGNORE_SECURITY)
        extensionContext.assets.open(MANIFEST_ASSET).use { stream ->
            val bytes = readBounded(stream, MAX_MANIFEST_BYTES)
            if (bytes == null) {
                null
            } else {
                PvmCompilerManifest.parse(String(bytes, Charsets.UTF_8)).orElse(null)
            }
        }
    } catch (failure: Exception) {
        Log.i(TAG, "extension manifest unreadable: ${failure.javaClass.simpleName}")
        null
    }

    /** Read the build pairing marker from the exact APK used by AVF, never
     * from a second package as a fallback. This is not a permission or a
     * per-run secret (PVM-09); it must not be included in a log or DTO. */
    fun pairingMarker(resolved: Resolution): String? {
        if (!resolved.ok || resolved.extVersionCode == null || resolved.extVersionCode <= 0L) return null
        val app = context.applicationContext
        val target = if (app.applicationInfo.sourceDir == resolved.payloadApkPath) app else {
            val ext = AccelExtensionRules.extensionPackageName(app.packageName)
            if (app.packageManager.checkSignatures(app.packageName, ext) != PackageManager.SIGNATURE_MATCH ||
                versionCodeOf(ext) != resolved.extVersionCode
            ) return null
            app.createPackageContext(ext, Context.CONTEXT_IGNORE_SECURITY)
        }
        if (target.applicationInfo.sourceDir != resolved.payloadApkPath) return null
        return try {
            target.assets.open("accel_token").use(::readMarker)
        } catch (_: java.io.IOException) {
            null
        }
    }

    companion object {
        private fun readBounded(stream: InputStream, limit: Int): ByteArray? {
            val bytes = ByteArray(limit + 1)
            var used = 0
            while (used < bytes.size) {
                val count = stream.read(bytes, used, bytes.size - used)
                if (count < 0) return bytes.copyOf(used)
                if (count == 0) return null
                used += count
            }
            return null
        }

        internal fun readMarker(stream: InputStream): String? =
            readBounded(stream, 63)?.toString(Charsets.US_ASCII)?.trimEnd(' ', '\t', '\r', '\n')
                ?.takeIf { it.matches(Regex("[0-9a-f]{32}")) }

        private const val TAG = "AccelExtension"
        private const val MANIFEST_ASSET = AndroidAcceleratorFactProvider.PVM_MANIFEST_ASSET
        private const val MAX_MANIFEST_BYTES = 64 * 1024

        /**
         * Manifest-only probe for fact sources: the parsed extension manifest
         * when the whole decision is [AccelExtensionRules.Status.OK], otherwise
         * empty so the facts collapse to "no payload compiler" (the same
         * conservative answer the rules give).
         */
        @JvmStatic
        fun admissibleExtensionManifest(context: Context): PvmCompilerManifest? {
            val resolution = AccelExtensionResolver(context).resolve()
            return if (resolution.ok) resolution.manifest else null
        }
    }
}
