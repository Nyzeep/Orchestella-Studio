package io.github.nyzeep.orchestella.runtime.engineuml;

import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.InputEvent;
import io.github.nyzeep.orchestella.runtime.contract.KeyEvent;
import io.github.nyzeep.orchestella.runtime.contract.PointerEvent;
import io.github.nyzeep.orchestella.runtime.contract.TextCommitEvent;
import io.github.nyzeep.orchestella.runtime.contract.display.RfbDisplayChannel;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free 3-slot Mailbox SHM {@link DisplayChannel} for UML guests.
 *
 * <p>Reads guest-produced RGBA8888 frames zero-copy from a read-only {@link ShmRegion} validated
 * fail-closed via {@link UmlShmRingFormat}, while exchanging lightweight 16-byte frame
 * notifications and compact binary input/control frames over an authenticated private stream.
 */
public final class UmlShmDisplayChannel implements DisplayChannel {
    public static final String PREAMBLE_PREFIX = "ORCHESTELLA/DISPLAY-SHM 1 ";
    public static final String READY_LINE = "ORCHESTELLA/DISPLAY-SHM READY 1";
    public static final String ERROR_PREFIX = "ORCHESTELLA/DISPLAY ERROR ";
    public static final String LAYERS_PREAMBLE_PREFIX = "ORCHESTELLA/LAYERS 1 ";
    public static final String LAYERS_READY_LINE = "ORCHESTELLA/LAYERS READY 1";
    public static final String LAYERS_END_LINE = "ORCHESTELLA/LAYERS END 1";
    public static final String LAYERS_FRAME_PREFIX = "ORCHESTELLA/LAYERS FRAME ";
    public static final int MAX_LAYERS_PER_FRAME = 32;
    public static final int MAX_LAYERS_LINE_BYTES = 16384;

    public static final int NOTIFY_FRAME = 0x01;
    public static final int NOTIFY_FRAME_BYTES = 16;

    public static final int MSG_INPUT_POINTER_ABS = 0x10;
    public static final int MSG_INPUT_KEY = 0x11;
    public static final int MSG_INPUT_TEXT_UTF8 = 0x12;
    public static final int MSG_SET_GENERATION = 0x13;
    public static final int MSG_INPUT_POINTER_REL = 0x14;
    public static final int MSG_INPUT_SCROLL = 0x15;
    public static final int MSG_REQUEST_FULL_FRAME = 0x16;

    public static final int MAX_TEXT_UTF8_BYTES = 4096;
    private static final int MAX_HANDSHAKE_LINE_BYTES = 256;
    private static final int MAX_SEQLOCK_RETRIES = 3;
    private static final int READER_POLL_TIMEOUT_MS = 20;
    private static final long READER_JOIN_TIMEOUT_MS = 500L;
    private static final int MAX_PENDING_WRITES = 512;
    // API-1 full memory barrier: AtomicInteger.getAndAdd(0) executes an acquire+release atomic
    // RMW (dmb ish on ARM64), strictly stronger than VarHandle.acquireFence() and compatible with
    // Android API 26-32 where VarHandle is unavailable.
    private static final AtomicInteger MEMORY_FENCE = new AtomicInteger();

    private static void acquireFence() {
        MEMORY_FENCE.getAndAdd(0);
    }

    /** Read-only mapped SHM region seam (implemented by JNI mmap or JVM test region). */
    public interface ShmRegion extends UmlShmRingFormat.ShmMemoryView {
        ByteBuffer buffer();

        @Override
        long capacity();

        long nativeAddress();

        @Override
        long loadAcquireLong(int offset);

        @Override
        int loadAcquireInt(int offset);

        /** Unmaps the shared memory region; returns {@code 0} on success or POSIX errno. */
        int unmap();

        boolean isMapped();

        @Override
        default void copyBytes(int offset, byte[] dest, int destOffset, int length) {
            ByteBuffer buf = buffer();
            for (int i = 0; i < length; i++) {
                dest[destOffset + i] = buf.get(offset + i);
            }
            UmlShmDisplayChannel.acquireFence();
        }
    }

    /** Factory seam creating one read-only {@link ShmRegion} mapping during {@link #connect()}. */
    @FunctionalInterface
    public interface ShmRegionMapper {
        ShmRegion mapReadOnly() throws IOException;
    }

    /** Pure-JVM {@link ShmRegion} helper backed by a direct {@link ByteBuffer} for tests. */
    public static class ByteBufferShmRegion implements ShmRegion {
        private final ByteBuffer backing;
        private final ByteBuffer littleEndianView;
        private final int unmapErrno;
        private final AtomicBoolean mapped = new AtomicBoolean(true);
        private final AtomicInteger unmapCalls = new AtomicInteger(0);

        public ByteBufferShmRegion(ByteBuffer directBuffer) {
            this(directBuffer, 0);
        }

        public ByteBufferShmRegion(ByteBuffer directBuffer, int unmapErrno) {
            Objects.requireNonNull(directBuffer, "directBuffer");
            if (!directBuffer.isDirect()) {
                throw new IllegalArgumentException("ByteBufferShmRegion requires a direct ByteBuffer");
            }
            this.backing = directBuffer;
            this.littleEndianView = directBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            this.unmapErrno = unmapErrno;
        }

        @Override
        public ByteBuffer buffer() {
            return backing;
        }

        @Override
        public long capacity() {
            return backing.capacity();
        }

        @Override
        public long nativeAddress() {
            return 0L;
        }

        @Override
        public long loadAcquireLong(int offset) {
            long value = littleEndianView.getLong(offset);
            UmlShmDisplayChannel.acquireFence();
            return value;
        }

        @Override
        public int loadAcquireInt(int offset) {
            int value = littleEndianView.getInt(offset);
            UmlShmDisplayChannel.acquireFence();
            return value;
        }

        @Override
        public int unmap() {
            unmapCalls.incrementAndGet();
            mapped.set(false);
            return unmapErrno;
        }

        @Override
        public boolean isMapped() {
            return mapped.get();
        }

        public int unmapCalls() {
            return unmapCalls.get();
        }
    }

    /** Metadata identifying the slot and seqlock generation of the last emitted frame. */
    public record SlotSnapshot(int slotIndex, long writeSeq, long frameSeq) {}

