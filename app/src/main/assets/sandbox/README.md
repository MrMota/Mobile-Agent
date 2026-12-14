# Mobile Agent sandbox

Termux is the agent's Linux sandbox. One-time setup:

1. Install **Termux** from F-Droid or GitHub (the Play Store version is outdated).
2. Open Termux and paste the first-time command from Mobile Agent > Settings > Termux sandbox
   (it grants storage access and sets `allow-external-apps=true`).
3. In Mobile Agent, grant the "Run commands in Termux" permission, then tap **Install build tools**
   (runs `setup-termux.sh`).

Then ask the agent things like "build me an APK of a tip calculator app" — it uses `apkbuild`:

    apkbuild init  <dir> <package.name> "App Name"
    apkbuild build <dir>      # -> <dir>/build/<AppName>.apk

The agent can install the result with the install_apk tool.
