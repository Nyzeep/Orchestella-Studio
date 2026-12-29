package io.github.nyzeep.orchestella.runtime.instance;

import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.BiPredicate;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Manages storage operations for Full Linux instances: disk expansion with space preflight
 * and one-way export backups to directories or archive streams (ADR-0007).
 */
public final class InstanceStorageManager {

    /** Upper bound for the metadata entry; real metadata is a few hundred bytes. */
    private static final long MAX_METADATA_ENTRY_BYTES = 1024L * 1024L;
    /** Upper bound for the SHA256SUMS entry; real manifests are a few hundred bytes. */
    private static final long MAX_CHECKSUMS_ENTRY_BYTES = 64L * 1024L;
    /** Minimum usable free space margin required before streaming an archive import. */
    public static final long DEFAULT_IMPORT_FREE_MARGIN_BYTES = 64L * 1024L * 1024L;
    /** Preserved audit/handoff keys in Instance extraMetadata (schema v1 compatible). */
    public static final String META_IMPORT_SOURCE_INSTANCE_ID = "import.sourceInstanceId";
    public static final String META_IMPORT_SOURCE_VOLUME_SHA256 = "import.sourceVolumeSha256";
    public static final String META_MIGRATION_SOURCE = "migration.source";
    public static final String META_MIGRATION_PENDING = "migration.pending";
    public static final String META_MIGRATION_VOLUME_STATE = "migration.volumeState";
    public static final String MIGRATION_SOURCE_UML_FULL = "uml-full-smp-arm64";
    public static final String MIGRATION_PENDING_UML_FULL_TO_QEMU = "uml-full-to-qemu";
    private static final String EMPTY_V2_SIGNATURE = "ORCHESTELLA_EMPTY_ROOT_VOLUME_V2";

    /** Explicit caller-controlled import options; migration is strictly opt-in. */
    public static final class ImportOptions {
        private final String targetInstanceId;
        private final boolean migrateUmlFullToQemu;
        private final BooleanSupplier cancelled;
        private final long minimumFreeMarginBytes;
        private final BiPredicate<String, String> migrationCheck;

        private ImportOptions(
                String targetInstanceId,
                boolean migrateUmlFullToQemu,
                BooleanSupplier cancelled,
                long minimumFreeMarginBytes) {
            this(targetInstanceId, migrateUmlFullToQemu, cancelled, minimumFreeMarginBytes, (id, version) -> true);
        }

        private ImportOptions(String targetInstanceId, boolean migrateUmlFullToQemu,
                BooleanSupplier cancelled, long minimumFreeMarginBytes, BiPredicate<String, String> migrationCheck) {
            this.migrationCheck = migrationCheck;
            this.targetInstanceId = targetInstanceId;
            this.migrateUmlFullToQemu = migrateUmlFullToQemu;
            this.cancelled = cancelled != null ? cancelled : () -> false;
            this.minimumFreeMarginBytes = Math.max(0L, minimumFreeMarginBytes);
        }

        public static ImportOptions defaults() {
            return new ImportOptions(null, false, null, DEFAULT_IMPORT_FREE_MARGIN_BYTES);
        }

        public static ImportOptions of(
                String targetInstanceId,
                boolean migrateUmlFullToQemu,
                BooleanSupplier cancelled,
                long minimumFreeMarginBytes) {
            return new ImportOptions(
                    targetInstanceId, migrateUmlFullToQemu, cancelled, minimumFreeMarginBytes);
        }

        public String targetInstanceId() { return targetInstanceId; }
        public boolean migrateUmlFullToQemu() { return migrateUmlFullToQemu; }
        public ImportOptions withMigrationCheck(BiPredicate<String, String> check) {
            return new ImportOptions(targetInstanceId, migrateUmlFullToQemu, cancelled,
                    minimumFreeMarginBytes, migrationCheck.and(check));
        }
        public BooleanSupplier cancelled() { return cancelled; }
        public long minimumFreeMarginBytes() { return minimumFreeMarginBytes; }
    }

    private InstanceStorageManager() {}

    /**
     * Rejects exports of instances whose disk may be mutating.
     *
     * <p>Callers that open or truncate a destination stream must invoke this before touching the
     * destination, so a rejected export does not destroy a previously good backup document.
     */
    public static void requireExportable(InstanceLifecycle.Instance instance) {
        Objects.requireNonNull(instance, "instance");
        if (instance.state() == InstanceLifecycle.State.RUNNING) {
            throw new IllegalStateException("cannot export a RUNNING instance");
        }
        if (instance.state() == InstanceLifecycle.State.PROVISIONING) {
            throw new IllegalStateException("cannot export a PROVISIONING instance");
        }
    }

    /**
     * Builds the export metadata shared by every export path (directory, archive, SAF).
     * Keeps hostname/user/sudo/hardware and observed provisioning evidence in the bundle.
     */
    public static StorageContract.InstanceExportMetadata createExportMetadata(
            InstanceLifecycle.Instance instance,
            long volumeSizeBytes,
            String volumeSha256,
            Clock clock) {
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(volumeSha256, "volumeSha256");
        Objects.requireNonNull(clock, "clock");
        InstanceLifecycle.ProvisioningEvidence evidence = instance.provisioningEvidence();
        StorageContract.ProvisioningEvidenceMetadata exportEvidence = evidence == null
                ? null
                : new StorageContract.ProvisioningEvidenceMetadata(
                        evidence.markerVersion(), evidence.rootfsSha256(), evidence.recordedAtMillis());
        return new StorageContract.InstanceExportMetadata(
                instance.id(),
                instance.distro().id(),
                instance.distro().version(),
                instance.runtimeClass().name(),
                instance.state().name(),
                volumeSizeBytes,
                volumeSha256,
                instance.createdAtMillis(),
                instance.updatedAtMillis(),
                clock.millis(),
                instance.hostname(),
                instance.defaultUser(),
                instance.hasSudo(),
                instance.hardwareConfig(),
                exportEvidence,
                instance.executionIdentity(),
                instance.kernelProfile());
    }

