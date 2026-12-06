package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * Live handle over one isolated GPU host backend subprocess ({@code libuml_vk_host.so}).
 *
 * <p>Keeps Vulkan driver execution strictly out-of-process from the Android/JVM runtime so
 * GPU driver faults cannot crash the host process.
 */
public interface UmlGpuProcessHandle {
    /** Host OS process id, or {@code -1} when unavailable. */
    long pid();

    /** True while the subprocess has not yet exited and been reaped. */
    boolean isAlive();

    /** Blocks until the subprocess terminates and returns its exit code. */
    int waitFor() throws InterruptedException;

    /** Waits up to {@code timeout} for termination; returns {@code true} once exited. */
    boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException;

    /** Returns the exit code of a terminated process (throws {@link IllegalThreadStateException} if still alive). */
    int exitValue();

    /** Requests graceful termination ({@code SIGTERM}). */
    void destroy();

    /** Requests immediate termination ({@code SIGKILL}). */
    void destroyForcibly();

    /** Standard error stream of the subprocess for bounded diagnostic capture. */
    InputStream stderr();
}
