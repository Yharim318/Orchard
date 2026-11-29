package orchard;

import orchard.app.BuildConfig;

/** Same calls as the desktop Log, written to logcat (tag "Orchard"; see it with {@code adb logcat -s Orchard}). */
final class Log {
    private static final String TAG = "Orchard";
    static volatile boolean debug = BuildConfig.DEBUG;

    private Log() {}

    static void info(String msg) {
        android.util.Log.i(TAG, msg);
    }

    static void warn(String msg) {
        android.util.Log.w(TAG, msg);
    }

    static void debug(String msg) {
        if (debug) android.util.Log.d(TAG, msg);
    }
}
