package io.github.nyzeep.orchestella;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.SystemClock;
import android.util.Log;

import io.github.nyzeep.orchestella.audio.LowLatencyAudioPlayer;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.KeyEvent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;

import org.json.JSONArray;
import org.json.JSONObject;

/** Observes a live full-profile QA session while a host operator changes the default network. */
final class W04NetworkStabilityProbe {
    private static final String TAG = "W045NetworkProbe";
    private static final long SAMPLE_MS = 100L;
    private static final long GAP_MS = 500L;
    private static final long STARTUP_MS = 15_000L;
    private static final int LINUX_KEY_B = 48;
    private static final String KEYBOARD_FIXTURE = """
            import pathlib, select, sys, tty
            tty.setcbreak(sys.stdin.fileno())
            output = pathlib.Path(sys.argv[1])
            frame = 0
            while True:
                print(f'\\rOrchestella QA {frame:05d}', end='', flush=True)
                ready, _, _ = select.select([sys.stdin], [], [], .08)
                if ready:
                    key = sys.stdin.read(1)
                    if key in ('a', 'b'):
                        with output.open('a') as marker:
                            marker.write(key)
                frame += 1
            """;
    private static final String PCM_FIXTURE = """
            import math, struct, sys
            signal = b''.join(struct.pack('<hh', sample, sample) for sample in
                (int(2400 * math.sin(2 * math.pi * 440 * i / 48000)) for i in range(4800)))
            while True:
                sys.stdout.buffer.write(signal)
                sys.stdout.buffer.flush()
            """;

    private W04NetworkStabilityProbe() {}

    static void run(Context target, UmlInstanceLauncher.Session session, String instanceId, W04GuestShell shell,
            DesktopActivity desktop, JSONObject result, String runToken, int seconds,
            String requestedDisplayShm) throws Exception {
        require(session.displayChannel() instanceof UmlDisplaySession, "network_display_session");
        UmlDisplaySession display = (UmlDisplaySession) session.displayChannel();
        DoubleBufferedRenderer renderer = desktop.surfaceControllerForQa().view().getController().getRenderer();
        LowLatencyAudioPlayer player = desktop.peripheralControllerForQa().audioPlayerForQa();
        require(player != null, "network_audio_player");
        long guestPid = session.guestPid();
        require(guestPid > 0, "network_guest_pid");
        String expectedTransport = "true".equals(requestedDisplayShm) ? "SHM"
                : "false".equals(requestedDisplayShm) ? "ZRLE" : "preserve";
        result.put("guest_pid_before", guestPid).put("sample_period_ms", SAMPLE_MS)
                .put("gap_reporting_floor_ms", GAP_MS).put("requested_seconds", seconds)
                .put("requested_transport", expectedTransport);

        String suffix = runToken.substring(0, 8);
        String visualUnit = "orchestella-w045-visual-" + suffix;
        String audioUnit = "orchestella-w045-audio-" + suffix;
        String marker = "/tmp/orchestella-w045-keys-" + suffix;
        ConnectivityManager networks = Objects.requireNonNull(target.getSystemService(ConnectivityManager.class));
        JSONArray changes = new JSONArray();
        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                String route = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi"
                        : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "cellular" : "other";
                recordRoute(changes, route, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
            }

            @Override
            public void onLost(Network network) {
                recordRoute(changes, "lost", false);
            }
        };

