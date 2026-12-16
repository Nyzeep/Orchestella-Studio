package io.github.nyzeep.orchestella.update;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import io.github.nyzeep.orchestella.GitHubUpdateChecker;
import io.github.nyzeep.orchestella.SettingsManager;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Runs the update check off the main thread, at most once at a time, and only when due.
 *
 * <p>The check is a plain GitHub Releases read: no download, no install, no identifiers. A
 * failure is silent by design — the badge simply keeps its previous answer and the next launch
 * tries again. Nothing here may block or crash a screen.
 */
public final class UpdateCoordinator {

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "update-check");
        thread.setDaemon(true);
        return thread;
    });
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);

    private UpdateCoordinator() {}

    public static UpdateCenter center(Context context) {
        return new UpdateCenter(PrefsUpdateStateStore.from(context));
    }

    /** Automatic check: no-op unless the interval elapsed. {@code onFinished} always runs. */
    public static void checkInBackground(Context context, String installedVersion, Runnable onFinished) {
        UpdateCenter center = center(context);
        if (!center.shouldCheck(System.currentTimeMillis())) {
            return;
        }
        run(context, installedVersion, false, ignored -> {
            if (onFinished != null) onFinished.run();
        });
    }

    /** A deliberate manual action bypasses the automatic schedule. */
    public static void checkNow(Context context, String installedVersion, Runnable onFinished) {
        run(context, installedVersion, true, ignored -> {
            if (onFinished != null) onFinished.run();
        });
    }

    /** Return false immediately if another check owns the slot. Never strand a channel reply. */
    public static boolean checkForAbout(Context context, String installedVersion, boolean manual,
                                        Consumer<GitHubUpdateChecker.Status> onFinished) {
        return run(context, installedVersion, manual, onFinished);
    }

    private static boolean run(Context context, String installedVersion, boolean force,
                               Consumer<GitHubUpdateChecker.Status> onFinished) {
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            return false;
        }
        Context app = context.getApplicationContext();
        UpdateCenter center = center(app);
        WORKER.execute(() -> {
            GitHubUpdateChecker.Status status = GitHubUpdateChecker.Status.ERROR;
            try {
                GitHubUpdateChecker checker = new GitHubUpdateChecker(new SettingsManager(app));
                GitHubUpdateChecker.UpdateResult result = checker.checkForUpdate(installedVersion, force);
                center.record(result, System.currentTimeMillis());
                status = result.status();
            } catch (RuntimeException ignored) {
                // A probe must never take a screen down; the next attempt retries.
            } finally {
                IN_FLIGHT.set(false);
                GitHubUpdateChecker.Status completed = status;
                MAIN.post(() -> onFinished.accept(completed));
            }
        });
        return true;
    }
}
