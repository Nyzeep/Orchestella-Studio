package io.github.nyzeep.orchestella;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Tracks active server/execution leases driving foreground service residency,
 * WakeLock retention, and WifiLock acquisition across VM instances, LAN SSH,
 * and LAN-exposed (0.0.0.0) port forwarding rules.
 */
public final class ServerLeaseRegistry {
    public enum LeaseType {
        VM_INSTANCE,
        LAN_SSH,
        LAN_FORWARDING,
        WATCHDOG_RECOVERY
    }

    public record VmLease(String instanceId, String generation, BatteryPolicy batteryPolicy) {}

    public record LanSshLease(String instanceId, int clientCount) {}

    public record LanForwardingLease(String ruleId, String instanceId) {}

    private static final ServerLeaseRegistry INSTANCE = new ServerLeaseRegistry();

    private final Map<String, VmLease> vmLeases = new ConcurrentHashMap<>();
    private final Map<String, Object> restartHolds = new ConcurrentHashMap<>();
    private final Map<String, LanSshLease> lanSshLeases = new ConcurrentHashMap<>();
    private final Map<String, LanForwardingLease> lanForwardingLeases = new ConcurrentHashMap<>();
    private final Set<String> watchdogRecoveryLeases = ConcurrentHashMap.newKeySet();
    private final Object interactiveUiLock = new Object();
    private final Set<String> interactiveUiTokens = ConcurrentHashMap.newKeySet();
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    public ServerLeaseRegistry() {}

    public static ServerLeaseRegistry getInstance() {
        return INSTANCE;
    }

    public void registerVmInstance(String instanceId, String generation, BatteryPolicy batteryPolicy) {
        if (instanceId == null || instanceId.trim().isEmpty()) {
            return;
        }
        BatteryPolicy effectivePolicy = batteryPolicy != null ? batteryPolicy : BatteryPolicy.BALANCED;
        vmLeases.put(instanceId, new VmLease(instanceId, generation, effectivePolicy));
        notifyListeners();
    }

    /** A restart can bridge an existing VM lease only. The token owns no VM or network resources. */
    Runnable retainForRestart(String instanceId, String generation) {
        VmLease existing = vmLeases.get(instanceId);
        if (existing == null || generation == null || !generation.equals(existing.generation())) return null;
        Object token = new Object();
        if (restartHolds.putIfAbsent(instanceId, token) != null) return null;
        Runnable release = () -> {
            if (restartHolds.remove(instanceId, token)) notifyListeners();
        };
        if (vmLeases.get(instanceId) != existing) {
            release.run();
            return null;
        }
        notifyListeners();
        return release;
    }

    boolean hasRestartHold() {
        return !restartHolds.isEmpty();
    }

    public void unregisterVmInstance(String instanceId) {
        if (instanceId == null) {
            return;
        }
        if (vmLeases.remove(instanceId) != null) {
            notifyListeners();
        }
    }

    public void unregisterVmInstance(String instanceId, String generation) {
        if (instanceId == null) {
            return;
        }
        VmLease existing = vmLeases.get(instanceId);
        if (existing == null) {
            return;
        }
        if (generation == null || Objects.equals(existing.generation(), generation)) {
            if (vmLeases.remove(instanceId, existing)) {
                notifyListeners();
            }
        }
    }

    public void registerLanSsh(String instanceId, int clientCount) {
        if (instanceId == null || instanceId.trim().isEmpty()) {
            return;
        }
        int clampedClients = Math.max(0, clientCount);
        lanSshLeases.put(instanceId, new LanSshLease(instanceId, clampedClients));
        notifyListeners();
    }

    public void updateLanSshClientCount(String instanceId, int clientCount) {
        if (instanceId == null || instanceId.trim().isEmpty()) {
            return;
        }
        int clampedClients = Math.max(0, clientCount);
        LanSshLease updated = lanSshLeases.computeIfPresent(
                instanceId, (id, current) -> new LanSshLease(id, clampedClients));
        if (updated != null) {
            notifyListeners();
        }
    }

    public void unregisterLanSsh(String instanceId) {
        if (instanceId == null) {
            return;
        }
        if (lanSshLeases.remove(instanceId) != null) {
            notifyListeners();
        }
    }

    public void registerLanForwarding(String ruleId, String instanceId) {
        if (ruleId == null || ruleId.trim().isEmpty()) {
            return;
        }
        lanForwardingLeases.put(ruleId, new LanForwardingLease(ruleId, instanceId));
        notifyListeners();
    }

    public void unregisterLanForwarding(String ruleId) {
        if (ruleId == null) {
            return;
        }
        if (lanForwardingLeases.remove(ruleId) != null) {
            notifyListeners();
        }
    }

    public void unregisterLanForwardingForInstance(String instanceId) {
        if (instanceId == null) {
            return;
        }
        boolean removed = false;
        for (Map.Entry<String, LanForwardingLease> entry : lanForwardingLeases.entrySet()) {
            if (Objects.equals(instanceId, entry.getValue().instanceId())) {
                if (lanForwardingLeases.remove(entry.getKey(), entry.getValue())) {
                    removed = true;
                }
            }
        }
        if (removed) {
            notifyListeners();
        }
    }

