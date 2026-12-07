package io.github.nyzeep.orchestella.runtime.engineuml;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable launch specification for one standalone User-Mode Linux guest process.
 *
 * <p>Builds a fixed, shell-free argv array for {@code libuml_kernel.so} and a minimal
 * environment. Secrets such as the Bridge authentication token and guest passwords never appear
 * in argv or environment variables.
 */
public final class UmlLaunchSpec {
    public enum RootMode {
        HOSTFS,
        EXT4_UBD
    }

    public static final int DEFAULT_MEMORY_MB = 512;
    public static final int MIN_MEMORY_MB = 256;
    public static final int DEFAULT_CONTROL_IN_FD = 3;
    public static final int DEFAULT_CONTROL_OUT_FD = 4;
    /** Guest vCPU count used when a launch does not request one (payload profile default). */
    public static final int DEFAULT_VCPUS = 1;
    /**
     * Lower bound of guest vCPUs the full-smp-arm64 payload can run a working userspace
     * with. W02·03 device evidence: an explicit ncpus=1 on the fixed um-arm64-v0.3.0 SMP
     * kernel hangs the systemd boot for the whole readiness budget (multi-user never
     * activates), matching the upstream release note that the SMP profile is documented
     * for {@code ncpus=2 or more}; single-vCPU guests belong to the UP fast profile.
     */
    public static final int MIN_SMP_VCPUS = 2;
    /**
     * Upper bound of guest vCPUs the full-smp-arm64 payload can bring online; mirrors the
     * fixed kernel's {@code CONFIG_NR_CPUS=16}. {@code ncpus=} is an upper-bound request the
     * UML kernel clamps against this limit, so requests above it are resolved, not rejected.
     */
    public static final int MAX_SMP_VCPUS = 16;
    /** Explicit kernel cmdline escape valve forcing Guest Mesa to llvmpipe software rendering. */
    public static final String KERNEL_ARG_GPU_DISABLED = "orchestella.gpu=0";
    /** Explicit kernel cmdline hint signalling an active host Vulkan acceleration channel. */
    public static final String KERNEL_ARG_GPU_ENABLED = "orchestella.gpu=1";
    /** Explicit environment escape valve forcing Guest graphics profile scripts to software fallback. */
    public static final String ENV_GPU_DISABLED = "ORCHESTELLA_GPU_DISABLED";
    private static final String DEFAULT_PATH = "/system/bin:/system/xbin:/vendor/bin";

    private final String kernelPath;
    private final String stubExePath;
    private final int memMb;
    private final int vcpus;
    private final boolean smpKernel;
    private final RootMode rootMode;
    private final Path ephemeralRootDir;
    private final Path ubd0Path;
    private final Path credsHostfsDir;
    private final Path gpuHostfsDir;
    private final Path displayHostfsDir;
    private final String umInitPath;
    private final Path runtimeDir;
    private final int controlInFd;
    private final int controlOutFd;
    private final Boolean gpuAccelerationOverride;
    private final List<String> extraArgs;

