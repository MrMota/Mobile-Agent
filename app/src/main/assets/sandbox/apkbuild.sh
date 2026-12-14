#!/data/data/com.termux/files/usr/bin/bash
# apkbuild - build Android APKs on the phone without Gradle (Java + XML resources).
#
#   apkbuild init     <dir> <package.name> "App Name"   create a working starter project
#   apkbuild build    <dir>                             check, compile, dex, package and sign
#   apkbuild check    <dir>                             only run the crash checks (apkcheck.py)
#   apkbuild crashkit <dir>                             add the crash reporter to an existing project
#   apkbuild doctor   [--fix]                           check the build tools (one line each); --fix installs missing ones
#
# Only the Android framework (android.jar) is available: NO AndroidX, AppCompat, Material, RecyclerView.
# Activities extend android.app.Activity. apkbuild build refuses projects that use those libraries.
#
# Crashes: projects get CrashReporter, which saves the stack trace to
# /storage/emulated/0/Download/MobileAgent/crashes/ and shows it on screen (readable with screen_read).
#
# Project layout:
#   <dir>/apkbuild.conf        APP_NAME, MIN_SDK, TARGET_SDK, VERSION_CODE, VERSION_NAME
#   <dir>/AndroidManifest.xml  must have package="..."
#   <dir>/res/                 layouts, values, drawables (vector XML or PNG)
#   <dir>/src/                 Java sources (package folders)
#   <dir>/assets/              optional
#   <dir>/libs/*.jar           optional plain Java/Android jars (no AARs)
# Output: <dir>/build/<AppName>.apk  (signed with ~/.mobileagent/debug.jks)
set -euo pipefail

STATE="$HOME/.mobileagent"
die() { echo "ERROR: $*" >&2; exit 1; }
step() { echo "==> $*"; }

find_jar() {
  local c
  for c in "$(cat "$STATE/android-jar-path" 2>/dev/null || true)" "$PREFIX/share/aapt/android.jar" "$PREFIX/share/java/android.jar" "$STATE/android.jar"; do
    if [ -n "$c" ] && [ -f "$c" ]; then echo "$c"; return 0; fi
  done
  return 1
}

# Termux package that provides each build tool
pkg_for() {
  case "$1" in
    java|javac|keytool) echo openjdk-17 ;;
    python3) echo python ;;
    *) echo "$1" ;;
  esac
}

cmd_doctor() {
  local fix=0 t missing=() ok=1
  [ "${1:-}" = "--fix" ] && fix=1
  # Run from the workspace copy (refreshed by the app on every start): update the installed command too
  local self here
  self="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"
  here="$(dirname "$self")"
  if [ -n "${PREFIX:-}" ] && [ -d "$PREFIX/bin" ] && [ "$self" != "$PREFIX/bin/apkbuild" ]; then
    if ! cmp -s "$self" "$PREFIX/bin/apkbuild" 2>/dev/null; then
      cp "$self" "$PREFIX/bin/apkbuild" 2>/dev/null && chmod 755 "$PREFIX/bin/apkbuild" && echo "  updated apkbuild in $PREFIX/bin"
    fi
    if [ -f "$here/apkcheck.py" ] && ! cmp -s "$here/apkcheck.py" "$PREFIX/bin/apkcheck.py" 2>/dev/null; then
      cp "$here/apkcheck.py" "$PREFIX/bin/apkcheck.py" 2>/dev/null && echo "  updated apkcheck.py in $PREFIX/bin"
    fi
  fi
  local tools=(javac keytool aapt2 d8 apksigner zipalign zip python3)
  for t in "${tools[@]}"; do
    command -v "$t" >/dev/null 2>&1 || missing+=("$t")
  done
  if [ "$fix" = 1 ] && [ "${#missing[@]}" -gt 0 ]; then
    local pkgs=() p
    for t in "${missing[@]}"; do
      p="$(pkg_for "$t")"
      [[ " ${pkgs[*]:-} " == *" $p "* ]] || pkgs+=("$p")
    done
    echo "==> Installing: ${pkgs[*]}"
    apt-get update -y >/dev/null 2>&1 || true
    for p in "${pkgs[@]}"; do
      if yes | pkg install -y "$p" >/dev/null 2>&1; then echo "    installed $p"; else echo "    FAILED    $p (try: pkg install $p)"; fi
    done
    missing=()
    for t in "${tools[@]}"; do command -v "$t" >/dev/null 2>&1 || missing+=("$t"); done
  fi
  for t in "${tools[@]}"; do
    if command -v "$t" >/dev/null 2>&1; then
      printf '  OK      %-10s %s\n' "$t" "$(command -v "$t")"
    else
      case "$t" in zipalign|python3) printf '  MISSING %-10s (optional: pkg install %s)\n' "$t" "$(pkg_for "$t")" ;;
        *) printf '  MISSING %-10s (pkg install %s)\n' "$t" "$(pkg_for "$t")"; ok=0 ;;
      esac
    fi
  done
  local jar
  if jar="$(find_jar)"; then echo "  OK      android.jar $jar"; else echo "  MISSING android.jar (run sandbox/setup-termux.sh)"; ok=0; fi
  if [ -f "$STATE/debug.jks" ]; then echo "  OK      signing key $STATE/debug.jks"; else echo "  MISSING signing key (run sandbox/setup-termux.sh)"; ok=0; fi
  if [ "$ok" = 1 ]; then
    echo "READY: apkbuild init / build will work"
  else
    if [ "$fix" = 1 ]; then echo "NOT READY: run bash <workspace>/sandbox/setup-termux.sh for the rest"
    else echo "NOT READY: run apkbuild doctor --fix"; fi
    return 1
  fi
}

