package io.github.nyzeep.orchestella;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import io.github.nyzeep.orchestella.runtime.contract.BridgeClient;
import io.github.nyzeep.orchestella.runtime.contract.BridgeControl;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Connects the app to the guest Bridge over the abstract-socket control
 * channel served by the packaged QEMU (bounded retries while the guest agent
 * starts), then drives the v1 protocol as the host initiator through
 * {@link BridgeClient} with this instance's token (smoke-harness wire: the
 * host sends HELLO/PING/RESIZE and the guest agent answers READY/PONG/OK),
 * and continuously dispatches guest-initiated commands such as notify and open-url.
 */
public final class BridgeConnector {
    /** Bridge session milestones for the host UI. */
    public interface Events {
        void onReady();

        void onPong();

        void onResize(int columns, int rows);

        default void onNotification(String title, String message) {}

        default void onOpenUrl(String url) {}
    }

    /** Result of one bridge session. */
    public static final class Session {
        public final int outcome;
        /** The connected control socket on the abstract-socket path; null
         * when the session ran over caller-owned streams (AVF path). */
        public final LocalSocket socket;

        Session(int outcome, LocalSocket socket) {
            this.outcome = outcome;
            this.socket = socket;
        }
    }

    private static final int CONNECT_ATTEMPTS = 100;
    private static final long CONNECT_BACKOFF_MS = 200;

    /**
     * Drives one host-initiated bridge session: HELLO/READY, PING/PONG and
     * RESIZE, then holds the control channel open until the guest closes it.
     * Retries the socket connect while the guest boots.
     */
    public Session serve(String socketName, String bridgeToken, int columns, int rows,
            Events events) throws IOException, InterruptedException {
        return serve(socketName, bridgeToken, columns, rows, events, null, null);
    }

    /**
     * Drives one host-initiated bridge session with notification and url opener adapters.
     */
    public Session serve(String socketName, String bridgeToken, int columns, int rows,
            Events events, BridgeControl.Notification notification,
            BridgeControl.UrlOpener urlOpener) throws IOException, InterruptedException {
        return serve(socketName, bridgeToken, columns, rows, events, notification, urlOpener, null);
    }

    /**
     * Drives one host-initiated bridge session with notification, url opener, and clipboard adapters.
     */
    public Session serve(String socketName, String bridgeToken, int columns, int rows,
            Events events, BridgeControl.Notification notification,
            BridgeControl.UrlOpener urlOpener, BridgeControl.Clipboard clipboard)
            throws IOException, InterruptedException {
        LocalSocket socket = connectWithRetry(socketName);
        try (InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream()) {
            return new Session(
                    serveControl(in, out, bridgeToken, columns, rows, events, notification,
                            urlOpener, clipboard),
                    socket);
        }
    }

    /**
     * Drives the identical host-initiated bridge session over caller-owned
     * streams — the AVF strategy's vsock control channel. This method does
     * NOT close the streams: their lifecycle belongs to the transport owner.
     */
    public Session serveStreams(InputStream in, OutputStream out, String bridgeToken,
            int columns, int rows, Events events, BridgeControl.Notification notification,
            BridgeControl.UrlOpener urlOpener) throws IOException, InterruptedException {
        return serveStreams(in, out, bridgeToken, columns, rows, events, notification, urlOpener, null);
    }

    /**
     * Drives the host-initiated bridge session over caller-owned streams with clipboard support.
     */
    public Session serveStreams(InputStream in, OutputStream out, String bridgeToken,
            int columns, int rows, Events events, BridgeControl.Notification notification,
            BridgeControl.UrlOpener urlOpener, BridgeControl.Clipboard clipboard)
            throws IOException, InterruptedException {
        return new Session(
                serveControl(in, out, bridgeToken, columns, rows, events, notification,
                        urlOpener, clipboard),
                null);
    }

    /** Uses the session's cached client; no second reader may ever own its control stream. */
    public Session serveSession(ExecutionSession session, String bridgeToken, int columns, int rows,
            Events events, BridgeControl.Notification notification, BridgeControl.UrlOpener urlOpener,
            BridgeControl.Clipboard clipboard) throws IOException, InterruptedException {
        LaunchStageObserver trace = session.launchStageObserver();
        BridgeClient client = session.bridgeClient();
        if (client == null) throw new IOException("Bridge control is unavailable");
        notifyChannelConnected(trace);
        client.setDiagnosticListener(message -> android.util.Log.i("OrchestellaBridge", message));
        android.util.Log.i("OrchestellaBridge", "session control start state=" + client.readinessState());
        BridgeControl.Seams seams = createSeams(events, notification, urlOpener, clipboard);
        client.startResponsePump(line -> {
            if (!client.isReady()) return "ORCHESTELLA/ERROR unauthenticated\n";
            BridgeControl.Result dispatched = BridgeControl.dispatch(line, seams);
            // Guest-to-host clipboard pushes forwarded by guest-agent's IPC socket are one-way;
            // writing ORCHESTELLA/OK back causes guest-agent to reply unsupported-command and
            // tear down the shared control channel with unsolicited_response.
            if (BridgeControl.isClipboardCommand(line)
                    && line.toUpperCase(java.util.Locale.ROOT).contains("CLIPBOARD PUT")) {
                return "";
            }
            return dispatched.wireResponse();
        });
        boolean authenticated;
        try {
            authenticated = client.handshake(bridgeToken).accepted();
        } catch (IOException | RuntimeException failure) {
            notifyAuthenticated(trace, false);
            throw failure;
        }
        notifyAuthenticated(trace, authenticated);
        if (!authenticated) return new Session(3, null);
        events.onReady();
        boolean pong = client.ping().accepted();
        notifyGuestCommand(trace, pong);
        if (pong) events.onPong();
        if (columns > 0 && rows > 0 && client.resize(columns, rows).accepted()) events.onResize(columns, rows);
        client.awaitResponsePump();
        return new Session(0, null);
    }