    /**
     * Expands the raw root-volume disk image of an instance to {@code targetSizeBytes}.
     *
     * <p>Preflight checks verify available host storage space to prevent ENOSPC overcommit.
     * Disk shrinking is strictly rejected. Only non-running instances may be resized.
     *
     * @param instance instance whose root volume is to be resized
     * @param targetSizeBytes target volume size in bytes (must be strictly greater than current size)
     * @param spaceChecker seam for checking available host storage space
     * @throws IOException on I/O error or if host storage space is insufficient
     * @throws IllegalStateException if instance is currently RUNNING or PROVISIONING
     * @throws IllegalArgumentException if target size is not greater than current size
     */
    public static void resizeRootVolume(
            InstanceLifecycle.Instance instance,
            long targetSizeBytes,
            StorageContract.StorageSpaceChecker spaceChecker) throws IOException {
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(spaceChecker, "spaceChecker");

        if (instance.state() == InstanceLifecycle.State.RUNNING) {
            throw new IllegalStateException("cannot resize disk of a RUNNING instance");
        }
        if (instance.state() == InstanceLifecycle.State.PROVISIONING) {
            throw new IllegalStateException("cannot resize disk of a PROVISIONING instance");
        }

        Path volumePath = instance.rootVolume();
        if (!Files.isRegularFile(volumePath)) {
            throw new IOException("root volume file does not exist: " + volumePath);
        }
        ExecutionPolicyContract.PreflightVerdict formatConflict =
                ExecutionPolicyContract.detectVolumeFormatConflict(
                        volumePath, instance.executionIdentity().volumeFormat());
        if (formatConflict != null) {
            throw new IOException(
                    "Refusing disk resize [" + formatConflict.code() + "]: " + formatConflict.detail());
        }

        long currentSizeBytes = Files.size(volumePath);
        StorageContract.DiskResizeSpec.validate(currentSizeBytes, targetSizeBytes);
        StorageContract.StoragePreflight.checkResizeSpace(spaceChecker, volumePath, currentSizeBytes, targetSizeBytes);

        try (RandomAccessFile raf = new RandomAccessFile(volumePath.toFile(), "rw")) {
            raf.setLength(targetSizeBytes);
        }
    }

    /**
     * Exports an instance (root-volume.raw, instance-metadata.json, and SHA256SUMS) to a directory.
     *
     * @param instance instance to export
     * @param destinationDirectory target directory
     * @param spaceChecker seam for checking available destination storage space
     * @param clock clock for timestamps
     * @return export metadata
     * @throws IOException on I/O failure or insufficient destination space
     * @throws IllegalStateException if instance is RUNNING or PROVISIONING
     */
    public static StorageContract.InstanceExportMetadata exportToDirectory(
            InstanceLifecycle.Instance instance,
            Path destinationDirectory,
            StorageContract.StorageSpaceChecker spaceChecker,
            Clock clock) throws IOException {
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(destinationDirectory, "destinationDirectory");
        Objects.requireNonNull(spaceChecker, "spaceChecker");
        Objects.requireNonNull(clock, "clock");

        requireExportable(instance);

        Path volumePath = instance.rootVolume();
        if (!Files.isRegularFile(volumePath)) {
            throw new IOException("root volume file does not exist: " + volumePath);
        }

        long volumeSize = Files.size(volumePath);
        Files.createDirectories(destinationDirectory);
        // Preflight destination storage space (volume size + 2MB safety margin for metadata)
        StorageContract.StoragePreflight.checkCreationSpace(
                spaceChecker, destinationDirectory, volumeSize + 2L * 1024L * 1024L);

        Path targetVolume = destinationDirectory.resolve(StorageContract.ROOT_VOLUME_FILE_NAME);
        MessageDigest volumeDigest = createSha256Digest();

        byte[] buffer = new byte[65536];
        try (InputStream in = Files.newInputStream(volumePath);
                OutputStream out = Files.newOutputStream(
                        targetVolume,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                volumeDigest.update(buffer, 0, read);
                out.write(buffer, 0, read);
            }
        }
        String volumeSha256 = StorageContract.bytesToHex(volumeDigest.digest());

        StorageContract.InstanceExportMetadata metadata =
                createExportMetadata(instance, volumeSize, volumeSha256, clock);

        Path metadataPath = destinationDirectory.resolve(StorageContract.METADATA_FILE_NAME);
        String metadataJson = metadata.toJson();
        Files.write(metadataPath, metadataJson.getBytes(StandardCharsets.UTF_8));

        String metadataSha256 = StorageContract.sha256Hex(metadataJson.getBytes(StandardCharsets.UTF_8));

        Map<String, String> checksumEntries = new LinkedHashMap<>();
        checksumEntries.put(StorageContract.ROOT_VOLUME_FILE_NAME, volumeSha256);
        checksumEntries.put(StorageContract.METADATA_FILE_NAME, metadataSha256);
        StorageContract.ChecksumManifest manifest = new StorageContract.ChecksumManifest(checksumEntries);

        Path checksumPath = destinationDirectory.resolve(StorageContract.CHECKSUMS_FILE_NAME);
        Files.write(checksumPath, manifest.format().getBytes(StandardCharsets.UTF_8));

        return metadata;
    }

    /**
     * Exports an instance into an archive output stream in ZIP format.
     *
     * <p>The ZIP stream contains:
     * <ol>
     *   <li>{@value StorageContract#ROOT_VOLUME_FILE_NAME}</li>
     *   <li>{@value StorageContract#METADATA_FILE_NAME}</li>
     *   <li>{@value StorageContract#CHECKSUMS_FILE_NAME}</li>
     * </ol>
     *
     * @param instance instance to export
     * @param destinationStream destination output stream
     * @param clock clock for timestamps
     * @return export metadata
     * @throws IOException on I/O error
     * @throws IllegalStateException if instance is RUNNING or PROVISIONING
     */
    public static StorageContract.InstanceExportMetadata exportToArchive(
            InstanceLifecycle.Instance instance,
            OutputStream destinationStream,
            Clock clock) throws IOException {
        return exportToArchive(instance, destinationStream, clock, null);
    }