    private UmlLaunchSpec(Builder builder) {
        this.kernelPath = requireNonBlank(builder.kernelPath, "kernelPath");
        this.stubExePath = requireNonBlank(builder.stubExePath, "stubExePath");
        if (builder.memMb < MIN_MEMORY_MB) {
            throw new IllegalArgumentException(
                    "memMb must be >= " + MIN_MEMORY_MB + ", got: " + builder.memMb);
        }
        this.memMb = builder.memMb;
        if (builder.vcpus < 1) {
            throw new IllegalArgumentException(
                    "vcpus must be >= " + DEFAULT_VCPUS + ", got: " + builder.vcpus);
        }
        if (!builder.smpKernel && builder.vcpus != 1) {
            throw new IllegalArgumentException(
                    "the fast-up-arm64 UP kernel runs exactly 1 vCPU, got: " + builder.vcpus);
        }
        if (builder.smpKernel && builder.vcpus < MIN_SMP_VCPUS) {
            throw new IllegalArgumentException(
                    "the full-smp-arm64 payload needs >= " + MIN_SMP_VCPUS
                            + " vCPUs for a working userspace boot; use the fast-up-arm64 profile for a single CPU, got: "
                            + builder.vcpus);
        }
        if (builder.smpKernel && builder.vcpus > MAX_SMP_VCPUS) {
            throw new IllegalArgumentException(
                    "vcpus must be <= " + MAX_SMP_VCPUS + " for the full-smp-arm64 payload, got: "
                            + builder.vcpus);
        }
        this.vcpus = builder.vcpus;
        this.smpKernel = builder.smpKernel;
        this.rootMode = Objects.requireNonNull(builder.rootMode, "rootMode");
        this.ephemeralRootDir = builder.ephemeralRootDir;
        this.ubd0Path = builder.ubd0Path;
        this.credsHostfsDir = builder.credsHostfsDir;
        this.gpuHostfsDir = builder.gpuHostfsDir;
        this.displayHostfsDir = builder.displayHostfsDir;
        if (builder.umInitPath != null) {
            String trimmedInit = builder.umInitPath.trim();
            if (!trimmedInit.startsWith("/")
                    || trimmedInit.indexOf('\0') >= 0
                    || trimmedInit.chars().anyMatch(Character::isWhitespace)) {
                throw new IllegalArgumentException(
                        "umInitPath must be an absolute path without whitespace: " + builder.umInitPath);
            }
            this.umInitPath = trimmedInit;
        } else {
            this.umInitPath = null;
        }
        if (this.rootMode == RootMode.HOSTFS) {
            Objects.requireNonNull(this.ephemeralRootDir, "ephemeralRootDir");
        } else {
            if (this.ubd0Path == null) {
                throw new IllegalArgumentException("ubd0Path must not be null for EXT4_UBD");
            }
            if (this.ephemeralRootDir != null) {
                throw new IllegalArgumentException(
                        "ephemeralRootDir must be null when rootMode is EXT4_UBD");
            }
        }
        this.runtimeDir = Objects.requireNonNull(builder.runtimeDir, "runtimeDir");
        if (builder.controlInFd < 3 || builder.controlOutFd < 3) {
            throw new IllegalArgumentException(
                    "control fds must not collide with stdio (fd >= 3 required)");
        }
        if (builder.controlInFd == builder.controlOutFd) {
            throw new IllegalArgumentException("controlInFd and controlOutFd must be distinct");
        }
        this.controlInFd = builder.controlInFd;
        this.controlOutFd = builder.controlOutFd;
        this.gpuAccelerationOverride = builder.gpuAccelerationOverride;
        this.extraArgs = List.copyOf(builder.extraArgs);
    }

    public static Builder builder() {
        return new Builder();
    }

    public String kernelPath() {
        return kernelPath;
    }

    public String stubExePath() {
        return stubExePath;
    }

    public int memMb() {
        return memMb;
    }

    /** Resolved guest vCPU count actually passed to (or defaulted by) the kernel. */
    public int vcpus() {
        return vcpus;
    }

    /** Whether the kernel payload is the SMP-capable full-smp-arm64 profile. */
    public boolean smpKernel() {
        return smpKernel;
    }

    public RootMode rootMode() {
        return rootMode;
    }

    public Path ephemeralRootDir() {
        return ephemeralRootDir;
    }

    public Path ubd0Path() {
        return ubd0Path;
    }

    public Path credsHostfsDir() {
        return credsHostfsDir;
    }

    /** Optional hostfs directory shared with the isolated host Vulkan backend for bulk transfers. */
    public Path gpuHostfsDir() {
        return gpuHostfsDir;
    }

    /** Optional hostfs directory exposing {@code display.shm} to the guest display relay. */
    public Path displayHostfsDir() {
        return displayHostfsDir;
    }

    public String umInitPath() {
        return umInitPath;
    }

    public Path runtimeDir() {
        return runtimeDir;
    }

    public int controlInFd() {
        return controlInFd;
    }

    public int controlOutFd() {
        return controlOutFd;
    }

    /** True iff GPU acceleration was explicitly enabled for this UML launch. */
    public boolean gpuAccelerationEnabled() {
        return Boolean.TRUE.equals(gpuAccelerationOverride);
    }

