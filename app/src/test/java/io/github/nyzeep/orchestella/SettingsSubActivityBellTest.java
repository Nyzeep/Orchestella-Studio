package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Intent;
import android.os.Bundle;

import com.google.android.material.materialswitch.MaterialSwitch;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
@LooperMode(LooperMode.Mode.PAUSED)
public final class SettingsSubActivityBellTest {
    @Test public void restoringTheAdvancedPageKeepsTheCurrentBellPreferences() {
        Application app = RuntimeEnvironment.getApplication();
        SettingsManager settings = new SettingsManager(app);
        settings.setAcceleratorLaneEnabled(false);
        Intent intent = SettingsSubActivity.Companion.intent(app, SettingsSubActivity.SECTION_ADVANCED);
        Bundle savedState = new Bundle();

        try (ActivityController<SettingsSubActivity> controller =
                     Robolectric.buildActivity(SettingsSubActivity.class, intent).setup()) {
            MaterialSwitch haptic = controller.get().findViewById(R.id.switch_settings_terminal_bell_haptic);
            MaterialSwitch flash = controller.get().findViewById(R.id.switch_settings_terminal_bell_flash);
            assertTrue(haptic.isChecked());
            assertTrue(flash.isChecked());
            haptic.performClick();
            assertFalse(settings.isTerminalBellHapticEnabled());
            assertTrue(settings.isTerminalBellFlashEnabled());
            controller.saveInstanceState(savedState);
        }

        settings.setTerminalBellHapticEnabled(true);
        settings.setTerminalBellFlashEnabled(false);
        try (ActivityController<SettingsSubActivity> restored =
                     Robolectric.buildActivity(SettingsSubActivity.class, intent).setup(savedState)) {
            MaterialSwitch haptic = restored.get().findViewById(R.id.switch_settings_terminal_bell_haptic);
            MaterialSwitch flash = restored.get().findViewById(R.id.switch_settings_terminal_bell_flash);
            assertTrue(haptic.isChecked());
            assertFalse(flash.isChecked());
            assertTrue(settings.isTerminalBellHapticEnabled());
            assertFalse(settings.isTerminalBellFlashEnabled());
        }
    }
}
