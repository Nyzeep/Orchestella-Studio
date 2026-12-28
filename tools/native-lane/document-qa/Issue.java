// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.streamstore;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.provider.DocumentsContract;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;

/** Explicit, signature-bound selection. No phone directory or user data. */
public final class Issue extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String mode = getIntent().getStringExtra("mode");
        try {
            if (!Store.CLIENT.equals(getCallingPackage()) ||
                getPackageManager().checkSignatures(Store.CLIENT, getPackageName()) != PackageManager.SIGNATURE_MATCH ||
                mode == null || !mode.matches(Store.MODES)) return;
            String id = mode + "-" + UUID.randomUUID();
            var dir = Files.createDirectory(getFilesDir().toPath().resolve(id));
            Files.write(dir.resolve(Store.NAME), Store.ORIGINAL, java.nio.file.StandardOpenOption.CREATE_NEW);
            Files.createFile(dir.resolve(Store.COPY));
            var uri = DocumentsContract.buildDocumentUri(Store.AUTH, id);
            grantUriPermission(Store.CLIENT, uri, Store.ACCESS);
            setResult(RESULT_OK, new Intent().putExtra("selection", uri.toString()));
        } catch (IOException e) {
            setResult(RESULT_CANCELED);
        } finally {
            finish();
        }
    }
}
