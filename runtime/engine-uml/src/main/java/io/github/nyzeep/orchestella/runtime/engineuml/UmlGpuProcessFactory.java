package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Seam for spawning {@code libuml_vk_host.so} as an isolated OS subprocess (never {@code dlopen}ing
 * {@code libvulkan.so} inside the host JVM process).
 */
@FunctionalInterface
public interface UmlGpuProcessFactory {
    UmlGpuProcessHandle spawn(List<String> argv, Map<String, String> env, Path workingDir)
            throws IOException;

    /** Production factory backed by {@link ProcessBuilder} with an explicit sanitized environment. */
    static UmlGpuProcessFactory systemDefault() {
        return (argv, env, workingDir) -> {
            Objects.requireNonNull(argv, "argv");
            if (argv.isEmpty()) {
                throw new IllegalArgumentException("argv must not be empty");
            }
            ProcessBuilder builder = new ProcessBuilder(argv);
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            Map<String, String> processEnv = builder.environment();
            processEnv.clear();
            if (env != null && !env.isEmpty()) {
                processEnv.putAll(env);
            }
            if (workingDir != null) {
                builder.directory(workingDir.toFile());
            }
            Process process = builder.start();
            return new ProcessBackedHandle(process);
        };
    }

    /** {@link UmlGpuProcessHandle} adapter over a real {@link java.lang.Process}. */
    final class ProcessBackedHandle implements UmlGpuProcessHandle {
        private final Process process;

        ProcessBackedHandle(Process process) {
            this.process = Objects.requireNonNull(process, "process");
        }

        @Override
        public long pid() {
            try {
                return process.pid();
            } catch (UnsupportedOperationException ignored) {
                return -1L;
            }
        }

        @Override
        public boolean isAlive() {
            return process.isAlive();
        }

        @Override
        public int waitFor() throws InterruptedException {
            return process.waitFor();
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return process.waitFor(timeout, unit);
        }

        @Override
        public int exitValue() {
            return process.exitValue();
        }

        @Override
        public void destroy() {
            process.destroy();
        }

        @Override
        public void destroyForcibly() {
            process.destroyForcibly();
        }

        @Override
        public InputStream stderr() {
            return process.getErrorStream();
        }
    }
}
