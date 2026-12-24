package io.github.nyzeep.orchestella;

import android.content.Context;
import android.net.ConnectivityManager;
import android.os.PowerManager;
import android.os.SystemClock;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import io.github.nyzeep.orchestella.runtime.distro.OfficialAlpineCatalog;
import io.github.nyzeep.orchestella.runtime.network.PortForwardingManager;

import java.io.DataInputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.json.JSONObject;

/** A front end and a volume-backed HTTP service. The second boot may observe Docker, never start or repair it. */
final class W04ServiceContinuity implements AutoCloseable {
    private final String name = "oe-continuity-" + UUID.randomUUID();
    private final String volume = name + "-data";
    private final PortForwardingManager forwarding;
    private final String instance;
    private final String proof;
    private final JSONObject evidence;
    private final Path pending;
    private boolean ownsMarker;
    private UmlInstanceLauncher.Session owner;
    private W04GuestShell shell;
    private PortForwardingEngine.Live engine;
    private String container;
    private String backend;
    private String boot;
    private PortForwardingRule local;
    private PortForwardingRule lan;

    W04ServiceContinuity(String instance, Path files, String token, JSONObject evidence) throws Exception {
        check(token.matches("[a-f0-9]{32}"), "invalid_service_token");
        this.proof = "w04-" + token;
        this.instance = instance;
        this.evidence = evidence;
        forwarding = PortForwardingManager.forInstance(instance, files.resolve("network"));
        pending = files.resolve("w04-pending-service-" + instance);
        if (Files.exists(pending, LinkOption.NOFOLLOW_LINKS)) evidence.put("cleanup_pending", true);
    }

    private static void check(boolean success, String step) throws Failure {
        if (!success) throw new Failure(step);
    }

    static final class Failure extends Exception {
        Failure(String step) { super(step); }
    }

    private String run(String command, String step) throws Exception {
        var result = shell.run(command, 65_000L);
        check(result.completed() && result.exitCode() == 0, step);
        return result.output().trim();
    }

    private String connect(UmlInstanceLauncher.Session session, W04GuestShell current) throws Exception {
        shell = current;
        owner = session;
        engine = session.portForwardingEngine();
        check(engine instanceof UmlPasstNetwork network && network.awaitReady(15_000), "relay_not_ready");
        // Calling the Docker CLI first could socket-activate an otherwise stopped daemon.
        run("timeout 50 sh -c 'until systemctl is-active --quiet docker.service; do sleep 1; done'",
                "docker_not_started_by_guest");
        String id = run("cat /proc/sys/kernel/random/boot_id", "read_boot");
        check(id.matches("[a-f0-9-]{36}"), "invalid_boot");
        return id;
    }

    private String image() throws Exception {
        // Prefer the exact OCI reference that the managed install already validated.
        String ref = run("python3 -c 'import json;print(json.load(open(\"/usr/local/lib/orchestella/inputs.json\"))"
                + "[\"docker_engine\"][\"alpine\"])'", "read_image_pin");
        check(ref.matches("docker\\.io/library/alpine@sha256:[a-f0-9]{64}"), "invalid_image_pin");
        if ("cached".equals(run("if docker image inspect " + ref
                + " >/dev/null 2>&1; then echo cached; fi", "image_inspect"))) return ref;
        var alpine = OfficialAlpineCatalog.alpineUmlFast();
        String archive = "/var/cache/orchestella/features/alpine-" + alpine.sha256() + ".tar.gz";
        run("test -f " + archive + " && test ! -L " + archive
                + " && test \"$(stat -c %s " + archive + ")\" = " + alpine.sizeBytes()
                + " && test \"$(sha256sum " + archive + " | cut -d' ' -f1)\" = " + alpine.sha256(),
                "run_managed_docker_check_first");
        String id = run("docker image import --change 'LABEL orchestella.qa=" + name + "' --message="
                + name + " " + archive, "image_import");
        check(id.matches("sha256:[a-f0-9]{64}"), "image_receipt");
        return id;
    }

