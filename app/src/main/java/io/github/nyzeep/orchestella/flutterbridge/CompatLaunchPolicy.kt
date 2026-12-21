package io.github.nyzeep.orchestella.flutterbridge

import android.content.Context
import android.os.Build
import android.os.Process
import io.github.nyzeep.orchestella.BuildConfig
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/** Entry and startup use the same checks. A standard debug APK has no Linux payload. */
internal object CompatLaunchPolicy {
    private const val BASE = "io.github.nyzeep.orchestella"
    private val qaId = Regex("""${Regex.escape(BASE)}\.qa\.[a-z0-9]{1,32}""")

    fun allowed(
        debug: Boolean, buildType: String, channel: String, id: String, isolatedQa: Boolean,
        is64Bit: Boolean, abis: Array<String>,
    ): Boolean {
        if (!is64Bit || "arm64-v8a" !in abis) return false
        if (channel == "preview") return !debug && !isolatedQa && buildType == "preview" && id == "$BASE.preview"
        if (!debug || buildType != "debug") return false
        return when (channel) {
            "dev" -> !isolatedQa && id == "$BASE.dev"
            "qa" -> isolatedQa && qaId.matches(id)
            else -> false
        }
    }

    fun availableIn(context: Context): Boolean = context.packageName == BuildConfig.APPLICATION_ID &&
        allowed(
            BuildConfig.DEBUG, BuildConfig.BUILD_TYPE, BuildConfig.BUILD_CHANNEL,
            BuildConfig.APPLICATION_ID, BuildConfig.IS_ISOLATED_QA_BUILD,
            Process.is64Bit(), Build.SUPPORTED_64_BIT_ABIS,
        )

    // Worker thread only. Probe the package manager's install directory without
    // spawning a child, creating a workspace or falling back to a writable copy.
    fun shell(context: Context): File? {
        if (!availableIn(context)) return null
        val dir = context.applicationInfo.nativeLibraryDir ?: return null
        return installedShell(File(dir))
    }

    fun installedShell(directory: File): File? {
        if (!directory.isAbsolute) return null
        return try {
            val dir = directory.canonicalFile
            if (!dir.isDirectory || dir.canWrite()) return null
            val shell = File(dir, "liborchestella_compat.so")
            val tools = listOf(shell, File(dir, "liborchestella_wc.so"), File(dir, "liborchestella_lua.so"))
            shell.takeIf { tools.all(::isCommand) }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun sqlLoader(context: Context): File? {
        val dir = shell(context)?.parentFile ?: return null
        return try {
            val loader = File(dir, "liborchestella_musl.so")
            loader.takeIf {
                isCommand(it) && isCommand(File(dir, "liborchestella_sql.so")) &&
                    isCommand(File(dir, "liborchestella_sqlite.so"), requireEntry = false)
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    // A shared object without a standalone entry point cannot serve as a
    // command. Trust comes from APK installation, not from the ELF header.
    private fun isCommand(file: File, requireEntry: Boolean = true): Boolean {
        if (!file.isFile || Files.isSymbolicLink(file.toPath()) || !file.canExecute() || file.canWrite()) {
            return false
        }
        val header = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        DataInputStream(file.inputStream()).use { it.readFully(header.array()) }
        return header.getInt(0) == 0x464c457f && header[4].toInt() == 2 && header[5].toInt() == 1 &&
            header.getShort(16).toInt() == 3 && header.getShort(18).toInt() == 183 &&
            (!requireEntry || header.getLong(24) != 0L)
    }
}