cmd_init() {
  local dir="${1:-}" pkg="${2:-}" name="${3:-My App}"
  [ -n "$dir" ] && [ -n "$pkg" ] || die "usage: apkbuild init <dir> <package.name> \"App Name\""
  [[ "$pkg" =~ ^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$ ]] || die "package must look like com.example.app (lowercase)"
  local pdir="$dir/src/$(echo "$pkg" | tr . /)"
  mkdir -p "$pdir" "$dir/res/layout" "$dir/res/values" "$dir/res/drawable"
  cat > "$dir/apkbuild.conf" <<CONF
APP_NAME="$name"
MIN_SDK=24
TARGET_SDK=auto
VERSION_CODE=1
VERSION_NAME=1.0
CONF
  cat > "$dir/AndroidManifest.xml" <<XML
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="$pkg">
    <application
        android:label="@string/app_name"
        android:icon="@drawable/ic_launcher"
        android:theme="@android:style/Theme.Material.Light.DarkActionBar">
        <activity android:name=".MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
XML
  cat > "$dir/res/values/strings.xml" <<XML
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">$name</string>
    <string name="hello">Hello from $name</string>
    <string name="tap">Tap me</string>
</resources>
XML
  cat > "$dir/res/drawable/ic_launcher.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="48dp" android:height="48dp"
    android:viewportWidth="48" android:viewportHeight="48">
    <path android:fillColor="#3F51B5" android:pathData="M24,2a22,22 0,1 1,0 44a22,22 0,1 1,0 -44z" />
    <path android:fillColor="#FFFFFF" android:pathData="M17,14 L35,24 L17,34 Z" />
</vector>
XML
  cat > "$dir/res/layout/activity_main.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:gravity="center"
    android:orientation="vertical"
    android:padding="24dp">
    <TextView
        android:id="@+id/message"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:text="@string/hello"
        android:textSize="24sp" />
    <Button
        android:id="@+id/button"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_marginTop="16dp"
        android:text="@string/tap" />
</LinearLayout>
XML
  cat > "$pdir/MainActivity.java" <<JAVA
package $pkg;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.TextView;

public class MainActivity extends Activity {
    private int taps = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        final TextView message = findViewById(R.id.message);
        Button button = findViewById(R.id.button);
        button.setOnClickListener(v -> {
            taps++;
            message.setText("Tapped " + taps + " times");
        });
    }
}
JAVA
  cmd_crashkit "$dir" >/dev/null
  echo "Created project in $dir (package $pkg), with CrashReporter. Build it with: apkbuild build $dir"
}

SELF_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

find_check() {
  local c
  for c in "$SELF_DIR/apkcheck.py" "$PREFIX/bin/apkcheck.py" "${WORKSPACE:-/nonexistent}/sandbox/apkcheck.py" "/storage/emulated/0/MobileAgent/sandbox/apkcheck.py"; do
    if [ -f "$c" ]; then echo "$c"; return 0; fi
  done
  return 1
}

cmd_check() {
  local dir="${1:-}"
  [ -n "$dir" ] && [ -d "$dir" ] || die "usage: apkbuild check <dir>"
  local chk
  if ! chk="$(find_check)"; then echo "(apkcheck.py not found, skipping checks)"; return 0; fi
  command -v python3 >/dev/null || { echo "(python3 not installed, skipping checks: pkg install python)"; return 0; }
  python3 "$chk" "$dir"
}