    /** Observed SHM display channel metrics and unmap status. */
    public record Statistics(
            long frames,
            long dirtyFrames,
            long fullFrames,
            long invalidFrames,
            long tornRetries,
            long firstFrameNanos,
            long lastFrameNanos,
            int sharedUnmapErrno) {}

    private final RfbDisplayChannel.StreamConnector connector;
    private final ShmRegionMapper regionMapper;
    private final String token;

    private final Object lifecycleLock = new Object();
    private final Object pollLock = new Object();
    private final Object writeLock = new Object();
    private final Object statsLock = new Object();

    private final CopyOnWriteArrayList<StateListener> stateListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<FrameListener> frameListeners = new CopyOnWriteArrayList<>();

    private volatile ConnectionState state = ConnectionState.DISCONNECTED;
    private volatile String statusMessage = "display-shm disconnected";
    private volatile String expectedGeneration;
    private volatile MappedRegion mapping;
    private volatile RfbDisplayChannel.Streams streams;
    private volatile Thread readerThread;
    private volatile Thread writerThread;
    private final LinkedBlockingQueue<byte[]> writeQueue = new LinkedBlockingQueue<>(MAX_PENDING_WRITES);
    private volatile boolean closing;

    private final class MappedRegion implements DisplayChannel.FrameData.ReadAccess {
        private final ShmRegion region;
        private int readers;
        private boolean retired;

        MappedRegion(ShmRegion region) {
            this.region = region;
        }

        @Override
        public synchronized boolean tryAcquire() {
            if (retired) {
                return false;
            }
            readers++;
            return true;
        }

        @Override
        public synchronized void release() {
            readers--;
            if (retired && readers == 0) {
                unmap();
            }
        }

        synchronized void retire() {
            retired = true;
            if (readers == 0) {
                unmap();
            }
        }

        private void unmap() {
            int errno = region.unmap();
            synchronized (statsLock) {
                statSharedUnmapErrno = errno;
            }
        }
    }

    private long lastEmittedSeq;
    private volatile SlotSnapshot lastEmittedSnapshot;
    private volatile int activeWidth;
    private volatile int activeHeight;
    private int pointerButtonMask;

    // Statistics guarded by statsLock
    private long statFrames;
    private long statDirtyFrames;
    private long statFullFrames;
    private long statInvalidFrames;
    private long statTornRetries;
    private final AtomicLong statTimeoutRecoveryFrames = new AtomicLong();
    private long statFirstFrameNanos;
    private long statLastFrameNanos;
    private int statSharedUnmapErrno;

    public UmlShmDisplayChannel(
            RfbDisplayChannel.StreamConnector connector,
            ShmRegionMapper regionMapper,
            String token) {
        this(connector, regionMapper, token, null);
    }

    public UmlShmDisplayChannel(
            RfbDisplayChannel.StreamConnector connector,
            ShmRegionMapper regionMapper,
            String token,
            String expectedGeneration) {
        this.connector = Objects.requireNonNull(connector, "connector");
        this.regionMapper = Objects.requireNonNull(regionMapper, "regionMapper");
        this.token = Objects.requireNonNull(token, "token");
        if (!UmlGpuEndpointLayout.isValidHexToken(token)) {
            throw new IllegalArgumentException("display token must be 64 lowercase hex characters");
        }
        if (expectedGeneration != null && !UmlShmRingFormat.isValidGeneration(expectedGeneration)) {
            throw new IllegalArgumentException(
                    "expectedGeneration must be 32 lowercase hex characters");
        }
        this.expectedGeneration = expectedGeneration;
    }

    /**
     * Maps the SHM region read-only, opens and authenticates the private stream, sends initial
     * {@code SET_GENERATION} (when configured) and {@code REQUEST_FULL_FRAME}, and starts the
     * non-blocking daemon reader thread {@code "uml-shm-display-reader"}.
     */
    public boolean connect() {
        synchronized (lifecycleLock) {
            if (state == ConnectionState.CONNECTED) {
                return false;
            }
            closing = false;
            synchronized (pollLock) {
                lastEmittedSeq = 0L;
                lastEmittedSnapshot = null;
            }
            activeWidth = 0;
            activeHeight = 0;
            pointerButtonMask = 0;

            ShmRegion mapped;
            try {
                mapped = regionMapper.mapReadOnly();
                if (mapped == null || !mapped.isMapped() || mapped.buffer() == null
                        || !mapped.buffer().isDirect()) {
                    throw new IOException("mapped SHM region must be direct and mapped");
                }
            } catch (IOException | RuntimeException failed) {
                transitionLocked(ConnectionState.ERROR, "SHM display mapping failed");
                return false;
            }
            MappedRegion sessionMapping = new MappedRegion(mapped);
            this.mapping = sessionMapping;

            RfbDisplayChannel.Streams opened;
            try {
                opened = Objects.requireNonNull(connector.open(), "connector streams");
            } catch (IOException | RuntimeException failed) {
                retireMappingLocked();
                transitionLocked(ConnectionState.ERROR, "SHM display stream connect failed");
                return false;
            }
            this.streams = opened;

            try {
                OutputStream out = opened.output();
                byte[] preamble = (PREAMBLE_PREFIX + token + "\n").getBytes(StandardCharsets.US_ASCII);
                out.write(preamble);
                out.flush();

                String reply = readBoundedAsciiLine(opened.input(), MAX_HANDSHAKE_LINE_BYTES);
                if (!READY_LINE.equals(reply)) {
                    String detail =
                            reply != null && reply.startsWith(ERROR_PREFIX)
                                    ? "SHM display authentication rejected"
                                    : "SHM display handshake failed";
                    failConnectLocked(detail);
                    return false;
                }

                String gen = expectedGeneration;
                if (gen != null) {
                    writeFramedMessageLocked(
                            out, MSG_SET_GENERATION, gen.getBytes(StandardCharsets.US_ASCII));
                }
                writeFramedMessageLocked(out, MSG_REQUEST_FULL_FRAME, new byte[0]);
            } catch (IOException | RuntimeException failed) {
                failConnectLocked("SHM display handshake I/O failed");
                return false;
            }

            opened.setReadTimeoutMillis(READER_POLL_TIMEOUT_MS);
            transitionLocked(ConnectionState.CONNECTED, "display-shm connected");
            writeQueue.clear();
            Thread writer = new Thread(() -> runWriter(opened), "uml-shm-display-writer");
            writer.setDaemon(true);
            this.writerThread = writer;
            writer.start();
            Thread reader = new Thread(
                    () -> runReader(opened, sessionMapping), "uml-shm-display-reader");
            reader.setDaemon(true);
            this.readerThread = reader;
            reader.start();
            return true;
        }
    }

