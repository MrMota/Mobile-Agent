---
name: android-apk-builder
description: Use when the user wants an Android app or APK built on this phone. Creates a Java + XML project and builds a signed, installable APK in the Termux sandbox with apkbuild (no Gradle, no PC), checks it for crash bugs, installs it and tests it on the phone.
---

# Build an Android APK on the phone

You build real, installable APKs here with Termux + `apkbuild` (apkcheck -> aapt2 -> javac -> d8 -> apksigner).
Apps are written in **Java 8 with XML layouts** using only the Android framework (android.jar).

**The toolchain has NO AndroidX, AppCompat, Material Components, RecyclerView, ConstraintLayout, CardView,
Kotlin, Gradle or Jetpack Compose.** Code that uses them does not compile. Use the framework classes:

| Do not use | Use instead |
| --- | --- |
| `androidx.appcompat.app.AppCompatActivity` | `android.app.Activity` |
| `androidx.fragment.app.Fragment` | `android.app.Fragment` or separate Activities |
| `androidx.appcompat.app.AlertDialog` | `android.app.AlertDialog` |
| `RecyclerView` | `ListView` / `GridView` + `BaseAdapter` |
| `ConstraintLayout`, `CardView` | `LinearLayout`, `FrameLayout`, `RelativeLayout`; a shape drawable for card corners |
| `Toolbar` (androidx) | `android.widget.Toolbar` or the theme's action bar |
| `NotificationCompat` | `android.app.Notification.Builder` (with a channel on API 26+) |
| `ContextCompat` / `ActivityCompat` | `checkSelfPermission()` / `requestPermissions()` on the Activity |
| `ViewPager2` | `ViewFlipper` or `HorizontalScrollView` |
| `Theme.AppCompat.*`, `Theme.MaterialComponents.*`, `?attr/colorPrimary`, `app:` attributes | `@android:style/Theme.Material.*` / `Theme.DeviceDefault.*`, `?android:attr/colorPrimary`, `android:` attributes |

## 1. Check the sandbox (once per session)
Run with termux_run (the workspace copy is always current, and it also updates the installed `apkbuild`):
```
bash <WORKSPACE>/sandbox/apkbuild.sh doctor
```
It prints one line per tool (OK or MISSING) and ends with READY or NOT READY.
- NOT READY: run `apkbuild doctor --fix` (installs the missing packages, timeout_sec 900), then `apkbuild doctor` again.
- Still NOT READY (android.jar or the signing key missing), or the script is not found: install the whole
  toolchain (several minutes, timeout_sec 1800):
```
bash <WORKSPACE>/sandbox/setup-termux.sh
```
Do not check tools with `command -v a b c`: it fails when any one is missing and does not say which.
`<WORKSPACE>` is the workspace path from your environment section. If termux_run fails with a permission or
"no result" error, tell the user to finish the Termux setup in Mobile Agent > Settings > Termux sandbox.

## 2. Plan small, then grow
Start with the smallest version that does the main job end to end (one or two screens with real logic), build it,
install it and test it. Then add screens one at a time, building and testing after each. A big app written in
one go with 20 screens is how apps end up crashing on start with features that do nothing.

## 3. Create the project
Pick a folder inside the workspace, e.g. `apps/TipCalc`, and a package like `com.mobileagent.tipcalc`.
```
apkbuild init <WORKSPACE>/apps/TipCalc com.mobileagent.tipcalc "Tip Calc"
```
This writes a working starter: `AndroidManifest.xml`, `apkbuild.conf`, `res/layout/activity_main.xml`,
`res/values/strings.xml`, `res/drawable/ic_launcher.xml`, `MainActivity.java`, and a crash reporter
(`App.java`, `CrashReporter.java`, `CrashActivity.java`). Keep the crash reporter. For a project made without it,
run `apkbuild crashkit <dir>` once.

## 4. Write the app
Use read_file / write_file / edit_file on the project files.
- UI: XML layouts in `res/layout/` (LinearLayout, FrameLayout, RelativeLayout, ScrollView, TextView, EditText,
  Button, ImageView, CheckBox, Switch, SeekBar, ListView, GridView...). Or build views in Java code.
- Logic: Java 8 in `src/`. Activities extend `android.app.Activity`. Lambdas are fine.
- Storage: `SharedPreferences`, files via `getFilesDir()`, `android.database.sqlite.SQLiteDatabase`.
- Custom drawing / games: subclass `android.view.View`, override `onDraw(Canvas)`, call `invalidate()`
  (or `postInvalidateOnAnimation()`) for animation, handle `onTouchEvent`.