    void deploy(UmlInstanceLauncher.Session session, W04GuestShell current, Checkpoint checkpoint) throws Exception {
        boot = connect(session, current);
        // A failed second boot cannot clean up through the first boot's dead PTY.
        // Keep a private marker until the next successful cleanup on this disk.
        if (Files.exists(pending, LinkOption.NOFOLLOW_LINKS)) {
            check(Files.isRegularFile(pending, LinkOption.NOFOLLOW_LINKS) && Files.size(pending) < 80,
                    "invalid_service_marker");
            String old = new String(Files.readAllBytes(pending), StandardCharsets.US_ASCII);
            check(old.matches("oe-continuity-[a-f0-9-]{36}"), "invalid_service_marker");
            clean(old);
            evidence.put("recovered_cleanup", true).put("cleanup_pending", false);
        }
        Files.write(pending, name.getBytes(StandardCharsets.US_ASCII), StandardOpenOption.CREATE_NEW);
        ownsMarker = true;
        evidence.put("cleanup_pending", true);
        // A process death during deployment must leave a visible recovery hint.
        checkpoint.save();
        String image = image();
        String port = run("python3 -c 'import socket;s=socket.socket();s.bind((\"127.0.0.1\",0));"
                + "print(s.getsockname()[1])'", "guest_port");
        check(port.matches("[1-9][0-9]{3,4}"), "invalid_guest_port");
        int guestPort = Integer.parseInt(port);
        check(guestPort <= 65535, "guest_port_range");
        run("docker volume create --label orchestella.qa=" + name + " " + volume, "create_volume");
        // The nonce is written once by a short-lived container. The server has a read-only mount.
        String handler = "chmod 755 /srv && printf '%s\\n' '#!/bin/sh' "
                + "'while IFS= read -r line; do [ \"${#line}\" -gt 1 ] || break; done' "
                + "'printf \"HTTP/1.0 200 OK\\r\\nContent-Length: 36\\r\\n\\r\\n\"; cat /srv/body' "
                + ">/srv/http && chmod 755 /srv/http && printf %s " + proof + " >/srv/body && chmod 644 /srv/body";
        run("docker run --label orchestella.qa=" + name + " --pull=never --rm --network none -v " + volume + ":/srv " + image
                + " sh -ec " + W04GuestShell.shellQuote(handler), "seed_volume");
        String network = name + "-net";
        run("docker network create --driver bridge --label orchestella.qa=" + name + " " + network,
                "create_network");
        String common = "docker run -d --label orchestella.qa=" + name
                + " --pull=never --restart=unless-stopped --network " + network
                + " --read-only --cap-drop=ALL --security-opt=no-new-privileges --user 65534:65534"
                + " --memory=64m --pids-limit=32 --stop-timeout 2";
        // The backend has no published port. Only the mount-free front end
        // opts in to the same controls available from the workstation.
        backend = run(common + " --name " + name + "-backend --network-alias backend -v "
                + volume + ":/srv:ro " + image + " nc -ll -p 8080 -e /srv/http 2>/dev/null", "start_backend");
        check(backend.matches("[a-f0-9]{64}"), "backend_receipt");
        String id = run(common + " --label io.orchestella.service=true --name " + name
                + " -p 127.0.0.1:" + port + ":8080 " + image
                + " nc -ll -p 8080 -e /bin/sh -ec 'exec nc -w 4 backend 8080' 2>/dev/null", "start_container");
        check(id.matches("[a-f0-9]{64}"), "container_receipt");
        container = id;
        // Isolate container/bridge failures from Android forwarding failures.
        String request = "import http.client;c=http.client.HTTPConnection(\"127.0.0.1\"," + port
                + ",timeout=3);c.request(\"GET\",\"/\");r=c.getresponse();"
                + "assert r.status==200 and r.read(37)==b\"" + proof + "\"";
        run("(i=0; until python3 -c " + W04GuestShell.shellQuote(request)
                + " 2>/dev/null; do i=$((i+1)); test $i -lt 6 || exit 1; sleep .5; done)", "guest_http");
        evidence.put("guest_http", true);
        try (var reservation = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            local = PortForwardingRule.defaultRule(name, Protocol.TCP, reservation.getLocalPort(), guestPort);
        }
        forwarding.addRule(local, engine);
        expectHttp(20_000);
        evidence.put("initial_http", true);
    }

