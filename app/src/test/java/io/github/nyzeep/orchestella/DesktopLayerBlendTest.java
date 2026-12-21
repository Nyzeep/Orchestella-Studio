package io.github.nyzeep.orchestella;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class DesktopLayerBlendTest {
    private static byte[] request(int serial, int width, int height, int ack) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeInt(0x4f424c31);
        out.writeInt(serial);
        out.writeInt(width);
        out.writeInt(height);
        out.writeLong(0L);
        out.writeInt(ack);
        return bytes.toByteArray();
    }

    private static void exchange(DesktopLayerBlend client, byte[] input, ByteArrayOutputStream output,
                                 DesktopLayerBlend.Kernel kernel) {
        assertThrows(IOException.class, () -> client.serve(
                new DataInputStream(new ByteArrayInputStream(input)), new DataOutputStream(output),
                ByteBuffer.allocateDirect(8), kernel));
    }

    @Test public void fullTileAndShortTailUseOneMappingAndBoundedStreamWrites() throws Exception {
        var input = new ByteArrayOutputStream();
        var frames = new DataOutputStream(input);
        byte[] pixels = new byte[262144 * 8];
        new java.util.Random(17).nextBytes(pixels);
        frames.write(request(10, 512, 512, 10), 0, 16);
        frames.write(pixels);
        frames.writeInt(10);
        frames.write(request(11, 1, 1, 11));
        var output = new ByteArrayOutputStream() {
            @Override public void write(byte[] bytes, int offset, int length) {
                assertTrue(bytes.length <= 65536);
                super.write(bytes, offset, length);
            }
        };
        var client = new DesktopLayerBlend();
        ByteBuffer mapping = ByteBuffer.allocateDirect(pixels.length);
        assertThrows(java.io.EOFException.class, () -> client.serve(
                new DataInputStream(new ByteArrayInputStream(input.toByteArray())),
                new DataOutputStream(output), mapping, (data, count) -> {
                    assertSame(mapping, data);
                    assertEquals(count * 8, data.remaining());
                    if (count == 1) assertEquals(0, data.getLong(0));
                    else assertEquals(ByteBuffer.wrap(pixels), data);
                    return true;
                }));
        var expected = new ByteArrayOutputStream();
        var replies = new DataOutputStream(expected);
        replies.writeInt(10);
        replies.write(pixels, 0, 262144 * 4);
        replies.writeLong(11L << 32);
        assertArrayEquals(expected.toByteArray(), output.toByteArray());
        assertEquals(2, client.applied());
        assertEquals(262145, client.pixels());
        var stats = client.stats();
        assertEquals(3145740L, stats.payloadBytes());
        assertTrue(stats.exchangeNs() >= stats.computeNs());
        assertTrue(stats.computeNs() > 0);
        client.reset();
        assertNotEquals(stats.generation(), client.stats().generation());
        assertEquals(0, client.stats().payloadBytes());
    }

    @Test public void onlyAppliedRepliesCountAndGenerationRevokesEvidence() throws Exception {
        var client = new DesktopLayerBlend();
        var input = new ByteArrayOutputStream();
        input.write(request(42, 1, 1, 42));
        input.write(request(42, 1, 1, 42)); // replay
        var output = new ByteArrayOutputStream();
        exchange(client, input.toByteArray(), output, (data, count) -> {
            assertTrue(data.isDirect());
            assertEquals(8, data.remaining());
            assertEquals(1, count);
            data.putInt(0, 123);
            return true;
        });
        assertEquals(1, client.applied());
        assertEquals(1, client.pixels());
        assertArrayEquals(new byte[]{0, 0, 0, 42, 0, 0, 0, 123}, output.toByteArray());
        client.reset();
        assertEquals(0, client.applied());
        assertEquals(0, client.pixels());
        client.close();
        assertFalse(client.live());
    }

    @Test public void malformedExtentsNeverReachGpu() throws Exception {
        var client = new DesktopLayerBlend();
        var calls = new AtomicInteger();
        for (int[] size : new int[][]{{0, 1}, {-1, 1}, {1, 4097}, {4096, 4096},
                {Integer.MAX_VALUE, Integer.MAX_VALUE}}) {
            exchange(client, request(1, size[0], size[1], 1), new ByteArrayOutputStream(),
                    (data, count) -> calls.incrementAndGet() > 0);
        }
        assertEquals(0, calls.get());
        assertEquals(0, client.applied());
    }

    @Test public void dispatchFailureAndBadAckDoNotCount() throws Exception {
        var client = new DesktopLayerBlend();
        var output = new ByteArrayOutputStream();
        exchange(client, request(2, 1, 1, 2), output, (data, n) -> false);
        assertEquals(0, output.size());
        exchange(client, request(2, 1, 1, 3), output, (data, n) -> true);
        assertEquals(8, output.size());
        assertEquals(0, client.applied());
        assertEquals(0, client.stats().computeNs());
        assertEquals(0, client.stats().payloadBytes());
    }

    @Test public void lateAckAfterGenerationChangeCannotPromoteNewDesktop() throws Exception {
        var client = new DesktopLayerBlend();
        var output = new ByteArrayOutputStream();
        exchange(client, request(7, 1, 1, 7), output, (data, n) -> {
            client.reset();
            return true;
        });
        assertEquals(8, output.size());
        assertEquals(0, client.applied());
        assertEquals(0, client.pixels());
        assertEquals(0, client.stats().exchangeNs());
    }
}
