// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.streamstore;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import android.os.Process;
import java.nio.file.Files;
import java.nio.file.LinkOption;

/** Explicitly start the provider's own test process, without changing device settings. */
public final class Ready extends Instrumentation {
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        start();
    }

    @Override public void onStart() {
        int result = Activity.RESULT_CANCELED;
        var status = new Bundle();
        try {
            var app = getTargetContext();
            if (!app.getPackageName().equals("io.github.nyzeep.orchestella.qa.streamstore")
                    || !app.getPackageName().equals(getContext().getPackageName())
                    || app.getApplicationInfo().uid != Process.myUid()) throw new SecurityException();
            var folder = app.getFilesDir().toPath();
            var done = folder.resolve("done-" + Process.myPid());
            try (var provider = app.getContentResolver().acquireContentProviderClient(Store.AUTH);
                 var issuer = app.getContentResolver().acquireContentProviderClient(app.getPackageName() + ".issue")) {
                if (provider == null || issuer == null) throw new IllegalStateException();
                Files.createFile(folder.resolve("ready-" + Process.myPid()));
                for (int i = 0; i < 300; i++) {
                    if (Files.isRegularFile(done, LinkOption.NOFOLLOW_LINKS)) {
                        result = Activity.RESULT_OK;
                        break;
                    }
                    Thread.sleep(1000);
                }
            }
        } catch (Exception e) {
            status.putString("error", e.getClass().getSimpleName());
        }
        finish(result, status);
    }
}
