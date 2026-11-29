package orchard;

import orchard.app.R;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.media.app.NotificationCompat.MediaStyle;
import androidx.media.session.MediaButtonReceiver;
import java.util.Map;
import java.util.Objects;

/**
 * Keeps Orchard playing in the background, like any music app: a foreground service with a media notification,
 * lock-screen and Bluetooth/headset controls (a MediaSession), audio focus (pausing for calls and other apps),
 * pausing when headphones are unplugged, and a wake lock while music plays. Its state comes from the engine
 * ({@link #onState}); its buttons send ordinary player commands to the engine.
 *
 * <p>It starts when music starts, and stops after {@link #IDLE_STOP_MS} without playback.
 */
public final class PlaybackService extends Service {

    private static final String CHANNEL = "playback";
    private static final int NOTIFICATION_ID = 1;
    private static final long IDLE_STOP_MS = 15 * 60_000L;
    private static final int ART_SIZE = 512;
    private static final long ACTIONS = PlaybackStateCompat.ACTION_PLAY | PlaybackStateCompat.ACTION_PAUSE
            | PlaybackStateCompat.ACTION_PLAY_PAUSE | PlaybackStateCompat.ACTION_SKIP_TO_NEXT
            | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS | PlaybackStateCompat.ACTION_SEEK_TO
            | PlaybackStateCompat.ACTION_STOP;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Map<String, Object> latest;
    private static volatile PlaybackService running;
    private static volatile boolean starting;

    /** Every engine state update (any thread). Starts the service when music starts. */
    static void onState(Context context, Map<String, Object> state) {
        latest = state;
        MAIN.post(() -> {
            PlaybackService s = running;
            if (s != null) {
                s.update(state);
            } else if (Boolean.TRUE.equals(state.get("isPlaying")) && !starting) {
                starting = true;
                try {
                    ContextCompat.startForegroundService(context, new Intent(context, PlaybackService.class));
                } catch (RuntimeException e) { // Android 12+ refuses when the app is in the background
                    starting = false;
                    Log.warn("Could not start the playback service: " + e);
                }
            }
        });
    }

    private MediaSessionCompat session;
    private NotificationManager notifications;
    private AudioManager audio;
    private AudioFocusRequest focusRequest;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private boolean foreground;
    private boolean noisyRegistered;

    // what's shown now, to avoid redrawing the notification on every position update
    private String shownKey;
    private String artUrl;
    private Bitmap art;

    // audio focus
    private boolean focusHeld;
    private boolean focusDisabled;
    private long focusGainedAt;
    private boolean resumeOnFocus;
    private boolean playing;

    private final Runnable idleStop = this::stopNow;
    /** Gives audio focus back once playback has really been paused a while (not for the pause inside a song change). */
    private final Runnable releaseFocus = () -> {
        if (!playing && !resumeOnFocus) abandonFocus();
    };
    private static final long RELEASE_FOCUS_MS = 3000;
    /**
     * The CPU and Wi-Fi stay awake this long after a pause, so a play from a paired computer (or the headphones)
     * is heard at once even with the screen off. Without it the phone went to sleep and Wi-Fi into power saving
     * the moment the music paused, and a resume first had to wake both (a noticeable lag).
     */
    private static final long AWAKE_AFTER_PAUSE_MS = 10 * 60_000L;
    private boolean locksReleaseScheduled;
    private final Runnable releaseLocks = () -> {
        locksReleaseScheduled = false;
        if (playing) return;
        if (wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    };

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                Log.info("Headphones disconnected: pausing.");
                command("pause");
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        running = this;
        starting = false;
        notifications = getSystemService(NotificationManager.class);
        audio = getSystemService(AudioManager.class);
        PowerManager pm = getSystemService(PowerManager.class);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Orchard:playback");
        wakeLock.setReferenceCounted(false);
        WifiManager wifi = getApplicationContext().getSystemService(WifiManager.class);
        if (wifi != null) {
            // Keeps Wi-Fi out of power saving (which delays every incoming packet with the screen off), like other
            // music apps that stream: Apple's audio and the remote's commands both arrive over it.
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Orchard:playback");
            wifiLock.setReferenceCounted(false);
        }

        NotificationChannel ch = new NotificationChannel(CHANNEL, getString(R.string.channel_playback), NotificationManager.IMPORTANCE_LOW);
        ch.setDescription(getString(R.string.channel_playback_desc));
        ch.setShowBadge(false);
        notifications.createNotificationChannel(ch);

        session = new MediaSessionCompat(this, "Orchard");
        session.setCallback(new MediaSessionCompat.Callback() {
            @Override
            public void onPlay() {
                command("play");
            }

            @Override
            public void onPause() {
                command("pause");
            }

            @Override
            public void onSkipToNext() {
                command("next");
            }

            @Override
            public void onSkipToPrevious() {
                command("prev");
            }

            @Override
            public void onStop() {
                command("pause");
            }

            @Override
            public void onSeekTo(long pos) {
                runCommand(Json.obj("type", "seek", "position", pos / 1000.0));
            }
        });
        session.setSessionActivity(openAppIntent());
        session.setActive(true);

        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setWillPauseWhenDucked(false) // the system lowers the volume for navigation prompts by itself
                .setOnAudioFocusChangeListener(this::onFocusChange, MAIN)
                .build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        MediaButtonReceiver.handleIntent(session, intent);
        // Started with startForegroundService: must go to the foreground right away, whatever the state.
        Map<String, Object> s = latest;
        goForeground(buildNotification(s == null ? Json.obj() : s));
        if (s != null) update(s);
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Orchard was swiped away from the recent apps: keep playing if music is on, like other music apps.
        if (!playing) stopNow();
    }

