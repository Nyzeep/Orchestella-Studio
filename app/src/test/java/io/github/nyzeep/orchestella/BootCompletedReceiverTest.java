package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.provider.Settings;
import java.lang.reflect.Field;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowNotificationManager;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public final class BootCompletedReceiverTest {
    private Application app;
    private ShadowApplication shadowApp;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        shadowApp = Shadows.shadowOf(app);
        shadowApp.clearStartedServices();
        new SettingsManager(app).setBootAutoStartEnabled(false);
    }

    @Test
    public void ignoresNullIntentOrContext() {
        BootCompletedReceiver receiver = new BootCompletedReceiver();
        receiver.onReceive(null, null);
        receiver.onReceive(null, new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertNull(shadowApp.getNextStartedService());
    }

    @Test
    public void ignoresNonBootCompletedAction() {
        BootCompletedReceiver receiver = new BootCompletedReceiver();
        receiver.onReceive(app, new Intent(Intent.ACTION_AIRPLANE_MODE_CHANGED));
        assertNull(shadowApp.getNextStartedService());
    }

    @Test
    public void doesNotStartServiceWhenBootAutoStartIsDisabledByDefault() {
        assertFalse(new SettingsManager(app).isBootAutoStartEnabled());
        BootCompletedReceiver receiver = new BootCompletedReceiver();
        receiver.onReceive(app, new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertNull(shadowApp.getNextStartedService());
    }

    @Test
    public void startsForegroundServiceWhenBootAutoStartIsEnabled() {
        new SettingsManager(app).setBootAutoStartEnabled(true);
        BootCompletedReceiver receiver = new BootCompletedReceiver();
        receiver.onReceive(app, new Intent(Intent.ACTION_BOOT_COMPLETED));

        Intent started = shadowApp.getNextStartedService();
        assertNotNull(started);
        assertEquals(OrchestellaForegroundService.ACTION_BOOT_AUTO_START, started.getAction());
        assertEquals(
                OrchestellaForegroundService.class.getName(),
                started.getComponent().getClassName());
    }

    @Test
    public void handlesForegroundServiceStartRestrictionsGracefully() {
        new SettingsManager(app).setBootAutoStartEnabled(true);
        Context blockedFgsContext = new ContextWrapper(app) {
            @Override
            public Context getApplicationContext() {
                return app;
            }

            @Override
            public ComponentName startForegroundService(Intent service) {
                throw new IllegalStateException("ForegroundServiceStartNotAllowedException simulated");
            }
        };

        BootCompletedReceiver receiver = new BootCompletedReceiver();
        receiver.onReceive(blockedFgsContext, new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertTrue(BootAutoStartCoordinator.lastStatusMessage().contains("boot start blocked"));

        Context securityDeniedContext = new ContextWrapper(app) {
            @Override
            public Context getApplicationContext() {
                return app;
            }

            @Override
            public ComponentName startForegroundService(Intent service) {
                throw new SecurityException("denied");
            }
        };
        receiver.onReceive(securityDeniedContext, new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertTrue(BootAutoStartCoordinator.lastStatusMessage().contains("security_exception"));
    }

    @Test
    public void batteryOptimizationHelperChecksStatusAndBuildsFallbackSettingsIntent() {
        assertFalse(BatteryOptimizationHelper.isIgnoringBatteryOptimizations(null));
        assertFalse(BatteryOptimizationHelper.isIgnoringBatteryOptimizations(app));

        Intent intent = BatteryOptimizationHelper.buildExemptionSettingsIntent(app);
        assertNotNull(intent);
        assertTrue(
                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS.equals(intent.getAction())
                        || Settings.ACTION_APPLICATION_DETAILS_SETTINGS.equals(intent.getAction()));
        assertTrue((intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
    }

    @Test
    public void foregroundServiceStartSwallowsBackgroundRestrictionsGracefully() {
        Context blockedFgsContext = new ContextWrapper(app) {
            @Override
            public Context getApplicationContext() {
                return app;
            }

            @Override
            public ComponentName startForegroundService(Intent service) {
                throw new IllegalStateException("ForegroundServiceStartNotAllowedException simulated");
            }
        };
        OrchestellaForegroundService.start(
                blockedFgsContext, "inst-1", "Alpine", "UML", BatteryPolicy.BALANCED, "gen-1");
        assertEquals("illegal_state", OrchestellaForegroundService.lastStartBlockReason());

        Context deniedContext = new ContextWrapper(app) {
            @Override
            public Context getApplicationContext() {
                return app;
            }

            @Override
            public ComponentName startForegroundService(Intent service) {
                throw new SecurityException("denied");
            }
        };
        OrchestellaForegroundService.start(
                deniedContext, "inst-1", "Alpine", "UML", BatteryPolicy.BALANCED, "gen-1");
        assertEquals("security_exception", OrchestellaForegroundService.lastStartBlockReason());

        OrchestellaForegroundService.start(
                app, "inst-1", "Alpine", "UML", BatteryPolicy.BALANCED, "gen-1");
        assertEquals("", OrchestellaForegroundService.lastStartBlockReason());
    }

    public static class RecordingForegroundService extends OrchestellaForegroundService {
        int startForegroundCalls;
        int updateNotificationCalls;
        RuntimeException throwOnStartForeground;

        @Override
        void startForegroundNotification(Notification notification) {
            if (throwOnStartForeground != null) {
                throw throwOnStartForeground;
            }
            startForegroundCalls++;
            super.startForegroundNotification(notification);
        }

        @Override
        void updateNotification(Notification notification) {
            updateNotificationCalls++;
            super.updateNotification(notification);
        }
    }

    @Test
    public void bootAutoStartRollsBackFlagWhenStartForegroundThrows() throws Exception {
        ServerLeaseRegistry.getInstance().clear();
        ServiceController<RecordingForegroundService> controller =
                Robolectric.buildService(RecordingForegroundService.class).create();
        RecordingForegroundService service = controller.get();
        try {
            service.throwOnStartForeground = new SecurityException("simulated fgs block");
            Intent bootIntent = new Intent(app, RecordingForegroundService.class)
                    .setAction(OrchestellaForegroundService.ACTION_BOOT_AUTO_START);
            try {
                service.onStartCommand(bootIntent, 0, 1);
                assertTrue("Expected SecurityException from startForeground", false);
            } catch (SecurityException expected) {
                // Expected to propagate after rollback.
            }
            Field flag = OrchestellaForegroundService.class.getDeclaredField("bootAutoStartInProgress");
            flag.setAccessible(true);
            assertFalse("bootAutoStartInProgress must reset on startForeground failure",
                    flag.getBoolean(service));
            assertFalse(OrchestellaForegroundService.leaseSnapshot().serviceRunning());
        } finally {
            controller.destroy();
            ServerLeaseRegistry.getInstance().clear();
        }
    }

    @Test
    public void stopActionUpdatesNotificationViaNotifyWhenAlreadyForegrounded() {
        ServerLeaseRegistry.getInstance().clear();
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        ShadowNotificationManager shadowNm = Shadows.shadowOf(nm);
        nm.cancelAll();

        ServiceController<RecordingForegroundService> controller =
                Robolectric.buildService(RecordingForegroundService.class).create();
        RecordingForegroundService service = controller.get();
        try {
            Intent startIntent = new Intent(app, RecordingForegroundService.class)
                    .setAction(OrchestellaForegroundService.ACTION_START)
                    .putExtra(OrchestellaForegroundService.EXTRA_INSTANCE_ID, "vm-1")
                    .putExtra(OrchestellaForegroundService.EXTRA_DISTRO_TITLE, "Alpine")
                    .putExtra(OrchestellaForegroundService.EXTRA_PERFORMANCE_BADGE, "UML")
                    .putExtra(OrchestellaForegroundService.EXTRA_BATTERY_POLICY, BatteryPolicy.BALANCED.name());
            service.onStartCommand(startIntent, 0, 1);
            assertEquals(1, service.startForegroundCalls);

            // Keep a second lease active so ACTION_STOP refreshes instead of stopping.
            ServerLeaseRegistry.getInstance().registerLanSsh("vm-1", 1);
            Intent stopIntent = new Intent(app, RecordingForegroundService.class)
                    .setAction(OrchestellaForegroundService.ACTION_STOP)
                    .putExtra(OrchestellaForegroundService.EXTRA_INSTANCE_ID, "vm-1");
            service.onStartCommand(stopIntent, 0, 2);

            assertEquals("ACTION_STOP must use notify() instead of re-invoking startForeground()",
                    1, service.startForegroundCalls);
            assertEquals("ACTION_STOP must update notification via notify()",
                    1, service.updateNotificationCalls);
            assertNotNull(shadowNm.getNotification(OrchestellaForegroundService.NOTIFICATION_ID));
        } finally {
            controller.destroy();
            ServerLeaseRegistry.getInstance().clear();
        }
    }

    @Test
    public void explicitRestartKeepsOnlyTheExistingServiceUntilHandoffOrExpiry() throws Exception {
        ServerLeaseRegistry registry = ServerLeaseRegistry.getInstance();
        registry.clear();
        String id = "vm-restart";
        String generation = InstanceLaunchGuard.begin(id);
        ServiceController<RecordingForegroundService> controller =
                Robolectric.buildService(RecordingForegroundService.class).create();
        RecordingForegroundService service = controller.get();
        try {
            assertNull(OrchestellaForegroundService.retainForRestart(id, generation));
            Intent start = new Intent(app, RecordingForegroundService.class)
                    .setAction(OrchestellaForegroundService.ACTION_START)
                    .putExtra(OrchestellaForegroundService.EXTRA_INSTANCE_ID, id)
                    .putExtra(OrchestellaForegroundService.EXTRA_SESSION_GENERATION, generation);
            Intent stop = new Intent(start).setAction(OrchestellaForegroundService.ACTION_STOP);
            service.onStartCommand(start, 0, 1);
            assertNull(OrchestellaForegroundService.retainForRestart(id, "stale"));
            AutoCloseable hold = OrchestellaForegroundService.retainForRestart(id, generation);
            assertNotNull(hold);
            assertNull(OrchestellaForegroundService.retainForRestart(id, generation));
            service.onStartCommand(stop, 0, 2);
            assertEquals(0, registry.vmLeaseCount());
            assertEquals(1, registry.activeLeaseCount());
            assertFalse(registry.hasNetworkServingLease());
            assertFalse(registry.hasWatchdogRecoveryLease());
            assertTrue(OrchestellaForegroundService.leaseSnapshot().serviceRunning());
            assertTrue(OrchestellaForegroundService.leaseSnapshot().wakeLockHeld());
            assertFalse(OrchestellaForegroundService.leaseSnapshot().wifiLockHeld());
            assertEquals(1, service.startForegroundCalls);

            InstanceLaunchGuard.end(id, generation);
            generation = InstanceLaunchGuard.begin(id);
            start.putExtra(OrchestellaForegroundService.EXTRA_SESSION_GENERATION, generation);
            stop.putExtra(OrchestellaForegroundService.EXTRA_SESSION_GENERATION, generation);
            service.onStartCommand(start, 0, 3);
            hold.close();
            assertEquals(1, registry.activeLeaseCount());
            assertTrue(OrchestellaForegroundService.leaseSnapshot().serviceRunning());
            AutoCloseable abandoned = OrchestellaForegroundService.retainForRestart(id, generation);
            assertNotNull(abandoned);
            hold.close(); // Late cleanup must not release another operation's hold.
            service.onStartCommand(stop, 0, 4);
            assertEquals(1, registry.activeLeaseCount());
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.MINUTES);
            assertFalse(registry.hasAnyActiveLease());
            assertFalse(OrchestellaForegroundService.leaseSnapshot().serviceRunning());
            assertFalse(OrchestellaForegroundService.leaseSnapshot().wakeLockHeld());
            abandoned.close();
        } finally {
            controller.destroy();
            InstanceLaunchGuard.end(id);
            registry.clear();
        }
    }

    @Test
    public void legacyNullStopDoesNotUnregisterActiveNonLegacyVmLeases() {
        ServerLeaseRegistry.getInstance().clear();
        String activeGen = InstanceLaunchGuard.begin("vm-active");
        assertNotNull(activeGen);
        ServiceController<RecordingForegroundService> controller =
                Robolectric.buildService(RecordingForegroundService.class).create();
        RecordingForegroundService service = controller.get();
        try {
            // Start a legacy (null-gen) lease first, then a real generation-tracked VM lease.
            Intent legacyStart = new Intent(app, RecordingForegroundService.class)
                    .setAction(OrchestellaForegroundService.ACTION_START)
                    .putExtra(OrchestellaForegroundService.EXTRA_INSTANCE_ID, "vm-legacy")
                    .putExtra(OrchestellaForegroundService.EXTRA_DISTRO_TITLE, "Alpine")
                    .putExtra(OrchestellaForegroundService.EXTRA_PERFORMANCE_BADGE, "UML")
                    .putExtra(OrchestellaForegroundService.EXTRA_BATTERY_POLICY, BatteryPolicy.BALANCED.name());
            service.onStartCommand(legacyStart, 0, 1);
            ServerLeaseRegistry.getInstance().registerVmInstance("vm-legacy", null, BatteryPolicy.BALANCED);

            Intent activeStart = new Intent(app, RecordingForegroundService.class)
                    .setAction(OrchestellaForegroundService.ACTION_START)
                    .putExtra(OrchestellaForegroundService.EXTRA_INSTANCE_ID, "vm-active")
                    .putExtra(OrchestellaForegroundService.EXTRA_SESSION_GENERATION, activeGen)
                    .putExtra(OrchestellaForegroundService.EXTRA_DISTRO_TITLE, "Debian")
                    .putExtra(OrchestellaForegroundService.EXTRA_PERFORMANCE_BADGE, "UML")
                    .putExtra(OrchestellaForegroundService.EXTRA_BATTERY_POLICY, BatteryPolicy.BALANCED.name());
            service.onStartCommand(activeStart, 0, 2);
            assertEquals(2, ServerLeaseRegistry.getInstance().vmLeaseCount());

            // First legacy stop (stopId=null, stopGen=null) removes only vm-legacy, never vm-active.
            Intent legacyStop = new Intent(app, RecordingForegroundService.class)
                    .setAction(OrchestellaForegroundService.ACTION_STOP);
            service.onStartCommand(legacyStop, 0, 3);
            assertEquals(1, ServerLeaseRegistry.getInstance().vmLeaseCount());
            assertTrue(ServerLeaseRegistry.getInstance().activeVmInstanceIds().contains("vm-active"));
            assertFalse(ServerLeaseRegistry.getInstance().activeVmInstanceIds().contains("vm-legacy"));

            // A second legacy stop is IGNORED and still leaves vm-active untouched.
            service.onStartCommand(legacyStop, 0, 4);
            assertEquals(1, ServerLeaseRegistry.getInstance().vmLeaseCount());
            assertTrue(ServerLeaseRegistry.getInstance().activeVmInstanceIds().contains("vm-active"));
        } finally {
            InstanceLaunchGuard.end("vm-active", activeGen);
            controller.destroy();
            ServerLeaseRegistry.getInstance().clear();
        }
    }
}
