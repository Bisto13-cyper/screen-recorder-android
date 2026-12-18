#!/usr/bin/env bash
# Check (and where easy, fix) the local toolchain for this repo:
#   JDK 17, Android SDK (platform 35, build-tools 35.0.0, NDK), Rust with
#   Android targets, and the Gradle 8.7 wrapper.
#
# The repo itself is text-only: gradlew + gradle/wrapper/gradle-wrapper.properties
# are committed, but the binary gradle-wrapper.jar is fetched/generated here.
# If ~/workspace/.toolchains/env.sh exists (the user-local toolchain install
# used on the dev VM) it is sourced automatically.
set -uo pipefail

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GRADLE_VERSION="8.7"
failures=0

if [ -f "$HOME/workspace/.toolchains/env.sh" ]; then
  # shellcheck disable=SC1091
  . "$HOME/workspace/.toolchains/env.sh"
fi
export GRADLE_OPTS="${GRADLE_OPTS:--Xmx768m -Dorg.gradle.daemon=false}"
export JAVA_OPTS="${JAVA_OPTS:--Xmx512m}"

note() { echo "==> $*"; }
warn() { echo "!!  $*" >&2; failures=$((failures + 1)); }

# --- JDK 17 ---------------------------------------------------------------
if command -v java >/dev/null 2>&1; then
  java_version="$(java -version 2>&1 | head -n1)"
  note "java: $java_version"
  case "$java_version" in
    *'"17.'*) : ;;
    *) warn "JDK 17 required (found: $java_version). Get Temurin 17: https://adoptium.net/temurin/releases/?version=17" ;;
  esac
else
  warn "java not found. Install Temurin JDK 17: https://adoptium.net/temurin/releases/?version=17 and set JAVA_HOME."
fi

# --- Android SDK ------------------------------------------------------------
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -n "$SDK" ] && [ -d "$SDK" ]; then
  note "Android SDK: $SDK"
  for pkg in "platform-tools" "platforms/android-35" "build-tools/35.0.0"; do
    [ -d "$SDK/$pkg" ] || warn "missing SDK package $pkg — install with: sdkmanager \"$pkg\""
  done
  NDK="${ANDROID_NDK_HOME:-${NDK_HOME:-}}"
  if [ -z "$NDK" ]; then
    NDK="$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -n1 || true)"
  fi
  if [ -n "$NDK" ] && [ -d "$NDK" ]; then
    note "Android NDK: $NDK"
  else
    warn "no NDK found — install with: sdkmanager \"ndk;26.3.11579264\""
  fi
  if [ ! -f "$REPO_DIR/local.properties" ]; then
    echo "sdk.dir=$SDK" > "$REPO_DIR/local.properties"
    note "wrote local.properties (sdk.dir=$SDK)"
  fi
else
  warn "ANDROID_HOME not set / SDK not found. Install Android command-line tools from https://developer.android.com/studio#command-line-tools-only then:"
  echo "    sdkmanager \"platform-tools\" \"platforms;android-35\" \"build-tools;35.0.0\" \"ndk;26.3.11579264\"" >&2
fi

# --- Rust -------------------------------------------------------------------
if command -v cargo >/dev/null 2>&1; then
  note "cargo: $(cargo --version 2>/dev/null)"
  if command -v rustup >/dev/null 2>&1; then
    installed="$(rustup target list --installed 2>/dev/null || true)"
    for target in aarch64-linux-android armv7-linux-androideabi x86_64-linux-android; do
      echo "$installed" | grep -qx "$target" || \
        warn "Rust target $target missing — install with: rustup target add $target"
    done
  fi
else
  warn "cargo not found. Install Rust: curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- --profile minimal"
  echo "    then: rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android" >&2
fi

# --- Gradle wrapper -----------------------------------------------------------
WRAPPER_JAR="$REPO_DIR/gradle/wrapper/gradle-wrapper.jar"
if [ -f "$WRAPPER_JAR" ]; then
  note "Gradle wrapper jar present"
else
  note "Gradle wrapper jar missing; generating it with Gradle $GRADLE_VERSION"
  GRADLE_BIN=""
  if command -v gradle >/dev/null 2>&1; then
    GRADLE_BIN="$(command -v gradle)"
  else
    # Fetch the Gradle distribution with curl and use it to generate the wrapper.
    DIST_DIR="${TOOLCHAINS_HOME:-$HOME/.cache/screen-recorder-toolchains}/gradle"
    if [ ! -x "$DIST_DIR/gradle-$GRADLE_VERSION/bin/gradle" ]; then
      mkdir -p "$DIST_DIR"
      note "downloading https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip"
      if curl -fL --retry 3 -o "$DIST_DIR/gradle-$GRADLE_VERSION-bin.zip" \
           "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip"; then
        (cd "$DIST_DIR" && unzip -qo "gradle-$GRADLE_VERSION-bin.zip")
      fi
    fi
    [ -x "$DIST_DIR/gradle-$GRADLE_VERSION/bin/gradle" ] && \
      GRADLE_BIN="$DIST_DIR/gradle-$GRADLE_VERSION/bin/gradle"
  fi
  if [ -n "$GRADLE_BIN" ]; then
    # Generate in a scratch dir: running `gradle wrapper` in the repo would
    # configure the Android project (and try to download plugins), and it
    # fails outright if settings.gradle(.kts) does not exist yet.
    SCRATCH="$(mktemp -d)"
    touch "$SCRATCH/settings.gradle"
    # --offline: skip the distribution-URL validation request (the jar is
    # generated locally; the URL in gradle-wrapper.properties stays https).
    if (cd "$SCRATCH" && "$GRADLE_BIN" --offline wrapper --gradle-version "$GRADLE_VERSION" --distribution-type bin >/dev/null); then
      mkdir -p "$REPO_DIR/gradle/wrapper"
      cp "$SCRATCH/gradle/wrapper/gradle-wrapper.jar" "$WRAPPER_JAR"
      [ -f "$REPO_DIR/gradle/wrapper/gradle-wrapper.properties" ] || \
        cp "$SCRATCH/gradle/wrapper/gradle-wrapper.properties" "$REPO_DIR/gradle/wrapper/"
      [ -f "$REPO_DIR/gradlew" ] || cp "$SCRATCH/gradlew" "$REPO_DIR/gradlew"
      [ -f "$REPO_DIR/gradlew.bat" ] || cp "$SCRATCH/gradlew.bat" "$REPO_DIR/gradlew.bat" 2>/dev/null || true
      chmod +x "$REPO_DIR/gradlew" 2>/dev/null || true
      note "generated gradle/wrapper/gradle-wrapper.jar"
    else
      warn "gradle wrapper generation failed"
    fi
    rm -rf "$SCRATCH"
  else
    warn "could not obtain Gradle $GRADLE_VERSION to generate the wrapper jar"
  fi
fi

# --- Summary ------------------------------------------------------------------
if [ "$failures" -eq 0 ]; then
  note "bootstrap OK. Next: scripts/build-rust.sh && ./gradlew assembleDebug"
else
  warn "bootstrap finished with $failures problem(s); fix the items above and re-run"
  exit 1
fi
