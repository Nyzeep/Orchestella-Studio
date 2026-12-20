package io.github.nyzeep.orchestella.compat

import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.WorkerThread

/** A finished Vulkan frame can go straight to Android's hardware canvas. */
internal object VulkanPlot {
    private val available by lazy {
        try {
            System.loadLibrary("orchestella_vkplot")
            true
        } catch (_: LinkageError) {
            false
        }
    }

    // Only a validated numeric series and theme colors cross this boundary.
    private external fun draw(
        target: HardwareBuffer,
        samples: FloatArray,
        radius: Float,
        ink: Int,
        background: Int,
    ): Boolean

    @WorkerThread
    @Synchronized
    fun render(
        series: VulkanSeries,
        width: Int,
        height: Int,
        radius: Float,
        ink: Int,
        background: Int,
    ): Bitmap? {
        if (Build.VERSION.SDK_INT < 29 || !available || width !in 1..2048 || height !in 1..2048) return null
        return try {
            renderHardware(series.y, width, height, radius, ink, background)
        } catch (_: RuntimeException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    @RequiresApi(29)
    private fun renderHardware(
        samples: FloatArray,
        width: Int,
        height: Int,
        radius: Float,
        ink: Int,
        background: Int,
    ): Bitmap? {
        val usage = HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
        val format = HardwareBuffer.RGBA_8888
        if (!HardwareBuffer.isSupported(width, height, format, 1, usage)) return null
        return HardwareBuffer.create(width, height, format, 1, usage).use { target ->
            if (draw(target, samples, radius, ink, background)) {
                // wrapHardwareBuffer retains its own reference. No pixel readback.
                Bitmap.wrapHardwareBuffer(target, null)
            } else null
        }
    }
}
