package orchard;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaRouter2;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Where this phone's music comes out: its own speaker, Bluetooth headphones, a wired or USB headset… The devices
 * menu shows it as "Sound on &lt;phone&gt;" ({@code route} in the state). Android chooses the output itself, so the
 * menu can't pick from a list like the desktop does; {@link #showPicker} opens the system's own output switcher.
 */
final class AudioRoute {

    private final Context context;
    private final AudioManager audio;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Map<String, Object> current;

    /** {@code onChange} runs (on the main thread) when headphones connect or disconnect. */
    AudioRoute(Context context, Runnable onChange) {
        this.context = context;
        this.audio = context.getSystemService(AudioManager.class);
        current = compute();
        if (audio == null) return;
        audio.registerAudioDeviceCallback(new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                changed();
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                changed();
            }

            private void changed() {
                // Android finishes switching the route a moment after the device appears or goes.
                main.postDelayed(() -> {
                    Map<String, Object> now = compute();
                    if (!Objects.equals(now, current)) {
                        current = now;
                        onChange.run();
                    }
                }, 400);
            }
        }, main);
    }

    /**
     * The current output: {@code {name, detail, headphones}}. Computed fresh each time, since switching between two
     * connected outputs in the system picker doesn't add or remove a device (no callback for that).
     */
    Map<String, Object> get() {
        current = compute();
        return current;
    }

    /** Opens Android's output switcher (Android 14+), or the Bluetooth settings on older versions. */
    void showPicker() {
        main.post(() -> {
            try {
                if (Build.VERSION.SDK_INT >= 34 && MediaRouter2.getInstance(context).showSystemOutputSwitcher()) return;
            } catch (RuntimeException e) {
                Log.warn("System output switcher unavailable: " + e.getMessage());
            }
            try {
                context.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (ActivityNotFoundException e) {
                Log.warn("No Bluetooth settings screen: " + e.getMessage());
            }
        });
    }

    private Map<String, Object> compute() {
        AudioDeviceInfo d = null;
        if (audio != null) {
            try {
                d = active();
            } catch (RuntimeException e) {
                Log.debug("Audio route unavailable: " + e.getMessage());
            }
        }
        return describe(d);
    }

    /** The device media plays through right now (Android 13+ says so; before that, the likeliest one). */
    private AudioDeviceInfo active() {
        if (Build.VERSION.SDK_INT >= 33) {
            AudioAttributes media = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            List<AudioDeviceInfo> list = audio.getAudioDevicesForAttributes(media);
            if (list != null && !list.isEmpty()) return list.get(0);
        }
        AudioDeviceInfo best = null;
        int bestRank = -1;
        for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int r = rank(d.getType());
            if (r > bestRank) {
                best = d;
                bestRank = r;
            }
        }
        return best;
    }

    /** How Android usually prefers outputs when several are connected (the last one plugged in aside). */
    private static int rank(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
            case AudioDeviceInfo.TYPE_HEARING_AID:
                return 4;
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                return 3;
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_HDMI:
                return 2;
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
                return 1;
            default:
                return 0;
        }
    }

    private static Map<String, Object> describe(AudioDeviceInfo d) {
        if (d == null) return Json.obj("name", "Phone speaker", "detail", "This phone", "headphones", false);
        String product = d.getProductName() == null ? "" : d.getProductName().toString().trim();
        String kind;
        boolean headphones;
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
                kind = "Bluetooth";
                headphones = true;
                break;
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
                kind = "Bluetooth speaker";
                headphones = false;
                break;
            case AudioDeviceInfo.TYPE_HEARING_AID:
                kind = "Hearing aid";
                headphones = true;
                break;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                kind = "Wired headphones";
                headphones = true;
                break;
            case AudioDeviceInfo.TYPE_USB_HEADSET:
                kind = "USB headset";
                headphones = true;
                break;
            case AudioDeviceInfo.TYPE_USB_DEVICE:
                kind = "USB audio";
                headphones = false;
                break;
            case AudioDeviceInfo.TYPE_HDMI:
                kind = "HDMI";
                headphones = false;
                break;
            default:
                return Json.obj("name", "Phone speaker", "detail", "This phone", "headphones", false);
        }
        // The built-in devices report the phone's model as their product name; only external ones have their own.
        boolean named = !product.isEmpty() && !product.equalsIgnoreCase(Build.MODEL);
        return Json.obj("name", named ? product : kind, "detail", named ? kind : "Connected", "headphones", headphones);
    }
}
