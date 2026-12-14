#!/data/data/com.termux/files/usr/bin/bash
# Mobile Agent build sandbox installer for Termux.
# Installs Java, aapt/aapt2, d8, apksigner, zip, git, python, finds or downloads android.jar,
# creates a signing key and installs the `apkbuild` command.
# Run inside Termux:  bash /storage/emulated/0/MobileAgent/sandbox/setup-termux.sh

say() { echo "[setup] $*"; }
export DEBIAN_FRONTEND=noninteractive
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
STATE="$HOME/.mobileagent"
mkdir -p "$STATE"

say "Updating package lists (this can take a few minutes)..."
apt-get update -y >/dev/null 2>&1 || say "update had problems, continuing"
say "Upgrading installed packages so libraries match (avoids CANNOT LINK errors)..."
yes | apt-get -y -o Dpkg::Options::=--force-confnew full-upgrade >/dev/null 2>&1 || say "upgrade had problems, continuing"

for p in openjdk-17 aapt aapt2 apksigner d8 zipalign zip unzip git python wget curl file which; do
  if dpkg -s "$p" >/dev/null 2>&1; then
    say "$p: already installed"
  elif yes | pkg install -y "$p" >/dev/null 2>&1; then
    say "$p: installed"
  else
    say "$p: not available (skipped)"
  fi
done

# ---- android.jar (the Android API the apps compile against) ----
JAR=""
for c in "$PREFIX/share/aapt/android.jar" "$PREFIX/share/java/android.jar" "$STATE/android.jar"; do
  if [ -f "$c" ]; then JAR="$c"; break; fi
done
if [ -z "$JAR" ]; then
  JAR="$(find "$PREFIX/share" -name android.jar 2>/dev/null | head -n 1)"
fi
if [ -z "$JAR" ]; then
  for api in 35 34 33 30; do
    say "Downloading android.jar for API $api ..."
    if curl -fsSL --retry 2 -o "$STATE/android.jar.part" "https://github.com/Sable/android-platforms/raw/master/android-$api/android.jar"; then
      mv "$STATE/android.jar.part" "$STATE/android.jar"
      JAR="$STATE/android.jar"
      break
    fi
  done
fi
if [ -n "$JAR" ]; then
  echo "$JAR" > "$STATE/android-jar-path"
  say "android.jar: $JAR"
else
  say "android.jar: NOT FOUND - put an android.jar at $STATE/android.jar"
fi

# ---- signing key for apps built on the phone ----
if [ ! -f "$STATE/debug.jks" ] && command -v keytool >/dev/null 2>&1; then
  keytool -genkeypair -keystore "$STATE/debug.jks" -storepass android -keypass android \
    -alias mobileagent -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Mobile Agent Builder" >/dev/null 2>&1 && say "signing key created: $STATE/debug.jks"
fi

# ---- apkbuild command ----
if [ -f "$SCRIPT_DIR/apkbuild.sh" ]; then
  cp "$SCRIPT_DIR/apkbuild.sh" "$PREFIX/bin/apkbuild" && chmod 755 "$PREFIX/bin/apkbuild" && say "installed: apkbuild"
fi
if [ -f "$SCRIPT_DIR/apkcheck.py" ]; then
  cp "$SCRIPT_DIR/apkcheck.py" "$PREFIX/bin/apkcheck.py" && say "installed: apkcheck.py (crash checks run by apkbuild build)"
fi

echo
say "Tool check:"
for t in java javac keytool aapt2 aapt d8 apksigner zipalign zip unzip git python; do
  if command -v "$t" >/dev/null 2>&1; then echo "  OK      $t"; else echo "  MISSING $t"; fi
done
echo
if command -v javac >/dev/null && command -v aapt2 >/dev/null && command -v d8 >/dev/null && command -v apksigner >/dev/null && [ -n "$JAR" ]; then
  say "SANDBOX READY. Build apps with: apkbuild init <dir> <package> \"App Name\" && apkbuild build <dir>"
else
  say "Some tools are missing - see above. Try: apkbuild doctor --fix"
fi
