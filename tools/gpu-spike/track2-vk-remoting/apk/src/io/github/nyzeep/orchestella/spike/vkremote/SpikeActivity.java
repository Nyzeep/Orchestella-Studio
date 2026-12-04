package io.github.nyzeep.orchestella.spike.vkremote;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;

public final class SpikeActivity extends Activity {
    private static final String TAG = "OrchestellaTrack2";
    private static final int SIGKILL = 9;
    private static final int SIGTERM = 15;

    static {
        System.loadLibrary("spike_uml_runner");
    }

    private static native int nativeSpawnChild(String[] argv, String logPath);
    private static native int[] nativeSpawnUml(String[] argv, String[] envp, String cwd);
    private static native int[] nativeSpawnPasst(String[] argv, String logPath);
    private static native void nativePumpPasst(int guestFd, int streamFd);
    private static native int nativeReadFd(int fd, byte[] buf);
    private static native void nativeCloseFd(int fd);
    private static native void nativeShutdownFd(int fd);
    private static native int nativeKillPid(int pid, int sig);
    private static native int nativeWaitPid(int pid, boolean nohang);
    private static native boolean nativeIsAlive(int pid);

    private TextView statusView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        statusView = new TextView(this);
        statusView.setPadding(24, 40, 24, 40);
        statusView.setText("Orchestella W04-06 Track 2 UML Vulkan Remoting Spike\nStarting...\n");
        ScrollView sv = new ScrollView(this);
        sv.addView(statusView);
        setContentView(sv);