        networks.registerDefaultNetworkCallback(callback);
        try {
            String launch = "systemd-run --user --quiet --collect --property=RuntimeMaxSec=" + (seconds + 60)
                    + " --setenv=XDG_RUNTIME_DIR=\"$XDG_RUNTIME_DIR\" --setenv=WAYLAND_DISPLAY=\"$WAYLAND_DISPLAY\"";
            checked(shell, launch + " --unit=" + visualUnit + " -- foot -T 'Orchestella QA' "
                    + pythonCommand(KEYBOARD_FIXTURE) + " " + marker, "network_visual_fixture");
            String audio = pythonCommand(PCM_FIXTURE)
                    + " | pacat --playback --raw --format=s16le --rate=48000 --channels=2 --volume=4096";
            checked(shell, launch + " --unit=" + audioUnit + " -- sh -c "
                    + W04GuestShell.shellQuote(audio), "network_audio_fixture");
            checked(shell, "systemctl --user is-active --quiet " + visualUnit
                    + " && systemctl --user is-active --quiet " + audioUnit,
                    "network_fixtures_inactive");

            long initialFrames = renderer.getRenderedFrameCount();
            long initialAudio = player.getTotalWrittenBytes();
            long armedUntil = SystemClock.elapsedRealtime() + STARTUP_MS;
            while (renderer.getRenderedFrameCount() <= initialFrames
                    || player.getTotalWrittenBytes() <= initialAudio) {
                require(SystemClock.elapsedRealtime() < armedUntil, "network_no_baseline_frame_or_pcm");
                SystemClock.sleep(SAMPLE_MS);
            }
            checkInput(shell, display, marker, "a", KeyEvent.KEY_A);
            result.put("guest_public_probe_before", probeGuestPublicReachability(shell));
            observe(session, instanceId, display, renderer, player, result, seconds, guestPid, expectedTransport);
            checkInput(shell, display, marker, "ab", LINUX_KEY_B);
            result.put("guest_public_probe_after", probeGuestPublicReachability(shell));
            result.put("keyboard_echo", "both");
        } catch (FixtureFailure failure) {
            result.put("failure_reason", failure.getMessage());
            throw failure;
        } finally {
            networks.unregisterNetworkCallback(callback);
            synchronized (changes) {
                result.put("default_network_events", changes);
            }
            boolean cleaned = false;
            try {
                W04GuestShell.CommandResult cleanup = shell.run(W04GuestShell.asDesktopUser(
                        "systemctl --user stop " + visualUnit + " " + audioUnit + "; "
                        + "if systemctl --user is-active --quiet " + visualUnit + " " + audioUnit
                        + "; then exit 1; fi; rm -f " + marker), 10_000);
                cleaned = cleanup.completed() && cleanup.exitCode() == 0;
            } catch (IOException cleanupFailure) {
                Log.w(TAG, "fixture cleanup not acknowledged");
            }
            result.put("fixture_cleanup_acknowledged", cleaned);
        }
        require(result.optBoolean("fixture_cleanup_acknowledged"), "network_fixture_cleanup");
        result.put("passed", true);
    }

    private static void observe(UmlInstanceLauncher.Session session, String instanceId, UmlDisplaySession display,
            DoubleBufferedRenderer renderer, LowLatencyAudioPlayer player, JSONObject result,
            int seconds, long guestPid, String expectedTransport) throws Exception {
        long start = SystemClock.elapsedRealtime();
        long now = start;
        GapTracker frames = new GapTracker(now, renderer.getRenderedFrameCount());
        GapTracker receive = new GapTracker(now, display.totalReceivedFrames());
        GapTracker pcm = new GapTracker(now, player.getTotalWrittenBytes());
        long underrunsBefore = player.getCompensator().getUnderrunCount();
        JSONArray transitions = new JSONArray();
        String transport = display.activeTransportLabel();
        UmlPasstNetwork.Status passt = session.networkStatus();
        result.put("start_elapsed_ms", start).put("initial_transport", transport)
                .put("transport_events", transitions);
        Log.i(TAG, "ready elapsed_ms=" + start + " transport=" + transport);
        if (!"preserve".equals(expectedTransport)) {
            require(expectedTransport.equals(transport),
                    "network_initial_transport_mismatch_expected_" + expectedTransport + "_actual_" + transport);
        }
        try {
            while (now - start < seconds * 1_000L) {
                SystemClock.sleep(SAMPLE_MS);
                now = SystemClock.elapsedRealtime();
                frames.sample(now, renderer.getRenderedFrameCount());
                receive.sample(now, display.totalReceivedFrames());
                pcm.sample(now, player.getTotalWrittenBytes());
                String next = display.activeTransportLabel();
                UmlPasstNetwork.Status nextPasst = session.networkStatus();
                if (!next.equals(transport) || nextPasst != passt) {
                    transport = next;
                    passt = nextPasst;
                    transitions.put(new JSONObject().put("elapsed_ms", now)
                            .put("display_transport", transport).put("network_status", passt.name()));
                }
                require(ExecutionSessionRegistry.get(instanceId) == session
                        && session.guestPid() == guestPid, "network_guest_replaced");
            }
        } finally {
            result.put("end_elapsed_ms", now).put("host_rendered_frames", frames.result(now))
                    .put("received_frames", receive.result(now)).put("audio_track_bytes", pcm.result(now))
                    .put("audio_underrun_delta", player.getCompensator().getUnderrunCount() - underrunsBefore)
                    .put("guest_pid_after", session.guestPid()).put("final_transport", transport);
        }
        require(frames.advancing(now) && receive.advancing(now), "network_frames_did_not_recover");
        require(pcm.advancing(now), "network_pcm_did_not_recover");
        require(result.getString("initial_transport").equals(transport), "network_transport_changed");
        if (!"preserve".equals(expectedTransport)) {
            require(expectedTransport.equals(transport),
                    "network_final_transport_mismatch_expected_" + expectedTransport + "_actual_" + transport);
        }
    }

    private static JSONObject probeGuestPublicReachability(W04GuestShell shell) {
        JSONObject probe = new JSONObject();
        try {
            W04GuestShell.CommandResult res = shell.run(
                    "python3 -c \"import socket; s = socket.create_connection(('1.1.1.1', 443), 4); s.close(); print('PUBLIC_TCP_OK')\" "
                    + "|| python3 -c \"import socket; s = socket.create_connection(('223.5.5.5', 443), 4); s.close(); print('PUBLIC_TCP_OK')\"",
                    10_000);
            boolean ok = res.completed() && res.exitCode() == 0 && res.stdout().contains("PUBLIC_TCP_OK");
            probe.put("ok", ok).put("exit_code", res.exitCode()).put("completed", res.completed());
        } catch (Exception failure) {
            try {
                probe.put("ok", false).put("error", failure.getClass().getSimpleName());
            } catch (Exception ignored) {
                // Best-effort diagnostic metadata.
            }
        }
        return probe;
    }

    private static void checkInput(W04GuestShell shell, DisplayChannel display, String marker,
            String expected, int key) throws IOException {
        long timestamp = System.nanoTime();
        boolean down = display.sendInputEvent(KeyEvent.press(key, 0, timestamp));
        boolean up = display.sendInputEvent(KeyEvent.release(key, 0, System.nanoTime()));
        require(down && up, "network_input_rejected");
        checked(shell, "for i in $(seq 20); do [ \"$(cat " + marker + " 2>/dev/null)\" = " + expected
                + " ] && exit 0; sleep .1; done; exit 1", "network_input_not_delivered");
    }

    private static void checked(W04GuestShell shell, String command, String failure) throws IOException {
        W04GuestShell.CommandResult status = shell.run(W04GuestShell.asDesktopUser(command), 10_000);
        require(status.completed() && status.exitCode() == 0, failure);
    }

    private static void recordRoute(JSONArray changes, String route, boolean validated) {
        long now = SystemClock.elapsedRealtime();
        synchronized (changes) {
            if (changes.length() >= 200) return;
            JSONObject previous = changes.optJSONObject(changes.length() - 1);
            if (previous != null && route.equals(previous.optString("route"))
                    && validated == previous.optBoolean("validated")) return;
            changes.put(new JSONObject(java.util.Map.of("elapsed_ms", now, "route", route, "validated", validated)));
        }
    }

    private static String pythonCommand(String source) {
        String encoded = Base64.getEncoder().encodeToString(source.getBytes(StandardCharsets.UTF_8));
        return "python3 -u -c 'import base64,sys; exec(base64.b64decode(sys.argv.pop(1)))' " + encoded;
    }

    private static void require(boolean condition, String failure) throws FixtureFailure {
        if (!condition) throw new FixtureFailure(failure);
    }

    private static final class FixtureFailure extends IOException {
        FixtureFailure(String failure) {
            super(failure);
        }
    }

    private static final class GapTracker {
        private final long initialCount;
        private final JSONArray gaps = new JSONArray();
        private long count;
        private long lastProgress;
        private long maxGap;

        GapTracker(long now, long count) {
            this.lastProgress = now;
            this.count = count;
            this.initialCount = count;
        }

        void sample(long now, long nextCount) {
            if (count == nextCount) return;
            long gap = now - lastProgress;
            maxGap = Math.max(maxGap, gap);
            if (gap >= GAP_MS && gaps.length() < 200) {
                gaps.put(new JSONObject(java.util.Map.of("last_sample_ms", lastProgress, "resumed_sample_ms", now)));
            }
            count = nextCount;
            lastProgress = now;
        }

        boolean advancing(long now) {
            return count > initialCount && now - lastProgress < GAP_MS;
        }

        JSONObject result(long now) throws Exception {
            return new JSONObject().put("delta", count - initialCount).put("closed_gaps", gaps)
                    .put("max_observed_gap_ms", Math.max(maxGap, now - lastProgress))
                    .put("final_gap_ms", now - lastProgress);
        }
    }
}
