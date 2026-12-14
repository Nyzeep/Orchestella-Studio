package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry;
import io.github.nyzeep.orchestella.runtime.distro.DistroManifest;
import io.github.nyzeep.orchestella.runtime.engineqemu.EmbeddedProvisionInput;
import io.github.nyzeep.orchestella.runtime.engineqemu.RuntimeArtifactManifest;
import io.github.nyzeep.orchestella.runtime.engineqemu.RuntimeAssetInstaller;
import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Prepares the verified QEMU runtime payload in private storage before a
 * launch: extracts the manifest-verified kernel and initramfs (policy section
 * 5: digest verification before anything becomes usable), derives the
 * embedded-provision initramfs (verified base + gzipped cpio input segment
 * carrying this instance's rootfs tarball and bridge token), and exposes the
 * launch paths. Nothing here executes QEMU.
 */
public final class QemuRuntimeBootstrapper {
    /** Opener seam so tests can prove the credentials-only path never touches the tarball. */
    @FunctionalInterface
    interface RootfsStreamOpener {
        InputStream open(Path path) throws IOException;
    }

    /** Launch paths for one instance. */
    public static final class RuntimePaths {
        public final Path kernel;
        public final Path initramfs;
        public final Path rootVolume;

        RuntimePaths(Path kernel, Path initramfs, Path rootVolume) {
            this.kernel = kernel;
            this.initramfs = initramfs;
            this.rootVolume = rootVolume;
        }
    }

    private final RuntimeArtifactManifest manifest;
    private final java.util.function.Function<String, InputStream> assetStreams;
    private final java.util.function.Function<String, InputStream> resourceStreams;
    private final Path runtimeDir;
    private final Path distroInputsDir;
    private final java.util.List<DistroManifest> distroManifests;
    private final RootfsStreamOpener rootfsStreams;
    /** Non-fatal degradation sink; never fails a launch (production wires it to the timeline). */
    private final java.util.function.Consumer<String> degradations;
    private byte[] terminalProgram;

    void includeTerminalProgram(byte[] verifiedProgram) {
        terminalProgram = verifiedProgram;
    }

    public QemuRuntimeBootstrapper(RuntimeArtifactManifest manifest,
            java.util.function.Function<String, InputStream> assetStreams,
            java.util.function.Function<String, InputStream> resourceStreams,
            Path runtimeDir, Path distroInputsDir) {
        this(manifest, assetStreams, resourceStreams, runtimeDir, distroInputsDir,
                DistroCatalogRegistry.createDefault().listAll());
    }

    /** Supplies a versioned, trusted manifest catalog; never derive it from downloaded files. */
    public QemuRuntimeBootstrapper(RuntimeArtifactManifest manifest,
            java.util.function.Function<String, InputStream> assetStreams,
            java.util.function.Function<String, InputStream> resourceStreams,
            Path runtimeDir, Path distroInputsDir, java.util.List<DistroManifest> distroManifests) {
        this(manifest, assetStreams, resourceStreams, runtimeDir, distroInputsDir, distroManifests,
                Files::newInputStream);
    }

    /** Launcher seam: reports non-fatal degradations such as an absent {@code proxy_relay} payload. */
    QemuRuntimeBootstrapper(RuntimeArtifactManifest manifest,
            java.util.function.Function<String, InputStream> assetStreams,
            java.util.function.Function<String, InputStream> resourceStreams,
            Path runtimeDir, Path distroInputsDir,
            java.util.function.Consumer<String> degradations) {
        this(manifest, assetStreams, resourceStreams, runtimeDir, distroInputsDir,
                DistroCatalogRegistry.createDefault().listAll(), Files::newInputStream, degradations);
    }

    /** Test seam: an opener that must never be called on the credentials-only path. */
    QemuRuntimeBootstrapper(RuntimeArtifactManifest manifest,
            java.util.function.Function<String, InputStream> assetStreams,
            java.util.function.Function<String, InputStream> resourceStreams,
            Path runtimeDir, Path distroInputsDir, java.util.List<DistroManifest> distroManifests,
            RootfsStreamOpener rootfsStreams) {
        this(manifest, assetStreams, resourceStreams, runtimeDir, distroInputsDir, distroManifests,
                rootfsStreams, note -> {});
    }

    QemuRuntimeBootstrapper(RuntimeArtifactManifest manifest,
            java.util.function.Function<String, InputStream> assetStreams,
            java.util.function.Function<String, InputStream> resourceStreams,
            Path runtimeDir, Path distroInputsDir, java.util.List<DistroManifest> distroManifests,
            RootfsStreamOpener rootfsStreams,
            java.util.function.Consumer<String> degradations) {
        this.manifest = Objects.requireNonNull(manifest, "manifest");
        this.assetStreams = Objects.requireNonNull(assetStreams, "assetStreams");
        this.resourceStreams = Objects.requireNonNull(resourceStreams, "resourceStreams");
        this.runtimeDir = Objects.requireNonNull(runtimeDir, "runtimeDir");
        this.distroInputsDir = Objects.requireNonNull(distroInputsDir, "distroInputsDir");
        this.distroManifests = java.util.List.copyOf(distroManifests);
        this.rootfsStreams = Objects.requireNonNull(rootfsStreams, "rootfsStreams");
        this.degradations = Objects.requireNonNull(degradations, "degradations");
    }

    public RuntimePaths bootstrap(String rootfsFileName, String bridgeToken, Path instanceRootVolume)
            throws IOException {
        return bootstrap(rootfsFileName, bridgeToken, null, instanceRootVolume);
    }

    public RuntimePaths bootstrap(
            String rootfsFileName, String bridgeToken, String guestPassword, Path instanceRootVolume)
            throws IOException {
        return bootstrap(rootfsFileName, bridgeToken, guestPassword, instanceRootVolume, null, null, null);
    }

    public RuntimePaths bootstrap(
            String rootfsFileName,
            String bridgeToken,
            String guestPassword,
            Path instanceRootVolume,
            String mirrorConfigFileName,
            byte[] mirrorConfigFileContent,
            byte[] firstBootScript)
            throws IOException {
        return bootstrap(rootfsFileName, bridgeToken, guestPassword, instanceRootVolume,
                mirrorConfigFileName, mirrorConfigFileContent, firstBootScript, null, null, false);
    }

    public RuntimePaths bootstrap(
            String rootfsFileName,
            String bridgeToken,
            String guestPassword,
            Path instanceRootVolume,
            String mirrorConfigFileName,
            byte[] mirrorConfigFileContent,
            byte[] firstBootScript,
            String hostname,
            String guestUser,
            boolean hasSudo)
            throws IOException {
        return bootstrap(rootfsFileName, bridgeToken, guestPassword, instanceRootVolume,
                mirrorConfigFileName, mirrorConfigFileContent, firstBootScript,
                hostname, guestUser, hasSudo, null);
    }

    /** Optional launch timeline; {@code null} keeps stage recording disabled. */
    public RuntimePaths bootstrap(
            String rootfsFileName,
            String bridgeToken,
            String guestPassword,
            Path instanceRootVolume,
            String mirrorConfigFileName,
            byte[] mirrorConfigFileContent,
            byte[] firstBootScript,
            String hostname,
            String guestUser,
            boolean hasSudo,
            LaunchTimeline timeline)
            throws IOException {
        return bootstrap(rootfsFileName, bridgeToken, guestPassword, instanceRootVolume,
                mirrorConfigFileName, mirrorConfigFileContent, firstBootScript,
                hostname, guestUser, hasSudo, timeline, false);
    }

    /**
     * Bootstraps launch inputs, optionally for an instance whose guest root volume already
     * reports {@code provisioning_version=1}. The credentials-only path must not open the
     * distribution tarball; callers remain responsible for producing trustworthy evidence.
     */
    public RuntimePaths bootstrap(
            String rootfsFileName,
            String bridgeToken,
            String guestPassword,
            Path instanceRootVolume,
            String mirrorConfigFileName,
            byte[] mirrorConfigFileContent,
            byte[] firstBootScript,
            String hostname,
            String guestUser,
            boolean hasSudo,
            LaunchTimeline timeline,
            boolean credentialsOnly)
            throws IOException {
        String validatedHostname = hostname == null ? null
                : io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig.normalizeHostname(hostname);
        if (guestUser != null && !io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig.isValidUsername(guestUser)) {
            throw new IllegalArgumentException("invalid guest username");
        }
        Objects.requireNonNull(instanceRootVolume, "instanceRootVolume");
        if (!Files.isRegularFile(instanceRootVolume)) {
            throw new IOException("root-volume-missing");
        }
        DistroManifest distroManifest = requireDistroManifest(rootfsFileName);
        Path rootfsPath = distroInputsDir.resolve(rootfsFileName);
        if (!credentialsOnly) {
            // Stat and size checks are part of the full path. An already provisioned
            // instance must neither open nor depend on the downloaded tarball being present.
            if (!Files.isRegularFile(rootfsPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("rootfs-file-missing");
            }
            distroManifest.requireExpectedSize(Files.size(rootfsPath));
        }
        RuntimeAssetInstaller installer = new RuntimeAssetInstaller();
        // W1-04 (R-08): phase baselines measure only the full assembly path (the
        // 3.45–10.51 s first-provision branch); the credentials-only fast path is
        // ~90 ms end to end and stays out of the diagnostics.
        boolean measurePhases = timeline != null && !credentialsOnly;
        long assetsStart = System.nanoTime();
        Path kernel = installer.install(manifest, "Image",
                () -> assetStreams.apply("Image"), runtimeDir);
        Path baseInitramfs = installer.install(manifest, "initramfs.cpio.gz",
                () -> resourceStreams.apply("initramfs.cpio.gz"), runtimeDir);
        if (timeline != null) timeline.mark(LaunchTimeline.Stage.ASSETS_VERIFIED);
        if (measurePhases) timeline.notePhase("assets-verify", elapsedMs(assetsStart));

        long guestPayloadStart = System.nanoTime();
        byte[] guestInit = null;
        try (InputStream in = resourceStreams.apply("guest_init")) {
            if (in != null) {
                guestInit = readGuestScript(in);
            }
        } catch (Exception failure) {
            throw new IOException("guest-init-unavailable", failure);
        }

        byte[] proxyRelay = null;
        try (InputStream in = resourceStreams.apply("proxy_relay")) {
            if (in == null) {
                // An absent payload is tolerated (fixtures and stripped builds report null), but it
                // is not silent any more: the guest then boots without its outbound proxy.
                degradations.accept("proxy-relay-absent");
            } else {
                proxyRelay = readGuestScript(in);
            }
        } catch (IOException | RuntimeException failure) {
            // Unreadable or oversized payload is a packaging defect, not an optional absence.
            degradations.accept("proxy-relay-unreadable: " + failure);
            throw new IOException("proxy-relay-unavailable", failure);
        }
        if (measurePhases) timeline.notePhase("guest-payload", elapsedMs(guestPayloadStart));

        // The manifest is the trust anchor; observed download metadata is used only for comparison.
        long rootfsSize = distroManifest.sizeBytes();
        Path initramfs = runtimeDir.resolve("initramfs-embedded.cpio.gz");
        Path partial = runtimeDir.resolve("initramfs-embedded.cpio.gz.partial");
        try {
            long baseCopyStart = System.nanoTime();
            try (InputStream base = Files.newInputStream(baseInitramfs)) {
                Files.copy(base, partial);
            }
            if (measurePhases) timeline.notePhase("base-copy", elapsedMs(baseCopyStart));
            long segmentStart = System.nanoTime();
            if (credentialsOnly) {
                try (java.io.OutputStream out = Files.newOutputStream(partial,
                        java.nio.file.StandardOpenOption.APPEND)) {
                    EmbeddedProvisionInput.writeCredentialsOnlySegment(
                            rootfsSize,
                            rootfsFileName,
                            bridgeToken,
                            guestPassword,
                            guestInit,
                            proxyRelay,
                            validatedHostname,
                            guestUser,
                            hasSudo,
                            mirrorConfigFileName,
                            mirrorConfigFileContent,
                            firstBootScript,
                            distroManifest.sha256(),
                            out);
                }
            } else {
                try (InputStream rootfsIn = rootfsStreams.open(rootfsPath);
                     java.io.OutputStream out = Files.newOutputStream(partial,
                             java.nio.file.StandardOpenOption.APPEND)) {
                    EmbeddedProvisionInput.writeSegment(
                            rootfsIn,
                            rootfsSize,
                            rootfsFileName,
                            bridgeToken,
                            guestPassword,
                            guestInit,
                            proxyRelay,
                            validatedHostname,
                            guestUser,
                            hasSudo,
                            mirrorConfigFileName,
                            mirrorConfigFileContent,
                            firstBootScript,
                            distroManifest.sha256(),
                            out);
                }
            }
            if (terminalProgram != null) {
                java.io.ByteArrayOutputStream segment = new java.io.ByteArrayOutputStream();
                EmbeddedProvisionInput.writeTerminalSegment(terminalProgram, segment);
                if (credentialsOnly && Files.size(partial) - Files.size(baseInitramfs) + segment.size()
                        > EmbeddedProvisionInput.CREDENTIALS_ONLY_MAX_BYTES) {
                    // Optional PTYs must not break the existing bounded boot path.
                    degradations.accept("terminal-pty-skipped-size");
                } else {
                    try (java.io.OutputStream out = Files.newOutputStream(partial,
                            java.nio.file.StandardOpenOption.APPEND)) {
                        segment.writeTo(out);
                    }
                }
            }
            if (measurePhases) timeline.notePhase("segment-write", elapsedMs(segmentStart));
            long moveStart = System.nanoTime();
            if (credentialsOnly
                    && Files.size(partial) - Files.size(baseInitramfs)
                            > EmbeddedProvisionInput.CREDENTIALS_ONLY_MAX_BYTES) {
                throw new IOException("credentials-only-initramfs-too-large");
            }
            Files.move(partial, initramfs, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            if (measurePhases) timeline.notePhase("atomic-move", elapsedMs(moveStart));
        } catch (IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(partial);
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
        if (timeline != null) {
            timeline.markInitramfsBuilt(credentialsOnly ? 0L : rootfsSize, Files.size(initramfs));
        }
        return new RuntimePaths(kernel, initramfs, instanceRootVolume);
    }

    /** Phase baselines only cover the full assembly path (see bootstrap). */
    private static long elapsedMs(long startedAt) {
        return Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
    }

    private static byte[] readGuestScript(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (count == 0) {
                int value = input.read();
                if (value == -1) break;
                if (output.size() >= 1024 * 1024) throw new IOException("guest-script-too-large");
                output.write(value);
            } else {
                if (count > 1024 * 1024 - output.size()) throw new IOException("guest-script-too-large");
                output.write(buffer, 0, count);
            }
        }
        return output.toByteArray();
    }

    private DistroManifest requireDistroManifest(String rootfsFileName) throws IOException {
        if (rootfsFileName == null || !rootfsFileName.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IOException("rootfs-manifest-unknown");
        }
        DistroManifest selected = null;
        for (DistroManifest candidate : distroManifests) {
            if (candidate.rootfsFileName().equals(rootfsFileName)) {
                if (selected != null) {
                    throw new IOException("rootfs-manifest-ambiguous");
                }
                selected = candidate;
            }
        }
        if (selected == null) {
            throw new IOException("rootfs-manifest-unknown");
        }
        return selected;
    }
}