- Theme: `@android:style/Theme.Material.Light.DarkActionBar`, `Theme.Material.Light.NoActionBar`, `Theme.Material.NoActionBar`...
- Colors/strings in `res/values/colors.xml` and `strings.xml`. Icon: edit `res/drawable/ic_launcher.xml` (vector).
- Change `APP_NAME`, `VERSION_CODE`, `VERSION_NAME` in `apkbuild.conf`. Leave `TARGET_SDK=auto` (34).

### Rules that prevent crashes
These are the bugs that made earlier apps crash. `apkbuild build` checks for them and stops on errors.
- **Declare every component.** Each Activity, Service and BroadcastReceiver needs its own line in
  `AndroidManifest.xml`, or opening it crashes with ActivityNotFoundException.
- **Lists:** prefer a `BaseAdapter` over a `List` of your model objects. `SimpleCursorAdapter`/`CursorAdapter`
  need a column named `_id`: query `SELECT rowid AS _id, * FROM tasks ...` (a TEXT `id` column is not enough).
- **findViewById** only finds views in the layout passed to this Activity's `setContentView`. An id that lives in
  another layout returns null and the next line crashes.
- **No network on the main thread.** HTTP calls go in an `ExecutorService` or `new Thread`, results back with
  `runOnUiThread`. Show progress and errors on screen.
- **Null and empty data.** Database values, Intent extras and JSON fields can be null or short: check before
  `substring`, `charAt`, `toUpperCase` or unboxing.
- **Foreground services** (target 34): manifest needs `FOREGROUND_SERVICE` plus the type permission, e.g.
  `FOREGROUND_SERVICE_DATA_SYNC` with `android:foregroundServiceType="dataSync"`. Return `START_NOT_STICKY`, or handle
  a null Intent when you return `START_STICKY`.
- **Runtime permissions:** POST_NOTIFICATIONS (Android 13+), CAMERA, RECORD_AUDIO, location and media need
  `requestPermissions(...)` in code, not only the manifest. BOOT_COMPLETED receivers need RECEIVE_BOOT_COMPLETED.
- **No crash-hiding code.** Do not wrap `onCreate` in try/catch to print the error, do not add your own
  uncaught-exception handler, and never show a dialog from the Application class (it throws BadTokenException
  and freezes the app). CrashReporter already records and shows crashes.
- **Storage:** write app data with `getFilesDir()`. Paths like `/storage/emulated/0/...` fail without All files access.
- **No stubs.** Never ship "logic would go here" or a fake `Thread.sleep` instead of the feature. Write the real
  code, or leave the feature out and tell the user.
- **API level:** with MIN_SDK 24, avoid `java.time`, `List.of`, `String.isBlank`/`strip`/`repeat` and
  `paddingVertical`/`paddingHorizontal` (API 26+), or set `MIN_SDK=26`.

## 5. Build
```
apkbuild build <WORKSPACE>/apps/TipCalc
```
(use timeout_sec 600). It first runs `apkcheck`: every `ERROR` line says where the bug is, why it crashes and how
to fix it; fix them all. Read the `WARNING` lines too and fix the ones that apply. Then it compiles and ends with
`BUILD SUCCESSFUL: <path to apk>`. Run only the checks with `apkbuild check <dir>`.

### Fix build errors
Read the FIRST error and fix it, then build again. Common ones:
- `error: resource ... not found` -> add the string/color/drawable, or fix the `@id/` / `@string/` name.
- `cannot find symbol ... R` -> the package in Java files must equal `package=` in the manifest.
- `cannot find symbol` for a class -> missing import (`android.widget.*`, `android.view.*`, `java.util.*`), or an
  AndroidX class that does not exist here (see the table above).
- `class X is public, should be declared in a file named X.java` -> rename the file.
- AAPT `attribute ... not found` -> an `app:` / AppCompat attribute or one too new for the platform; use `android:` ones.
Repeat until BUILD SUCCESSFUL.

## 6. Install and test on the phone (required)
A successful build does not mean the app works. Test it before you report success.
1. Copy the APK somewhere easy to find, e.g. `copy_path` to `apks/<AppName>.apk`.
2. Call `install_apk` with the APK path. The user taps Install (the first time they may need to allow
   "Install unknown apps" for Mobile Agent; the tool opens that setting). Wait until they confirm.
3. `launch_app` the new app, then `screen_read`. Walk through the main flow with `screen_tap` / `screen_type`,
   reading the screen after each step: open every screen you built and use its main action.
4. If the app shows **App crashed**, closes, or a screen is blank:
   - `list_dir /storage/emulated/0/Download/MobileAgent/crashes` and `read_file` the newest
     `crash-<package>-*.txt` (or `screen_read` the crash screen, which shows the same stack trace).
   - Find the first line of the stack trace inside your package (`at com.your.pkg...`), fix the cause, rebuild,
     reinstall and test again.
5. Without phone control, ask the user to open the app and tell you what happens, and read the crash files.
6. Report done only when the main flow works: say what the app does, where the APK is, and anything not built yet.
