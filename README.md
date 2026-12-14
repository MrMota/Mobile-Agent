# Mobile Agent

An AI agent app that runs on Android, with a desktop (Windows) version. It talks to Ollama or any OpenAI-compatible endpoint, and it can build Android APKs and PC games.

Download the APK and the Windows exe from the **Releases** page.

## Android app (`app/`)

Kotlin + Jetpack Compose. Package `com.mobileagent.app`, min SDK 26.

Build a signed release APK (JDK 17):

```
./gradlew assembleRelease
```

Signing needs a `keystore.properties` file in the project root, which is not in this repo:

```
storeFile=keystore/mobileagent-release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

## Desktop app (`desktop/`)

Python 3.13 + pywebview, packaged as a single exe with PyInstaller. See [desktop/README.md](desktop/README.md).