    @Override
    public ConnectionState state() {
        return state;
    }

    public String statusMessage() {
        return statusMessage;
    }

    public Statistics statistics() {
        synchronized (statsLock) {
            return new Statistics(
                    statFrames,
                    statDirtyFrames,
                    statFullFrames,
                    statInvalidFrames,
                    statTornRetries,
                    statFirstFrameNanos,
                    statLastFrameNanos,
                    statSharedUnmapErrno);
        }
    }

    public SlotSnapshot lastEmittedSlotSnapshot() {
        return lastEmittedSnapshot;
    }

    /**
     * Re-checks whether {@code slotIndex} still carries {@code expectedWriteSeq} (seqlock stability
     * check for downstream zero-copy GPU upload consumers).
     */
    public boolean isSlotUnchanged(int slotIndex, long expectedWriteSeq) {
        MappedRegion current = mapping;
        if (current == null
                || slotIndex < 0
                || slotIndex >= UmlShmRingFormat.MAX_SLOT_COUNT
                || expectedWriteSeq <= 0L
                || (expectedWriteSeq & 1L) != 0L
                || !current.tryAcquire()) {
            return false;
        }
        try {
            int offset = UmlShmRingFormat.slotHeaderOffset(slotIndex)
                    + UmlShmRingFormat.OFF_SLOT_WRITE_SEQ;
            return current.region.loadAcquireLong(offset) == expectedWriteSeq;
        } finally {
            current.release();
        }
    }

    /**
     * Public seam: polls the mapped 3-slot SHM mailbox for the newest committed frame and emits it
     * to registered {@link FrameListener}s if valid and newer than the last emitted sequence.
     *
     * @return {@code true} iff a new validated frame was emitted.
     */
    public boolean pollLatestFrame() {
        return pollLatestFrameInternal(mapping, -1, false);
    }

    /**
     * Updates the expected 32-char lowercase hex generation and, when connected, transmits
     * {@code SET_GENERATION} followed by {@code REQUEST_FULL_FRAME}.
     */
    public void updateExpectedGeneration(String generation) {
        if (!UmlShmRingFormat.isValidGeneration(generation)) {
            throw new IllegalArgumentException(
                    "expectedGeneration must be 32 lowercase hex characters");
        }
        synchronized (pollLock) {
            if (!generation.equals(this.expectedGeneration)) {
                this.expectedGeneration = generation;
                lastEmittedSnapshot = null;
            }
        }
        if (state == ConnectionState.CONNECTED) {
            synchronized (writeLock) {
                if (state == ConnectionState.CONNECTED && !closing && streams != null) {
                    byte[] genFrame =
                            buildFramedMessage(
                                    MSG_SET_GENERATION,
                                    generation.getBytes(StandardCharsets.US_ASCII));
                    byte[] reqFrame = buildFramedMessage(MSG_REQUEST_FULL_FRAME, new byte[0]);
                    byte[] combined = new byte[genFrame.length + reqFrame.length];
                    System.arraycopy(genFrame, 0, combined, 0, genFrame.length);
                    System.arraycopy(reqFrame, 0, combined, genFrame.length, reqFrame.length);
                    enqueueWrite(combined, true);
                }
            }
        }
    }

    @Override
    public void addStateListener(StateListener listener) {
        stateListeners.addIfAbsent(Objects.requireNonNull(listener, "listener"));
    }

    @Override
    public void removeStateListener(StateListener listener) {
        stateListeners.remove(listener);
    }

    @Override
    public void registerFrameListener(FrameListener listener) {
        frameListeners.addIfAbsent(Objects.requireNonNull(listener, "listener"));
    }

    @Override
    public void unregisterFrameListener(FrameListener listener) {
        frameListeners.remove(listener);
    }

    @Override
    public boolean sendInputEvent(InputEvent event) {
        if (event == null || state != ConnectionState.CONNECTED || closing) {
            return false;
        }
        synchronized (writeLock) {
            if (state != ConnectionState.CONNECTED || closing || streams == null) {
                return false;
            }
            int nextMask = pointerButtonMask;
            if (event instanceof PointerEvent pointer) {
                switch (pointer.action()) {
                    case BUTTON_DOWN -> {
                        int bit = mapPointerButtonBit(pointer.button());
                        if (bit == 0) {
                            return false;
                        }
                        nextMask |= bit;
                    }
                    case BUTTON_UP -> {
                        int bit = mapPointerButtonBit(pointer.button());
                        if (bit == 0) {
                            return false;
                        }
                        nextMask &= ~bit;
                    }
                    case RELATIVE_MOVE -> {
                        int mask = pointer.buttonMask();
                        if ((mask & ~7) != 0) {
                            return false;
                        }
                        nextMask = mask;
                    }
                    default -> {
                        // MOVE / SCROLL preserve pointerButtonMask.
                    }
                }
            }
            byte[] frame = encodeInputFrameLocked(event, nextMask);
            if (frame == null) {
                return false;
            }
            boolean highPriority = isHighPriorityInput(event);
            if (!enqueueWrite(frame, highPriority)) {
                return false;
            }
            pointerButtonMask = nextMask;
            return true;
        }
    }

    private static boolean isHighPriorityInput(InputEvent event) {
        if (event instanceof KeyEvent || event instanceof TextCommitEvent) {
            return true;
        }
        if (event instanceof PointerEvent pointer) {
            return pointer.action() == PointerEvent.Action.BUTTON_DOWN
                    || pointer.action() == PointerEvent.Action.BUTTON_UP;
        }
        return false;
    }