# Adds CrashReporter + CrashActivity (+ App when the manifest has no Application class).
cmd_crashkit() {
  local dir="${1:-}"
  [ -n "$dir" ] && [ -f "$dir/AndroidManifest.xml" ] || die "usage: apkbuild crashkit <dir>"
  local pkg; pkg="$(sed -n 's/.*package="\([^"]*\)".*/\1/p' "$dir/AndroidManifest.xml" | head -1)"
  [ -n "$pkg" ] || die "no package= in $dir/AndroidManifest.xml"
  local pdir="$dir/src/$(echo "$pkg" | tr . /)"
  mkdir -p "$pdir"
  cat > "$pdir/CrashReporter.java" <<'JAVA'
package __PKG__;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Saves every crash and shows it in CrashActivity instead of letting the app die silently. */
public final class CrashReporter {
    public static final String EXTRA_REPORT = "crash_report";

    private CrashReporter() {}

    public static void install(Context context) {
        final Context app = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            String report = build(app, thread, error);
            save(app, report);
            try {
                Intent i = new Intent(app, CrashActivity.class);
                i.putExtra(EXTRA_REPORT, report);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                app.startActivity(i);
            } catch (Throwable t) {
                if (previous != null) {
                    previous.uncaughtException(thread, error);
                    return;
                }
            }
            // The crashed process must end: its main thread is dead and would only freeze.
            android.os.Process.killProcess(android.os.Process.myPid());
            System.exit(10);
        });
    }

    static String build(Context app, Thread thread, Throwable error) {
        StringWriter sw = new StringWriter();
        error.printStackTrace(new PrintWriter(sw));
        String version = "?";
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            version = pi.versionName + " (" + pi.versionCode + ")";
        } catch (Exception ignored) {
        }
        return "App: " + app.getPackageName() + " " + version + "\n"
                + "Android: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), " + Build.MANUFACTURER + " " + Build.MODEL + "\n"
                + "Time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()) + "\n"
                + "Thread: " + thread.getName() + "\n\n"
                + sw;
    }

    static void save(Context app, String report) {
        try (OutputStream o = new FileOutputStream(new File(app.getFilesDir(), "crash.txt"))) {
            o.write(report.getBytes("UTF-8"));
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= 29) {
            // Download/MobileAgent/crashes/ (MediaStore, no permission needed) so the agent can read it.
            try {
                ContentValues v = new ContentValues();
                v.put("_display_name", "crash-" + app.getPackageName() + "-" + System.currentTimeMillis() + ".txt");
                v.put("mime_type", "text/plain");
                v.put("relative_path", "Download/MobileAgent/crashes");
                Uri uri = app.getContentResolver().insert(Uri.parse("content://media/external/downloads"), v);
                if (uri != null) {
                    try (OutputStream o = app.getContentResolver().openOutputStream(uri)) {
                        if (o != null) o.write(report.getBytes("UTF-8"));
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
JAVA
  cat > "$pdir/CrashActivity.java" <<'JAVA'
package __PKG__;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Runs in its own process (:crash) and shows the saved crash report. */
public class CrashActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final String report = getIntent().getStringExtra(CrashReporter.EXTRA_REPORT) != null
                ? getIntent().getStringExtra(CrashReporter.EXTRA_REPORT) : "No report";
        int pad = (int) (16 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("App crashed");
        title.setTextSize(20);
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("Saved to Download/MobileAgent/crashes");
        hint.setTextSize(13);
        root.addView(hint);

        LinearLayout buttons = new LinearLayout(this);
        Button copy = new Button(this);
        copy.setText("Copy");
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("crash", report));
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
        });
        Button restart = new Button(this);
        restart.setText("Restart");
        restart.setOnClickListener(v -> {
            Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launch != null) startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            finish();
        });
        buttons.addView(copy);
        buttons.addView(restart);
        root.addView(buttons);

        TextView body = new TextView(this);
        body.setText(report);
        body.setTypeface(Typeface.MONOSPACE);
        body.setTextSize(11);
        body.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }
}
JAVA
  sed -i "s/__PKG__/$pkg/" "$pdir/CrashReporter.java" "$pdir/CrashActivity.java"
  local mf="$dir/AndroidManifest.xml"
  if ! grep -q 'CrashActivity' "$mf"; then
    sed -i 's#</application>#    <activity android:name=".CrashActivity" android:process=":crash" android:exported="false" android:excludeFromRecents="true" android:theme="@android:style/Theme.Material.Light" />\n    </application>#' "$mf"
  fi
  local appname; appname="$(tr '\n' ' ' < "$mf" | sed -n 's/.*<application[^>]*android:name="\([^"]*\)".*/\1/p')"
  if [ -z "$appname" ]; then
    cat > "$pdir/App.java" <<'JAVA'
package __PKG__;

import android.app.Application;

public class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        CrashReporter.install(this);
    }
}
JAVA
    sed -i "s/__PKG__/$pkg/" "$pdir/App.java"
    sed -i '0,/<application/s#<application#<application android:name=".App"#' "$mf"
    echo "crashkit: added CrashReporter, CrashActivity and App (registered in the manifest)"
  else
    local cls="${appname##*.}"
    local f; f="$(grep -rl "class $cls " "$dir/src" | head -1 || true)"
    if [ -n "$f" ] && ! grep -q 'CrashReporter.install' "$f"; then
      sed -i '0,/super\.onCreate();/s//super.onCreate();\n        CrashReporter.install(this);/' "$f"
    fi
    echo "crashkit: added CrashReporter and CrashActivity; $cls.onCreate now calls CrashReporter.install(this)"
    echo "          remove any other setDefaultUncaughtExceptionHandler code from $cls"
  fi
}

