package io.github.nyzeep.orchestella;

import android.content.Context;
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.engineuml.GuestFeatureBundleExtractor;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Worker-thread API. Only a fresh, explicit inspection can issue a one-use update ticket. */
public final class UmlGuestMaintenance {
    private UmlGuestMaintenance() {}

    public record Result(String state, String currentSha256, String targetSha256,
                         List<String> changedFiles, String confirmationToken, String message) {
        public Result {
            changedFiles = List.copyOf(changedFiles);
        }
    }

    record Identity(String id, long created, long updated, Path root, String distro, String version,
                    String profile, String seed) {
        static Identity of(InstanceLifecycle.Instance instance) {
            return new Identity(instance.id(), instance.createdAtMillis(), instance.updatedAtMillis(),
                    instance.rootVolume(), instance.distro().id(), instance.distro().version(),
                    instance.kernelProfile(), instance.provisioningEvidence().rootfsSha256());
        }
    }

    record Ticket(Identity identity, String volumeSha256, String target, String token, long issuedAt) {
        boolean matches(Identity selected, String bundle, String confirmation, long now) {
            return identity.equals(selected) && target.equals(bundle) && token.equals(confirmation)
                    && now - issuedAt >= 0 && now - issuedAt < TimeUnit.MINUTES.toNanos(10);
        }
    }

    static final class Confirmations {
        private final ConcurrentHashMap<String, Ticket> entries = new ConcurrentHashMap<>();

        void issue(Ticket ticket) {
            entries.put(ticket.identity().id(), ticket);
        }

        void invalidate(String id) {
            entries.remove(id);
        }

        Ticket consume(String id, String token) {
            Ticket current = entries.get(id);
            if (current == null || !current.token().equals(token)) return null;
            return entries.remove(id, current) ? current : null;
        }
    }

    private static final Confirmations TICKETS = new Confirmations();
    private static final ConcurrentHashMap<String, String> PHASES = new ConcurrentHashMap<>();

    public static String phase(String instanceId) {
        return instanceId == null ? "IDLE" : PHASES.getOrDefault(instanceId, "IDLE");
    }

    public static Result inspect(Context context, String instanceId) {
        return run(context, instanceId, null);
    }

    public static Result apply(Context context, String instanceId, String confirmationToken) {
        if (confirmationToken == null || confirmationToken.isBlank()) return expired();
        return run(context, instanceId, confirmationToken);
    }