    private boolean enqueueWrite(byte[] frame, boolean highPriority) {
        if (closing || state != ConnectionState.CONNECTED) {
            return false;
        }
        if (writeQueue.offer(frame)) {
            return true;
        }
        if (!highPriority) {
            return false;
        }
        // Evict oldest queued entry to ensure control / button / key transitions are never dropped.
        for (int attempt = 0; attempt < 4; attempt++) {
            writeQueue.poll();
            if (closing || state != ConnectionState.CONNECTED) {
                return false;
            }
            if (writeQueue.offer(frame)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void close() {
        Thread readerToJoin;
        Thread writerToJoin;
        RfbDisplayChannel.Streams streamsToClose;
        boolean notifyDisconnect;
        synchronized (lifecycleLock) {
            if (closing && state == ConnectionState.DISCONNECTED) {
                return;
            }
            closing = true;
            streamsToClose = streams;
            streams = null;
            readerToJoin = readerThread;
            readerThread = null;
            writerToJoin = writerThread;
            writerThread = null;
            retireMappingLocked();
            notifyDisconnect = state != ConnectionState.DISCONNECTED;
            state = ConnectionState.DISCONNECTED;
            statusMessage = "display-shm closed";
        }
        writeQueue.clear();
        if (writerToJoin != null) {
            writerToJoin.interrupt();
        }
        if (streamsToClose != null) {
            streamsToClose.close();
        }
        if (writerToJoin != null && writerToJoin != Thread.currentThread()) {
            try {
                writerToJoin.join(READER_JOIN_TIMEOUT_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (readerToJoin != null && readerToJoin != Thread.currentThread()) {
            readerToJoin.interrupt();
            try {
                readerToJoin.join(READER_JOIN_TIMEOUT_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (notifyDisconnect) {
            notifyStateListeners(ConnectionState.DISCONNECTED, "display-shm closed");
        }
    }

    private void failConnectLocked(String detail) {
        RfbDisplayChannel.Streams current = streams;
        streams = null;
        if (current != null) {
            current.close();
        }
        retireMappingLocked();
        transitionLocked(ConnectionState.ERROR, detail);
    }

    private void transitionLocked(ConnectionState next, String detail) {
        state = next;
        statusMessage = detail;
        notifyStateListeners(next, detail);
    }

    private void notifyStateListeners(ConnectionState next, String detail) {
        for (StateListener listener : stateListeners) {
            try {
                listener.onStateChanged(next, detail);
            } catch (RuntimeException ignored) {
                // Listener exceptions must never break channel lifecycle.
            }
        }
    }

    private void retireMappingLocked() {
        MappedRegion current = mapping;
        mapping = null;
        if (current != null) {
            current.retire();
        }
    }

    /** Number of frames recovered by polling the mapped ring after a notify read timeout. */
    public long timeoutRecoveryFrames() {
        return statTimeoutRecoveryFrames.get();
    }

    private void runReader(RfbDisplayChannel.Streams sessionStreams, MappedRegion sessionMapping) {
        byte[] notifyBuf = new byte[NOTIFY_FRAME_BYTES];
        int offset = 0;
        InputStream in = sessionStreams.input();
        try {
            while (!closing && streams == sessionStreams && state == ConnectionState.CONNECTED) {
                try {
                    int read = in.read(notifyBuf, offset, NOTIFY_FRAME_BYTES - offset);
                    if (read < 0) {
                        throw new EOFException("unexpected EOF on display-shm stream");
                    }
                    offset += read;
                    if (offset == NOTIFY_FRAME_BYTES) {
                        offset = 0;
                        int type = notifyBuf[0] & 0xFF;
                        int slotIndex = notifyBuf[1] & 0xFF;
                        if (type == NOTIFY_FRAME) {
                            pollLatestFrameInternal(sessionMapping, slotIndex, false);
                        }
                    }
                } catch (SocketTimeoutException idle) {
                    // display.shm is locally mmap()'d: checking latestFrameSeq on read timeout
                    // prevents permanent display freezes if a TCP wakeup stalls in busybox nc/passt.
                    // Partial notify bytes stay buffered in notifyBuf[0..offset).
                    pollLatestFrameInternal(sessionMapping, -1, true);
                }
            }
        } catch (IOException ended) {
            if (!closing) {
                RfbDisplayChannel.Streams toClose = null;
                Thread writerToStop = null;
                boolean shouldCleanup = false;
                String msg =
                        ended instanceof EOFException
                                ? "display-shm stream ended"
                                : "display-shm stream I/O error";
                synchronized (lifecycleLock) {
                    if (!closing && streams == sessionStreams
                            && state == ConnectionState.CONNECTED) {
                        toClose = streams;
                        streams = null;
                        readerThread = null;
                        writerToStop = writerThread;
                        writerThread = null;
                        retireMappingLocked();
                        writeQueue.clear();
                        state = ConnectionState.ERROR;
                        statusMessage = msg;
                        shouldCleanup = true;
                    }
                }
                if (shouldCleanup) {
                    if (writerToStop != null) {
                        writerToStop.interrupt();
                    }
                    if (toClose != null) {
                        toClose.close();
                    }
                    if (!closing) {
                        notifyStateListeners(ConnectionState.ERROR, msg);
                    }
                }
            }
        }
    }

    private void runWriter(RfbDisplayChannel.Streams sessionStreams) {
        OutputStream out = sessionStreams.output();
        try {
            while (!closing && state == ConnectionState.CONNECTED) {
                byte[] frame = writeQueue.take();
                if (closing || state != ConnectionState.CONNECTED) {
                    break;
                }
                out.write(frame);
                byte[] next;
                while (!closing
                        && state == ConnectionState.CONNECTED
                        && (next = writeQueue.poll()) != null) {
                    out.write(next);
                }
                out.flush();
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException disconnected) {
            // Wake the reader so it retires the mapping and reports the transport failure.
            sessionStreams.close();
        } finally {
            writeQueue.clear();
        }
    }

    private boolean pollLatestFrameInternal(
            MappedRegion current, int hintSlotIndex, boolean fromTimeoutRecovery) {
        if (current == null || current != mapping || closing || !current.tryAcquire()) {
            return false;
        }
        try {
            return readMappedFrame(current, hintSlotIndex, fromTimeoutRecovery);
        } finally {
            current.release();
        }
    }

    private boolean readMappedFrame(
            MappedRegion current, int hintSlotIndex, boolean fromTimeoutRecovery) {
        synchronized (pollLock) {
            if (current != mapping || closing) {
                return false;
            }
            ShmRegion region = current.region;
            UmlShmRingFormat.GlobalHeader global;
            try {
                global = UmlShmRingFormat.parseAndValidateGlobalHeader(region, expectedGeneration);
            } catch (IllegalArgumentException invalid) {
                incrementInvalidFrames();
                return false;
            }

            if (global.latestFrameSeq() == 0L) {
                return false;
            }

            for (int attempt = 0; attempt < MAX_SEQLOCK_RETRIES; attempt++) {
                CandidateSlot candidate = selectCandidateSlot(region, global, hintSlotIndex);
                if (candidate == null) {
                    continue;
                }

                int slotIndex = candidate.slotIndex;
                long writeSeqBefore = candidate.writeSeq;
                int writeSeqOffset =
                        UmlShmRingFormat.slotHeaderOffset(slotIndex)
                                + UmlShmRingFormat.OFF_SLOT_WRITE_SEQ;

                UmlShmRingFormat.SlotHeader slotHeader;
                try {
                    slotHeader =
                            UmlShmRingFormat.parseAndValidateSlotHeader(region, global, slotIndex);
                } catch (IllegalArgumentException invalid) {
                    long writeSeqCheck = region.loadAcquireLong(writeSeqOffset);
                    if (writeSeqCheck != writeSeqBefore) {
                        incrementTornRetries();
                        continue;
                    }
                    incrementInvalidFrames();
                    return false;
                }

                if (slotHeader.writeSeq() != writeSeqBefore) {
                    incrementTornRetries();
                    continue;
                }

                if (slotHeader.frameSeq() <= lastEmittedSeq) {
                    return false;
                }
                if (slotHeader.frameSeq() > global.latestFrameSeq()) {
                    continue;
                }

                String captureGeneration = null;
                if ((global.flags() & UmlShmRingFormat.GLOBAL_FLAG_SLOT_GENERATIONS) != 0) {
                    byte[] tag = new byte[UmlShmRingFormat.GENERATION_LENGTH];
                    region.copyBytes(UmlShmRingFormat.SLOT_GENERATION_BASE_OFFSET
                            + slotIndex * tag.length, tag, 0, tag.length);
                    if (!global.generation().equals(new String(tag, StandardCharsets.US_ASCII))) {
                        incrementTornRetries();
                        continue;
                    }
                    captureGeneration = global.generation();
                }

                UmlShmRingFormat.DirtyRect mergedDirty =
                        UmlShmRingFormat.mergeDirtyRects(region, lastEmittedSeq, slotHeader);

                long writeSeqAfter = region.loadAcquireLong(writeSeqOffset);
                if (writeSeqAfter != writeSeqBefore) {
                    incrementTornRetries();
                    continue;
                }

                long payloadOffset = UmlShmRingFormat.slotPayloadOffset(global, slotIndex);
                int payloadBytes = slotHeader.stride() * slotHeader.height();
                ByteBuffer backing = region.buffer();
                if (payloadOffset < 0L
                        || payloadBytes <= 0
                        || payloadOffset + payloadBytes > backing.capacity()) {
                    incrementInvalidFrames();
                    return false;
                }

                ByteBuffer view = backing.duplicate();
                int intOffset = (int) payloadOffset;
                view.limit(intOffset + payloadBytes);
                view.position(intOffset);

                long nowNs = System.nanoTime();
                DisplayChannel.FrameData frame =
                        DisplayChannel.FrameData.fromMappedReadOnly(
                                slotHeader.width(),
                                slotHeader.height(),
                                slotHeader.stride(),
                                slotHeader.format(),
                                view,
                                slotHeader.frameSeq(),
                                nowNs,
                                mergedDirty.x(),
                                mergedDirty.y(),
                                mergedDirty.width(),
                                mergedDirty.height(),
                                current,
                                region.nativeAddress(),
                                writeSeqOffset,
                                writeSeqBefore);
                if (captureGeneration != null) {
                    frame = frame.withCaptureGeneration(captureGeneration);
                }

                boolean isFull = frame.isFullFrameDirty();
                synchronized (statsLock) {
                    statFrames++;
                    if (isFull) {
                        statFullFrames++;
                    } else {
                        statDirtyFrames++;
                    }
                    if (fromTimeoutRecovery) {
                        statTimeoutRecoveryFrames.incrementAndGet();
                    }
                    if (statFirstFrameNanos == 0L) {
                        statFirstFrameNanos = nowNs;
                    }
                    statLastFrameNanos = nowNs;
                }
                lastEmittedSeq = slotHeader.frameSeq();
                activeWidth = slotHeader.width();
                activeHeight = slotHeader.height();
                lastEmittedSnapshot =
                        new SlotSnapshot(slotIndex, writeSeqBefore, slotHeader.frameSeq());

                for (FrameListener listener : frameListeners) {
                    if (closing || current != mapping) {
                        break;
                    }
                    try {
                        listener.onFrameAvailable(frame);
                    } catch (RuntimeException ignored) {
                        // Listener exceptions must not crash reader thread.
                    }
                }
                return true;
            }
            return false;
        }
    }

    private CandidateSlot selectCandidateSlot(
            ShmRegion region, UmlShmRingFormat.GlobalHeader global, int hintSlotIndex) {
        int slotCount = global.slotCount();
        int preferred = global.latestSlotIndex();
        if (preferred >= 0 && preferred < slotCount) {
            long ws = readWriteSeq(region, preferred);
            if (ws > 0L && (ws & 1L) == 0L) {
                long fs = readFrameSeq(region, preferred);
                if (fs > lastEmittedSeq && fs <= global.latestFrameSeq()) {
                    return new CandidateSlot(preferred, ws);
                }
            } else if ((ws & 1L) != 0L) {
                incrementTornRetries();
            }
        }

        // A slot's even seqlock alone does not publish it to the global ring.
        int bestSlot = -1;
        long bestWriteSeq = 0L;
        long bestFrameSeq = lastEmittedSeq;
        for (int s = 0; s < slotCount; s++) {
            int candidate = (hintSlotIndex >= 0 && hintSlotIndex < slotCount)
                    ? (hintSlotIndex + s) % slotCount
                    : s;
            long ws = readWriteSeq(region, candidate);
            if (ws <= 0L || (ws & 1L) != 0L) {
                continue;
            }
            long fs = readFrameSeq(region, candidate);
            if (fs > bestFrameSeq && fs <= global.latestFrameSeq()) {
                bestFrameSeq = fs;
                bestSlot = candidate;
                bestWriteSeq = ws;
            }
        }
        return bestSlot >= 0 ? new CandidateSlot(bestSlot, bestWriteSeq) : null;
    }

    private static long readWriteSeq(ShmRegion region, int slotIndex) {
        return region.loadAcquireLong(
                UmlShmRingFormat.slotHeaderOffset(slotIndex) + UmlShmRingFormat.OFF_SLOT_WRITE_SEQ);
    }

    private static long readFrameSeq(ShmRegion region, int slotIndex) {
        return region.loadAcquireLong(
                UmlShmRingFormat.slotHeaderOffset(slotIndex) + UmlShmRingFormat.OFF_SLOT_FRAME_SEQ);
    }

    private void incrementInvalidFrames() {
        synchronized (statsLock) {
            statInvalidFrames++;
        }
    }

    private void incrementTornRetries() {
        synchronized (statsLock) {
            statTornRetries++;
        }
    }

    private byte[] encodeInputFrameLocked(InputEvent event, int targetButtonMask) {
        if (event instanceof PointerEvent pointer) {
            if (!Double.isFinite(pointer.x())
                    || !Double.isFinite(pointer.y())
                    || !Double.isFinite(pointer.deltaX())
                    || !Double.isFinite(pointer.deltaY())) {
                return null;
            }
            return switch (pointer.action()) {
                case MOVE -> {
                    if (pointer.button() != PointerEvent.BUTTON_NONE) {
                        yield null;
                    }
                    yield buildPointerAbsFrame(pointer.x(), pointer.y(), targetButtonMask);
                }
                case BUTTON_DOWN -> {
                    int bit = mapPointerButtonBit(pointer.button());
                    if (bit == 0) {
                        yield null;
                    }
                    yield buildPointerAbsFrame(pointer.x(), pointer.y(), targetButtonMask);
                }
                case BUTTON_UP -> {
                    int bit = mapPointerButtonBit(pointer.button());
                    if (bit == 0) {
                        yield null;
                    }
                    yield buildPointerAbsFrame(pointer.x(), pointer.y(), targetButtonMask);
                }
                case RELATIVE_MOVE -> {
                    int mask = pointer.buttonMask();
                    if ((mask & ~7) != 0) {
                        yield null;
                    }
                    ByteBuffer payload = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
                    payload.putInt((int) Math.round(pointer.deltaX()));
                    payload.putInt((int) Math.round(pointer.deltaY()));
                    payload.putInt(mask);
                    yield buildFramedMessage(MSG_INPUT_POINTER_REL, payload.array());
                }
                case SCROLL -> {
                    ByteBuffer payload = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                    payload.putInt((int) Math.round(pointer.deltaX()));
                    payload.putInt((int) Math.round(pointer.deltaY()));
                    yield buildFramedMessage(MSG_INPUT_SCROLL, payload.array());
                }
            };
        }
        if (event instanceof KeyEvent key) {
            ByteBuffer payload = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            payload.putInt(key.keyCode());
            payload.put((byte) (key.isPressed() ? 1 : 0));
            payload.put((byte) 1); // is_linux_keycode = 1
            payload.putShort((short) 0);
            return buildFramedMessage(MSG_INPUT_KEY, payload.array());
        }
        if (event instanceof TextCommitEvent textEvent) {
            String text = textEvent.text();
            if (text.isEmpty() || hasUnpairedSurrogates(text)) {
                return null;
            }
            byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
            if (utf8.length == 0 || utf8.length > MAX_TEXT_UTF8_BYTES) {
                return null;
            }
            return buildFramedMessage(MSG_INPUT_TEXT_UTF8, utf8);
        }
        return null;
    }

    private byte[] buildPointerAbsFrame(double rawX, double rawY, int buttonMask) {
        int w = activeWidth;
        int h = activeHeight;
        int x = clampCoord(rawX, w);
        int y = clampCoord(rawY, h);
        ByteBuffer payload = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        payload.putShort((short) x);
        payload.putShort((short) y);
        payload.putShort((short) Math.min(w, 65_535));
        payload.putShort((short) Math.min(h, 65_535));
        payload.putInt(buttonMask);
        return buildFramedMessage(MSG_INPUT_POINTER_ABS, payload.array());
    }

    private static int clampCoord(double value, int limit) {
        long rounded = Math.round(value);
        int max = limit > 0 ? Math.min(limit - 1, 65_535) : 65_535;
        if (rounded < 0L) {
            return 0;
        }
        if (rounded > max) {
            return max;
        }
        return (int) rounded;
    }

    private static int mapPointerButtonBit(int button) {
        int mapped = PointerEvent.fromLinuxButton(button);
        if (mapped != 0) {
            return mapped;
        }
        if (button >= 1 && button <= 7) {
            return button;
        }
        return 0;
    }

    private static boolean hasUnpairedSurrogates(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (cp >= 0xD800 && cp <= 0xDFFF) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    private static byte[] buildFramedMessage(int type, byte[] payload) {
        if (payload.length > 0xFFFF) {
            throw new IllegalArgumentException("framed payload exceeds uint16 max");
        }
        byte[] frame = new byte[4 + payload.length];
        frame[0] = (byte) type;
        frame[1] = 0;
        frame[2] = (byte) (payload.length & 0xFF);
        frame[3] = (byte) ((payload.length >>> 8) & 0xFF);
        System.arraycopy(payload, 0, frame, 4, payload.length);
        return frame;
    }

    private static void writeFramedMessageLocked(OutputStream out, int type, byte[] payload)
            throws IOException {
        out.write(buildFramedMessage(type, payload));
        out.flush();
    }

    private static String readBoundedAsciiLine(InputStream in, int maxBytes) throws IOException {
        return readBoundedAsciiLine(in, new byte[maxBytes]);
    }

    private static String readBoundedAsciiLine(InputStream in, byte[] buf) throws IOException {
        int count = 0;
        while (true) {
            int b = in.read();
            if (b < 0) {
                return null;
            }
            if (b == '\n') {
                int len = count > 0 && buf[count - 1] == '\r' ? count - 1 : count;
                return new String(buf, 0, len, StandardCharsets.US_ASCII);
            }
            if (count >= buf.length) {
                return null;
            }
            buf[count++] = (byte) b;
        }
    }

    private static void readFully(InputStream in, byte[] buf, int length) throws IOException {
        int offset = 0;
        while (offset < length) {
            int read = in.read(buf, offset, length - offset);
            if (read < 0) {
                throw new EOFException("unexpected EOF on display-shm stream");
            }
            offset += read;
        }
    }

    private record CandidateSlot(int slotIndex, long writeSeq) {}

    /** Scene layer metadata emitted by {@code display-relay.py} over {@code ORCHESTELLA/LAYERS 1}. */
    public record LayerMetadata(
            long surfaceId,
            int zOrder,
            int x,
            int y,
            int width,
            int height,
            int cropX,
            int cropY,
            int cropWidth,
            int cropHeight,
            int transform,
            float alpha,
            boolean visible) {}

    /** Parsed {@code ORCHESTELLA/LAYERS FRAME} payload. */
    public record SceneLayersFrame(long generation, java.util.List<LayerMetadata> layers) {
        public SceneLayersFrame {
            layers = layers != null ? java.util.Collections.unmodifiableList(new java.util.ArrayList<>(layers))
                    : java.util.Collections.emptyList();
        }
    }

    @FunctionalInterface
    public interface LayersListener {
        void onLayersUpdated(SceneLayersFrame frame);
    }

    /**
     * Parses a single {@code ORCHESTELLA/LAYERS FRAME {...}} line without external JSON
     * dependencies (API-26 / pure-JVM safe, bounded to {@value #MAX_LAYERS_PER_FRAME} layers).
     */
    public static SceneLayersFrame parseLayersFrameLine(String line) {
        if (line == null) {
            throw new IllegalArgumentException("layers line must not be null");
        }
        String trimmed = line.trim();
        if (!trimmed.startsWith(LAYERS_FRAME_PREFIX)) {
            throw new IllegalArgumentException("missing ORCHESTELLA/LAYERS FRAME prefix");
        }
        String json = trimmed.substring(LAYERS_FRAME_PREFIX.length()).trim();
        if (json.length() > MAX_LAYERS_LINE_BYTES) {
            throw new IllegalArgumentException("layers JSON exceeds max line size");
        }
        MiniJsonParser parser = new MiniJsonParser(json);
        java.util.Map<String, Object> root = parser.parseObject();
        parser.expectEnd();
        long generation = toLong(root.get("generation"), 0L);
        Object rawLayers = root.get("layers");
        if (rawLayers == null) {
            return new SceneLayersFrame(generation, java.util.Collections.emptyList());
        }
        if (!(rawLayers instanceof java.util.List<?> list)) {
            throw new IllegalArgumentException("layers field must be an array");
        }
        if (list.size() > MAX_LAYERS_PER_FRAME) {
            throw new IllegalArgumentException("layers count exceeds max " + MAX_LAYERS_PER_FRAME);
        }
        java.util.List<LayerMetadata> parsed = new java.util.ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof java.util.Map<?, ?> obj)) {
                throw new IllegalArgumentException("layer entry must be an object");
            }
            long surfaceId = toLong(obj.get("surface_id"), -1L);
            if (surfaceId <= 0L) {
                throw new IllegalArgumentException("layer missing valid surface_id");
            }
            int zOrder = toInt(obj.get("z_order"), 1);
            int x = toInt(obj.get("x"), 0);
            int y = toInt(obj.get("y"), 0);
            int w = Math.max(0, toInt(obj.get("w"), 0));
            int h = Math.max(0, toInt(obj.get("h"), 0));
            int cropX = Math.max(0, toInt(obj.get("crop_x"), 0));
            int cropY = Math.max(0, toInt(obj.get("crop_y"), 0));
            int cropW = Math.max(0, toInt(obj.get("crop_w"), 0));
            int cropH = Math.max(0, toInt(obj.get("crop_h"), 0));
            int transform = Math.max(0, Math.min(7, toInt(obj.get("transform"), 0)));
            float alpha = clampAlpha(toFloat(obj.get("alpha"), 1.0f));
            boolean visible = toBoolean(obj.get("visible"), true);
            parsed.add(new LayerMetadata(
                    surfaceId, zOrder, x, y, w, h, cropX, cropY, cropW, cropH,
                    transform, alpha, visible));
        }
        return new SceneLayersFrame(generation, parsed);
    }

    /** Authenticated stream client consuming {@code ORCHESTELLA/LAYERS 1} scene metadata frames. */
    public static final class LayersClient implements AutoCloseable {
        private final RfbDisplayChannel.StreamConnector connector;
        private final String token;
        private final LayersListener listener;
        private final Runnable onStreamEnded;
        private final Object lifecycleLock = new Object();
        private volatile boolean closing;
        private volatile RfbDisplayChannel.Streams streams;
        private volatile Thread readerThread;
        private boolean connecting;

        public LayersClient(
                RfbDisplayChannel.StreamConnector connector,
                String token,
                LayersListener listener) {
            this(connector, token, listener, () -> {});
        }

        /** Reports remote EOF or a read failure after READY. Explicit close owns its own cleanup. */
        public LayersClient(
                RfbDisplayChannel.StreamConnector connector,
                String token,
                LayersListener listener,
                Runnable onStreamEnded) {
            this.connector = Objects.requireNonNull(connector, "connector");
            this.token = Objects.requireNonNull(token, "token");
            if (!UmlGpuEndpointLayout.isValidHexToken(token)) {
                throw new IllegalArgumentException("layers token must be 64 lowercase hex characters");
            }
            this.listener = Objects.requireNonNull(listener, "listener");
            this.onStreamEnded = Objects.requireNonNull(onStreamEnded, "onStreamEnded");
        }

        public boolean connect() {
            synchronized (lifecycleLock) {
                if (closing || connecting || readerThread != null) return false;
                connecting = true;
            }
            RfbDisplayChannel.Streams candidate = null;
            boolean connected = false;
            try {
                final RfbDisplayChannel.Streams opened = Objects.requireNonNull(connector.open());
                candidate = opened;
                synchronized (lifecycleLock) {
                    if (closing) return false;
                    // close() must own the socket before any potentially blocking handshake I/O.
                    streams = opened;
                }
                InputStream input = new java.io.BufferedInputStream(opened.input());
                OutputStream out = opened.output();
                out.write((LAYERS_PREAMBLE_PREFIX + token + "\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                if (!LAYERS_READY_LINE.equals(readBoundedAsciiLine(input, MAX_HANDSHAKE_LINE_BYTES))) {
                    return false;
                }
                synchronized (lifecycleLock) {
                    if (closing || streams != opened) return false;
                    Thread t = new Thread(() -> readLoop(opened, input), "uml-layers-reader");
                    t.setDaemon(true);
                    readerThread = t;
                    t.start();
                    connected = true;
                    return true;
                }
            } catch (IOException | RuntimeException failed) {
                return false;
            } finally {
                synchronized (lifecycleLock) {
                    connecting = false;
                    if (!connected) streams = null;
                }
                if (!connected && candidate != null) candidate.close();
            }
        }

        private void readLoop(RfbDisplayChannel.Streams opened, InputStream in) {
            try {
                byte[] lineBuffer = new byte[MAX_LAYERS_LINE_BYTES];
                while (!closing && streams == opened) {
                    String line = readBoundedAsciiLine(in, lineBuffer);
                    if (line == null || LAYERS_END_LINE.equals(line)) {
                        break;
                    }
                    if (!line.startsWith(LAYERS_FRAME_PREFIX)) {
                        continue;
                    }
                    try {
                        SceneLayersFrame frame = parseLayersFrameLine(line);
                        if (!closing && streams == opened) listener.onLayersUpdated(frame);
                    } catch (IllegalArgumentException ignored) {
                        // Ignore malformed layer frame without crashing session.
                    }
                }
            } catch (IOException ignored) {
            } finally {
                boolean notify;
                synchronized (lifecycleLock) {
                    notify = !closing && streams == opened;
                    if (streams == opened) streams = null;
                    if (readerThread == Thread.currentThread()) readerThread = null;
                }
                // Never call the owner while holding the client lock. An EOF
                // may race bridge replacement or arrive before connect returns.
                if (notify) {
                    // Retire this generation even if the forwarding transport
                    // blocks while closing its own read/write endpoints.
                    try {
                        onStreamEnded.run();
                    } finally {
                        opened.close();
                    }
                }
            }
        }

        @Override
        public void close() {
            RfbDisplayChannel.Streams toClose;
            Thread toJoin;
            synchronized (lifecycleLock) {
                closing = true;
                toClose = streams;
                streams = null;
                toJoin = readerThread;
                readerThread = null;
            }
            if (toClose != null) {
                toClose.close();
            }
            if (toJoin != null && toJoin != Thread.currentThread()) {
                toJoin.interrupt();
                try {
                    toJoin.join(READER_JOIN_TIMEOUT_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static int toInt(Object val, int fallback) {
        if (val instanceof Number n) {
            return n.intValue();
        }
        return fallback;
    }

    private static long toLong(Object val, long fallback) {
        if (val instanceof Number n) {
            return n.longValue();
        }
        return fallback;
    }

    private static float toFloat(Object val, float fallback) {
        if (val instanceof Number n) {
            return n.floatValue();
        }
        return fallback;
    }

    private static float clampAlpha(float alpha) {
        if (!Float.isFinite(alpha)) {
            throw new IllegalArgumentException("layer alpha must be finite");
        }
        return Math.max(0.0f, Math.min(1.0f, alpha));
    }

    private static boolean toBoolean(Object val, boolean fallback) {
        if (val instanceof Boolean b) {
            return b;
        }
        return fallback;
    }

    private static final class MiniJsonParser {
        private final String s;
        private int pos;

        MiniJsonParser(String s) {
            this.s = s;
        }

        void expectEnd() {
            skipWs();
            if (pos != s.length()) {
                throw new IllegalArgumentException("unexpected trailing JSON characters");
            }
        }

        java.util.Map<String, Object> parseObject() {
            skipWs();
            expect('{');
            java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
            skipWs();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                expect(':');
                Object value = parseValue();
                map.put(key, value);
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek('}')) {
                    pos++;
                    return map;
                } else {
                    throw new IllegalArgumentException("expected ',' or '}' in JSON object");
                }
            }
        }

        private java.util.List<Object> parseArray() {
            expect('[');
            java.util.List<Object> list = new java.util.ArrayList<>();
            skipWs();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek(']')) {
                    pos++;
                    return list;
                } else {
                    throw new IllegalArgumentException("expected ',' or ']' in JSON array");
                }
            }
        }

        private Object parseValue() {
            skipWs();
            if (pos >= s.length()) {
                throw new IllegalArgumentException("unexpected end of JSON");
            }
            char c = s.charAt(pos);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't' && s.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (c == 'f' && s.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            if (c == 'n' && s.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            return parseNumber();
        }

        private String parseString() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new IllegalArgumentException("unterminated escape");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> out.append(esc);
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'u' -> {
                            if (pos + 4 > s.length()) {
                                throw new IllegalArgumentException("invalid unicode escape");
                            }
                            out.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("unknown escape: " + esc);
                    }
                } else {
                    out.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated JSON string");
        }

        private Number parseNumber() {
            int start = pos;
            if (pos < s.length() && s.charAt(pos) == '-') pos++;
            boolean isFloat = false;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    if (c == '.' || c == 'e' || c == 'E') isFloat = true;
                    pos++;
                } else {
                    break;
                }
            }
            if (pos == start) {
                throw new IllegalArgumentException("expected JSON number");
            }
            String token = s.substring(start, pos);
            try {
                return isFloat ? Double.parseDouble(token) : Long.parseLong(token);
            } catch (NumberFormatException bad) {
                throw new IllegalArgumentException("invalid JSON number: " + token, bad);
            }
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }

        private boolean peek(char expected) {
            return pos < s.length() && s.charAt(pos) == expected;
        }

        private void expect(char expected) {
            if (pos >= s.length() || s.charAt(pos) != expected) {
                throw new IllegalArgumentException("expected '" + expected + "'");
            }
            pos++;
        }
    }
}