cmd_build() {
  local dir="${1:-}"
  [ -n "$dir" ] && [ -d "$dir" ] || die "usage: apkbuild build <dir>"
  dir="$(cd "$dir" && pwd)"
  APP_NAME="app"; MIN_SDK=24; TARGET_SDK=auto; VERSION_CODE=1; VERSION_NAME=1.0
  # shellcheck disable=SC1091
  [ -f "$dir/apkbuild.conf" ] && source "$dir/apkbuild.conf"
  [ -f "$dir/AndroidManifest.xml" ] || die "missing $dir/AndroidManifest.xml"
  [ -d "$dir/res" ] || die "missing $dir/res"
  for t in aapt2 javac d8 apksigner zip; do command -v "$t" >/dev/null || die "$t not installed (run: apkbuild doctor --fix)"; done
  local jar; jar="$(find_jar)" || die "android.jar not found (run sandbox/setup-termux.sh)"
  if [ "$TARGET_SDK" = "auto" ]; then
    if command -v zipalign >/dev/null; then TARGET_SDK=34; else TARGET_SDK=29; fi
  fi
  step "Checking for crash bugs"
  cmd_check "$dir" || die "apkcheck found errors above. Fix every ERROR (each line says why it crashes and how to fix it), then build again"

  local out="$dir/build"
  rm -rf "$out"; mkdir -p "$out/gen" "$out/classes" "$out/dex"

  step "Compiling resources"
  aapt2 compile --dir "$dir/res" -o "$out/res.zip"

  step "Linking (min $MIN_SDK, target $TARGET_SDK)"
  local assets=()
  [ -d "$dir/assets" ] && assets=(-A "$dir/assets")
  aapt2 link -o "$out/unsigned.apk" -I "$jar" \
    --manifest "$dir/AndroidManifest.xml" --java "$out/gen" \
    --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
    --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
    --auto-add-overlay "${assets[@]}" "$out/res.zip"

  step "Compiling Java"
  local cp="$jar"
  if ls "$dir"/libs/*.jar >/dev/null 2>&1; then
    for l in "$dir"/libs/*.jar; do cp="$cp:$l"; done
  fi
  find "$dir/src" "$out/gen" -name '*.java' > "$out/sources.txt"
  [ -s "$out/sources.txt" ] || die "no .java files in $dir/src"
  javac -encoding UTF-8 -source 8 -target 8 -nowarn -Xlint:-options -classpath "$cp" -d "$out/classes" @"$out/sources.txt"

  step "Dexing"
  local libjars=()
  if ls "$dir"/libs/*.jar >/dev/null 2>&1; then libjars=("$dir"/libs/*.jar); fi
  find "$out/classes" -name '*.class' > "$out/classes.txt"
  d8 --release --min-api "$MIN_SDK" --lib "$jar" --output "$out/dex" $(cat "$out/classes.txt") "${libjars[@]}"

  step "Packaging"
  (cd "$out/dex" && zip -q -u "$out/unsigned.apk" classes*.dex)
  if [ -d "$dir/lib" ]; then (cd "$dir" && zip -q -r -u "$out/unsigned.apk" lib); fi
  local aligned="$out/aligned.apk"
  if command -v zipalign >/dev/null; then
    zipalign -p -f 4 "$out/unsigned.apk" "$aligned"
  else
    cp "$out/unsigned.apk" "$aligned"
  fi

  step "Signing"
  [ -f "$STATE/debug.jks" ] || keytool -genkeypair -keystore "$STATE/debug.jks" -storepass android -keypass android \
      -alias mobileagent -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Mobile Agent Builder" >/dev/null 2>&1
  local safe; safe="$(echo "$APP_NAME" | tr -cd 'A-Za-z0-9._-')"; [ -n "$safe" ] || safe=app
  local apk="$out/$safe.apk"
  apksigner sign --ks "$STATE/debug.jks" --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias mobileagent --out "$apk" "$aligned"
  apksigner verify "$apk"
  rm -f "$apk.idsig"
  echo
  echo "BUILD SUCCESSFUL: $apk ($(du -h "$apk" | cut -f1))"
}

case "${1:-}" in
  init) shift; cmd_init "$@" ;;
  build) shift; cmd_build "$@" ;;
  check) shift; cmd_check "$@" ;;
  crashkit) shift; cmd_crashkit "$@" ;;
  doctor) shift; cmd_doctor "$@" ;;
  *) sed -n '2,23p' "$0"; exit 1 ;;
esac
