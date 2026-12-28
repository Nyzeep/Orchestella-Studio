// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.streamstore;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.provider.DocumentsContract;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;

/** Signature permission, exact package and calling UID required even for call(). */
public final class Issue extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] a, String b, String[] c, String d) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }

    @Override public Bundle call(String method, String mode, Bundle extras) {
        var app = getContext();
        var pm = app.getPackageManager();
        app.enforceCallingPermission(app.getPackageName() + ".ISSUE", "test identity");
        try {
            if (!"issue".equals(method) || !Store.CLIENT.equals(getCallingPackage()) ||
                pm.getPackageUid(Store.CLIENT, 0) != Binder.getCallingUid() ||
                pm.checkSignatures(Store.CLIENT, app.getPackageName()) != PackageManager.SIGNATURE_MATCH ||
                mode == null || !mode.matches(Store.MODES)) throw new SecurityException();
        } catch (PackageManager.NameNotFoundException e) { throw new SecurityException(); }
        long identity = Binder.clearCallingIdentity();
        try {
            String id = mode + "-" + UUID.randomUUID();
            var dir = Files.createDirectory(app.getFilesDir().toPath().resolve(id));
            Files.write(dir.resolve(Store.NAME), Store.ORIGINAL, java.nio.file.StandardOpenOption.CREATE_NEW);
            Files.createFile(dir.resolve(Store.COPY));
            var uri = DocumentsContract.buildDocumentUri(Store.AUTH, id);
            app.grantUriPermission(Store.CLIENT, uri, Store.ACCESS);
            var result = new Bundle();
            result.putString("selection", uri.toString());
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("cannot create private document");
        } finally { Binder.restoreCallingIdentity(identity); }
    }
}
