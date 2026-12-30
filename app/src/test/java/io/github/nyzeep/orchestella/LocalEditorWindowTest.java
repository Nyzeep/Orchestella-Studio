package io.github.nyzeep.orchestella;

import static org.junit.Assert.*;

import android.content.Intent;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

@RunWith(AndroidJUnit4.class)
@Config(sdk = 35, qualifiers = "w640dp-h300dp-land-mdpi")
public class LocalEditorWindowTest {
    @Test public void pauseWithoutStopRequiresANewForegroundCheckAndIgnoresTheOlderResult() throws Exception {
        checkPauseAndRetry(false);
    }

    @Test public void pauseAfterEarlyFailureKeepsTheReasonAndRequiresANewCheck() throws Exception {
        checkPauseAndRetry(true);
    }

    private static void checkPauseAndRetry(boolean waitForFailure) throws Exception {
        Intent intent = new Intent(ApplicationProvider.getApplicationContext(), LocalEditorActivity.class)
                .putExtra("instanceId", UUID.randomUUID().toString())
                .putExtra("projectToken", "a".repeat(64));
        var scene = Robolectric.buildActivity(LocalEditorActivity.class, intent).setup();
        try {
            View content = scene.get().findViewById(android.R.id.content);
            if (waitForFailure) awaitStatus(content, "实例未运行");
            scene.pause();
            awaitStatus(content, "窗口已离开前台");
            scene.resume();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            awaitStatus(content, "窗口已离开前台");
            if (waitForFailure) awaitStatus(content, "实例未运行");
            View retry = find(content, v -> v instanceof TextView label && v.isShown() &&
                    "重新检查".contentEquals(label.getText()));
            assertNotNull(retry);
            assertTrue(retry.performClick());
            awaitStatus(content, "实例未运行");
            assertNull(find(content, v -> v instanceof WebView || v instanceof TextView label && v.isShown() &&
                    "启动并打开".contentEquals(label.getText())));
        } finally { scene.pause().stop().destroy(); }
    }

    private static void awaitStatus(View content, String expected) throws InterruptedException {
        for (int n = 0; n < 100; n++) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            if (find(content, v -> v instanceof TextView label && v.isShown() &&
                    label.getText().toString().contains(expected)) != null) return;
            Thread.sleep(25);
        }
        fail("Editor did not display the expected status");
    }

    @Test public void offlineGuideAndRetryNeedNeitherWebViewNorLanAndRespectSystemBars() throws Exception {
        Intent intent = new Intent(ApplicationProvider.getApplicationContext(), LocalEditorActivity.class)
                .putExtra("instanceId", UUID.randomUUID().toString());
        var controller = Robolectric.buildActivity(LocalEditorActivity.class, intent).setup();
        try {
            View content = controller.get().findViewById(android.R.id.content);
            View guide = find(content, view -> view instanceof ScrollView);
            assertNotNull(guide);
            View retry = find(guide, view -> view instanceof TextView text && "重新检查".contentEquals(text.getText()));
            assertNotNull(retry);
            for (int i = 0; i < 2; i++) {
                // The feature control executor posts its result to the UI thread.
                for (int j = 0; j < 100 && !retry.isShown(); j++) {
                    Thread.sleep(25);
                    Shadows.shadowOf(Looper.getMainLooper()).idle();
                }
                assertTrue(retry.isShown());
                assertNotNull(find(guide, view -> view instanceof TextView text
                        && text.getText().toString().contains("实例未运行")));
                assertNull(find(content, view -> view instanceof WebView));
                assertNull(find(content, view -> view instanceof TextView text
                        && "开启局域网协作".contentEquals(text.getText()) && view.isShown()));
                if (i == 0) assertTrue(retry.performClick());
            }
            View column = (View) guide.getParent();
            ViewCompat.dispatchApplyWindowInsets(column, new WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 32, 44, 18)).build());
            assertEquals(32, column.getPaddingTop());
            assertEquals(44, column.getPaddingRight());
            assertEquals(18, column.getPaddingBottom());
        } finally {
            controller.pause().stop().destroy();
        }
    }

    private static View find(View root, Predicate<View> match) {
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View hit = find(group.getChildAt(i), match);
                if (hit != null) return hit;
            }
        }
        return null;
    }
}