    /**
     * Stage trace hooks (ticket 27), fired at the existing serving route's own
     * handler signals: the stage facts come from the handshake/ping results the
     * connector already consumed — never from a second reader and never from
     * terminal text. Observation failures are swallowed.
     */
    static void notifyChannelConnected(LaunchStageObserver trace) {
        if (trace == null) return;
        try {
            trace.onGate(ProductionStageRecorder.Stage.VSOCK_CONNECTED);
        } catch (RuntimeException | LinkageError ignored) {
            // Observation must never affect serving.
        }
    }

    static void notifyAuthenticated(LaunchStageObserver trace, boolean accepted) {
        if (trace == null) return;
        try {
            if (accepted) {
                trace.onGateAuthenticated(ProductionStageRecorder.Stage.AGENT_AUTHENTICATED);
            } else {
                trace.onFailure(ProductionStageRecorder.Failure.READINESS_FAILED);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Observation must never affect serving.
        }
    }

    static void notifyGuestCommand(LaunchStageObserver trace, boolean accepted) {
        if (trace == null) return;
        try {
            if (accepted) {
                trace.onGateAuthenticated(ProductionStageRecorder.Stage.GUEST_COMMAND_OK);
            } else {
                trace.onFailure(ProductionStageRecorder.Failure.GUEST_COMMAND_FAILED);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Observation must never affect serving.
        }
    }

    private int serveControl(InputStream in, OutputStream out, String bridgeToken, int columns,
            int rows, Events events, BridgeControl.Notification notification,
            BridgeControl.UrlOpener urlOpener, BridgeControl.Clipboard clipboard)
            throws IOException, InterruptedException {
        BridgeClient client = new BridgeClient(in, out);
        if (!client.handshake(bridgeToken).accepted()) {
            return 3;
        }
        events.onReady();
        if (client.ping().accepted()) {
            events.onPong();
        }
        if (columns > 0 && rows > 0 && client.resize(columns, rows).accepted()) {
            events.onResize(columns, rows);
        }
        serveControlLoop(in, out, events, notification, urlOpener, clipboard);
        return 0;
    }

    /**
     * Serves the bidirectional control loop for guest-initiated commands
     * (such as NOTIFY and OPEN-URL) until the guest closes the channel.
     */
    static void serveControlLoop(InputStream in, OutputStream out, Events events,
            BridgeControl.Notification notification, BridgeControl.UrlOpener urlOpener)
            throws IOException {
        serveControlLoop(in, out, events, notification, urlOpener, null);
    }

    /**
     * Serves the bidirectional control loop for guest-initiated commands
     * (such as NOTIFY, OPEN-URL, and CLIPBOARD) until the guest closes the channel.
     */
    static void serveControlLoop(InputStream in, OutputStream out, Events events,
            BridgeControl.Notification notification, BridgeControl.UrlOpener urlOpener,
            BridgeControl.Clipboard clipboard)
            throws IOException {
        BridgeControl.Seams seams = createSeams(events, notification, urlOpener, clipboard);
        while (true) {
            String requestLine = readLine(in);
            if (requestLine == null) break;
            if (requestLine.isEmpty()) continue;
            BridgeControl.Result result = BridgeControl.dispatch(requestLine, seams);
            out.write(result.wireResponse().getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
    }

    private static BridgeControl.Seams createSeams(Events events, BridgeControl.Notification notification,
            BridgeControl.UrlOpener urlOpener, BridgeControl.Clipboard clipboard) {
        return BridgeControl.Seams.of(
                null,
                null,
                (title, message) -> {
                    boolean handled = notification != null && notification.notify(title, message);
                    if (handled && events != null) {
                        events.onNotification(title, message);
                    }
                    return handled;
                },
                url -> {
                    boolean handled = urlOpener != null && urlOpener.openUrl(url);
                    if (handled && events != null) {
                        events.onOpenUrl(url);
                    }
                    return handled;
                },
                null,
                clipboard);

    }


    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            buffer.write(b);
            if (b == '\n') {
                return new String(buffer.toByteArray(), StandardCharsets.US_ASCII);
            }
            if (buffer.size() > 2048) {
                while ((b = in.read()) != -1 && b != '\n') {
                    // discard oversized line
                }
                return "";
            }
        }
        if (buffer.size() == 0) {
            return null;
        }
        return new String(buffer.toByteArray(), StandardCharsets.US_ASCII);
    }

    /** Opens a raw stream to the terminal channel (guest console ttyAMA0). */
    public LocalSocket connectTerminal(String socketName) throws IOException,
            InterruptedException {
        return connectWithRetry(socketName);
    }

    private LocalSocket connectWithRetry(String socketName) throws IOException,
            InterruptedException {
        LocalSocketAddress address = new LocalSocketAddress(socketName,
                LocalSocketAddress.Namespace.ABSTRACT);
        IOException last = null;
        for (int attempt = 0; attempt < CONNECT_ATTEMPTS; attempt++) {
            try {
                LocalSocket socket = new LocalSocket();
                socket.connect(address);
                return socket;
            } catch (IOException e) {
                last = e;
                Thread.sleep(CONNECT_BACKOFF_MS);
            }
        }
        throw last != null ? last : new IOException("bridge connect failed");
    }
}
