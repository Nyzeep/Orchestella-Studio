package io.github.nyzeep.orchestella.audio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Android framework implementation of {@link AudioFocusSeam} using {@link AudioManager}.
 */
public final class AndroidAudioFocusAdapter implements AudioFocusSeam {

    private final AudioManager audioManager;
    private final int sdkInt;
    private final Object stateLock = new Object();
    private final AtomicLong requestGeneration = new AtomicLong(0L);
    private AudioFocusRequest focusRequest;
    private AudioManager.OnAudioFocusChangeListener frameworkListener;

    public AndroidAudioFocusAdapter(Context context) {
        Objects.requireNonNull(context, "context");
        this.audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (this.audioManager == null) {
            throw new IllegalStateException("AudioManager not available");
        }
        this.sdkInt = Build.VERSION.SDK_INT;
    }

    public AndroidAudioFocusAdapter(AudioManager audioManager) {
        this(audioManager, Build.VERSION.SDK_INT);
    }

    AndroidAudioFocusAdapter(AudioManager audioManager, int sdkInt) {
        this.audioManager = Objects.requireNonNull(audioManager, "audioManager");
        this.sdkInt = sdkInt;
    }

    @Override
    public int requestFocus(FocusChangeListener listener) {
        synchronized (stateLock) {
            // Bump generation first so any synchronous or delayed callback delivered to a
            // previously registered framework listener is ignored immediately.
            final long generation = requestGeneration.incrementAndGet();
            abandonCurrentLocked();

            AudioManager.OnAudioFocusChangeListener newFrameworkListener = focusChange -> {
                if (requestGeneration.get() != generation) {
                    return;
                }
                if (listener != null) {
                    listener.onFocusChange(focusChange);
                }
            };

            if (sdkInt >= Build.VERSION_CODES.O) {
                AudioAttributes attributes = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();

                AudioFocusRequest newFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attributes)
                        .setAcceptsDelayedFocusGain(false)
                        .setOnAudioFocusChangeListener(newFrameworkListener)
                        .build();

                int result = audioManager.requestAudioFocus(newFocusRequest);
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    focusRequest = newFocusRequest;
                    frameworkListener = newFrameworkListener;
                    return REQUEST_GRANTED;
                }
                requestGeneration.compareAndSet(generation, generation + 1L);
                focusRequest = null;
                frameworkListener = null;
                return REQUEST_FAILED;
            } else {
                int result = audioManager.requestAudioFocus(
                        newFrameworkListener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN);
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    focusRequest = null;
                    frameworkListener = newFrameworkListener;
                    return REQUEST_GRANTED;
                }
                requestGeneration.compareAndSet(generation, generation + 1L);
                focusRequest = null;
                frameworkListener = null;
                return REQUEST_FAILED;
            }
        }
    }

    @Override
    public int abandonFocus(FocusChangeListener listener) {
        synchronized (stateLock) {
            requestGeneration.incrementAndGet();
            return abandonCurrentLocked();
        }
    }

    private int abandonCurrentLocked() {
        if (sdkInt >= Build.VERSION_CODES.O && focusRequest != null) {
            AudioFocusRequest oldRequest = focusRequest;
            focusRequest = null;
            frameworkListener = null;
            int result = audioManager.abandonAudioFocusRequest(oldRequest);
            return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ? REQUEST_GRANTED : REQUEST_FAILED;
        } else if (frameworkListener != null) {
            AudioManager.OnAudioFocusChangeListener oldListener = frameworkListener;
            focusRequest = null;
            frameworkListener = null;
            int result = audioManager.abandonAudioFocus(oldListener);
            return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ? REQUEST_GRANTED : REQUEST_FAILED;
        }
        return REQUEST_GRANTED;
    }
}