    public static StorageContract.InstanceExportMetadata exportToArchive(
            InstanceLifecycle.Instance instance,
            OutputStream destinationStream,
            Clock clock,
            BooleanSupplier cancelled) throws IOException {
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(destinationStream, "destinationStream");
        Objects.requireNonNull(clock, "clock");
        BooleanSupplier cancelCheck = cancelled != null ? cancelled : () -> false;

        requireExportable(instance);

        Path volumePath = instance.rootVolume();
        if (!Files.isRegularFile(volumePath)) {
            throw new IOException("root volume file does not exist: " + volumePath);
        }

        long volumeSize = Files.size(volumePath);
        ZipOutputStream zip = new ZipOutputStream(destinationStream);

        // 1. Stream root-volume.raw into ZIP entry and compute SHA-256
        ZipEntry volumeEntry = new ZipEntry(StorageContract.ROOT_VOLUME_FILE_NAME);
        zip.putNextEntry(volumeEntry);

        MessageDigest volumeDigest = createSha256Digest();
        byte[] buffer = new byte[65536];
        try (InputStream in = Files.newInputStream(volumePath)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (cancelCheck.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    throw new IOException("archive export cancelled");
                }
                volumeDigest.update(buffer, 0, read);
                zip.write(buffer, 0, read);
            }
        }
        zip.closeEntry();
        String volumeSha256 = StorageContract.bytesToHex(volumeDigest.digest());

        // 2. Write instance-metadata.json
        StorageContract.InstanceExportMetadata metadata =
                createExportMetadata(instance, volumeSize, volumeSha256, clock);

        byte[] metadataBytes = metadata.toJson().getBytes(StandardCharsets.UTF_8);
        String metadataSha256 = StorageContract.sha256Hex(metadataBytes);

        ZipEntry metadataEntry = new ZipEntry(StorageContract.METADATA_FILE_NAME);
        zip.putNextEntry(metadataEntry);
        zip.write(metadataBytes);
        zip.closeEntry();

        // 3. Write SHA256SUMS
        Map<String, String> checksumEntries = new LinkedHashMap<>();
        checksumEntries.put(StorageContract.ROOT_VOLUME_FILE_NAME, volumeSha256);
        checksumEntries.put(StorageContract.METADATA_FILE_NAME, metadataSha256);
        StorageContract.ChecksumManifest manifest = new StorageContract.ChecksumManifest(checksumEntries);

        byte[] checksumBytes = manifest.format().getBytes(StandardCharsets.UTF_8);
        ZipEntry checksumEntry = new ZipEntry(StorageContract.CHECKSUMS_FILE_NAME);
        zip.putNextEntry(checksumEntry);
        zip.write(checksumBytes);
        zip.closeEntry();

        zip.finish();
        zip.flush();

