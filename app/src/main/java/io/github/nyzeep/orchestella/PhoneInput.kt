package io.github.nyzeep.orchestella

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** A foreground read capability owned by one terminal process. No registry keyed by instance name. */
internal class PhoneInput {
    private val active = AtomicReference<Lease?>()
    private val reading = AtomicBoolean()

    fun connect(allowed: () -> Boolean, open: (Boolean, String) -> InputStream): Lease {
        val next = Lease(allowed, open)
        active.getAndSet(next)?.close()
        return next
    }

    fun current(): Lease? = active.get()
    fun disconnect() = active.getAndSet(null)?.close()

    inner class Lease(
        private val allowed: () -> Boolean,
        private val open: (Boolean, String) -> InputStream,
    ) : Closeable {
        private val worker = AtomicReference<FutureTask<Long>?>()

        override fun close() {
            active.compareAndSet(this, null)
            worker.getAndSet(null)?.cancel(true)
        }

        fun valid(): Boolean {
            if (active.get() !== this) return false
            if (try { allowed() } catch (_: RuntimeException) { false }) return active.get() === this
            close()
            return false
        }

        private fun check() {
            if (Thread.currentThread().isInterrupted || !valid()) throw PhoneDocuments.AccessDenied()
        }

        /** A slow provider must never hold the terminal or write into the next command.
         * Only the command's private sink (preview or child stdin) runs on this worker.
         * An uninterruptible provider occupies at most one reader per session. */
        fun read(list: Boolean, path: String, limit: Int, send: (ByteArray, Int) -> Unit): Long {
            require(limit in 1..ProjectRules.EACH)
            if (PhoneFolder.components(path).isEmpty() && !list) throw IOException()
            check()
            val task = FutureTask {
                if (!reading.compareAndSet(false, true)) throw ProjectProblem("上次读取尚未结束，请稍后重试。")
                try {
                    check()
                    open(list, path).use { stream ->
                        val buffer = ByteArray(65536)
                        var total = 0
                        while (true) {
                            check()
                            val count = stream.read(buffer, 0, minOf(buffer.size, limit - total + 1))
                            check()
                            if (count < 0) break
                            if (count == 0) throw IOException()
                            if (count > limit - total) throw PhoneDocuments.TooLarge()
                            send(buffer, count)
                            total += count
                        }
                        total.toLong()
                    }
                } catch (_: SecurityException) {
                    close()
                    throw PhoneDocuments.AccessDenied()
                } finally {
                    reading.set(false)
                }
            }
            if (!worker.compareAndSet(null, task)) throw ProjectProblem("请先完成当前读取。")
            thread(name = "PhoneInput", isDaemon = true) { task.run() }
            try {
                return task.get(10, TimeUnit.SECONDS).also { check() }
            } catch (_: TimeoutException) {
                close()
                throw ProjectProblem("手机文件读取超时。请检查文件后重新共享。")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException()
            } catch (_: CancellationException) {
                throw PhoneDocuments.AccessDenied()
            } catch (e: ExecutionException) {
                throw e.cause as? IOException ?: IOException(e.cause)
            } finally {
                worker.compareAndSet(task, null)
                task.cancel(true)
            }
        }
    }
}
