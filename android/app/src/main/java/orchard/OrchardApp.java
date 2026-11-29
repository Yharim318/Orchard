package orchard;

import android.app.Application;

/** Creates the shared {@link Core} for whichever part of the app starts first (the screen or the player service). */
public final class OrchardApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Core.init(this);
    }
}
