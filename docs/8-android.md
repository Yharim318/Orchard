# 8. The Android app

The Android app (`android/`) is Orchard on a phone, as a full member of your Orchard setup:

- it **plays music on the phone itself** (Apple's web player runs inside the app);
- it **controls your Orchard computers** like the phone remote does, and hands playback between phone and computer
  (Spotify-Connect style, both ways);
- your computers (and paired browsers) can **control the phone** as a speaker;
- it **links with your computers by itself**: no QR code, because it proves it's signed in to the same Apple Music
  account, exactly as two computers do;
- it **updates itself** from GitHub releases.

It needs only an Apple Music subscription, like the desktop app.

> **Status:** builds. The phone↔computer networking was tested against the real desktop code (discovery,
> account linking in both directions, keys accepted both ways), the UI in the app's mode against a stand-in for
> its Java side (including switching to a computer), and the sound handling against a fake MusicKit.
> Whether Apple's player plays full songs in Android's WebView can only be confirmed on a phone; see
> [First run on a phone](#first-run-on-a-phone).

## Why it can work

Only Apple's own web player (MusicKit) can decrypt Apple Music, and it needs a browser with the **Widevine** DRM
module. Android's System WebView ships Widevine (it's the same Chromium as Chrome), so an app can run
music.apple.com in a WebView and get the same player the desktop app drives in Chrome or Edge.

## How it's built

```
┌──────────────────────────────── the phone (one app) ───────────────────────────────┐
│  MainActivity                                                                       │
│   ┌─ UI WebView ───────────────────────────────────────────────────────┐            │
│   │ https://appassets.androidplatform.net/assets/web/index.html?host=1 │            │
│   │ the shared web/ files  +  assets/android/ui-bridge.js              │            │
│   └── fetch('/api/…'), fetch('/__host/…') ──► orchardHost (message channel) ┐       │
│                                                                          ▼       │
│   Java: UiPage ─ WebServer ─ Hub ─ HostLink ─ Core ─ Engine ─ PlaybackService     │
│                   │                  │         │                                    │
│          LanServer (:8787) ◄────── Orchard computers, browsers (keys required)       │
│          Discovery (UDP 8788) · AccountLink (same Apple account) · Access (keys)      │
│                                                                                     │
│   ┌─ Engine WebView (hidden, off-screen) ──────────────────────────────┐            │
│   │ https://music.apple.com/  + engine-bridge.js + engine/engine.js    │            │
│   │ MusicKit → Widevine → 🔊                                            │            │
│   └────────────────────────────────────────────────────────────────────┘            │
└─────────────────────────────────────────────────────────────────────────────────────┘
```

It mirrors the desktop app piece for piece:

| Desktop | Android | Difference |
|---------|---------|------------|
| App window at `music.apple.com/orchard` + hidden iframe | Two WebViews: the UI, and Apple's page (moved off-screen while hidden) | Apple's page is a normal top-level page, like the desktop's *window mode*: first-party cookies, nothing to unblock. |
| DevTools: `Runtime.evaluate`, a binding, `addScriptToEvaluateOnNewDocument` | `evaluateJavascript`, `WebViewCompat.addWebMessageListener`, `addDocumentStartJavaScript` | `evaluateJavascript` doesn't wait for promises: each call has an id and the result comes back as a `{type: 'reply', id}` message (`engine-bridge.js`, `__orchardCall`). |
| App window: requests intercepted under `/orchard`, events pushed with `__orchardPush` (`HostLink`) | Same model: the UI runs in **host mode** (`HOST_PROXY` in store.js), requests go over the message channel, events are pushed (`P` messages) | The UI page can't reach plain-HTTP addresses from its https origin either, so requests for a computer go through Java (`X-Orchard-Peer`, `HostLink.forward`) and that computer's events are relayed. |
| HTTP server on 8787 (`com.sun.net.httpserver`) | `LanServer`: a small HTTP/1.1 server, same routes (`WebServer.lan`) | **Nothing is trusted for coming from the phone itself**: other apps on the phone can connect to it too. Every request needs a key, as from any other device. The app's own page uses the private channel instead. |
| `Discovery` (multicast + Tailscale CLI) | `Discovery`: same packets and port, plus fallbacks | Multicast often doesn't get between a phone and a computer, even at home (mesh routers commonly drop it between Wi-Fi and wired devices). So the phone also: sends its heartbeat by unicast to every Orchard heard from and to where Orchards were found before (`known-speakers.txt`); asks a known Orchard for `/api/info` when its heartbeat stops arriving; and, while it knows none, checks its own network (up to a /22) for port 8787 every 3 minutes. Over Tailscale the computer finds the phone (it sends to every tailnet device; the phone can't list the tailnet). Wi-Fi drops multicast unless an app holds a `MulticastLock` (Core does). |
| `AccountLink`, `Access` | `AccountLink` (port, same protocol), `Access` (**the same file**) | X25519 needs Android 13+; older phones work on their own but don't link. |
| `/api/img` artwork cache (1 GB) | `ArtCache` (300 MB, app cache folder) | |
| `Updater` (orchard.exe) | `Updater` (orchard.apk) | Installing an app always asks you on Android; see [Updates](#updates). |
| Runs until you close it | `PlaybackService`: foreground media service | Notification/lock-screen controls, headset buttons, audio focus, pausing when headphones are unplugged, wake lock while playing. |

### Shared code

`android/app/build.gradle` copies these from `src/main` at build time, so the two apps can't drift apart:

- `src/main/resources/web/**`: the whole UI.
- `src/main/resources/engine/engine.js`: the bridge in Apple's page.
- `src/main/java/orchard/Json.java`, `ArtworkStore.java` and **`Access.java`**. Access must be the very same file:
  the phone and the computers check each other's keys with it. It therefore sticks to Java APIs Android has
  (e.g. `Files.readAllBytes`, not `Files.readString`). `ArtworkStore` and `Access` throw `WebServer.HttpError`,
  which is why the Android API class is also called `WebServer`.

The Android classes are in package `orchard` too (so they can use those package-private classes); the generated
`R`/`BuildConfig` are in `orchard.app`, the app's id.

### Files

| File (`android/app/src/main/…`) | What it does |
|---|---|
| `java/orchard/Core.java` | Like `Orchard.java`: identity, the parts below, linked computers, change announcements, sign-out handling. Starts the network side (on a worker thread). |
| `java/orchard/Engine.java` | Owns Apple's page: creates it (desktop user agent, Widevine permission, sign-in popups), injects the bridge, `invoke()` with replies, state, reloads when it doesn't start or crashes. |
| `java/orchard/UiPage.java` | Owns the UI WebView: assets, the message channel (`req` with headers, `/__host/…`, pushes), pictures, the file picker, the back button. |
| `java/orchard/WebServer.java` | All API routes, for the app's page (`local`) and the network (`lan`, with the desktop's key, host and origin rules). |
| `java/orchard/LanServer.java` | The network HTTP server. |
| `java/orchard/HostLink.java` | The page's link to the speaker it controls: this phone, or a relayed computer. |
| `java/orchard/Hub.java` | Live events: the app's page and event streams from the network. |
| `java/orchard/Discovery.java`, `Net.java`, `AccountLink.java` | Finding Orchards, the phone's addresses, the same-account proof. |
| `java/orchard/Updater.java` | Updates from GitHub releases. |
| `java/orchard/AudioRoute.java` | Where the phone's sound goes (speaker, Bluetooth, wired…), added to every state as `route` for the devices menu's "Sound on <phone>"; `showPicker()` opens Android's output switcher (`MediaRouter2.showSystemOutputSwitcher`, Android 14+). Android 13+ asks `getAudioDevicesForAttributes(media)`; older versions guess from the connected outputs. |
| `java/orchard/SystemVolume.java` | Orchard's volume on a phone is the phone's media volume: `Engine` keeps Apple's player at 100% (`pinPageVolume`, also undoing a volume Apple's page remembered), a `volume` command sets the phone's media volume, and every state reports it, so the volume keys move the slider here and on paired computers. A slider value is reported back as set while the phone stays on the step it was rounded to (no jump under the finger). Fixed-volume devices keep Apple's volume. |
| `java/orchard/ArtCache.java`, `PlaybackService.java`, `MainActivity.java` | Artwork cache, background playback, the screen. |
| `assets/android/engine-bridge.js` | Runs before `engine.js` in Apple's page: the message channel, no-HLS, idle rendering, and the sound handling below. |
| `assets/android/ui-bridge.js` | Runs before the UI: hands `/api` and `/__host` requests to Java, delivers pushed events, `__orchardBack`. |