    /** Use the same private PTY and command protocol as the workstation. No direct
     * docker start or stop commands in the probe, even if an operation fails. */
    private void verifyAction(String action, String expected) throws Exception {
        var active = owner;
        var hub = active.secondaryTerminals();
        check(hub != null, "container_pty");
        var pty = hub.open(132, 32);
        try {
            var task = new FutureTask<>(() -> DockerServiceProtocol.INSTANCE.exchange(
                    pty.terminalOutput(), pty.terminalInput(), action, action.equals("list") ? null : container,
                    () -> owner == active && active.isRuntimeAlive()));
            try {
                var worker = new Thread(task, "w04-container-control");
                worker.setDaemon(true);
                worker.start();
                var rows = task.get(40, TimeUnit.SECONDS);
                var found = rows.stream().filter(row -> container.equals(row.getId())).findFirst();
                check(found.isPresent(), "container_not_listed");
                var row = found.get();
                check(row.getControllable() && name.equals(row.getName())
                        && row.getPorts().equals(java.util.List.of(local.guestPort())), "container_identity");
                check(expected.equals(row.getState()), "container_action_" + action);
            } finally {
                task.cancel(true);
            }
        } finally {
            pty.close();
        }
    }

    void verifyControls() throws Exception {
        verifyAction("list", "running");
        evidence.put("container_listed", true);
        verifyAction("stop", "exited");
        try {
            expectHttp(0);
            throw new Failure("container_still_serving");
        } catch (Failure stopped) {
            if (!"http_response".equals(stopped.getMessage())) throw stopped;
        }
        evidence.put("container_stopped", true);
        verifyAction("start", "running");
        expectHttp(20_000);
        evidence.put("container_started", true);
    }

    interface Checkpoint { void save() throws Exception; }

    // Compare changes, not wall clock age. A host crash or disconnected USB must
    // unwind the same try-with-resources as a failed HTTP check.
    private static final class HostLease {
        private final Path path;
        private long stamp = -1;
        private long changedAt;

        HostLease(Path path) { this.path = path; }