        Thread runner = new Thread(this::runAllTests, "track2-spike-runner");
        runner.start();
    }

    private void updateUi(String msg) {
        Log.i(TAG, msg);
        runOnUiThread(() -> statusView.setText(msg));
    }

    private static String randomHex64() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(64);
        for (byte v : b) {
            sb.append(String.format("%02x", v & 0xff));
        }
        return sb.toString();
    }

    private static int pickFreePort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return ss.getLocalPort();
        }
    }

    private static String readSelinuxContext() {
        try {
            byte[] data = Files.readAllBytes(new File("/proc/self/attr/current").toPath());
            return new String(data, StandardCharsets.UTF_8).replace("\0", "").trim();
        } catch (Exception e) {
            return "unknown";
        }
    }

    private void runAllTests() {
        File filesDir = getFilesDir();
        File doneFile = new File(filesDir, "track2.done");
        if (doneFile.exists()) doneFile.delete();
        File hostfsDir = new File(filesDir, "hostfs");
        hostfsDir.mkdirs();
        // Clean stale run outputs/xfer files in hostfsDir (keep any override binaries)
        File[] old = hostfsDir.listFiles();
        if (old != null) {
            for (File f : old) {
                String n = f.getName();
                if (n.startsWith("xfer_") || n.equals("kill_me.ready") || n.equals("vk_token.hex")
                        || n.endsWith(".log") || n.endsWith(".txt")) {
                    f.delete();
                }
            }
        }
        File runtimeDir = new File(filesDir, "uml-runtime");
        File tmpDir = new File(runtimeDir, "tmp");
        tmpDir.mkdirs();

        File umlLogFile = new File(filesDir, "track2-uml-console.log");
        File daemonLogFile = new File(filesDir, "track2-host-daemon.log");
        File passtLogFile = new File(filesDir, "track2-passt.log");
        File metaFile = new File(filesDir, "track2-app-meta.txt");

        int daemonPid = -1;
        int passtPid = -1;
        int umlPid = -1;
        int ptyFd = -1;
        int guestNetFd = -1;
        int passtStreamFd = -1;

        try {
            String nativeDir = getApplicationInfo().nativeLibraryDir;
            String daemonBin = new File(nativeDir, "libvk_remote_host.so").getAbsolutePath();
            String kernelBin = new File(nativeDir, "libuml_kernel.so").getAbsolutePath();
            String stubBin = new File(nativeDir, "libuml_stub.so").getAbsolutePath();
            String passtBin = new File(nativeDir, "libuml_passt.so").getAbsolutePath();
            File rootfsImg = new File(filesDir, "track2-rootfs.ext4");

            if (!rootfsImg.exists()) {
                updateUi("ERROR: missing " + rootfsImg.getAbsolutePath());
                return;
            }

            int port = pickFreePort();
            String token = randomHex64();
            File tokenFile = new File(hostfsDir, "vk_token.hex");
            Files.write(tokenFile.toPath(), token.getBytes(StandardCharsets.US_ASCII));
            tokenFile.setReadable(true, true);

            File readyFile = new File(filesDir, "daemon.ready");
            if (readyFile.exists()) readyFile.delete();

            // 1. Launch independent child-process Vulkan remoting host daemon (256 MiB quota, hostfs enabled)
            long quotaBytes = 256L * 1024L * 1024L;
            String[] daemonArgv = new String[] {
                daemonBin,
                "--port", String.valueOf(port),
                "--token-file", tokenFile.getAbsolutePath(),
                "--quota-bytes", String.valueOf(quotaBytes),
                "--hostfs-dir", hostfsDir.getAbsolutePath(),
                "--ready-file", readyFile.getAbsolutePath()
            };
            daemonPid = nativeSpawnChild(daemonArgv, daemonLogFile.getAbsolutePath());
            long deadline = System.currentTimeMillis() + 5000;
            while (!readyFile.exists() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            if (!readyFile.exists()) {
                updateUi("ERROR: host daemon failed to become ready (pid=" + daemonPid + ")");
                return;
            }
            updateUi("Host daemon ready pid=" + daemonPid + " port=" + port + "\nBooting stock unmodified UML...");

            // 2. Launch stock unmodified UML kernel with vec0 fd=5 + ext4 rootfs
            String[] umlArgv = new String[] {
                kernelBin,
                "mem=1024M",
                "ncpus=2",
                "rw",
                "loglevel=3",
                "con=null",
                "ssl=null",
                "con0=fd:0,fd:1",
                "seccomp=on",
                "panic=1",
                "stub_exe=" + stubBin,
                "ubd0=" + rootfsImg.getAbsolutePath(),
                "umroot=/dev/ubda",
                "umrootfstype=ext4",
                "uminit=/um-spike-init.sh",
                "um.standalone=1",
                "um.vkport=" + port,
                "um.hostfs=" + hostfsDir.getAbsolutePath()
            };
            String[] umlEnvp = new String[] {
                "TMPDIR=" + tmpDir.getAbsolutePath(),
                "HOME=" + runtimeDir.getAbsolutePath(),
                "PATH=/system/bin:/system/xbin:/vendor/bin"
            };
            int[] umlRes = nativeSpawnUml(umlArgv, umlEnvp, runtimeDir.getAbsolutePath());
            if (umlRes == null) {
                updateUi("ERROR: nativeSpawnUml failed");
                return;
            }
            umlPid = umlRes[0];
            ptyFd = umlRes[1];
            guestNetFd = umlRes[2];

            // 3. Launch passt mapping 10.0.2.2 -> 127.0.0.1 (NO --no-map-gw!)
            File passtPidFile = new File(runtimeDir, "passt.pid");
            if (passtPidFile.exists()) passtPidFile.delete();
            String[] passtArgv = new String[] {
                passtBin,
                "-f", "-q", "-F", "3", "-4",
                "-a", "10.0.2.15/24",
                "-g", "10.0.2.2",
                "--map-host-loopback", "10.0.2.2",
                "--no-icmp", "--no-dhcp",
                "--dns-forward", "10.0.2.3",
                "--dns-host", "192.0.2.1",
                "-t", "none", "-u", "none",
                "-P", passtPidFile.getAbsolutePath()
            };
            int[] passtRes = nativeSpawnPasst(passtArgv, passtLogFile.getAbsolutePath());
            passtPid = passtRes[0];
            passtStreamFd = passtRes[1];

            final int gFd = guestNetFd;
            final int sFd = passtStreamFd;
            Thread pumpThread = new Thread(() -> nativePumpPasst(gFd, sFd), "passt-pump");
            pumpThread.setDaemon(true);
            pumpThread.start();

            // 4. Watcher thread for Test 5 (SIGKILL host daemon when guest writes kill_me.ready!)
            final int targetDaemonPid = daemonPid;
            final File killMarker = new File(hostfsDir, "kill_me.ready");
            final boolean[] daemonKilled = new boolean[] { false };
            final int[] daemonKillWaitRc = new int[] { -1 };
            Thread killWatcher = new Thread(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    if (killMarker.exists()) {
                        Log.i(TAG, "SIGKILL_TRIGGERED daemonPid=" + targetDaemonPid);
                        nativeKillPid(targetDaemonPid, SIGKILL);
                        daemonKillWaitRc[0] = nativeWaitPid(targetDaemonPid, false);
                        daemonKilled[0] = true;
                        break;
                    }
                    try { Thread.sleep(50); } catch (InterruptedException e) { break; }
                }
            }, "kill-watcher");
            killWatcher.setDaemon(true);
            killWatcher.start();

            // 5. Read UML console PTY stream until UML exits (bounded 180s timeout)
            final int consoleFd = ptyFd;
            Thread consoleReader = new Thread(() -> {
                byte[] buf = new byte[4096];
                try (FileOutputStream fos = new FileOutputStream(umlLogFile)) {
                    while (true) {
                        int n = nativeReadFd(consoleFd, buf);
                        if (n <= 0) break;
                        fos.write(buf, 0, n);
                        fos.flush();
                    }
                } catch (Exception ignored) {
                }
            }, "uml-console-reader");
            consoleReader.setDaemon(true);
            consoleReader.start();

            long umlDeadline = System.currentTimeMillis() + 180000L;
            int umlExit = -999;
            while (System.currentTimeMillis() < umlDeadline) {
                int r = nativeWaitPid(umlPid, true);
                if (r != 0) {
                    umlExit = r;
                    break;
                }
                Thread.sleep(200);
            }
            if (umlExit == -999) {
                nativeKillPid(umlPid, SIGKILL);
                umlExit = nativeWaitPid(umlPid, false);
            }
            killWatcher.interrupt();

            // Cleanup passt & daemon if still alive
            nativeShutdownFd(passtStreamFd);
            nativeKillPid(passtPid, SIGTERM);
            Thread.sleep(100);
            if (nativeWaitPid(passtPid, true) == 0) {
                nativeKillPid(passtPid, SIGKILL);
                nativeWaitPid(passtPid, false);
            }
            if (!daemonKilled[0] && daemonPid > 0) {
                nativeKillPid(daemonPid, SIGKILL);
                nativeWaitPid(daemonPid, false);
            }
            nativeCloseFd(ptyFd);
            nativeCloseFd(guestNetFd);
            nativeCloseFd(passtStreamFd);
            consoleReader.join(2000);

            boolean daemonResidual = nativeIsAlive(daemonPid);
            boolean passtResidual = nativeIsAlive(passtPid);
            boolean umlResidual = nativeIsAlive(umlPid);

            String meta =
                "appAlive=true\n" +
                "selinuxContext=" + readSelinuxContext() + "\n" +
                "vkPort=" + port + "\n" +
                "quotaBytes=" + quotaBytes + "\n" +
                "umlExit=" + umlExit + "\n" +
                "daemonKilledBySigkill=" + daemonKilled[0] + "\n" +
                "daemonKillWaitStatus=" + daemonKillWaitRc[0] + "\n" +
                "residualDaemon=" + daemonResidual + "\n" +
                "residualPasst=" + passtResidual + "\n" +
                "residualUml=" + umlResidual + "\n";
            Files.write(metaFile.toPath(), meta.getBytes(StandardCharsets.UTF_8));
            updateUi("TRACK2_SPIKE_DONE\n" + meta);
        } catch (Exception e) {
            Log.e(TAG, "Spike failed", e);
            updateUi("ERROR: " + e);
        } finally {
            try { doneFile.createNewFile(); } catch (Exception ignored) {}
        }
    }
}