### Sound on a phone (`engine-bridge.js`)

A phone's audio path keeps a little more decoded sound in flight than a computer's, and Bluetooth headphones
behave differently. These deal with that, all in Apple's page on Android only:

- **A volume gate.** The bridge sits between MusicKit and its media elements' volume: each element plays at
  MusicKit's volume × a gate. MusicKit reading the volume back still sees its own value.
- **Manual song switches** (skip, previous, picking a song, seeking). After a skip MusicKit plays the old song on
  for ~0.4 s, then pauses and empties its media element and starts the next song on it. The bridge fades out over
  120 ms at once and fades in over 150 ms once the element has really moved (a new element, a seek, or the position
  going back to the start) and played 50 ms on. Never later than 4 s; back after 1.5 s if nothing changed (next on
  the last song), at once if the command fails; skipping while paused isn't muted.
- **The gate never reaches 0** (it stops at 0.0001, −80 dB). Chromium treats a media element at volume 0 as muted and
  swaps its audio output for a dummy one: the ~0.4 s already queued for the speaker is dropped (the element's clock
  jumps ahead; an earlier version took that jump for the new song) and the output is reopened when the volume comes
  back.
- **After a queue edit** (move, remove, play next, add): engine.js still drops MusicKit's stale preload
  (`refreshNextPreload`, the desktop fix). On top of that, the next change of song is muted from ~1 s before its
  end until the song that's really next is playing; if MusicKit briefly starts the old one, it isn't heard.
  The log says when that happens (`edited queue: MusicKit moved to … instead of the new next song`). Gives
  the sound back after 8 s whatever happens.
