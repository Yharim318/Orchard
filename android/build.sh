#!/usr/bin/env bash
# Builds the Orchard Android app into build/orchard.apk (the repository's build/ folder, next to orchard.jar).
#   android/build.sh             release build (default): not debuggable
#   android/build.sh --debug     debug build: Apple's page can be inspected from chrome://inspect, and anything with
#                                ADB access can read the app's data (its keys, your Apple Music sign-in). Install a
#                                debug build only while debugging, and put a release build back afterwards.
# Anything after that goes to Gradle (the release workflow adds -PorchardRelease=true: a build that updates itself).
# Needs a JDK 17+ and the Android SDK (ANDROID_HOME, default ~/android-sdk). See docs/8-android.md.
set -euo pipefail
cd "$(dirname "$0")"

variant=release
if [[ "${1:-}" == "--debug" ]]; then variant=debug; shift; fi
if [[ "${1:-}" == "--release" ]]; then variant=release; shift; fi # (the old way to ask for it; still accepted)

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/android-sdk}}"
if [[ ! -d "$SDK/platforms" ]]; then
  echo "Android SDK not found at $SDK. Install it (docs/8-android.md) or set ANDROID_HOME." >&2
  exit 1
fi
printf 'sdk.dir=%s\n' "$SDK" > local.properties

# A plain JDK 17+: GraalVM (used for the desktop build) can't build Android apps (its jlink adds a module
# Android's build can't find). ANDROID_JAVA_HOME wins, then a JDK 17 in ~/.local/opt, then JAVA_HOME.
if [[ -z "${ANDROID_JAVA_HOME:-}" ]]; then
  for d in "$HOME"/.local/opt/jdk-17*; do [[ -x "$d/bin/java" ]] && ANDROID_JAVA_HOME="$d"; done
fi
if [[ -n "${ANDROID_JAVA_HOME:-}" ]]; then
  export JAVA_HOME="$ANDROID_JAVA_HOME"
  export PATH="$JAVA_HOME/bin:$PATH"
fi
if java -version 2>&1 | grep -qi graalvm; then
  echo "Warning: building with GraalVM, which fails at 'JdkImageTransform'. Set ANDROID_JAVA_HOME to a plain JDK 17+." >&2
fi

# The signing key. Android only installs an update over the existing app (keeping its data, including the
# Apple Music sign-in) if it is signed with the same key, so it is made once and then always reused. It lives
# outside the repository: anyone holding it could make an "update" that reads the app's data.
SIGNING="${ORCHARD_ANDROID_SIGNING:-$HOME/.android/orchard-signing.properties}"
if [[ ! -f "$SIGNING" ]]; then
  mkdir -p "$(dirname "$SIGNING")"
  store="$(dirname "$SIGNING")/orchard-signing.jks"
  if [[ -e "$store" ]]; then
    echo "$store exists but $SIGNING doesn't; not overwriting the key. Restore $SIGNING from your backup." >&2
    exit 1
  fi
  pass="$(head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n')"
  umask 077 # the key and its passwords: readable by you only
  keytool -genkeypair -keystore "$store" -storetype PKCS12 -alias orchard -keyalg RSA -keysize 3072 \
    -validity 36500 -dname "CN=Orchard" -storepass "$pass" -keypass "$pass" >/dev/null
  printf 'storeFile=%s\nstorePassword=%s\nkeyAlias=orchard\nkeyPassword=%s\n' "$store" "$pass" "$pass" > "$SIGNING"
  echo "Created the app's signing key: $store (settings in $SIGNING)."
  echo "Back both files up: without them, a new build can't update the installed app (you'd have to sign in again)."
fi

task="assemble${variant^}"
./gradlew --console=plain "$task" "$@"
mkdir -p ../build
cp "app/build/outputs/apk/$variant/app-$variant.apk" ../build/orchard.apk
echo "Built build/orchard.apk ($variant)"
if [[ "$variant" == debug ]]; then
  echo "Note: a debug build lets anything with ADB access read Orchard's data. Reinstall a release build when done." >&2
fi