    public void registerWatchdogRecovery(String instanceId) {
        if (instanceId == null || instanceId.trim().isEmpty()) {
            return;
        }
        if (watchdogRecoveryLeases.add(instanceId)) {
            notifyListeners();
        }
    }

    public void unregisterWatchdogRecovery(String instanceId) {
        if (instanceId == null) {
            return;
        }
        if (watchdogRecoveryLeases.remove(instanceId)) {
            notifyListeners();
        }
    }

    public boolean hasWatchdogRecoveryLease() {
        return !watchdogRecoveryLeases.isEmpty();
    }

    public int watchdogRecoveryLeaseCount() {
        return watchdogRecoveryLeases.size();
    }

    public boolean hasAnyActiveLease() {
        return !vmLeases.isEmpty()
                || hasRestartHold()
                || !lanSshLeases.isEmpty()
                || !lanForwardingLeases.isEmpty()
                || !watchdogRecoveryLeases.isEmpty();
    }

    public boolean hasNetworkServingLease() {
        return !lanSshLeases.isEmpty() || !lanForwardingLeases.isEmpty();
    }

    /** Marks a foreground interactive Activity (Terminal/Desktop) as visibly resident. */
    public void enterInteractiveUi(String token) {
        if (token == null || token.trim().isEmpty()) {
            return;
        }
        boolean becameActive;
        synchronized (interactiveUiLock) {
            boolean wasActive = !interactiveUiTokens.isEmpty();
            interactiveUiTokens.add(token);
            becameActive = !wasActive;
        }
        if (becameActive) {
            notifyListeners();
        }
    }

    /** Clears foreground interactive UI residency when an Activity stops or is destroyed. */
    public void exitInteractiveUi(String token) {
        if (token == null || token.trim().isEmpty()) {
            return;
        }
        boolean becameInactive;
        synchronized (interactiveUiLock) {
            becameInactive = interactiveUiTokens.remove(token) && interactiveUiTokens.isEmpty();
        }
        if (becameInactive) {
            notifyListeners();
        }
    }

    public boolean isInteractiveUiActive() {
        return !interactiveUiTokens.isEmpty();
    }

    public int interactiveUiCount() {
        return interactiveUiTokens.size();
    }

    public int activeLeaseCount() {
        return vmLeases.size()
                + restartHolds.size()
                + lanSshLeases.size()
                + lanForwardingLeases.size()
                + watchdogRecoveryLeases.size();
    }

    public int vmLeaseCount() {
        return vmLeases.size();
    }

    public int lanSshLeaseCount() {
        return lanSshLeases.size();
    }

    public int lanForwardingLeaseCount() {
        return lanForwardingLeases.size();
    }

    public int totalLanSshClients() {
        int total = 0;
        for (LanSshLease lease : lanSshLeases.values()) {
            total += lease.clientCount();
        }
        return total;
    }

    public BatteryPolicy effectiveBatteryPolicy() {
        for (VmLease lease : vmLeases.values()) {
            if (lease.batteryPolicy() == BatteryPolicy.PERFORMANCE) {
                return BatteryPolicy.PERFORMANCE;
            }
        }
        return BatteryPolicy.BALANCED;
    }

    public List<String> activeVmInstanceIds() {
        return Collections.unmodifiableList(new ArrayList<>(vmLeases.keySet()));
    }

    public String activeLeaseSummary() {
        int vm = vmLeases.size();
        int ssh = lanSshLeases.size();
        int fwd = lanForwardingLeases.size();
        int recovery = watchdogRecoveryLeases.size();
        int restarting = restartHolds.size();
        if (vm == 0 && ssh == 0 && fwd == 0 && recovery == 0 && restarting == 0) {
            return "空闲 (0)";
        }
        List<String> parts = new ArrayList<>(4);
        if (vm > 0) {
            parts.add("VM: " + vm);
        }
        if (ssh > 0) {
            int clients = totalLanSshClients();
            parts.add(clients > 0 ? "LAN SSH: " + ssh + " (" + clients + " 客户端)" : "LAN SSH: " + ssh);
        }
        if (fwd > 0) {
            parts.add("LAN 转发: " + fwd);
        }
        if (recovery > 0) {
            parts.add("恢复中: " + recovery);
        }
        if (restarting > 0) {
            parts.add("重启中: " + restarting);
        }
        return String.join(" · ", parts);
    }

    public void addListener(Runnable listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(Runnable listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public void clear() {
        boolean hadAny;
        synchronized (interactiveUiLock) {
            hadAny = hasAnyActiveLease() || isInteractiveUiActive();
            vmLeases.clear();
            restartHolds.clear();
            lanSshLeases.clear();
            lanForwardingLeases.clear();
            watchdogRecoveryLeases.clear();
            interactiveUiTokens.clear();
        }
        if (hadAny) {
            notifyListeners();
        }
    }

    private void notifyListeners() {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException ignored) {
                // Listener isolation: one failing observer must not drop registry updates.
            }
        }
    }
}