- **The audio output stays open while playing, and only while playing.** Every song change closes and reopens the
  media element's stream, so an inaudible Web Audio stream (a −80 dB constant, `startKeepAlive`) keeps the phone's
  output open from the first song on. After **3 s** of real pause it's suspended along with any other Web Audio and
  stray media (logged: `audio released while paused: …`), and `PlaybackService` gives up audio focus (also only after
  3 s, not in the pause inside a song change): multipoint Bluetooth headphones (connected to the phone and a
  computer) follow the device with an open audio stream, even a silent one. Contexts resume when music plays again.

- **Pause and resume are faded too** (`pausing`/`resuming`): out over 100 ms before MusicKit pauses, so what's
  still in the phone's buffer is silent (with the screen off phones play from a deeper buffer: a hard pause went
  on for a moment and that moment came back on resume, with a crackle); on resume the Web Audio held while paused
  is resumed *before* MusicKit plays (`wakeAudio`), then the sound fades in over 200 ms.
- **Screen off = hidden page.** Chromium runs a hidden, silent page's timers at most once a second, so while
  `document.hidden` the fades' short waits run on message-channel tasks instead (`soon`).
- **Awake after a pause.** `PlaybackService` keeps its partial wake lock and a Wi-Fi lock (`WIFI_MODE_FULL_HIGH_PERF`,
  no Wi-Fi power saving) while playing and for 10 minutes after a pause (`AWAKE_AFTER_PAUSE_MS`), so a remote's
  play doesn't first have to wake a sleeping phone and its Wi-Fi.

### Smoothness

- The screen asks for the display's fastest refresh rate (`MainActivity.preferFastestRefreshRate`): some phones
  (OnePlus among them) run apps they don't know at 60 Hz on a 120 Hz screen.
- Apple's page is moved off-screen while hidden: only one full-screen WebView is drawn per frame. It stays
  `VISIBLE` for Chromium, so its timers aren't throttled.
- The UI WebView pre-renders tiles around the visible area (`setOffscreenPreRaster`) and its renderer has
  foreground priority.
- (Shared UI) progress bars restyle only when they'd visibly move, not on every frame.

### Decisions worth knowing before changing things

- **Desktop user agent for Apple's page** (`Engine.desktopUserAgent`). MusicKit detects the platform from the user
  agent only; with the desktop one it uses exactly the player the desktop app is built around (`AudioPlayer`,
  seamless transitions). DRM doesn't depend on the user agent.
- **"No HLS"** in Apple's page keeps MusicKit on its Chrome path (Media Source Extensions + Widevine).
- **Back button**: closes a dialog/menu/the full player first, then goes back a page, then moves Orchard to the
  background. It never finishes the activity.

## Building

Needs, on Linux/WSL (all installed under your home folder, nothing system-wide):

| What | Where `android/build.sh` looks |
|------|------|
| Android SDK with `platforms;android-35`, `build-tools;35.0.0`, `platform-tools` | `$ANDROID_HOME`, else `~/android-sdk` |
| A **plain** JDK 17+ (not GraalVM: its `jlink` adds `jdk.internal.vm.ci` and the build fails at `JdkImageTransform`) | `$ANDROID_JAVA_HOME`, else `~/.local/opt/jdk-17*`, else `$JAVA_HOME` |

Gradle itself comes from the wrapper (`android/gradlew`). Setting up from nothing:

```bash
# SDK command-line tools → ~/android-sdk
mkdir -p ~/android-sdk/cmdline-tools && cd ~/android-sdk
curl -LO https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
unzip commandlinetools-linux-*.zip -d cmdline-tools && mv cmdline-tools/cmdline-tools cmdline-tools/latest
yes | cmdline-tools/latest/bin/sdkmanager --licenses
cmdline-tools/latest/bin/sdkmanager "platforms;android-35" "build-tools;35.0.0" "platform-tools"
# JDK 17 → ~/.local/opt/jdk-17…
mkdir -p ~/.local/opt && cd ~/.local/opt
curl -L "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse" | tar xz
```