    private static Result run(Context context, String id, String confirmation) {
        if (id == null || id.isBlank()) return expired();
        Ticket ticket = confirmation == null ? null : TICKETS.consume(id, confirmation);
        if (confirmation != null && ticket == null) return expired();
        try {
            Context app = context.getApplicationContext();
            Path files = app.getFilesDir().toPath();
            var store = new InstanceLifecycle.FileStore(files.resolve("instances"));
            var instance = store.load(id);
            if (!id.equals(instance.id()) || !supported(instance)) {
                return status("UNSUPPORTED", "目前仅支持完整档 UML 中使用 systemd 的实例。");
            }
            if (!instance.isProvisioned() || instance.provisioningEvidence().rootfsSha256() == null) {
                return identityMismatch();
            }
            if (!eligible(instance, files) || OfflineInstanceStopReset.INSTANCE.androidProbe(app.getFilesDir())
                    .probe(instance) != RuntimeProcessSupervisor.StopResult.ALREADY_STOPPED) {
                return blocked();
            }
            Identity selected = Identity.of(instance);
            String generation = InstanceLaunchGuard.begin(id);
            if (generation == null) return blocked();
            PHASES.put(id, confirmation == null ? "CHECKING" : "APPLYING");
            if (confirmation == null) TICKETS.invalidate(id);
            boolean retain = false;
            try {
                GuestFeatureBundleExtractor.Bundle bundle;
                try (InputStream input = PackagedAssetStreams.openResource(app, "guest_init")) {
                    if (input == null) throw new IOException("guest-init-unavailable");
                    bundle = GuestFeatureBundleExtractor.extract(input);
                }
                String target = bundle.bundleSha256();
                if (confirmation != null && !ticket.matches(selected, target, confirmation, System.nanoTime())) {
                    return expired();
                }
                var result = new UmlInstanceLauncher(app, store).maintainComponents(
                        instance, generation, bundle, confirmation == null ? null : ticket.volumeSha256(),
                        (key, gen) -> stillStopped(store, files, selected, gen));
                var inventory = result.inventory();
                if (confirmation != null) {
                    return new Result("APPLIED", inventory.currentSha256(), target, List.of(), "",
                            "组件已更新并核验，已保留独立回退卷。请启动实例检查登录和服务。如需恢复，请把更新前导出的备份导入新实例。");
                }
                if (inventory.changedFiles().isEmpty()) {
                    return new Result("CURRENT", inventory.currentSha256(), target, List.of(), "",
                            "组件文件、执行权限和版本记录均与当前应用一致。");
                }
                String token = UUID.randomUUID().toString();
                TICKETS.issue(new Ticket(selected, result.volumeSha256(), target, token, System.nanoTime()));
                return new Result("AVAILABLE", inventory.currentSha256(), target, inventory.changedFiles(), token,
                        "请先导出备份。更新会替换列出的受管文件，包括手动改动。需另存更新副本和回退卷，核验通过后才会切换。");
            } catch (UmlInstanceRootfsProvisioner.ProvisionException failure) {
                if (UmlInstanceRootfsProvisioner.REASON_COMPONENT_IDENTITY.equals(failure.reason())) {
                    return identityMismatch();
                }
                retain = UmlInstanceRootfsProvisioner.REASON_GUEST_STOP_UNCONFIRMED.equals(failure.reason());
                if (retain) return status("BLOCKED", "无法确认维护进程已退出，已锁定原盘。请先检查运行状态。");
                throw failure;
            } finally {
                if (retain) {
                    PHASES.put(id, "STOP_UNCONFIRMED");
                } else {
                    PHASES.remove(id);
                    InstanceLaunchGuard.end(id, generation);
                }
            }
        } catch (StorageContract.InsufficientStorageException insufficient) {
            return status("BLOCKED", "可用空间不足，无法创建独立副本。原盘已保留，请释放空间后重新检查。");
        } catch (IOException | RuntimeException failure) {
            return status("FAILED", "未能核验实例、磁盘或组件。请核对备份与停机状态，再手动检查。");
        }
    }

    public static boolean supported(InstanceLifecycle.Instance instance) {
        return instance.executionIdentity().strategy().strategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL
                && "full-smp-arm64".equals(instance.kernelProfile())
                && UmlDistroCapabilityCatalog.resolveRuntimeProfile(instance.distro().id(), instance.distro().version(),
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64).usesNativeSystemdInit();
    }

    private static boolean eligible(InstanceLifecycle.Instance instance, Path files) {
        Path root = instance.rootVolume();
        return instance.state() == InstanceLifecycle.State.STOPPED && instance.isProvisioned()
                && instance.provisioningEvidence().rootfsSha256() != null
                && root.getFileName().toString().matches("[a-zA-Z0-9._-]+\\.raw")
                && (files.resolve("root-volumes").equals(root.getParent())
                        || files.resolve("qa-uml-roots").equals(root.getParent()))
                && !Files.isSymbolicLink(root.getParent()) && !Files.isSymbolicLink(root);
    }

    private static boolean stillStopped(InstanceLifecycle.FileStore store, Path files, Identity selected, String gen) {
        try {
            var current = store.load(selected.id());
            return gen.equals(InstanceLaunchGuard.generation(selected.id()))
                    && ExecutionSessionRegistry.get(selected.id()) == null
                    && eligible(current, files) && supported(current) && selected.equals(Identity.of(current));
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    private static Result expired() {
        return status("BLOCKED", "更新确认已失效。请重新检查当前实例。");
    }

    private static Result blocked() {
        return status("BLOCKED", "请先正常关闭已装配的实例，并确认磁盘未被占用。");
    }

    private static Result identityMismatch() {
        return status("BLOCKED", "实例身份与磁盘装配记录不匹配或来源无法核验。请核对原实例和备份，未执行更新。");
    }

    private static Result status(String state, String message) {
        return new Result(state, "", "", List.of(), "", message);
    }
}
