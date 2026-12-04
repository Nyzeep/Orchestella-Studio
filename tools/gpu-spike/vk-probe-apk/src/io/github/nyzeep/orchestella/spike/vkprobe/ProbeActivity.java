package io.github.nyzeep.orchestella.spike.vkprobe;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;

public final class ProbeActivity extends Activity {
    private static final String TAG = "OrchestellaVkProbe";

    static {
        System.loadLibrary("vk_probe");
    }

    private static native String runProbe(String outputPath);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        File outFile = new File(getFilesDir(), "day1-host-vulkan-census.json");
        File doneFile = new File(getFilesDir(), "probe.done");
        if (doneFile.exists()) {
            doneFile.delete();
        }

        String summary = runProbe(outFile.getAbsolutePath());
        try {
            doneFile.createNewFile();
        } catch (Exception ignored) {
        }

        Log.i(TAG, "PROBE_COMPLETE " + summary);

        TextView tv = new TextView(this);
        tv.setPadding(32, 48, 32, 48);
        tv.setText("Orchestella W04-06 Day 1 Vulkan Probe\n\n" + summary);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        setContentView(sv);
    }
}
