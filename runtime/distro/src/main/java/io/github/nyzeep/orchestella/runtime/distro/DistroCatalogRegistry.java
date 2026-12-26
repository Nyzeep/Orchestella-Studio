package io.github.nyzeep.orchestella.runtime.distro;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Unified catalog registry managing the supported official Linux distribution manifests.
 */
public final class DistroCatalogRegistry {

    private static final DistroCatalogRegistry INSTANCE = createDefault();

    private final Map<String, DistroManifest> manifests;
    private final Map<String, DistroManifest> versionedManifests;

    public DistroCatalogRegistry() {
        this.manifests = new LinkedHashMap<>();
        this.versionedManifests = new LinkedHashMap<>();
    }

    public static DistroCatalogRegistry getInstance() {
        return INSTANCE;
    }

    public static DistroCatalogRegistry createNewRegistry() {
        return new DistroCatalogRegistry();
    }

    public static DistroCatalogRegistry createDefault() {
        DistroCatalogRegistry registry = new DistroCatalogRegistry();
        registry.register(OfficialUbuntuCatalog.ubuntu());
        registry.registerVersioned(OfficialUbuntuCatalog.ubuntu2604CloudImg());
        registry.registerVersioned(OfficialVoidCatalog.musl());
        registry.register(OfficialDebianCatalog.debian());
        registry.register(OfficialFedoraCatalog.fedora());
        registry.register(OfficialArchCatalog.arch());
        registry.register(OfficialOpenSuseCatalog.opensuse());
        registry.register(OfficialAlmaLinuxCatalog.almalinux());
        registry.register(OfficialRockyLinuxCatalog.rocky());
        return registry;
    }

    public synchronized void register(DistroManifest manifest) {
        Objects.requireNonNull(manifest, "manifest must not be null");
        manifests.put(manifest.id(), manifest);
        versionedManifests.put(versionKey(manifest.id(), manifest.version()), manifest);
    }

    /**
     * Registers an additional versioned manifest without overwriting the default legacy entry for
     * {@code manifest.id()} or expanding {@link #supportedDistroIds()} / {@link #listAll()}.
     */
    public synchronized void registerVersioned(DistroManifest manifest) {
        Objects.requireNonNull(manifest, "manifest must not be null");
        versionedManifests.put(versionKey(manifest.id(), manifest.version()), manifest);
    }

    public synchronized DistroManifest get(String distroId) {
        if (distroId == null) {
            return null;
        }
        return manifests.get(distroId.toLowerCase(Locale.ROOT));
    }

    /**
     * Returns the pinned manifest for {@code (distroId, version)}. Legacy null/blank/"latest"
     * lookups resolve to the default entry (e.g. Ubuntu 24.04); unknown explicit versions return
     * {@code null} instead of falling back to another release.
     */
    public synchronized DistroManifest get(String distroId, String version) {
        if (distroId == null) {
            return null;
        }
        String id = distroId.trim().toLowerCase(Locale.ROOT);
        if (version == null || version.isBlank() || "latest".equalsIgnoreCase(version.trim())) {
            return manifests.get(id);
        }
        return versionedManifests.get(versionKey(id, version));
    }

    public synchronized DistroManifest require(String distroId) {
        DistroManifest manifest = get(distroId);
        if (manifest == null) {
            throw new IllegalArgumentException("unsupported distro id: " + distroId);
        }
        return manifest;
    }

    /** Versioned QA manifests are not QEMU migration targets. Keep legacy Noble aliases. */
    public synchronized boolean supportsQemuMigration(String distroId, String version) {
        DistroManifest target = get(distroId);
        if (target == null) return false;
        if ("ubuntu".equals(target.id())) {
            return OfficialUbuntuCatalog.isLegacyUbuntu2404Version(version);
        }
        return get(distroId, version) == target;
    }

    public synchronized DistroManifest require(String distroId, String version) {
        DistroManifest manifest = get(distroId, version);
        if (manifest == null) {
            throw new IllegalArgumentException(
                    "unsupported distro identity: " + distroId + "@" + version);
        }
        return manifest;
    }

    public synchronized List<DistroManifest> listVersions(String distroId) {
        if (distroId == null) {
            return List.of();
        }
        String prefix = distroId.trim().toLowerCase(Locale.ROOT) + "@";
        List<DistroManifest> matches = new ArrayList<>();
        for (Map.Entry<String, DistroManifest> entry : versionedManifests.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                matches.add(entry.getValue());
            }
        }
        return Collections.unmodifiableList(matches);
    }

    public synchronized boolean contains(String distroId) {
        if (distroId == null) {
            return false;
        }
        return manifests.containsKey(distroId.toLowerCase(Locale.ROOT));
    }

    private static String versionKey(String distroId, String version) {
        return distroId.trim().toLowerCase(Locale.ROOT)
                + "@"
                + version.trim().toLowerCase(Locale.ROOT);
    }

    public synchronized List<DistroManifest> listAll() {
        return Collections.unmodifiableList(new ArrayList<>(manifests.values()));
    }

    public synchronized Set<String> supportedDistroIds() {
        return Collections.unmodifiableSet(new java.util.LinkedHashSet<>(manifests.keySet()));
    }

    public PackageManagerType getPackageManager(String distroId) {
        return PackageManagerType.forDistroId(distroId);
    }
}
