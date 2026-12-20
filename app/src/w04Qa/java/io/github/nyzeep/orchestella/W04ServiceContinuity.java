package io.github.nyzeep.orchestella;

import android.os.SystemClock;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingEngine;
import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import io.github.nyzeep.orchestella.runtime.distro.OfficialAlpineCatalog;
import io.github.nyzeep.orchestella.runtime.network.PortForwardingManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;

import org.json.JSONObject;

/** One disposable HTTP service. The second boot may observe Docker, never start or repair it. */
final class W04ServiceContinuity implements AutoCloseable {
    private final String name = "oe-continuity-" + UUID.randomUUID();
    private final String volume = name + "-data";
    private final PortForwardingManager forwarding;
    private final String proof;
    private final JSONObject evidence;
    private W04GuestShell shell;
    private PortForwardingEngine.Live engine;
    private String imported;
    private String container;
    private String boot;
    private boolean volumeCreated;
    private PortForwardingRule local;
    private PortForwardingRule lan;

    W04ServiceContinuity(String instance, Path files, String token, JSONObject evidence) throws Exception {
        check(token.matches("[a-f0-9]{32}"), "invalid_service_token");
        this.proof = "w04-" + token;
        this.evidence = evidence;
        forwarding = PortForwardingManager.forInstance(instance, files.resolve("network"));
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
        String id = run("docker image import --message=" + name + " " + archive, "image_import");
        check(id.matches("sha256:[a-f0-9]{64}"), "image_receipt");
        imported = id;
        return id;
    }

    void deploy(UmlInstanceLauncher.Session session, W04GuestShell current) throws Exception {
        boot = connect(session, current);
        String image = image();
        String port = run("python3 -c 'import socket;s=socket.socket();s.bind((\"127.0.0.1\",0));"
                + "print(s.getsockname()[1])'", "guest_port");
        check(port.matches("[1-9][0-9]{3,4}"), "invalid_guest_port");
        int guestPort = Integer.parseInt(port);
        check(guestPort <= 65535, "guest_port_range");
        run("docker volume create --label orchestella.qa=" + name + " " + volume, "create_volume");
        volumeCreated = true;
        // The nonce is written once by a short-lived container. The server has a read-only mount.
        String handler = "printf '%s\\n' '#!/bin/sh' 'IFS= read -r req || exit 1' "
                + "'printf \"HTTP/1.0 200 OK\\r\\nContent-Length: 36\\r\\n\\r\\n\"; cat /srv/body' "
                + ">/srv/http && chmod 755 /srv/http && printf %s " + proof + " >/srv/body && chmod 644 /srv/body";
        run("docker run --pull=never --rm --network none -v " + volume + ":/srv " + image
                + " sh -ec " + W04GuestShell.shellQuote(handler), "seed_volume");
        String id = run("docker run -d --pull=never --restart=unless-stopped --name " + name
                + " --read-only --cap-drop=ALL --security-opt=no-new-privileges --user 65534:65534"
                + " --memory=64m --pids-limit=32 -v " + volume + ":/srv:ro -p 127.0.0.1:" + port
                + ":8080 " + image + " nc -ll -p 8080 -e /srv/http 2>/dev/null", "start_container");
        check(id.matches("[a-f0-9]{64}"), "container_receipt");
        container = id;
        try (var reservation = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            local = PortForwardingRule.defaultRule(name, Protocol.TCP, reservation.getLocalPort(), guestPort);
        }
        forwarding.addRule(local, engine);
        expectHttp(20_000);
        evidence.put("initial_http", true);
    }

    void backgroundChecks() throws Exception {
        long start = SystemClock.elapsedRealtime();
        for (int i = 0; i < 6; i++) {
            SystemClock.sleep(2500);
            expectHttp(0);
        }
        evidence.put("background_checks", 6).put("background_ms", SystemClock.elapsedRealtime() - start);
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
                + " {{.HostConfig.RestartPolicy.Name}} {{(index .Mounts 0).Name}}' " + name, "inspect_recovered");
        check(actual.equals(container + " true unless-stopped " + volume), "wrong_container_or_volume");
        evidence.put("same_container", true).put("same_volume", true).put("recovered_http", true);
    }

    private void expectHttp(long waitMs) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + waitMs;
        do {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", local.hostPort()), 2000);
                s.setSoTimeout(3500);
                s.getOutputStream().write("GET / HTTP/1.0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                var input = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                if ("HTTP/1.0 200 OK".equals(input.readLine()) && "Content-Length: 36".equals(input.readLine())
                        && "".equals(input.readLine()) && proof.equals(input.readLine())) return;
            } catch (java.io.IOException unavailable) {
                // Docker may still be restoring its bridge. Do not start the container here.
            }
            if (SystemClock.elapsedRealtime() >= deadline) throw new Failure("http_response");
            SystemClock.sleep(600);
        } while (true);
    }

    @Override public void close() throws Exception {
        // Do not touch unrelated containers or use a global prune on a shared QA disk.
        try {
            if (lan != null) forwarding.removeRule(lan.id(), engine);
        } finally {
            try {
                if (local != null) forwarding.removeRule(local.id(), engine);
            } finally {
                String cleanup = "rc=0";
                if (container != null) cleanup += "; docker rm -f " + container + " >/dev/null || rc=1";
                if (volumeCreated) cleanup += "; docker volume rm " + volume + " >/dev/null || rc=1";
                if (imported != null) cleanup += "; docker image rm " + imported + " >/dev/null || rc=1";
                if (shell != null && (volumeCreated || imported != null)) {
                    run("(" + cleanup + "; exit $rc)", "cleanup_service");
                }
            }
        }
        evidence.put("cleaned", true);
    }
}
