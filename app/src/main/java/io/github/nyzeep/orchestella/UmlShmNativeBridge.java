package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.engineuml.UmlShmDisplayChannel;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Host Android JNI bridge for {@code liborchestella_uml_shm.so}: deterministic read-only
 * {@code mmap(PROT_READ, MAP_SHARED)}, acquire-ordered seqlock header loads, and explicit
 * {@code munmap()} reporting POSIX {@code errno} ({@code shared_unmap_errno}).
 */
public final class UmlShmNativeBridge {
    private static volatile boolean nativeLoaded;

    static {
        try {
            System.loadLibrary("orchestella_uml_shm");
            nativeLoaded = true;
        } catch (Throwable ignored) {
            nativeLoaded = false;
        }
    }

    /** Testable native seam; production uses JNI calls to {@code liborchestella_uml_shm.so}. */
    interface NativeOps {
        boolean available();
        int openReadOnlyNoFollow(String path, long minSizeBytes);
        void closeFd(int fd);
        long mapReadOnly(int fd, long sizeBytes);
        ByteBuffer wrapDirectBuffer(long address, long sizeBytes);
        int unmap(long address, long sizeBytes);
        long loadAcquireLong(long address, int byteOffset, long capacity);
        int loadAcquireInt(long address, int byteOffset, long capacity);
    }

    private static final NativeOps JNI_OPS = new NativeOps() {
        @Override public boolean available() { return nativeLoaded; }
        @Override public int openReadOnlyNoFollow(String path, long minSizeBytes) {
            return nativeOpenReadOnlyNoFollow(path, minSizeBytes);
        }
        @Override public void closeFd(int fd) { nativeCloseFd(fd); }
        @Override public long mapReadOnly(int fd, long sizeBytes) { return nativeMapReadOnly(fd, sizeBytes); }
        @Override public ByteBuffer wrapDirectBuffer(long address, long sizeBytes) {
            return nativeWrapDirectBuffer(address, sizeBytes);
        }
        @Override public int unmap(long address, long sizeBytes) { return nativeUnmap(address, sizeBytes); }
        @Override public long loadAcquireLong(long address, int byteOffset, long capacity) {
            return nativeLoadAcquireLong(address, byteOffset, capacity);
        }
        @Override public int loadAcquireInt(long address, int byteOffset, long capacity) {
            return nativeLoadAcquireInt(address, byteOffset, capacity);
        }
    };

    private UmlShmNativeBridge() {}

    public static boolean isNativeAvailable() {
        return nativeLoaded;
    }

    /** Creates a {@link UmlShmDisplayChannel.ShmRegionMapper} mapping {@code shmFile} read-only. */
    public static UmlShmDisplayChannel.ShmRegionMapper mapperForFile(Path shmFile, long expectedSizeBytes) {
        Objects.requireNonNull(shmFile, "shmFile");
        if (expectedSizeBytes <= 0L) {
            throw new IllegalArgumentException("expectedSizeBytes must be positive");
        }
        return () -> mapFileReadOnly(shmFile, expectedSizeBytes, JNI_OPS);
    }

    static UmlShmDisplayChannel.ShmRegion mapFileReadOnly(
            Path shmFile, long expectedSizeBytes, NativeOps ops) throws IOException {
        if (!ops.available()) {
            throw new IOException("liborchestella_uml_shm.so unavailable");
        }
        // Single atomic O_RDONLY | O_NOFOLLOW | O_CLOEXEC + fstat(S_ISREG, 0600, size) in native C++
        // prevents path TOCTOU symlink swaps and host SIGBUS on truncated backing files.
        int fd = ops.openReadOnlyNoFollow(shmFile.toAbsolutePath().toString(), expectedSizeBytes);
        if (fd < 0) {
            throw new IOException("SHM backing file open/validation failed for " + shmFile.getFileName());
        }
        long addr = 0L;
        try {
            addr = ops.mapReadOnly(fd, expectedSizeBytes);
            if (addr == 0L) {
                throw new IOException("nativeMapReadOnly failed for " + shmFile.getFileName());
            }
            ByteBuffer direct = ops.wrapDirectBuffer(addr, expectedSizeBytes);
            if (direct == null || !direct.isDirect()) {
                ops.unmap(addr, expectedSizeBytes);
                addr = 0L;
                throw new IOException("nativeWrapDirectBuffer returned non-direct buffer");
            }
            ByteBuffer readOnly = direct.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
            // POSIX mmap retains an independent kernel reference after closing the FD.
            ops.closeFd(fd);
            fd = -1;
            return new NativeShmRegion(ops, addr, expectedSizeBytes, readOnly);
        } catch (IOException | RuntimeException failure) {
            if (addr != 0L) {
                ops.unmap(addr, expectedSizeBytes);
            }
            if (fd >= 0) {
                ops.closeFd(fd);
            }
            if (failure instanceof IOException io) {
                throw io;
            }
            throw new IOException("SHM read-only map failed", failure);
        }
    }

    static final class NativeShmRegion implements UmlShmDisplayChannel.ShmRegion {
        private final NativeOps ops;
        private final long address;
        private final long capacity;
        private final ByteBuffer readOnlyBuffer;
        private final ReentrantReadWriteLock mapLock = new ReentrantReadWriteLock();
        private final AtomicBoolean mapped = new AtomicBoolean(true);
        private volatile int lastUnmapErrno;

        NativeShmRegion(NativeOps ops, long address, long capacity, ByteBuffer readOnlyBuffer) {
            this.ops = Objects.requireNonNull(ops, "ops");
            this.address = address;
            this.capacity = capacity;
            this.readOnlyBuffer = Objects.requireNonNull(readOnlyBuffer, "readOnlyBuffer");
        }

        @Override
        public ByteBuffer buffer() {
            return readOnlyBuffer;
        }

        @Override
        public long capacity() {
            return capacity;
        }

        @Override
        public long nativeAddress() {
            return mapped.get() ? address : 0L;
        }

        @Override
        public long loadAcquireLong(int offset) {
            if (offset < 0 || (long) offset + 8L > capacity) {
                return 0L;
            }
            mapLock.readLock().lock();
            try {
                if (!mapped.get()) {
                    return 0L;
                }
                return ops.loadAcquireLong(address, offset, capacity);
            } finally {
                mapLock.readLock().unlock();
            }
        }

        @Override
        public int loadAcquireInt(int offset) {
            if (offset < 0 || (long) offset + 4L > capacity) {
                return 0;
            }
            mapLock.readLock().lock();
            try {
                if (!mapped.get()) {
                    return 0;
                }
                return ops.loadAcquireInt(address, offset, capacity);
            } finally {
                mapLock.readLock().unlock();
            }
        }

        @Override
        public int unmap() {
            mapLock.writeLock().lock();
            try {
                if (!mapped.compareAndSet(true, false)) {
                    return lastUnmapErrno;
                }
                int errno = ops.unmap(address, capacity);
                lastUnmapErrno = errno;
                return errno;
            } finally {
                mapLock.writeLock().unlock();
            }
        }

        @Override
        public boolean isMapped() {
            return mapped.get();
        }
    }

    private static native int nativeOpenReadOnlyNoFollow(String path, long minSizeBytes);
    private static native void nativeCloseFd(int fd);
    private static native long nativeMapReadOnly(int fd, long sizeBytes);
    private static native ByteBuffer nativeWrapDirectBuffer(long address, long sizeBytes);
    private static native int nativeUnmap(long address, long sizeBytes);
    private static native long nativeLoadAcquireLong(long address, int byteOffset, long capacity);
    private static native int nativeLoadAcquireInt(long address, int byteOffset, long capacity);
}
