// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.streamstore;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.*;
import android.os.storage.StorageManager;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsProvider;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.nio.file.*;
import java.util.Arrays;

/** Dedicated QA UID. No discoverable roots, user files, network or path parameters. */
public final class Store extends DocumentsProvider {
    static final String CLIENT = "io.github.nyzeep.orchestella.qa.streamcheck";
    static final String AUTH = "io.github.nyzeep.orchestella.qa.streamstore.documents";
    static final String MODES = "(small|large|cancel|revoke|disconnect|space|retry)";
    static final String NAME = "中文结果.html", COPY = "中文结果 (1).html";
    static final byte[] ORIGINAL = {79, 76, 68};
    static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private final HandlerThread io = new HandlerThread("stream-fault");
    private volatile long peak;
    private volatile String injected = "";

    @Override public boolean onCreate() { io.start(); return true; }
    @Override public Cursor queryRoots(String[] projection) {
        return new MatrixCursor(projection == null ? new String[]{DocumentsContract.Root.COLUMN_ROOT_ID} : projection);
    }
    @Override public Cursor queryChildDocuments(String id, String[] cols, String sort) throws FileNotFoundException {
        throw new FileNotFoundException();
    }

    private File target(String id) throws FileNotFoundException {
        try {
            var pm = getContext().getPackageManager();
            if (id == null || !id.matches(MODES + "-[0-9a-f-]{36}") ||
                pm.getPackageUid(CLIENT, 0) != Binder.getCallingUid() ||
                pm.checkSignatures(CLIENT, getContext().getPackageName()) != PackageManager.SIGNATURE_MATCH)
                throw new FileNotFoundException();
            var dir = getContext().getFilesDir().toPath().resolve(id);
            var file = dir.resolve(COPY);
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new FileNotFoundException();
            return file.toFile();
        } catch (PackageManager.NameNotFoundException e) {
            throw new FileNotFoundException();
        }
    }

    @Override public Cursor queryDocument(String id, String[] cols) throws FileNotFoundException {
        File file = target(id);
        var result = new MatrixCursor(cols != null ? cols : new String[]{
                Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE,
                Document.COLUMN_FLAGS, Document.COLUMN_MIME_TYPE});
        var row = result.newRow();
        for (String col : result.getColumnNames()) {
            switch (col) {
                case Document.COLUMN_DOCUMENT_ID: row.add(id); break;
                case Document.COLUMN_DISPLAY_NAME: row.add(COPY); break;
                case Document.COLUMN_MIME_TYPE: row.add("text/html"); break;
                case Document.COLUMN_FLAGS: row.add(Document.FLAG_SUPPORTS_WRITE); break;
                case Document.COLUMN_SIZE: row.add(file.length()); break;
                default: row.add(null);
            }
        }
        return result;
    }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        File file = target(id);
        boolean write = "rw".equals(mode);
        if ((!write && !"r".equals(mode)) || (write && file.length() != 0)) throw new FileNotFoundException();
        if (write) { peak = Debug.getPss(); injected = ""; }
        // Normal trials use ordinary descriptors. Only the ENOSPC control uses
        // a proxy and only the disconnect control returns a failing read pipe.
        try {
            if (write && id.startsWith("space-")) {
                return getContext().getSystemService(StorageManager.class).openProxyFileDescriptor(
                    ParcelFileDescriptor.MODE_READ_WRITE, new ProxyFileDescriptorCallback() {
                        @Override public long onGetSize() { return file.length(); }
                        @Override public int onWrite(long offset, int size, byte[] data) throws ErrnoException {
                            if (offset >= 1048576) {
                                injected = "ENOSPC";
                                throw new ErrnoException("fixture", OsConstants.ENOSPC);
                            }
                            try (var sink = new RandomAccessFile(file, "rw")) {
                                if (offset != sink.length()) throw new IOException();
                                sink.seek(offset);
                                sink.write(data, 0, size);
                                return size;
                            } catch (IOException e) { throw new ErrnoException("fixture", OsConstants.EIO); }
                        }
                        @Override public void onFsync() {}
                        @Override public void onRelease() {}
                    }, new Handler(io.getLooper()));
            }
            if (!write && id.startsWith("disconnect-")) {
                ParcelFileDescriptor[] p = ParcelFileDescriptor.createReliablePipe();
                new Handler(io.getLooper()).post(() -> {
                    try (var stream = new FileInputStream(file)) {
                        var out = new ParcelFileDescriptor.AutoCloseOutputStream(p[1]);
                        byte[] block = new byte[65536];
                        for (int i = 0; i < 16; ++i) {
                            int count = stream.read(block);
                            if (count < 1) break;
                            out.write(block, 0, count);
                        }
                        injected = "read-pipe";
                    } catch (IOException ignored) {
                        injected = "pipe-error";
                    } finally {
                        try { p[1].closeWithError("QA interrupted"); } catch (IOException ignored) {}
                    }
                });
                return p[0];
            }
            FileDescriptor fd = Os.open(file.getPath(), (write ? OsConstants.O_RDWR : OsConstants.O_RDONLY) |
                    OsConstants.O_CLOEXEC | OsConstants.O_NOFOLLOW, 0);
            try { return ParcelFileDescriptor.dup(fd); } finally { Os.close(fd); }
        } catch (ErrnoException | IOException e) { throw new FileNotFoundException(); }
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!"qa-status".equals(method) && !"qa-revoke".equals(method)) return super.call(method, arg, extras);
        try {
            File file = target(arg);
            long identity = Binder.clearCallingIdentity();
            try {
                if ("qa-revoke".equals(method)) {
                    getContext().revokeUriPermission(CLIENT, DocumentsContract.buildDocumentUri(AUTH, arg), ACCESS);
                    if (arg.startsWith("revoke-")) injected = "revoked";
                }
                var result = new Bundle();
                long pss = Debug.getPss();
                peak = Math.max(peak, pss);
                result.putLong("providerPssKiB", pss);
                result.putLong("providerPeakKiB", peak);
                result.putLong("length", file.length());
                result.putString("injected", injected);
                result.putBoolean("intact", Arrays.equals(ORIGINAL,
                        Files.readAllBytes(file.getParentFile().toPath().resolve(NAME))));
                return result;
            } finally { Binder.restoreCallingIdentity(identity); }
        } catch (IOException e) { throw new SecurityException("invalid trial"); }
    }
}