    @Override
    public void onDestroy() {
        running = null;
        MAIN.removeCallbacks(idleStop);
        MAIN.removeCallbacks(releaseFocus);
        setPlayingResources(false);
        MAIN.removeCallbacks(releaseLocks);
        playing = false;
        releaseLocks.run();
        abandonFocus();
        session.setActive(false);
        session.release();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ state from the engine (main thread)

    private void update(Map<String, Object> s) {
        boolean nowPlaying = Boolean.TRUE.equals(s.get("isPlaying"));
        Map<String, Object> item = Json.map(s.get("item"));
        if (nowPlaying && !playing) onStartedPlaying();
        // Paused by you (not by a call): let go of audio focus, so the phone doesn't keep a claim on the sound
        // (and on multipoint Bluetooth headphones) while nothing plays. Only after 3 s: every song change has a
        // moment of "paused" in it, and dropping focus there makes Android reshuffle the audio mid-switch.
        if (nowPlaying) MAIN.removeCallbacks(releaseFocus);
        else if (playing && !resumeOnFocus) {
            MAIN.removeCallbacks(releaseFocus);
            MAIN.postDelayed(releaseFocus, RELEASE_FOCUS_MS);
        }
        playing = nowPlaying;
        setPlayingResources(nowPlaying);

        // Paused or stopped: the notification stays a while, then the service ends.
        MAIN.removeCallbacks(idleStop);
        if (!nowPlaying) MAIN.postDelayed(idleStop, item == null ? 60_000 : IDLE_STOP_MS);

        session.setPlaybackState(new PlaybackStateCompat.Builder()
                .setActions(ACTIONS)
                .setState(playbackState(s), (long) (num(s.get("position")) * 1000), nowPlaying ? 1f : 0f,
                        SystemClock.elapsedRealtime())
                .build());

        String title = item == null ? "" : String.valueOf(item.getOrDefault("title", ""));
        String artist = item == null ? "" : String.valueOf(item.getOrDefault("artist", ""));
        String album = item == null ? "" : String.valueOf(item.getOrDefault("album", ""));
        long durationMs = (long) (num(s.get("duration")) * 1000);
        String wantArt = artworkUrl(item == null ? null : Json.str(item, "artwork"));
        if (!Objects.equals(wantArt, artUrl)) {
            artUrl = wantArt;
            art = null;
            if (wantArt != null) loadArt(wantArt);
        }
        String key = title + "\n" + artist + "\n" + album + "\n" + durationMs + "\n" + nowPlaying + "\n" + (art != null);
        if (key.equals(shownKey)) return;
        shownKey = key;
        MediaMetadataCompat.Builder md = new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, album)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs);
        if (art != null) md.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art);
        session.setMetadata(md.build());
        Notification n = buildNotification(s);
        if (foreground) notifications.notify(NOTIFICATION_ID, n);
        else goForeground(n);
    }

    private static int playbackState(Map<String, Object> s) {
        if (!Boolean.TRUE.equals(s.get("ready"))) return PlaybackStateCompat.STATE_CONNECTING;
        if (Boolean.TRUE.equals(s.get("isPlaying"))) return PlaybackStateCompat.STATE_PLAYING;
        // MusicKit.PlaybackStates: 0 none, 1 loading, 2 playing, 3 paused, 4 stopped, 5 ended, 6 seeking,
        // 7 waiting, 8 stalled, 9 completed (the queue ran out). "ended" is the moment between two songs.
        int ps = (int) num(s.get("playbackState"));
        if (ps == 1 || ps == 5 || ps == 6 || ps == 7 || ps == 8) return PlaybackStateCompat.STATE_BUFFERING;
        if (s.get("item") == null || ps == 0 || ps == 4 || ps == 9) return PlaybackStateCompat.STATE_STOPPED;
        return PlaybackStateCompat.STATE_PAUSED;
    }

    private Notification buildNotification(Map<String, Object> s) {
        Map<String, Object> item = Json.map(s.get("item"));
        boolean isPlaying = Boolean.TRUE.equals(s.get("isPlaying"));
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(item == null ? getString(R.string.app_name) : Json.str(item, "title"))
                .setContentText(item == null ? "" : Json.str(item, "artist"))
                .setLargeIcon(art)
                .setContentIntent(openAppIntent())
                .setDeleteIntent(MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_STOP))
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setOngoing(isPlaying)
                .addAction(R.drawable.ic_skip_previous, getString(R.string.previous),
                        MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS))
                .addAction(isPlaying ? R.drawable.ic_pause : R.drawable.ic_play, getString(isPlaying ? R.string.pause : R.string.play),
                        MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PLAY_PAUSE))
                .addAction(R.drawable.ic_skip_next, getString(R.string.next),
                        MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_SKIP_TO_NEXT))
                .setStyle(new MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    private void goForeground(Notification n) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
            foreground = true;
        } catch (RuntimeException e) { // Android 12+: not allowed from the background
            Log.warn("Could not show the playback notification: " + e);
            notifications.notify(NOTIFICATION_ID, n);
        }
    }

    private void stopNow() {
        if (playing) return;
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            foreground = false;
        }
        notifications.cancel(NOTIFICATION_ID);
        stopSelf();
    }

    private PendingIntent openAppIntent() {
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    // ------------------------------------------------------------------ artwork

    /** Apple's artwork address template ({w}x{h}{c}.{f}) at notification size. */
    static String artworkUrl(String template) {
        if (template == null || template.isEmpty()) return null;
        return template.replace("{w}", String.valueOf(ART_SIZE)).replace("{h}", String.valueOf(ART_SIZE))
                .replace("{c}", "bb").replace("{f}", "jpg");
    }

    private void loadArt(String url) {
        Core.get().worker().execute(() -> {
            Bitmap bmp = null;
            try {
                ArtCache.Hit hit = Core.get().artCache().get(url);
                bmp = BitmapFactory.decodeByteArray(hit.bytes(), 0, hit.bytes().length);
            } catch (RuntimeException e) {
                Log.debug("No notification artwork: " + e.getMessage());
            }
            Bitmap result = bmp;
            MAIN.post(() -> {
                if (!url.equals(artUrl) || result == null || running != this) return;
                art = result;
                shownKey = null; // redraw with the picture
                Map<String, Object> s = latest;
                if (s != null) update(s);
            });
        });
    }

    // ------------------------------------------------------------------ audio focus, wake lock, unplugging

    private void onStartedPlaying() {
        resumeOnFocus = false;
        if (focusDisabled || focusHeld) return;
        if (audio.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focusHeld = true;
            focusGainedAt = SystemClock.elapsedRealtime();
        }
    }

    private void onFocusChange(int change) {
        switch (change) {
            case AudioManager.AUDIOFOCUS_GAIN -> {
                focusHeld = true;
                if (resumeOnFocus) {
                    resumeOnFocus = false;
                    command("play");
                }
            }
            case AudioManager.AUDIOFOCUS_LOSS -> {
                focusHeld = false;
                // Lost the moment playback started: something inside the app (the WebView's own media session)
                // is managing focus too. Fighting it would pause every song as it starts, so step back.
                if (SystemClock.elapsedRealtime() - focusGainedAt < 3000) {
                    Log.warn("Audio focus was taken right after playback started; Orchard stops managing audio focus.");
                    focusDisabled = true;
                    return;
                }
                resumeOnFocus = false;
                if (playing) command("pause"); // another app started playing
            }
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { // a call, a voice assistant…
                if (playing) {
                    resumeOnFocus = true;
                    command("pause");
                }
            }
            default -> { } // ducking: Android lowers the volume itself
        }
    }

    private void abandonFocus() {
        if (focusHeld) audio.abandonAudioFocusRequest(focusRequest);
        focusHeld = false;
    }

    private void setPlayingResources(boolean on) {
        if (on) {
            MAIN.removeCallbacks(releaseLocks);
            locksReleaseScheduled = false;
            if (!wakeLock.isHeld()) wakeLock.acquire(); // released a while after playback stops
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
            if (!noisyRegistered) {
                ContextCompat.registerReceiver(this, noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                        ContextCompat.RECEIVER_NOT_EXPORTED);
                noisyRegistered = true;
            }
        } else {
            if (!locksReleaseScheduled && (wakeLock.isHeld() || (wifiLock != null && wifiLock.isHeld()))) {
                locksReleaseScheduled = true;
                MAIN.postDelayed(releaseLocks, AWAKE_AFTER_PAUSE_MS);
            }
            if (noisyRegistered) {
                unregisterReceiver(noisy);
                noisyRegistered = false;
            }
        }
    }

    // ------------------------------------------------------------------ commands to the engine

    private static void command(String type) {
        runCommand(Json.obj("type", type));
    }

    private static void runCommand(Map<String, Object> cmd) {
        Core.get().worker().execute(() -> {
            try {
                Core.get().engine().command(cmd);
            } catch (RuntimeException e) {
                Log.warn("Player command " + cmd.get("type") + " failed: " + e.getMessage());
            }
        });
    }

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0;
    }
}
