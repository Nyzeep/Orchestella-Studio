package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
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
            // Android ART (core-oj.jar) lacks Java 9 ProcessBuilder.Redirect.DISCARD.
            // Redirect stdout to the OS null sink instead so it works across Android API 26-36 & JVM.
            builder.redirectOutput(ProcessBuilder.Redirect.to(osNullFile()));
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

    /** Returns the OS null sink file ({@code /dev/null} on POSIX/Android, {@code NUL} on Windows). */
    static File osNullFile() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("win") ? new File("NUL") : new File("/dev/null");
    }

    /** {@link UmlGpuProcessHandle} adapter over a real {@link java.lang.Process}. */
    final class ProcessBackedHandle implements UmlGpuProcessHandle {
        // Reflective lookup avoids emitting a direct Process.pid() reference in DEX (Android API 34+).
        private static final Method PROCESS_PID_METHOD = resolveProcessPidMethod();

        private final Process process;

        ProcessBackedHandle(Process process) {
            this.process = Objects.requireNonNull(process, "process");
        }

        private static Method resolveProcessPidMethod() {
            try {
                return Process.class.getMethod("pid");
            } catch (NoSuchMethodException | SecurityException ignored) {
                return null;
            }
        }

        @Override
        public long pid() {
            if (PROCESS_PID_METHOD != null) {
                try {
                    Object value = PROCESS_PID_METHOD.invoke(process);
                    if (value instanceof Number num) {
                        long pid = num.longValue();
                        if (pid > 0L) {
                            return pid;
                        }
                    }
                } catch (Throwable ignored) {
                    // Fall through to reflective field lookup.
                }
            }
            return readUnixProcessPidReflective(process);
        }

        private static long readUnixProcessPidReflective(Process process) {
            for (Class<?> cls = process.getClass();
                    cls != null && cls != Object.class;
                    cls = cls.getSuperclass()) {
                try {
                    Field pidField = cls.getDeclaredField("pid");
                    pidField.setAccessible(true);
                    Object value = pidField.get(process);
                    if (value instanceof Number num) {
                        long pid = num.longValue();
                        return pid > 0L ? pid : -1L;
                    }
                } catch (NoSuchFieldException ignored) {
                    // Try superclass.
                } catch (Throwable ignored) {
                    // Fall back to ready-file PID parsed by UmlGpuBackendSupervisor.
                    break;
                }
            }
            return -1L;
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
