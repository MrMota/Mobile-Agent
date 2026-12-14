#!/usr/bin/env python3
"""apkcheck - finds the mistakes that make apkbuild apps crash at runtime, before they are built.

    python3 apkcheck.py <project dir>

Exit code 1 when there are errors (apkbuild stops), 0 when there are only warnings or nothing.
Every finding says where it is, why it crashes and how to fix it.
"""
import os
import re
import sys

errors = []
warnings = []


def err(where, msg):
    errors.append("ERROR   %s: %s" % (where, msg))


def warn(where, msg):
    warnings.append("WARNING %s: %s" % (where, msg))


def read(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            return f.read()
    except OSError:
        return ""


def rel(root, path):
    return os.path.relpath(path, root).replace(os.sep, "/")


def line_of(text, index):
    return text.count("\n", 0, index) + 1


def strip_comments(java):
    java = re.sub(r"/\*.*?\*/", lambda m: "\n" * m.group(0).count("\n"), java, flags=re.S)
    return re.sub(r"//[^\n]*", "", java)


ANDROIDX_HINT = (
    "AndroidX, AppCompat and Material Components are NOT in the apkbuild toolchain (only android.jar). "
    "Use framework classes: android.app.Activity (not AppCompatActivity), android.app.Fragment, "
    "android.app.AlertDialog, android.widget.ListView/GridView + BaseAdapter (not RecyclerView), "
    "android.widget.Toolbar or the action bar, android.app.Notification.Builder (not NotificationCompat), "
    "context.checkSelfPermission/requestPermissions (not ContextCompat/ActivityCompat), "
    "Theme.Material.* / Theme.DeviceDefault.* themes."
)


def main():
    if len(sys.argv) < 2:
        print(__doc__.strip())
        return 2
    root = os.path.abspath(sys.argv[1])
    manifest_path = os.path.join(root, "AndroidManifest.xml")
    manifest = read(manifest_path)
    conf = read(os.path.join(root, "apkbuild.conf"))
    m = re.search(r"MIN_SDK=(\d+)", conf)
    min_sdk = int(m.group(1)) if m else 24

    java_files = []
    for base, _, files in os.walk(os.path.join(root, "src")):
        for f in files:
            if f.endswith(".java"):
                java_files.append(os.path.join(base, f))
    xml_files = []
    for base, _, files in os.walk(os.path.join(root, "res")):
        for f in files:
            if f.endswith(".xml"):
                xml_files.append(os.path.join(base, f))
    layouts = {}
    for p in xml_files:
        if os.sep + "layout" in os.path.dirname(p):
            layouts.setdefault(os.path.splitext(os.path.basename(p))[0], []).append(p)
    java = {p: strip_comments(read(p)) for p in java_files}
    all_java = "\n".join(java.values())

    # ---------- 1. AndroidX / support / Material: not available ----------
    for p, src in java.items():
        for mm in re.finditer(r"^\s*import\s+(androidx\.[\w.]+|android\.support\.[\w.]+|com\.google\.android\.material\.[\w.]+)", src, re.M):
            err("%s:%d" % (rel(root, p), line_of(src, mm.start())), "imports %s. %s" % (mm.group(1), ANDROIDX_HINT))
        for mm in re.finditer(r"\b(AppCompatActivity|FragmentActivity|ContextCompat|ActivityCompat|NotificationCompat|RecyclerView|ViewPager2|MaterialButton|CardView|ConstraintLayout)\b", src):
            if "import" not in src[max(0, mm.start() - 60):mm.start()]:
                err("%s:%d" % (rel(root, p), line_of(src, mm.start())), "uses %s, which is an AndroidX class. %s" % (mm.group(1), ANDROIDX_HINT))
                break
    for p in xml_files + [manifest_path]:
        x = read(p)
        for mm in re.finditer(r"<(androidx\.[\w.]+|android\.support\.[\w.]+|com\.google\.android\.material\.[\w.]+)", x):
            err("%s:%d" % (rel(root, p), line_of(x, mm.start())), "uses <%s>. %s" % (mm.group(1), ANDROIDX_HINT))
        for mm in re.finditer(r"Theme\.(AppCompat|MaterialComponents|Material3)[\w.]*", x):
            err("%s:%d" % (rel(root, p), line_of(x, mm.start())), "theme %s needs AppCompat/Material libraries. Use @android:style/Theme.Material.Light.NoActionBar or Theme.DeviceDefault.*" % mm.group(0))
        if re.search(r"xmlns:app=\"http://schemas.android.com/apk/res-auto\"", x) and re.search(r"\sapp:\w+=", x):
            mm = re.search(r"\sapp:\w+=", x)
            err("%s:%d" % (rel(root, p), line_of(x, mm.start())), "app: attributes come from AndroidX/Material libraries and do not exist here. Use android: attributes only")
        for mm in re.finditer(r"\?attr/(\w+)", x):
            err("%s:%d" % (rel(root, p), line_of(x, mm.start())), "?attr/%s is an AppCompat theme attribute. Use ?android:attr/%s or a @color resource" % (mm.group(1), mm.group(1)))

    # ---------- 2. Components must be declared in the manifest ----------
    pkg_m = re.search(r'package="([\w.]+)"', manifest)
    pkg = pkg_m.group(1) if pkg_m else ""
    declared = set()
    for mm in re.finditer(r"<(activity|service|receiver|provider)\b[^>]*android:name=\"([\w.$]+)\"", manifest):
        name = mm.group(2)
        declared.add(pkg + name if name.startswith(".") else (name if "." in name else pkg + "." + name))
    app_m = re.search(r"<application\b[^>]*android:name=\"([\w.$]+)\"", manifest)
    for p, src in java.items():
        pm = re.search(r"^\s*package\s+([\w.]+)\s*;", src, re.M)
        jpkg = pm.group(1) if pm else ""
        for mm in re.finditer(r"\bpublic\s+(?:final\s+)?class\s+(\w+)\s+extends\s+(Activity|ListActivity|PreferenceActivity|TabActivity|Service|IntentService|BroadcastReceiver|ContentProvider)\b", src):
            full = jpkg + "." + mm.group(1)
            if full not in declared:
                kind = {"Service": "service", "IntentService": "service", "BroadcastReceiver": "receiver", "ContentProvider": "provider"}.get(mm.group(2), "activity")
                err(rel(root, p), "%s %s is not declared in AndroidManifest.xml, so starting it crashes (ActivityNotFoundException or the component never runs). Add <%s android:name=\".%s\" />" % (kind, mm.group(1), kind, full[len(pkg) + 1:] if full.startswith(pkg + ".") else full))
    if app_m:
        name = app_m.group(1)
        cls = name.split(".")[-1]
        if not re.search(r"class\s+%s\s+extends\s+Application\b" % re.escape(cls), all_java):
            err("AndroidManifest.xml", "<application android:name=\"%s\"> has no matching class extending android.app.Application, so the app crashes on start" % name)

    # ---------- 3. findViewById ids must exist in the activity's layout ----------
    def layout_ids(name, seen=None):
        seen = seen or set()
        if name in seen:
            return set()
        seen.add(name)
        ids = set()
        for lp in layouts.get(name, []):
            x = read(lp)
            ids |= set(re.findall(r"@\+id/(\w+)", x))
            for inc in re.findall(r"<include\b[^>]*layout=\"@layout/(\w+)\"", x):
                ids |= layout_ids(inc, seen)
            for inc_id in re.findall(r"<include\b[^>]*android:id=\"@\+id/(\w+)\"", x):
                ids.add(inc_id)
        return ids

    for p, src in java.items():
        if not re.search(r"\bextends\s+(Activity|ListActivity|PreferenceActivity)\b", src):
            continue
        cv = re.findall(r"setContentView\(\s*R\.layout\.(\w+)\s*\)", src)
        if len(set(cv)) != 1:
            continue
        ids = layout_ids(cv[0])
        # only calls on the activity itself, not view.findViewById(...)
        for mm in re.finditer(r"(?<![\w.)\]])findViewById\(\s*R\.id\.(\w+)\s*\)", src):
            if mm.group(1) not in ids:
                err("%s:%d" % (rel(root, p), line_of(src, mm.start())), "findViewById(R.id.%s) but res/layout/%s.xml has no view with that id (it exists in another layout), so it returns null and the next call crashes with NullPointerException" % (mm.group(1), cv[0]))

    # ---------- 4. CursorAdapter needs an _id column ----------
    # \b_id\b does not match inside user_id or task_id ("_" is a word character)
    has_id = lambda text: re.search(r"\b_id\b|BaseColumns\._ID|\browid\b", text, re.I) is not None
    db_ok = any(has_id(src) for src in java.values() if "SQLiteOpenHelper" in src or "SQLiteDatabase" in src)
    for p, src in java.items():
        mm = re.search(r"new\s+SimpleCursorAdapter|extends\s+(?:Simple|Resource)?CursorAdapter", src)
        if mm and not has_id(src) and not db_ok:
            err("%s:%d" % (rel(root, p), line_of(src, mm.start())),
                "SimpleCursorAdapter/CursorAdapter require a column named _id in the Cursor, but the queries feeding it have none, so the list crashes with "
                "IllegalArgumentException: column '_id' does not exist. Select it, e.g. db.rawQuery(\"SELECT rowid AS _id, * FROM tasks WHERE user_id = ?\", args), "
                "or use a BaseAdapter over a List")

    # ---------- 5. Foreground services ----------
    fgs_perm = {
        "dataSync": "FOREGROUND_SERVICE_DATA_SYNC", "mediaPlayback": "FOREGROUND_SERVICE_MEDIA_PLAYBACK",
        "location": "FOREGROUND_SERVICE_LOCATION", "camera": "FOREGROUND_SERVICE_CAMERA",
        "microphone": "FOREGROUND_SERVICE_MICROPHONE", "specialUse": "FOREGROUND_SERVICE_SPECIAL_USE",
        "connectedDevice": "FOREGROUND_SERVICE_CONNECTED_DEVICE", "shortService": None,
        "health": "FOREGROUND_SERVICE_HEALTH", "remoteMessaging": "FOREGROUND_SERVICE_REMOTE_MESSAGING",
        "mediaProjection": "FOREGROUND_SERVICE_MEDIA_PROJECTION", "phoneCall": "FOREGROUND_SERVICE_PHONE_CALL",
    }
    if re.search(r"startForeground\(", all_java):
        if "android.permission.FOREGROUND_SERVICE\"" not in manifest:
            err("AndroidManifest.xml", "startForeground() needs <uses-permission android:name=\"android.permission.FOREGROUND_SERVICE\" /> (SecurityException otherwise)")
        types = re.findall(r"android:foregroundServiceType=\"([\w|]+)\"", manifest)
        if not types:
            err("AndroidManifest.xml", "a service calls startForeground() but has no android:foregroundServiceType. On Android 14+ that crashes (MissingForegroundServiceTypeException). Add e.g. android:foregroundServiceType=\"dataSync\" plus its permission")
        for t in "|".join(types).split("|") if types else []:
            perm = fgs_perm.get(t)
            if perm and ("android.permission." + perm) not in manifest:
                err("AndroidManifest.xml", "foregroundServiceType=\"%s\" needs <uses-permission android:name=\"android.permission.%s\" />. Without it startForeground() throws SecurityException on Android 14+" % (t, perm))
    for p, src in java.items():
        osc = re.search(r"onStartCommand\(\s*Intent\s+(\w+)", src)
        if osc and "START_STICKY" in src and not re.search(r"%s\s*==\s*null|null\s*==\s*%s|%s\s*!=\s*null" % ((osc.group(1),) * 3), src):
            warn(rel(root, p), "onStartCommand returns START_STICKY, so Android restarts the service with a null Intent; %s.getXxxExtra() then crashes with NullPointerException. Check for null, or return START_NOT_STICKY" % osc.group(1))

    # ---------- 6. Permissions that need code or a manifest entry ----------
    if "BOOT_COMPLETED" in manifest and "RECEIVE_BOOT_COMPLETED" not in manifest:
        warn("AndroidManifest.xml", "a receiver listens for BOOT_COMPLETED but RECEIVE_BOOT_COMPLETED is not requested, so it never runs")
    if "POST_NOTIFICATIONS" in manifest and "requestPermissions" not in all_java:
        warn("AndroidManifest.xml", "POST_NOTIFICATIONS is a runtime permission on Android 13+. Call requestPermissions(new String[]{\"android.permission.POST_NOTIFICATIONS\"}, 1) or notifications stay hidden")
    for perm in ("CAMERA", "RECORD_AUDIO", "ACCESS_FINE_LOCATION", "READ_CONTACTS", "READ_MEDIA_IMAGES"):
        if ("android.permission." + perm) in manifest and "requestPermissions" not in all_java:
            warn("AndroidManifest.xml", "%s is a runtime permission; without checkSelfPermission + requestPermissions the feature fails with SecurityException" % perm)

    # ---------- 7. Patterns that crash or hang ----------
    for p, src in java.items():
        r = rel(root, p)
        is_app = re.search(r"extends\s+Application\b", src)
        if is_app and re.search(r"AlertDialog\.Builder\(|\.show\(\)", src):
            err(r, "shows a dialog from the Application class. Dialogs need an Activity window: this throws WindowManager$BadTokenException, and inside an uncaught-exception handler it leaves the app frozen. Log the crash to a file and let the default handler run (see CrashReporter in apkbuild init)")
        if "setDefaultUncaughtExceptionHandler" in src and not re.search(r"\.uncaughtException\(|killProcess|System\.exit", src):
            err(r, "the uncaught-exception handler never ends the process or calls the previous handler, so after a crash the main thread is dead and the app freezes instead of closing")
        if re.search(r"extends\s+(Activity|ListActivity)\b", src) and re.search(r"\.openConnection\(|HttpURLConnection|new\s+Socket\(", src) and not re.search(r"new\s+Thread|Executor|AsyncTask|HandlerThread", src):
            err(r, "does network I/O in an Activity with no background thread: NetworkOnMainThreadException. Run it on new Thread(...) or an ExecutorService and post results with runOnUiThread")
        for mm in re.finditer(r"/storage/emulated/0|/sdcard/", src):
            warn("%s:%d" % (r, line_of(src, mm.start())), "writes to shared storage by path. Without All files access that fails on Android 11+; use getFilesDir()/getExternalFilesDir() or MediaStore")
            break
        if min_sdk < 26 and re.search(r"\bjava\.time\.", src):
            warn(r, "java.time needs API 26 but MIN_SDK is %d: NoClassDefFoundError on older phones. Use java.util.Calendar/SimpleDateFormat or set MIN_SDK=26" % min_sdk)
        for mm in re.finditer(r"\b(List|Set|Map)\.of\(|\.isBlank\(\)|\.strip\(\)|\.repeat\(\d|Files\.readString|String\.join", src):
            if mm.group(0).startswith("String.join"):
                continue
            warn("%s:%d" % (r, line_of(src, mm.start())), "%s is a Java 9+/11 API missing on older Android versions (NoSuchMethodError). Use Arrays.asList / trim().isEmpty() / a loop" % mm.group(0).rstrip("("))
            break
        for mm in re.finditer(r"(\w+)\.substring\(\s*0\s*,\s*(\d+)\s*\)", src):
            n = int(mm.group(2))
            if n > 1 and not re.search(r"%s\.length\(\)" % re.escape(mm.group(1)), src[max(0, mm.start() - 200):mm.start() + 200]):
                warn("%s:%d" % (r, line_of(src, mm.start())), "%s.substring(0, %d) without a length check throws StringIndexOutOfBoundsException on shorter strings" % (mm.group(1), n))
                break
        if re.search(r"protected\s+void\s+onResume\(\)", src) and re.search(r"finish\(\);\s*return;", src):
            warn(r, "onCreate can finish() early and return, but onResume() still uses fields set later in onCreate. Guard onResume with an isFinishing() / null check")

    # ---------- 8. Unfinished code that makes features silently do nothing ----------
    stub = re.compile(r"(//|/\*|\*)[^\n]*(TODO|FIXME|would go here|for now,? just|simulate (?:work|the)|placeholder|not implemented|stub)", re.I)
    for p in java_files:
        raw = read(p)
        for mm in stub.finditer(raw):
            warn("%s:%d" % (rel(root, p), line_of(raw, mm.start())), "unfinished code: \"%s\". The feature does nothing for the user; write the real logic or remove the feature" % mm.group(0).strip()[:90])
            break

    # ---------- 9. XML that needs a newer API than MIN_SDK ----------
    if min_sdk < 26:
        hits = [rel(root, p) for p in xml_files if re.search(r"android:(paddingVertical|paddingHorizontal|layout_marginVertical|layout_marginHorizontal)=", read(p))]
        if hits:
            warn(", ".join(hits[:6]) + (" and %d more" % (len(hits) - 6) if len(hits) > 6 else ""),
                 "paddingVertical/paddingHorizontal/marginVertical/marginHorizontal need API 26 and are ignored on older phones (MIN_SDK=%d). Use the four separate sides or set MIN_SDK=26" % min_sdk)

    for line in errors + warnings:
        print(line)
    print("apkcheck: %d error(s), %d warning(s)" % (len(errors), len(warnings)))
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
