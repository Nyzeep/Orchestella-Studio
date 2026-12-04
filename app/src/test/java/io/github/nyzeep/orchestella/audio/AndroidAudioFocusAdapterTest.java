package io.github.nyzeep.orchestella.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers;

/**
 * Robolectric unit tests for {@link AndroidAudioFocusAdapter} across API 26+ and legacy branches.
 */
@RunWith(RobolectricTestRunner.class)
@Config(
        sdk = 34,
        application = Application.class,
        shadows = {AndroidAudioFocusAdapterTest.RecordingAudioManagerShadow.class}
)
public final class AndroidAudioFocusAdapterTest {

    private AudioManager audioManager;
    private RecordingAudioManagerShadow shadowAudioManager;

    @Before
    public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        shadowAudioManager = Shadow.extract(audioManager);
        shadowAudioManager.clearRecorded();
    }

    @Test
    public void repeatedRequestFocusAbandonsPreviousAndIgnoresStaleLoss() {
        AndroidAudioFocusAdapter adapter = new AndroidAudioFocusAdapter(audioManager);
        List<Integer> receivedChanges = new ArrayList<>();
        AudioFocusSeam.FocusChangeListener listener = receivedChanges::add;

        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.requestFocus(listener));
        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.requestFocus(listener));

        assertEquals(
                List.of("requestO#0", "abandonO#0", "requestO#1"),
                shadowAudioManager.events
        );

        // Simulate Android AudioService delivering delayed AUDIOFOCUS_LOSS to the stale listener.
        shadowAudioManager.registeredListeners.get(0).onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);

        assertTrue(
                "Stale framework listener AUDIOFOCUS_LOSS must never reach FocusChangeListener",
                receivedChanges.isEmpty()
        );
    }

    @Test
    public void activeListenerReceivesFocusLossAndGainNormally() {
        AndroidAudioFocusAdapter adapter = new AndroidAudioFocusAdapter(audioManager);
        List<Integer> receivedChanges = new ArrayList<>();

        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.requestFocus(receivedChanges::add));
        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.requestFocus(receivedChanges::add));

        AudioManager.OnAudioFocusChangeListener currentListener =
                shadowAudioManager.registeredListeners.get(1);
        currentListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);
        currentListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN);

        assertEquals(
                List.of(AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_GAIN),
                receivedChanges
        );
    }

    @Test
    public void abandonFocusIgnoresLateAsyncLossCallback() {
        AndroidAudioFocusAdapter adapter = new AndroidAudioFocusAdapter(audioManager);
        List<Integer> receivedChanges = new ArrayList<>();
        AudioFocusSeam.FocusChangeListener listener = receivedChanges::add;

        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.requestFocus(listener));
        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.abandonFocus(listener));

        assertEquals(List.of("requestO#0", "abandonO#0"), shadowAudioManager.events);

        shadowAudioManager.registeredListeners.get(0).onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);

        assertTrue(
                "Late AUDIOFOCUS_LOSS after abandonFocus() must be ignored",
                receivedChanges.isEmpty()
        );
    }

    @Test
    public void deniedRequestFocusClearsDanglingReferencesAndIgnoresLateCallback() {
        AndroidAudioFocusAdapter adapter = new AndroidAudioFocusAdapter(audioManager);
        List<Integer> receivedChanges = new ArrayList<>();
        AudioFocusSeam.FocusChangeListener listener = receivedChanges::add;

        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.requestFocus(listener));

        shadowAudioManager.nextRequestResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED;
        assertEquals(AudioFocusSeam.REQUEST_FAILED, adapter.requestFocus(listener));
        // Subsequent abandonFocus() must be a no-op since the denied request is not retained.
        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.abandonFocus(listener));

        assertEquals(
                List.of("requestO#0", "abandonO#0", "requestO#1"),
                shadowAudioManager.events
        );

        shadowAudioManager.registeredListeners.get(0).onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);
        shadowAudioManager.registeredListeners.get(1).onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);
        assertTrue(receivedChanges.isEmpty());
    }

    @Test
    public void audioFocusHandlerSurvivesDoubleRequestWithStaleAsyncLoss() {
        AndroidAudioFocusAdapter adapter = new AndroidAudioFocusAdapter(audioManager);
        AtomicBoolean permanentLoss = new AtomicBoolean(false);
        AudioFocusHandler handler = new AudioFocusHandler(adapter, new AudioFocusHandler.Listener() {
            @Override
            public void onVolumeChanged(float volume) {
            }

            @Override
            public void onPlaybackCommand(boolean resume, boolean pause) {
            }

            @Override
            public void onFocusLostPermanently() {
                permanentLoss.set(true);
            }
        });

        assertTrue(handler.requestFocus());
        assertTrue(handler.requestFocus());

        // Stale listener from the first requestFocus() fires after the second request succeeds.
        shadowAudioManager.registeredListeners.get(0).onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);

        assertTrue("Playback must remain allowed after stale self-loss", handler.isPlaybackAllowed());
        assertEquals(AudioFocusHandler.VOLUME_FULL, handler.getCurrentVolume(), 0.001f);
        assertFalse("Stale self-loss must not trigger permanent loss", permanentLoss.get());
    }

    @Test
    public void legacyApiAbandonsPreviousIgnoresStaleAndForwardsCurrent() {
        AndroidAudioFocusAdapter adapter =
                new AndroidAudioFocusAdapter(audioManager, Build.VERSION_CODES.N_MR1);
        List<Integer> receivedChanges = new ArrayList<>();
        AudioFocusSeam.FocusChangeListener listener = receivedChanges::add;

        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.requestFocus(listener));
        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.requestFocus(listener));

        assertEquals(
                List.of("requestLegacy#0", "abandonLegacy#0", "requestLegacy#1"),
                shadowAudioManager.events
        );

        // Stale listener is ignored.
        shadowAudioManager.registeredListeners.get(0).onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);
        assertTrue(receivedChanges.isEmpty());

        // Active listener forwards LOSS and GAIN normally.
        AudioManager.OnAudioFocusChangeListener activeListener =
                shadowAudioManager.registeredListeners.get(1);
        activeListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);
        activeListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN);
        assertEquals(
                List.of(AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_GAIN),
                receivedChanges
        );

        // After abandonFocus(), late AUDIOFOCUS_LOSS is ignored.
        receivedChanges.clear();
        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.abandonFocus(listener));
        assertEquals(
                List.of("requestLegacy#0", "abandonLegacy#0", "requestLegacy#1", "abandonLegacy#1"),
                shadowAudioManager.events
        );
        activeListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);
        assertTrue(receivedChanges.isEmpty());
    }

    @Test
    public void legacyApiDeniedRequestClearsReference() {
        AndroidAudioFocusAdapter adapter =
                new AndroidAudioFocusAdapter(audioManager, Build.VERSION_CODES.N_MR1);
        List<Integer> receivedChanges = new ArrayList<>();

        shadowAudioManager.nextRequestResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED;
        assertEquals(AudioFocusSeam.REQUEST_FAILED, adapter.requestFocus(receivedChanges::add));
        assertEquals(AudioFocusSeam.REQUEST_GRANTED, adapter.abandonFocus(receivedChanges::add));

        assertEquals(List.of("requestLegacy#0"), shadowAudioManager.events);
        shadowAudioManager.registeredListeners.get(0).onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);
        assertTrue(receivedChanges.isEmpty());
    }

    @Implements(AudioManager.class)
    public static class RecordingAudioManagerShadow {
        final List<String> events = new ArrayList<>();
        final List<AudioFocusRequest> requestedO = new ArrayList<>();
        final List<AudioManager.OnAudioFocusChangeListener> registeredListeners = new ArrayList<>();
        int nextRequestResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        int nextAbandonResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED;

        void clearRecorded() {
            events.clear();
            requestedO.clear();
            registeredListeners.clear();
            nextRequestResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            nextAbandonResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }

        @Implementation(minSdk = Build.VERSION_CODES.O)
        protected int requestAudioFocus(AudioFocusRequest focusRequest) {
            int idx = requestedO.size();
            requestedO.add(focusRequest);
            AudioManager.OnAudioFocusChangeListener listener =
                    ReflectionHelpers.callInstanceMethod(focusRequest, "getOnAudioFocusChangeListener");
            registeredListeners.add(listener);
            events.add("requestO#" + idx);
            return nextRequestResult;
        }

        @Implementation(minSdk = Build.VERSION_CODES.O)
        protected int abandonAudioFocusRequest(AudioFocusRequest focusRequest) {
            int idx = requestedO.indexOf(focusRequest);
            events.add("abandonO#" + idx);
            return nextAbandonResult;
        }

        @Implementation
        protected int requestAudioFocus(
                AudioManager.OnAudioFocusChangeListener l,
                int streamType,
                int durationHint
        ) {
            int idx = registeredListeners.size();
            registeredListeners.add(l);
            events.add("requestLegacy#" + idx);
            return nextRequestResult;
        }

        @Implementation
        protected int abandonAudioFocus(AudioManager.OnAudioFocusChangeListener l) {
            int idx = registeredListeners.indexOf(l);
            events.add("abandonLegacy#" + idx);
            return nextAbandonResult;
        }
    }
}