    /** True iff GPU acceleration was explicitly disabled ({@code orchestella.gpu=0}). */
    public boolean gpuAccelerationExplicitlyDisabled() {
        return Boolean.FALSE.equals(gpuAccelerationOverride);
    }

    public List<String> extraArgs() {
        return extraArgs;
    }

    /**
     * Single validation point mapping the requested guest CPU count to the effective vCPU
     * count for one kernel payload profile. A UP kernel always resolves to 1 regardless of
     * the request; an SMP kernel clamps the request to {@link #MAX_SMP_VCPUS} (matching the
     * kernel's own {@code uml_ncpus_setup()} clamp against {@code CONFIG_NR_CPUS}) and
     * refuses requests below {@link #MIN_SMP_VCPUS} because the fixed payload cannot run a
     * working userspace on a single CPU. A null request resolves to {@link #DEFAULT_VCPUS},
     * which is only meaningful for the UP profile — an SMP launch without an explicit
     * request is a caller bug and is rejected.
     */
    public static int resolveVcpus(boolean smpKernel, Integer requestedVcpus) {
        int requested = requestedVcpus == null ? DEFAULT_VCPUS : requestedVcpus.intValue();
        if (requested < 1) {
            throw new IllegalArgumentException(
                    "requested vcpus must be >= " + DEFAULT_VCPUS + ", got: " + requested);
        }
        if (smpKernel && requested < MIN_SMP_VCPUS) {
            throw new IllegalArgumentException(
                    "the full-smp-arm64 payload needs >= " + MIN_SMP_VCPUS
                            + " vCPUs for a working userspace boot; requested: " + requested);
        }
        return smpKernel ? Math.min(requested, MAX_SMP_VCPUS) : DEFAULT_VCPUS;
    }

    /** Builds the shell-free kernel command line arguments. */
    public List<String> argv() {
        List<String> args = new ArrayList<>(18 + extraArgs.size());
        args.add(kernelPath);
        args.add("mem=" + memMb + "M");
        if (smpKernel) {
            // W02·03 device evidence: without ncpus= the full-smp payload brings up every
            // host CPU it can see (measured 7 online on the 4 KB candidate), so a 1-vCPU
            // request MUST carry an explicit ncpus=1 — the face-channel "omit the knob for
            // one vCPU" rule only holds for the UP kernel, which must never see the knob.
            args.add("ncpus=" + vcpus);
        }
        args.add("rw");
        args.add("loglevel=3");
        args.add("con=null");
        args.add("ssl=null");
        args.add("con0=fd:0,fd:1");
        args.add("ssl0=fd:" + controlInFd + ",fd:" + controlOutFd);
        args.add("seccomp=on");
        args.add("panic=1");
        args.add("stub_exe=" + stubExePath);
        if (ubd0Path != null) {
            args.add("ubd0=" + ubd0Path.toAbsolutePath());
        }
        if (rootMode == RootMode.EXT4_UBD) {
            args.add("umroot=/dev/ubda");
            args.add("umrootfstype=ext4");
        } else {
            args.add("umroot=" + ephemeralRootDir.toAbsolutePath());
            args.add("umrootfstype=hostfs");
        }
        if (credsHostfsDir != null) {
            args.add("um.creds=" + credsHostfsDir.toAbsolutePath());
        }
        if (gpuHostfsDir != null) {
            args.add("um.gpuhfs=" + gpuHostfsDir.toAbsolutePath());
        }
        if (displayHostfsDir != null) {
            args.add("um.disphfs=" + displayHostfsDir.toAbsolutePath());
        }
        if (umInitPath != null) {
            args.add("uminit=" + umInitPath);
        }
        args.add("um.standalone=1");
        if (Boolean.FALSE.equals(gpuAccelerationOverride)) {
            args.add(KERNEL_ARG_GPU_DISABLED);
        } else if (Boolean.TRUE.equals(gpuAccelerationOverride)) {
            args.add(KERNEL_ARG_GPU_ENABLED);
        }
        args.addAll(extraArgs);
        return Collections.unmodifiableList(args);
    }

