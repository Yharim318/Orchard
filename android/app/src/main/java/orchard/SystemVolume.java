package orchard;

import android.content.Context;
import android.database.ContentObserver;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Handler;
import android.provider.Settings;
import java.util.function.DoubleConsumer;

/**
 * The phone's media volume as Orchard's volume. Without this the music played at Apple's player volume times the
 * phone's media volume: two volumes that didn't know about each other. Now Apple's player stays at 100% and
 * Orchard's volume (the slider here and on paired computers) is the phone's own media volume: moving the slider
 * moves the phone's volume, and the phone's volume keys move the slider.
 *
 * <p>The phone only has a few volume steps (15 on most phones). A value set from a slider is reported back as set
 * while the phone stays on the step it was rounded to, so a slider doesn't jump to the nearest step under the
 * finger; a change on the phone itself reports the step.
 */
final class SystemVolume {

    private final AudioManager audio;
    private final int max;
    private final DoubleConsumer onChange;

    // guarded by this
    private double requested = -1;
    private int requestedIndex = -1;
    private double last;

    private SystemVolume(AudioManager audio, Handler main, Context context, DoubleConsumer onChange) {
        this.audio = audio;
        this.max = Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        this.onChange = onChange;
        this.last = get();
        // Volume changes (keys, the system slider, Bluetooth headphones' own buttons) are written to system settings.
        context.getContentResolver().registerContentObserver(Settings.System.CONTENT_URI, true, new ContentObserver(main) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                check();
            }
        });
    }

    /** The phone's media volume, or null where it can't be set (a fixed-volume device): Apple's volume is used then. */
    static SystemVolume create(Context context, Handler main, DoubleConsumer onChange) {
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null || audio.isVolumeFixed()) return null;
        return new SystemVolume(audio, main, context, onChange);
    }

    /** Current volume, 0 to 1. */
    synchronized double get() {
        int index = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (index == requestedIndex && requested >= 0) return requested;
        requested = -1;
        requestedIndex = -1;
        return index / (double) max;
    }

    /** Sets the phone's media volume (0 to 1), without showing the phone's volume panel. */
    void set(double value) {
        double v = Math.max(0, Math.min(1, value));
        int index = (int) Math.round(v * max);
        if (v > 0 && index == 0) index = 1; // a little above 0 stays audible
        synchronized (this) {
            requested = v;
            requestedIndex = index;
            last = v;
        }
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0);
        } catch (SecurityException e) { // Do Not Disturb rules on some phones
            Log.warn("Could not set the phone's volume: " + e.getMessage());
        }
    }

    private void check() {
        double v = get();
        boolean changed;
        synchronized (this) {
            changed = Math.abs(v - last) > 1e-6;
            last = v;
        }
        if (changed) onChange.accept(v);
    }
}