Then:

```bash
android/build.sh             # → build/orchard.apk (release: not debuggable)
android/build.sh --debug     # debug: both pages can be inspected (see below); anything with ADB access can then
                             # read the app's data (its keys, the Apple Music sign-in), so put a release build back after
```

The version is the desktop's `Orchard.VERSION` (versionCode `major*10000 + minor*100 + patch`).

### The signing key (keeps your sign-in across updates)

Android installs an update over the existing app, keeping its data and so the Apple Music sign-in, **only if
both are signed with the same key**. The first `build.sh` run creates one:
`~/.android/orchard-signing.jks` plus `~/.android/orchard-signing.properties` (its passwords). Back both up.
If they're lost, no new build or release can update the installed app: you'd have to uninstall it and sign in
again. They're kept out of the repository: anyone with the key could build an "update" that reads the app's data.

## Updates

Settings > Updates works as on the desktop (on a phone, Settings is the last tab in the bottom bar; it shows a dot
when an update is waiting). Builds from the release workflow check GitHub as soon as the app starts and then every
6 hours, and download a new `orchard.apk` by themselves; your own builds only when you press **Check now**. A download is
checked (size and SHA-256 from GitHub; this app, newer, same signing key) and then waits for you: tap the update
button and confirm in Android's installer (the first time, Android also asks you to allow Orchard to install
apps). The sign-in is kept.

### Releases with the APK

The release workflow (`.github/workflows/release.yml`) adds `orchard.apk` to each release once the signing key
is in the repository's secrets. **It must be your existing key**: an APK signed with any other key can't update
the app on your phone. From WSL, with the GitHub CLI signed in:

```bash
base64 -w0 ~/.android/orchard-signing.jks | gh secret set ORCHARD_ANDROID_KEYSTORE --repo Yharim318/Orchard
sed -n 's/^storePassword=//p' ~/.android/orchard-signing.properties | gh secret set ORCHARD_ANDROID_KEYSTORE_PASSWORD --repo Yharim318/Orchard
```

Without them, releases simply have no APK (the job says so and stops).

## Installing

Copy `build/orchard.apk` to the phone (USB, cloud drive, email to yourself…), open it, and allow installing apps
from that source when asked. With USB debugging on and Android platform-tools on the computer,
`adb install -r build/orchard.apk` does the same (`-r` keeps the app's data).

## First run on a phone

1. Open Orchard. The UI appears; Apple's page loads in the background ("Starting Apple Music…").
2. **Sign in**: Apple's page comes forward with an "Apple Music · Sign in here" bar. Use Apple's **Sign In**
   button there. Orchard hides the page again once you're signed in, and the sign-in survives app updates.
3. Play something, then lock the phone: music should continue, with controls on the lock screen.
4. With an Orchard computer running on the same Wi-Fi (or Tailscale) and signed in to the same account, the
   two link by themselves within about a minute: the computer shows up under **Devices** on the phone, and the
   phone on the computer. Pick one to move playback there.

If something doesn't work, these show what's happening:

- **Logs**: `adb logcat -s Orchard` (state changes, linking, the sound handling, errors).
- **Inspect the pages** (debug builds, `android/build.sh --debug`): on the computer open `chrome://inspect` (or `edge://inspect`); both the
  UI page and Apple's page are listed.

| Symptom | Where to look |
|---|---|
| Stays on "Starting Apple Music…" | Apple's page didn't load MusicKit. Inspect it: unsupported-browser page? Then the user agent (`Engine.desktopUserAgent`). |
| Signed in, but only 30-second previews, or songs fail at start | DRM: `Engine.onPermissionRequest` must grant protected media; then try allowing HLS (`engine-bridge.js`). |
| Computer and phone don't see each other | Is Orchard open on the phone (`http://<phone>:8787/api/info` answers)? On the same network the phone finds the computer within ~15 s even if the router drops multicast; the computer must let in UDP 8788 and TCP 8787 (Windows Firewall: allow orchard.exe on the network's profile, Private and/or Public). Campus, work and guest networks block devices from reaching each other: use Tailscale on both. Logcat shows `Found speaker: …`; they then link within about a minute (both signed in to Apple Music). |
| They see each other but don't link | Logcat/computer log: `Not linked with …` says why. Both must be signed in; the phone needs Android 13+. |
| The old song blips after a queue edit | Logcat: `dropping preloaded …` (engine.js), `edited queue: …` (the bridge). |
| Headphones still prefer the phone while paused | Logcat: `audio released while paused` shows what was released; if nothing was, something other than Orchard's page holds the audio. |

## Not in the Android app (yet)

- A **log window** (Ctrl+Shift+T on the desktop): use `adb logcat -s Orchard`.
- Discovering computers over Tailscale from the phone's side (the computers find the phone; see the table).