        void checkOwner() throws Exception {
            if (path == null) return;
            check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), "owner_cancelled");
            long current = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis();
            long now = SystemClock.elapsedRealtime();
            if (stamp != current) {
                stamp = current;
                changedAt = now;
            }
            check(now - changedAt < 240_000L, "owner_expired");
        }
    }

    void backgroundChecks(Context context, int seconds, boolean requireScreenOff, BooleanSupplier background,
            Path ownerFile, Checkpoint checkpoint) throws Exception {
        var power = context.getSystemService(PowerManager.class);
        var connectivity = context.getSystemService(ConnectivityManager.class);
        var network = connectivity.getActiveNetwork();
        int cadence = seconds <= 3600 ? 30 : 300;
        int count = Math.max(6, (seconds + cadence - 1) / cadence);
        long interval = (seconds * 1000L + count - 1) / count;
        int noninteractive = 0;
        int changes = 0;
        long maxGap = 0;
        int wake = 0;
        int protectedSamples = 0;
        var lease = new HostLease(ownerFile);
        var generation = ExecutionSessionRegistry.generation(instance, owner);
        evidence.put("background_planned", count).put("interval_ms", interval);
        checkpoint.save();
        lease.checkOwner();
        long start = SystemClock.elapsedRealtime();
        long last = start;
        for (int i = 1; i <= count; i++) {
            long due = start + seconds * 1000L * i / count;
            long remaining;
            while ((remaining = due - SystemClock.elapsedRealtime()) > 0) {
                Thread.sleep(Math.min(60_000L, remaining));
                lease.checkOwner();
                check(background.getAsBoolean(), "not_background");
                check(owner.isRuntimeAlive() && ExecutionSessionRegistry.get(instance) == owner, "background_runtime_lost");
                check(engine.isApplied(local), "background_listener_lost");
            }
            long late = SystemClock.elapsedRealtime() - due;
            evidence.put("sample_due_late_ms", late);
            check(late <= 10_000L, "background_gap");
            var snapshot = OrchestellaForegroundService.leaseSnapshot();
            if (snapshot.serviceRunning() && generation != null
                    && generation.equals(snapshot.generationByInstance().get(instance))) protectedSamples++;
            if (snapshot.wakeLockHeld()) wake++;
            if (!power.isInteractive()) noninteractive++;
            var next = connectivity.getActiveNetwork();
            if (!Objects.equals(network, next)) changes++;
            network = next;
            try {
                expectHttp(0);
            } catch (Failure unavailable) {
                evidence.put("listener_present", engine.isApplied(local));
                if (engine instanceof UmlPasstNetwork relay) {
                    evidence.put("relay_status", relay.status().name());
                }
                throw unavailable;
            }
            check(background.getAsBoolean(), "not_background");
            long now = SystemClock.elapsedRealtime();
            maxGap = Math.max(maxGap, now - last);
            evidence.put("background_checks", i).put("background_ms", now - start)
                    .put("max_gap_ms", maxGap).put("noninteractive_checks", noninteractive)
                    .put("network_changes", changes).put("foreground_service_checks", protectedSamples)
                    .put("wake_lock_checks", wake);
            check(maxGap <= interval + 10_000L, "background_gap");
            check(now - due <= 10_000L, "background_gap");
            // Fail while this boot's PTY can still remove the marked containers and volume.
            if (seconds > 3600 || requireScreenOff) check(protectedSamples == i, "foreground_service_lost");
            if (requireScreenOff) {
                check(noninteractive == i, "screen_interactive");
                check(wake == i, "wake_lock_lost");
            }
            if (seconds > 3600 || i % 10 == 0 || i == count) checkpoint.save();
            last = now;
        }
    }

    void verifyListenerClosed() throws Exception {
        check(!engine.isApplied(local), "first_rule_still_applied");
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", local.hostPort()), 2000);
            throw new Failure("first_listener_still_open");
        } catch (ConnectException refused) {
            evidence.put("first_listener_closed", true);
        }
    }

    void verifyLan(Path cache, String token) throws Exception {
        lan = PortForwardingRule.builder().id(name + "-lan").protocol(Protocol.TCP)
                .hostPort(49152 + new java.security.SecureRandom().nextInt(16384))
                .guestPort(local.guestPort()).bindAddress(PortForwardingRule.LAN_EXPOSED_ADDRESS)
                .allowLanExposure(true).build();
        forwarding.addRule(lan, engine);
        try {
            check(engine.isApplied(lan) && engine.boundAddress(lan) != null, "lan_not_bound");
            W04ServerForwarding.waitForHost(cache, token, lan.hostPort());
            evidence.put("lan_http", true);
        } finally {
            // Keep only the saved template. A new guest boot cannot renew LAN authorization.
            forwarding.setListening(lan.id(), engine, false);
        }
    }

    void verifyColdBoot(UmlInstanceLauncher.Session session, W04GuestShell current) throws Exception {
        String newBoot = connect(session, current);
        check(!newBoot.equals(boot), "same_kernel");
        evidence.put("new_kernel", true);
        if (lan != null) {
            check(forwarding.getRule(lan.id()).isPresent() && !engine.isApplied(lan)
                    && engine.boundAddress(lan) == null, "lan_reopened");
            evidence.put("lan_stayed_closed", true);
        }
        check(engine.isApplied(local), "local_rule_not_restored");
        expectHttp(35_000);
        String actual = run("docker inspect --format '{{.Id}} {{.State.Running}}"
                + " {{.HostConfig.RestartPolicy.Name}} {{(index .Mounts 0).Name}}' " + name + "-backend",
                "inspect_backend");
        check(actual.equals(backend + " true unless-stopped " + volume), "wrong_backend_or_volume");
        String front = run("docker inspect --format '{{.Id}} {{.State.Running}}"
                + " {{.HostConfig.RestartPolicy.Name}}' " + name, "inspect_recovered");
        check(front.equals(container + " true unless-stopped"), "wrong_frontend");
        evidence.put("same_container", true).put("same_backend", true)
                .put("same_volume", true).put("recovered_http", true);
    }

    private void expectHttp(long waitMs) throws Exception {
        byte[] expected = ("HTTP/1.0 200 OK\r\nContent-Length: 36\r\n\r\n" + proof)
                .getBytes(StandardCharsets.US_ASCII);
        byte[] received = new byte[expected.length];
        long deadline = SystemClock.elapsedRealtime() + waitMs;
        do {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", local.hostPort()), 2000);
                s.setSoTimeout(3500);
                s.getOutputStream().write("GET / HTTP/1.0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                // Read exactly the known response. No trailing newline or EOF is required.
                var input = new DataInputStream(s.getInputStream());
                long readDeadline = SystemClock.elapsedRealtime() + 3500L;
                for (int offset = 0; offset < received.length;) {
                    long left = readDeadline - SystemClock.elapsedRealtime();
                    if (left <= 0) throw new java.net.SocketTimeoutException();
                    s.setSoTimeout((int) left);
                    int n = input.read(received, offset, received.length - offset);
                    if (n < 0) throw new java.io.EOFException();
                    offset += n;
                }
                if (Arrays.equals(expected, received)) return;
            } catch (java.io.IOException unavailable) {
                // Docker may still be restoring its bridge. Do not start the container here.
            }
            if (SystemClock.elapsedRealtime() >= deadline) throw new Failure("http_response");
            SystemClock.sleep(600);
        } while (true);
    }

    private void clean(String ownerName) throws Exception {
        // Scope every operation to the saved random ID. Never prune the guest.
        try {
            forwarding.removeRule(ownerName + "-lan", engine);
        } finally {
            try {
                forwarding.removeRule(ownerName, engine);
            } finally {
                check(owner != null && owner.isRuntimeAlive(), "cleanup_requires_next_boot");
                String filter = " --filter label=orchestella.qa=" + ownerName;
                run("(set -e; c=$(docker ps -aq" + filter + "); "
                        + "if [ -n \"$c\" ]; then docker rm -f $c >/dev/null; fi; "
                        + "n=$(docker network ls --format '{{.Name}}'" + filter + "); "
                        + "if [ -n \"$n\" ]; then test \"$n\" = " + ownerName
                        + "-net && docker network rm \"$n\" >/dev/null || exit 1; fi; "
                        + "v=$(docker volume ls -q" + filter + "); "
                        + "if [ -n \"$v\" ]; then test \"$v\" = " + ownerName + "-data && docker volume rm \"$v\" >/dev/null || exit 1; fi; "
                        + "im=$(docker image ls -aq" + filter + "); "
                        + "if [ -n \"$im\" ]; then docker image rm $im >/dev/null; fi)", "cleanup_service");
            }
        }
        Files.delete(pending);
    }

    @Override public void close() throws Exception {
        // An earlier run's marker may still need recovery if connect() or clean(old) failed.
        if (ownsMarker) {
            clean(name);
            ownsMarker = false;
            evidence.put("cleanup_pending", false).put("cleaned", true);
        }
    }
}
