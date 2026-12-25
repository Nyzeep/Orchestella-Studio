package io.github.nyzeep.orchestella

import android.system.Os
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy
import io.github.nyzeep.orchestella.runtime.contract.StorageContract.RootVolumeFormat
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import java.nio.file.Files
import java.nio.file.Path

/** Android storage behind an image, independent of free space inside the guest. */
internal object RootVolumeUsage {
    fun physicalBytes(instance: InstanceLifecycle.Instance): Long {
        val identity = instance.executionIdentity()
        val sparseUml = identity.strategy().strategy() == ExecutionStrategy.USER_MODE_KERNEL &&
            identity.volumeFormat().format() == RootVolumeFormat.RAW_SPARSE
        return measure(instance.rootVolume(), sparseUml) { Os.stat(it.toString()).st_blocks }
    }

    internal fun measure(path: Path, sparseUml: Boolean, allocatedBlocks: (Path) -> Long): Long {
        return try {
            if (!sparseUml) return if (Files.exists(path)) Files.size(path) else 0L
            // Linux st_blocks uses 512-byte units, regardless of the host page
            // size. st_size includes every unallocated hole in a sparse image.
            val blocks = allocatedBlocks(path)
            if (blocks < 0) -1L else Math.multiplyExact(blocks, 512L)
        } catch (_: Exception) {
            if (sparseUml) -1L else 0L
        }
    }
}