        return metadata;
    }

    /**
     * Verifies the integrity of an exported directory bundle.
     *
     * @param directory directory containing the exported files
     * @return verified export metadata
     * @throws IOException on verification failure or missing files
     */
    public static StorageContract.InstanceExportMetadata verifyDirectoryExport(Path directory) throws IOException {
        Objects.requireNonNull(directory, "directory");
        Path volumePath = directory.resolve(StorageContract.ROOT_VOLUME_FILE_NAME);
        Path metadataPath = directory.resolve(StorageContract.METADATA_FILE_NAME);
        Path checksumPath = directory.resolve(StorageContract.CHECKSUMS_FILE_NAME);

        if (!Files.isRegularFile(volumePath)) {
            throw new IOException("missing exported root-volume: " + volumePath);
        }
        if (!Files.isRegularFile(metadataPath)) {
            throw new IOException("missing exported metadata: " + metadataPath);
        }
        if (!Files.isRegularFile(checksumPath)) {
            throw new IOException("missing exported checksum manifest: " + checksumPath);
        }

        String checksumContent = new String(Files.readAllBytes(checksumPath), StandardCharsets.UTF_8);
        StorageContract.ChecksumManifest manifest = StorageContract.ChecksumManifest.parse(checksumContent);

        String expectedVolumeHash = manifest.getHash(StorageContract.ROOT_VOLUME_FILE_NAME);
        if (expectedVolumeHash == null) {
            throw new IOException("SHA256SUMS does not include root-volume.raw");
        }
        String actualVolumeHash;
        try (InputStream in = Files.newInputStream(volumePath)) {
            actualVolumeHash = StorageContract.sha256Hex(in);
        }
        if (!expectedVolumeHash.equalsIgnoreCase(actualVolumeHash)) {
            throw new IOException("root-volume.raw checksum mismatch: expected "
                    + expectedVolumeHash + ", got " + actualVolumeHash);
        }

        String expectedMetaHash = manifest.getHash(StorageContract.METADATA_FILE_NAME);
        if (expectedMetaHash == null) {
            throw new IOException("SHA256SUMS does not include instance-metadata.json");
        }
        String metadataContent = new String(Files.readAllBytes(metadataPath), StandardCharsets.UTF_8);
        String actualMetaHash = StorageContract.sha256Hex(metadataContent.getBytes(StandardCharsets.UTF_8));
        if (!expectedMetaHash.equalsIgnoreCase(actualMetaHash)) {
            throw new IOException("instance-metadata.json checksum mismatch: expected "
                    + expectedMetaHash + ", got " + actualMetaHash);
        }

        StorageContract.InstanceExportMetadata metadata =
                StorageContract.InstanceExportMetadata.fromJson(metadataContent);
        if (!metadata.sha256RootVolume().equalsIgnoreCase(actualVolumeHash)) {
            throw new IOException("metadata sha256RootVolume does not match volume hash");
        }

        return metadata;
    }

    /**
     * Verifies the integrity of an exported archive stream in ZIP format.
     *
     * @param archiveInputStream input stream containing the exported ZIP
     * @return verified export metadata
     * @throws IOException on verification failure
     */
    public static StorageContract.InstanceExportMetadata verifyArchiveExport(InputStream archiveInputStream)
            throws IOException {
        Objects.requireNonNull(archiveInputStream, "archiveInputStream");

        byte[] volumeBytes = null;
        String volumeSha256 = null;
        String metadataContent = null;
        String metadataSha256 = null;
        String checksumContent = null;

        try (ZipInputStream zip = new ZipInputStream(archiveInputStream)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] temp = new byte[8192];
                int read;
                while ((read = zip.read(temp)) != -1) {
                    buffer.write(temp, 0, read);
                }
                byte[] entryData = buffer.toByteArray();

                if (StorageContract.ROOT_VOLUME_FILE_NAME.equals(entry.getName())) {
                    volumeBytes = entryData;
                    volumeSha256 = StorageContract.sha256Hex(volumeBytes);
                } else if (StorageContract.METADATA_FILE_NAME.equals(entry.getName())) {
                    metadataContent = new String(entryData, StandardCharsets.UTF_8);
                    metadataSha256 = StorageContract.sha256Hex(entryData);
                } else if (StorageContract.CHECKSUMS_FILE_NAME.equals(entry.getName())) {
                    checksumContent = new String(entryData, StandardCharsets.UTF_8);
                }
                zip.closeEntry();
            }
        }

        if (volumeBytes == null) {
            throw new IOException("archive is missing " + StorageContract.ROOT_VOLUME_FILE_NAME);
        }
        if (metadataContent == null) {
            throw new IOException("archive is missing " + StorageContract.METADATA_FILE_NAME);
        }
        if (checksumContent == null) {
            throw new IOException("archive is missing " + StorageContract.CHECKSUMS_FILE_NAME);
        }

        StorageContract.ChecksumManifest manifest = StorageContract.ChecksumManifest.parse(checksumContent);
        String expectedVolumeHash = manifest.getHash(StorageContract.ROOT_VOLUME_FILE_NAME);
        if (!Objects.equals(expectedVolumeHash, volumeSha256)) {
            throw new IOException("archive root-volume checksum mismatch");
        }

        String expectedMetaHash = manifest.getHash(StorageContract.METADATA_FILE_NAME);
        if (!Objects.equals(expectedMetaHash, metadataSha256)) {
            throw new IOException("archive metadata checksum mismatch");
        }

        StorageContract.InstanceExportMetadata metadata =
                StorageContract.InstanceExportMetadata.fromJson(metadataContent);
        if (!metadata.sha256RootVolume().equalsIgnoreCase(volumeSha256)) {
            throw new IOException("archive metadata sha256RootVolume mismatch");
        }

        return metadata;
    }

    /**
     * Imports an instance from an archive ZIP stream, streaming the root volume to {@code targetRootVolume},
     * performing on-the-fly SHA-256 integrity verification, and registering a new independent instance.
     *
     * @param archiveInputStream input stream containing the backup archive
     * @param targetRootVolume destination path for the raw root-volume disk
     * @param store instance store to save the restored instance
     * @param clock clock for timestamps
     * @return newly restored instance in STOPPED state
     * @throws IOException on I/O error or if SHA-256 integrity verification fails
     */
    public static InstanceLifecycle.Instance importFromArchive(
            InputStream archiveInputStream,
            Path targetRootVolume,
            InstanceLifecycle.Store store,
            Clock clock) throws IOException {
        return importFromArchiveWithOptions(archiveInputStream, targetRootVolume, ImportOptions.defaults(), store, clock);
    }

    /**
     * Imports an instance from an archive ZIP stream with an explicit instance ID.
     */
    public static InstanceLifecycle.Instance importFromArchive(
            InputStream archiveInputStream,
            Path targetRootVolume,
            String targetInstanceId,
            InstanceLifecycle.Store store,
            Clock clock) throws IOException {
        return importFromArchiveWithOptions(
                archiveInputStream,
                targetRootVolume,
                ImportOptions.of(targetInstanceId, false, null, DEFAULT_IMPORT_FREE_MARGIN_BYTES),
                store,
                clock);
    }

    /**
     * Imports an instance archive with explicit options: sparse hole-preserving writes,
     * usable-space preflight, cooperative cancellation, and opt-in UML full-profile to QEMU
     * migration (never silent).
     */
    public static InstanceLifecycle.Instance importFromArchiveWithOptions(
            InputStream archiveInputStream,
            Path targetRootVolume,
            ImportOptions options,
            InstanceLifecycle.Store store,
            Clock clock) throws IOException {
        Objects.requireNonNull(archiveInputStream, "archiveInputStream");
        Objects.requireNonNull(targetRootVolume, "targetRootVolume");
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(clock, "clock");
        ImportOptions effectiveOptions = options != null ? options : ImportOptions.defaults();

        rejectExistingTarget(targetRootVolume);
        String targetInstanceId = effectiveOptions.targetInstanceId();
        String instanceId = (targetInstanceId != null && !targetInstanceId.trim().isEmpty())
                ? targetInstanceId.trim()
                : UUID.randomUUID().toString();
        requireCanonicalInstanceId(instanceId);
        requireNoExistingInstance(store, instanceId);

        Path parentDir = targetRootVolume.toAbsolutePath().getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
            requireMinimumFreeSpace(parentDir, effectiveOptions.minimumFreeMarginBytes());
        }

        Path tempVolume = targetRootVolume.resolveSibling(
                targetRootVolume.getFileName().toString() + ".import.tmp." + System.nanoTime());

        try {
            ParsedArchive archive = readArchive(
                    archiveInputStream, tempVolume, effectiveOptions.cancelled());

            StorageContract.ChecksumManifest manifest;
            try {
                manifest = StorageContract.ChecksumManifest.parse(archive.checksumContent);
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid SHA256SUMS manifest: " + e.getMessage(), e);
            }
            String expectedVolumeHash = manifest.getHash(StorageContract.ROOT_VOLUME_FILE_NAME);
            if (expectedVolumeHash == null || !expectedVolumeHash.equalsIgnoreCase(archive.volumeSha256)) {
                throw new IOException("archive root-volume checksum mismatch: expected "
                        + expectedVolumeHash + ", got " + archive.volumeSha256);
            }

            String computedMetadataHash = StorageContract.sha256Hex(archive.metadataBytes);
            String expectedMetaHash = manifest.getHash(StorageContract.METADATA_FILE_NAME);
            if (expectedMetaHash == null || !expectedMetaHash.equalsIgnoreCase(computedMetadataHash)) {
                throw new IOException("archive metadata checksum mismatch: expected "
                        + expectedMetaHash + ", got " + computedMetadataHash);
            }

            StorageContract.InstanceExportMetadata metadata;
            try {
                metadata = StorageContract.InstanceExportMetadata.fromJson(
                        new String(archive.metadataBytes, StandardCharsets.UTF_8));
            } catch (RuntimeException e) {
                throw new IOException("Invalid instance metadata format: " + e.getMessage(), e);
            }
            if (!metadata.sha256RootVolume().equalsIgnoreCase(archive.volumeSha256)) {
                throw new IOException("archive metadata sha256RootVolume mismatch");
            }

            // Build and validate the full instance before touching the final path, so malformed
            // metadata or unrecognized/conflicting execution & volume formats cannot leave a stray
            // root volume behind.
            // SAF may return different bytes when reopened after the confirmation.
            if (effectiveOptions.migrateUmlFullToQemu()
                    && !effectiveOptions.migrationCheck.test(metadata.distroId(), metadata.distroVersion())) {
                throw new IOException("此发行版版本没有匹配的 QEMU 镜像，请保留原 UML 策略。");
            }
            validateImportContract(tempVolume, metadata.executionIdentity());
            InstanceLifecycle.Instance instance = restoredInstance(
                    instanceId, targetRootVolume, tempVolume, metadata,
                    effectiveOptions.migrateUmlFullToQemu(), clock);

            synchronized (store.stateMonitor()) {
                requireNoExistingInstance(store, instanceId);
                rejectExistingTarget(targetRootVolume);
                moveIntoPlace(tempVolume, targetRootVolume);
                try {
                    store.save(instance);
                } catch (IOException | RuntimeException failure) {
                    // A failed save must not leave an untracked root volume behind.
                    try {
                        Files.deleteIfExists(targetRootVolume);
                    } catch (IOException cleanupFailure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                    throw failure;
                }
            }
            return instance;
        } finally {
            try {
                Files.deleteIfExists(tempVolume);
            } catch (IOException ignored) {
                // The temp volume is cleaned up best-effort in finally: the primary failure
                // (if any) was already thrown above with the tracked volume left in place.
            }
        }
    }

    /** Returns true iff the volume has an ext2/3/4 superblock magic (0xEF53 LE at byte offset 1080). */
    public static boolean hasExt4Superblock(Path volumePath) {
        if (volumePath == null || !Files.isRegularFile(volumePath)) return false;
        try (FileChannel ch = FileChannel.open(volumePath, StandardOpenOption.READ)) {
            if (ch.size() < 1082L) return false;
            ByteBuffer buf = ByteBuffer.allocate(2);
            int read = ch.read(buf, 1080L);
            if (read != 2) return false;
            return (buf.get(0) & 0xFF) == 0x53 && (buf.get(1) & 0xFF) == 0xEF;
        } catch (IOException ignored) {
            return false;
        }
    }

    /** Returns true iff the volume starts with the host-created empty root volume V2 marker. */
    public static boolean hasEmptyV2CreationMarker(Path volumePath) {
        if (volumePath == null || !Files.isRegularFile(volumePath)) return false;
        try (FileChannel ch = FileChannel.open(volumePath, StandardOpenOption.READ)) {
            if (ch.size() < EMPTY_V2_SIGNATURE.length()) return false;
            ByteBuffer buf = ByteBuffer.allocate(EMPTY_V2_SIGNATURE.length());
            int read = ch.read(buf, 0L);
            if (read != EMPTY_V2_SIGNATURE.length()) return false;
            return EMPTY_V2_SIGNATURE.equals(new String(buf.array(), StandardCharsets.US_ASCII));
        } catch (IOException ignored) {
            return false;
        }
    }

    /** Checks whether metadata describes a UML full-smp-arm64 archive. */
    public static boolean isUmlFullProfileArchive(StorageContract.InstanceExportMetadata metadata) {
        if (metadata == null) return false;
        ExecutionPolicyContract.InstanceExecutionIdentity id = metadata.executionIdentity();
        return id != null
                && id.strategy().isKnown()
                && id.strategy().strategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                && "full-smp-arm64".equals(metadata.kernelProfile());
    }

    /** Finds an existing instance matching the archive's original instanceId or volume SHA-256. */
    public static InstanceLifecycle.Instance findDuplicateImportCandidate(
            InstanceLifecycle.Store store,
            StorageContract.InstanceExportMetadata metadata) throws IOException {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(metadata, "metadata");
        String srcId = metadata.instanceId();
        String srcSha = metadata.sha256RootVolume();
        for (InstanceLifecycle.Instance existing : store.list()) {
            if (srcId != null && srcId.equals(existing.id())) {
                return existing;
            }
            Map<String, String> extra = existing.extraMetadata();
            if (srcId != null && srcId.equals(extra.get(META_IMPORT_SOURCE_INSTANCE_ID))) {
                return existing;
            }
            // Fresh sparse roots of different releases can be byte-identical.
            if (srcSha != null && srcSha.equalsIgnoreCase(extra.get(META_IMPORT_SOURCE_VOLUME_SHA256))
                    && existing.distro().id().equals(metadata.distroId())
                    && existing.distro().version().equals(metadata.distroVersion())) {
                return existing;
            }
        }
        return null;
    }

    /**
     * Reads instance-metadata.json from a seekable ZIP channel via the Central Directory in O(1)
     * without decompressing multi-GiB root-volume.raw. Falls back cleanly to streaming if needed.
     */
    public static StorageContract.InstanceExportMetadata inspectArchiveMetadata(
            SeekableByteChannel channel) throws IOException {
        Objects.requireNonNull(channel, "channel");
        long fileSize = channel.size();
        if (fileSize < 22L) {
            throw new IOException("Archive is truncated (too small to be a ZIP)");
        }
        int searchLen = (int) Math.min(fileSize, 65557L);
        ByteBuffer tail = ByteBuffer.allocate(searchLen).order(ByteOrder.LITTLE_ENDIAN);
        readFullyAt(channel, fileSize - searchLen, tail);
        int eocdPos = -1;
        for (int i = searchLen - 22; i >= 0; i--) {
            if (tail.getInt(i) == 0x06054b50) {
                int commentLen = tail.getShort(i + 20) & 0xFFFF;
                if (i + 22 + commentLen == searchLen) {
                    eocdPos = i;
                    break;
                }
            }
        }
        if (eocdPos < 0) {
            throw new IOException("Archive is not a valid ZIP (missing EOCD)");
        }
        long cdSize = tail.getInt(eocdPos + 12) & 0xFFFFFFFFL;
        long cdOffset = tail.getInt(eocdPos + 16) & 0xFFFFFFFFL;
        if (cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL || cdOffset + cdSize > fileSize || cdSize > 16L * 1024L * 1024L) {
            // ZIP64 or oversized central directory: inspect via stream fallback from position 0.
            channel.position(0L);
            return inspectArchiveMetadata(java.nio.channels.Channels.newInputStream(channel));
        }
        ByteBuffer cd = ByteBuffer.allocate((int) cdSize).order(ByteOrder.LITTLE_ENDIAN);
        readFullyAt(channel, cdOffset, cd);
        int pos = 0;
        while (pos + 46 <= cd.limit()) {
            if (cd.getInt(pos) != 0x02014b50) break;
            int method = cd.getShort(pos + 10) & 0xFFFF;
            long compSize = cd.getInt(pos + 20) & 0xFFFFFFFFL;
            long uncompSize = cd.getInt(pos + 24) & 0xFFFFFFFFL;
            int nameLen = cd.getShort(pos + 28) & 0xFFFF;
            int extraLen = cd.getShort(pos + 30) & 0xFFFF;
            int commentLen = cd.getShort(pos + 32) & 0xFFFF;
            long localHeaderOffset = cd.getInt(pos + 42) & 0xFFFFFFFFL;
            if (pos + 46 + nameLen > cd.limit()) break;
            byte[] nameBytes = new byte[nameLen];
            cd.position(pos + 46);
            cd.get(nameBytes);
            String name = new String(nameBytes, StandardCharsets.UTF_8);
            pos += 46 + nameLen + extraLen + commentLen;
            if (!StorageContract.METADATA_FILE_NAME.equals(name)) continue;
            if (uncompSize > MAX_METADATA_ENTRY_BYTES || compSize > MAX_METADATA_ENTRY_BYTES) {
                throw new IOException("archive metadata entry exceeds limit");
            }
            if (localHeaderOffset == 0xFFFFFFFFL || localHeaderOffset + 30L > fileSize) {
                channel.position(0L);
                return inspectArchiveMetadata(java.nio.channels.Channels.newInputStream(channel));
            }
            ByteBuffer lfh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
            readFullyAt(channel, localHeaderOffset, lfh);
            if (lfh.getInt(0) != 0x04034b50) {
                throw new IOException("corrupt ZIP local header for metadata");
            }
            int lNameLen = lfh.getShort(26) & 0xFFFF;
            int lExtraLen = lfh.getShort(28) & 0xFFFF;
            long dataOffset = localHeaderOffset + 30L + lNameLen + lExtraLen;
            ByteBuffer raw = ByteBuffer.allocate((int) compSize);
            readFullyAt(channel, dataOffset, raw);
            byte[] jsonBytes;
            if (method == ZipEntry.STORED) {
                jsonBytes = raw.array();
            } else if (method == ZipEntry.DEFLATED) {
                Inflater inflater = new Inflater(true);
                try (InputStream inf = new InflaterInputStream(
                        new java.io.ByteArrayInputStream(raw.array()), inflater)) {
                    jsonBytes = readEntryBytes(inf, name, MAX_METADATA_ENTRY_BYTES);
                } finally {
                    inflater.end();
                }
            } else {
                throw new IOException("unsupported ZIP compression method for metadata: " + method);
            }
            try {
                return StorageContract.InstanceExportMetadata.fromJson(
                        new String(jsonBytes, StandardCharsets.UTF_8));
            } catch (RuntimeException badJson) {
                throw new IOException("Invalid instance metadata format: " + badJson.getMessage(), badJson);
            }
        }
        throw new IOException("Archive is missing " + StorageContract.METADATA_FILE_NAME);
    }

    /** Streaming fallback to read instance-metadata.json from any InputStream. */
    public static StorageContract.InstanceExportMetadata inspectArchiveMetadata(
            InputStream archiveInputStream) throws IOException {
        Objects.requireNonNull(archiveInputStream, "archiveInputStream");
        // ZipInputStream returns no entries for both a non-ZIP stream and a valid
        // empty ZIP. Preserve the prefix even for providers without mark/reset.
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(archiveInputStream, Integer.BYTES))) {
            input.mark(Integer.BYTES);
            int signature;
            try {
                signature = Integer.reverseBytes(input.readInt());
            } catch (EOFException shortHeader) {
                throw new IOException("Archive is truncated (too small to be a ZIP)", shortHeader);
            }
            // Local file header, ordinary or ZIP64 end record, and spanning marker.
            if (signature != 0x04034b50 && signature != 0x06054b50
                    && signature != 0x06064b50 && signature != 0x08074b50) {
                throw new IOException("Archive is not a valid ZIP (unrecognized signature)");
            }
            input.reset();
            return inspectZipEntries(input);
        }
    }

    private static StorageContract.InstanceExportMetadata inspectZipEntries(
            InputStream archiveInputStream) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(archiveInputStream)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                requireSafeEntryName(name);
                if (StorageContract.METADATA_FILE_NAME.equals(name)) {
                    byte[] bytes = readEntryBytes(zip, name, MAX_METADATA_ENTRY_BYTES);
                    try {
                        return StorageContract.InstanceExportMetadata.fromJson(
                                new String(bytes, StandardCharsets.UTF_8));
                    } catch (RuntimeException badJson) {
                        throw new IOException("Invalid instance metadata format: " + badJson.getMessage(), badJson);
                    }
                }
                zip.closeEntry();
            }
        }
        throw new IOException("Archive is missing " + StorageContract.METADATA_FILE_NAME);
    }

    private static void readFullyAt(SeekableByteChannel ch, long offset, ByteBuffer dst) throws IOException {
        ch.position(offset);
        while (dst.hasRemaining()) {
            int n = ch.read(dst);
            if (n < 0) throw new IOException("unexpected EOF reading ZIP archive");
        }
        dst.flip();
    }

    /** Measured before creating an import volume, not an estimate of archive size. */
    public static final class ImportSpaceException extends IOException {
        private static final long serialVersionUID = 1L;
        private final long usableBytes;
        private final long minimumBytes;

        public ImportSpaceException(long usableBytes, long minimumBytes) {
            super("insufficient disk space for archive import: usable="
                    + usableBytes + " bytes, required>=" + minimumBytes + " bytes");
            this.usableBytes = usableBytes;
            this.minimumBytes = minimumBytes;
        }

        public long usableBytes() { return usableBytes; }
        public long minimumBytes() { return minimumBytes; }
    }

    private static void requireMinimumFreeSpace(Path dir, long minimumBytes) throws IOException {
        if (minimumBytes <= 0L) return;
        try {
            FileStore fs = Files.getFileStore(dir);
            long usable = fs.getUsableSpace();
            if (usable < minimumBytes) {
                throw new ImportSpaceException(usable, minimumBytes);
            }
        } catch (UnsupportedOperationException | SecurityException ignored) {
            // Custom virtual FileSystem in tests may not report FileStore space.
        }
    }

    private static void rejectExistingTarget(Path targetRootVolume) throws IOException {
        if (Files.exists(targetRootVolume)) {
            throw new IOException("refusing to overwrite existing root volume: " + targetRootVolume);
        }
    }

    /**
     * Validates an existing or staged root volume and persisted execution identity before
     * registering an imported instance.
     */
    public static void validateImportContract(
            Path volumePath, ExecutionPolicyContract.InstanceExecutionIdentity executionIdentity)
            throws IOException {
        Objects.requireNonNull(volumePath, "volumePath");
        ExecutionPolicyContract.InstanceExecutionIdentity effectiveIdentity =
                executionIdentity != null
                        ? executionIdentity
                        : ExecutionPolicyContract.InstanceExecutionIdentity.legacyAbsent();
        if (effectiveIdentity.hasUnknownStrategy()) {
            throw new IOException(
                    "Unsupported execution strategy in archive metadata ["
                            + ExecutionPolicyContract.PreflightCode.UNKNOWN_EXECUTION_STRATEGY
                            + "]: "
                            + effectiveIdentity.strategy().rawValue());
        }
        if (effectiveIdentity.hasUnrecognizedVolumeFormat()) {
            throw new IOException(
                    "Unrecognized root volume format in archive metadata ["
                            + ExecutionPolicyContract.PreflightCode.UNRECOGNIZED_VOLUME_FORMAT
                            + "]: "
                            + effectiveIdentity.volumeFormat().rawValue());
        }
        ExecutionPolicyContract.PreflightVerdict volumeConflict =
                ExecutionPolicyContract.detectVolumeFormatConflict(
                        volumePath, effectiveIdentity.volumeFormat());
        if (volumeConflict != null) {
            throw new IOException(
                    "Archive root volume format conflict [" + volumeConflict.code() + "]: "
                            + volumeConflict.detail());
        }
    }

    private static void requireCanonicalInstanceId(String instanceId) throws IOException {
        try {
            UUID.fromString(instanceId);
        } catch (IllegalArgumentException malformed) {
            throw new IOException("invalid target instance id: " + instanceId, malformed);
        }
    }

    private static void requireNoExistingInstance(InstanceLifecycle.Store store, String instanceId)
            throws IOException {
        for (InstanceLifecycle.Instance existing : store.list()) {
            if (existing.id().equals(instanceId)) {
                throw new IOException("instance already exists: " + instanceId);
            }
        }
    }

    private static ParsedArchive readArchive(
            InputStream archiveInputStream, Path tempVolume, BooleanSupplier cancelled)
            throws IOException {
        byte[] metadataBytes = null;
        String checksumContent = null;
        String volumeSha256 = null;
        boolean volumeSeen = false;
        boolean metadataSeen = false;
        boolean checksumsSeen = false;

        try (ZipInputStream zip = new ZipInputStream(archiveInputStream)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    throw new IOException("archive import cancelled");
                }
                String name = entry.getName();
                requireSafeEntryName(name);
                if (StorageContract.ROOT_VOLUME_FILE_NAME.equals(name)) {
                    if (volumeSeen) {
                        throw new IOException("archive contains duplicate entry: " + name);
                    }
                    volumeSeen = true;
                    if (entry.getSize() > StorageContract.MAX_ROOT_VOLUME_BYTES) {
                        throw new IOException("archive root volume exceeds maximum supported size of "
                                + StorageContract.MAX_ROOT_VOLUME_BYTES + " bytes");
                    }
                    volumeSha256 = copyVolumeEntrySparse(zip, tempVolume, cancelled);
                } else if (StorageContract.METADATA_FILE_NAME.equals(name)) {
                    if (metadataSeen) {
                        throw new IOException("archive contains duplicate entry: " + name);
                    }
                    metadataSeen = true;
                    metadataBytes = readEntryBytes(zip, name, MAX_METADATA_ENTRY_BYTES);
                } else if (StorageContract.CHECKSUMS_FILE_NAME.equals(name)) {
                    if (checksumsSeen) {
                        throw new IOException("archive contains duplicate entry: " + name);
                    }
                    checksumsSeen = true;
                    checksumContent =
                            new String(readEntryBytes(zip, name, MAX_CHECKSUMS_ENTRY_BYTES), StandardCharsets.UTF_8);
                }
                // Unknown entries are ignored for forward compatibility. They are never used as
                // paths; every entry name is still validated before this branch.
                zip.closeEntry();
            }
        }

        if (volumeSha256 == null || !Files.exists(tempVolume)) {
            throw new IOException("Archive is missing " + StorageContract.ROOT_VOLUME_FILE_NAME);
        }
        if (metadataBytes == null) {
            throw new IOException("Archive is missing " + StorageContract.METADATA_FILE_NAME);
        }
        if (checksumContent == null) {
            throw new IOException("Archive is missing " + StorageContract.CHECKSUMS_FILE_NAME);
        }
        return new ParsedArchive(metadataBytes, checksumContent, volumeSha256);
    }

    /**
     * Streams root-volume.raw into tempVolume while preserving sparse holes for all-zero blocks
     * so multi-GiB sparse images do not inflate physical flash storage on import.
     */
    private static String copyVolumeEntrySparse(
            ZipInputStream zip, Path tempVolume, BooleanSupplier cancelled) throws IOException {
        MessageDigest digest = createSha256Digest();
        long position = 0L;
        long lastWrittenEnd = 0L;
        byte[] buffer = new byte[65536];
        try (FileChannel channel = FileChannel.open(
                tempVolume,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
                StandardOpenOption.SPARSE)) {
            int read;
            while ((read = zip.read(buffer)) != -1) {
                if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    throw new IOException("archive import cancelled");
                }
                if (position + read > StorageContract.MAX_ROOT_VOLUME_BYTES) {
                    throw new IOException("archive root volume exceeds maximum supported size of "
                            + StorageContract.MAX_ROOT_VOLUME_BYTES + " bytes");
                }
                digest.update(buffer, 0, read);
                if (!isAllZero(buffer, read)) {
                    ByteBuffer slice = ByteBuffer.wrap(buffer, 0, read);
                    long writePos = position;
                    while (slice.hasRemaining()) {
                        int n = channel.write(slice, writePos);
                        writePos += n;
                    }
                    lastWrittenEnd = position + read;
                }
                position += read;
            }
            if (position > lastWrittenEnd) {
                // Extend logical size with a sparse trailing hole (write 0-byte or seek+1-zero only if needed).
                // On POSIX/Linux/Windows sparse FileChannel, writing a single zero byte at position-1
                // guarantees exact logical file length without allocating intermediate zero blocks.
                ByteBuffer oneZero = ByteBuffer.wrap(new byte[]{0});
                channel.write(oneZero, position - 1L);
            }
        }
        return StorageContract.bytesToHex(digest.digest());
    }

    private static boolean isAllZero(byte[] buffer, int length) {
        for (int i = 0; i < length; i++) {
            if (buffer[i] != 0) return false;
        }
        return true;
    }

    private static byte[] readEntryBytes(InputStream stream, String name, long limit) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] temp = new byte[8192];
        long total = 0;
        int read;
        while ((read = stream.read(temp)) != -1) {
            total += read;
            if (total > limit) {
                throw new IOException("archive entry '" + name + "' exceeds " + limit + " bytes");
            }
            buffer.write(temp, 0, read);
        }
        return buffer.toByteArray();
    }

    private static void requireSafeEntryName(String name) throws IOException {
        if (name == null || name.isEmpty()) {
            throw new IOException("archive contains an entry with an empty name");
        }
        if (name.startsWith("/") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.contains("..")) {
            throw new IOException("unsafe archive entry name: " + name);
        }
        try {
            if (Paths.get(name).isAbsolute()) {
                throw new IOException("unsafe archive entry name: " + name);
            }
        } catch (InvalidPathException invalid) {
            throw new IOException("invalid archive entry name: " + name, invalid);
        }
    }

    private static void moveIntoPlace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            Files.move(source, target);
        }
    }

    private static InstanceLifecycle.Instance restoredInstance(
            String instanceId,
            Path targetRootVolume,
            Path stagedTempVolume,
            StorageContract.InstanceExportMetadata metadata,
            boolean migrateUmlFullToQemu,
            Clock clock) throws IOException {
        FullLinuxContract.RuntimeClass runtimeClass;
        try {
            runtimeClass = FullLinuxContract.RuntimeClass.valueOf(metadata.runtimeClass());
        } catch (IllegalArgumentException unknownRuntime) {
            throw new IOException(
                    "Invalid runtime class in instance metadata: " + metadata.runtimeClass(),
                    unknownRuntime);
        }

        ExecutionPolicyContract.InstanceExecutionIdentity executionIdentity = metadata.executionIdentity();
        if (executionIdentity.hasUnknownStrategy()) {
            throw new IOException(
                    "Unsupported execution strategy in archive metadata ["
                            + ExecutionPolicyContract.PreflightCode.UNKNOWN_EXECUTION_STRATEGY
                            + "]: "
                            + executionIdentity.strategy().rawValue());
        }
        if (executionIdentity.hasUnrecognizedVolumeFormat()) {
            throw new IOException(
                    "Unrecognized root volume format in archive metadata ["
                            + ExecutionPolicyContract.PreflightCode.UNRECOGNIZED_VOLUME_FORMAT
                            + "]: "
                            + executionIdentity.volumeFormat().rawValue());
        }

        String kernelProfile = metadata.kernelProfile();
        Map<String, String> extraMetadata = new TreeMap<>();
        if (metadata.instanceId() != null && !metadata.instanceId().isBlank()) {
            extraMetadata.put(META_IMPORT_SOURCE_INSTANCE_ID, metadata.instanceId());
        }
        if (metadata.sha256RootVolume() != null && !metadata.sha256RootVolume().isBlank()) {
            extraMetadata.put(META_IMPORT_SOURCE_VOLUME_SHA256, metadata.sha256RootVolume());
        }

        InstanceLifecycle.ProvisioningEvidence provisioningEvidence = null;
        StorageContract.ProvisioningEvidenceMetadata importedEvidence = metadata.provisioningEvidence();
        if (importedEvidence != null) {
            provisioningEvidence = new InstanceLifecycle.ProvisioningEvidence(
                    importedEvidence.markerVersion(),
                    importedEvidence.rootfsSha256(),
                    importedEvidence.recordedAtMillis());
        }

        if (migrateUmlFullToQemu) {
            if (!isUmlFullProfileArchive(metadata)) {
                throw new IOException(
                        "UML full-profile migration requested for non-full-profile archive");
            }
            executionIdentity = ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                    FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                    StorageContract.RootVolumeFormat.RAW_SPARSE);
            kernelProfile = null;
            extraMetadata.put(META_MIGRATION_SOURCE, MIGRATION_SOURCE_UML_FULL);
            if (hasExt4Superblock(stagedTempVolume)) {
                extraMetadata.put(META_MIGRATION_PENDING, MIGRATION_PENDING_UML_FULL_TO_QEMU);
                extraMetadata.put(META_MIGRATION_VOLUME_STATE, "ext4-adopt");
            } else if (hasEmptyV2CreationMarker(stagedTempVolume)) {
                extraMetadata.put(META_MIGRATION_VOLUME_STATE, "empty-v2-reprovision");
                provisioningEvidence = null;
            } else {
                throw new IOException(
                        "UML full-profile volume is neither ext4 nor an unprovisioned v2 volume; refusing migration");
            }
        }

        try {
            InstanceLifecycle.DistroReference distro = new InstanceLifecycle.DistroReference(
                    metadata.distroId(), metadata.distroVersion());
            return InstanceLifecycle.Instance.restore(
                    instanceId,
                    distro,
                    targetRootVolume,
                    runtimeClass,
                    InstanceLifecycle.State.STOPPED,
                    metadata.hardwareConfig(),
                    metadata.hostname(),
                    metadata.defaultUser(),
                    metadata.hasSudo(),
                    provisioningEvidence,
                    executionIdentity,
                    kernelProfile,
                    extraMetadata,
                    clock);
        } catch (IllegalArgumentException invalidMetadata) {
            throw new IOException(
                    "Invalid instance metadata format: " + invalidMetadata.getMessage(),
                    invalidMetadata);
        }
    }

    private static final class ParsedArchive {
        private final byte[] metadataBytes;
        private final String checksumContent;
        private final String volumeSha256;

        private ParsedArchive(byte[] metadataBytes, String checksumContent, String volumeSha256) {
            this.metadataBytes = metadataBytes;
            this.checksumContent = checksumContent;
            this.volumeSha256 = volumeSha256;
        }
    }

    private static MessageDigest createSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
