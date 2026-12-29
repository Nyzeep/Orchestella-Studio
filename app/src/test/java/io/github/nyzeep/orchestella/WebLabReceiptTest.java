package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.Assert.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class WebLabReceiptTest {
    @Test public void staleInstanceAndWrongContentCannotSucceedEvenWith200() throws Exception {
        for (String marker : new String[]{"stale", "current"}) {
            try (ServerSocket server = new ServerSocket()) {
                server.bind(new InetSocketAddress("127.0.0.1", 0));
                server.setSoTimeout(3000);
                FutureTask<Void> response = new FutureTask<>(() -> {
                    try (Socket client = server.accept()) {
                        client.setSoTimeout(3000);
                        var in = new java.io.BufferedReader(new java.io.InputStreamReader(client.getInputStream(), US_ASCII));
                        while (!in.readLine().isEmpty()) { /* discard request */ }
                        String page = marker.equals("stale") ? "match" : "wrong";
                        client.getOutputStream().write(("HTTP/1.0 200 OK\r\nX-Web-Lab: " + marker
                                + "\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: 5\r\n\r\n" + page).getBytes(US_ASCII));
                    }
                    return null;
                });
                new Thread(response).start();
                var ticket = new WebLabGuest.Ticket("test", "current");
                assertThrows(WebLabGuest.Problem.class, () -> ticket.read(server.getLocalPort(), "match".getBytes(US_ASCII)));
                response.get(4, TimeUnit.SECONDS);
            }
        }
    }

    @Test public void invalidNamesEncodingAndSizesAreRejected() {
        assertFalse(WebLabGuest.valid("web-lab-123abc\n"));
        assertFalse(WebLabGuest.valid(null));
        assertThrows(IOException.class, () -> WebLabGuest.checkPage(new byte[]{(byte) 0xc0}));
        assertThrows(IOException.class, () -> WebLabGuest.checkPage(new byte[0]));
        assertThrows(IOException.class, () -> WebLabGuest.checkPage(new byte[WebLabGuest.LIMIT + 1]));
        assertThrows(IOException.class, () -> WebLabGuest.checkPage(new byte[]{0, 42}));
        for (String name : new String[]{"../outside", ".hidden", "a/b", "a\\b", "a\nSAVE", "a..b", "a;id"}) {
            assertThrows(IOException.class, () -> new WebLabGuest.Target("developer", name, "index.html").request());
        }
        for (String entry : new String[]{"/index.html", "../index.html", "run.sh", "index.htm", "other/index.html"}) {
            assertThrows(IOException.class, () -> new WebLabGuest.Target("developer", "中文", entry).request());
        }
        for (String user : new String[]{"root", "nobody", "-user", "name\nuser", "a;sh"}) {
            assertThrows(IOException.class, () -> new WebLabGuest.Target(user, "中文", "index.html").request());
        }
    }
}