    /** Builds the minimal host process environment for UML. */
    public Map<String, String> environment() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("TMPDIR", runtimeDir.resolve("tmp").toAbsolutePath().toString());
        env.put("HOME", runtimeDir.toAbsolutePath().toString());
        env.put("PATH", DEFAULT_PATH);
        if (Boolean.FALSE.equals(gpuAccelerationOverride)) {
            env.put(ENV_GPU_DISABLED, "1");
        }
        return Collections.unmodifiableMap(env);
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    public static final class Builder {
        private String kernelPath;
        private String stubExePath;
        private int memMb = DEFAULT_MEMORY_MB;
        private int vcpus = DEFAULT_VCPUS;
        private boolean smpKernel = false;
        private RootMode rootMode = RootMode.HOSTFS;
        private Path ephemeralRootDir;
        private Path ubd0Path;
        private Path credsHostfsDir;
        private Path gpuHostfsDir;
        private Path displayHostfsDir;
        private String umInitPath;
        private Path runtimeDir;
        private int controlInFd = DEFAULT_CONTROL_IN_FD;
        private int controlOutFd = DEFAULT_CONTROL_OUT_FD;
        private Boolean gpuAccelerationOverride;
        private List<String> extraArgs = List.of();

        private Builder() {}

        public Builder kernelPath(String kernelPath) {
            this.kernelPath = kernelPath;
            return this;
        }

        public Builder stubExePath(String stubExePath) {
            this.stubExePath = stubExePath;
            return this;
        }

        public Builder memMb(int memMb) {
            this.memMb = memMb;
            return this;
        }

        /** Sets the resolved guest vCPU count; must be 1 for an UP kernel payload. */
        public Builder vcpus(int vcpus) {
            this.vcpus = vcpus;
            return this;
        }

        /** Marks the kernel payload as the SMP-capable full-smp-arm64 profile. */
        public Builder smpKernel(boolean smpKernel) {
            this.smpKernel = smpKernel;
            return this;
        }

        public Builder rootMode(RootMode rootMode) {
            this.rootMode = rootMode;
            return this;
        }

        public Builder ephemeralRootDir(Path ephemeralRootDir) {
            this.ephemeralRootDir = ephemeralRootDir;
            return this;
        }

        public Builder ubd0Path(Path ubd0Path) {
            this.ubd0Path = ubd0Path;
            return this;
        }

        public Builder credsHostfsDir(Path credsHostfsDir) {
            this.credsHostfsDir = credsHostfsDir;
            return this;
        }

        /** Optional hostfs bulk-transfer directory emitted as {@code um.gpuhfs=<absPath>}. */
        public Builder gpuHostfsDir(Path gpuHostfsDir) {
            this.gpuHostfsDir = gpuHostfsDir;
            return this;
        }

        /** Optional hostfs SHM display directory emitted as {@code um.disphfs=<absPath>}. */
        public Builder displayHostfsDir(Path displayHostfsDir) {
            this.displayHostfsDir = displayHostfsDir;
            return this;
        }

        public Builder umInitPath(String umInitPath) {
            this.umInitPath = umInitPath;
            return this;
        }

        public Builder runtimeDir(Path runtimeDir) {
            this.runtimeDir = runtimeDir;
            return this;
        }

        public Builder controlInFd(int controlInFd) {
            this.controlInFd = controlInFd;
            return this;
        }

        public Builder controlOutFd(int controlOutFd) {
            this.controlOutFd = controlOutFd;
            return this;
        }

        /**
         * Configures explicit Guest GPU policy on the kernel command line: {@code false} emits
         * {@link #KERNEL_ARG_GPU_DISABLED} ({@code orchestella.gpu=0}) and {@code true} emits
         * {@link #KERNEL_ARG_GPU_ENABLED} ({@code orchestella.gpu=1}). Leaving this unset omits
         * the argument for backward compatibility with legacy callers.
         */
        public Builder gpuAccelerationEnabled(boolean gpuAccelerationEnabled) {
            this.gpuAccelerationOverride = gpuAccelerationEnabled;
            return this;
        }

        public Builder extraArgs(List<String> extraArgs) {
            this.extraArgs = extraArgs == null ? List.of() : List.copyOf(extraArgs);
            return this;
        }

        public UmlLaunchSpec build() {
            return new UmlLaunchSpec(this);
        }
    }
}
