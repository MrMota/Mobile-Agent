# Mobile Agent desktop

A standalone Windows app (one .exe, no install) with the same agent as the phone app, running on your PC.

**Run:** `output\MobileAgent-Desktop-1.0.0.exe`. It needs the Microsoft Edge WebView2 runtime, which comes with Windows 10 and 11.

## Models
In Settings > Model:
- **Ollama**: the URL (default `http://localhost:11434`). Models are listed with their size. Context window and thinking mode are set here too.
- **OpenAI-compatible**: any server with `/v1/chat/completions` (OpenAI, OpenRouter, LM Studio, llama.cpp, vLLM, freellmapi…). Give the base URL (with or without `/v1`) and the API key, if the server needs one. `auto` is always offered, for routers like freellmapi.

Models without native tool calling switch to text tool calls automatically. Tool calls a model writes into its text are picked up too, including JSON, `<tool_call>` tags and Qwen3-Coder's `<function=…>` format.

## Build tools
Settings > Build tools shows what is installed.
- **Android APKs**: needs a JDK and the Android SDK (build-tools, a platform, platform-tools). If they are missing, **Set up Android** installs them. Clicking it accepts the Android SDK and Temurin licenses. Apps are Java + XML and use only the Android framework: no AndroidX, the same as the phone build chain. Every build runs the crash checks (apkcheck) first. `android_install` / `android_logs` test the app on a USB phone or an emulator.
- **PC games**: Python + pygame, packaged with PyInstaller into one .exe. **Set up PC games** (or the agent's `game_doctor fix=true`) creates a private environment in `%APPDATA%\MobileAgent\gamebuild-venv`.

## Where things are
- Workspace (the agent's files, projects, skills): `%USERPROFILE%\MobileAgent` (changeable in Settings)
- Settings and chats: `%APPDATA%\MobileAgent`
- APK signing key (debug): `%APPDATA%\MobileAgent\debug.jks`

## Safety
- The UI server listens only on 127.0.0.1, checks the Host header, and needs a random token issued for each launch.
- Approvals default to asking before commands, installs and builds, and before writes outside the workspace.
- Web content goes to the model marked as untrusted.
- Deleting moves files to the Recycle Bin.

## Build from source
```
cd desktop
python -m venv .venv
.venv\Scripts\pip install pywebview pyinstaller
.venv\Scripts\python build.py
```
The exe goes to `output\`. To run without packaging: `.venv\Scripts\python run.py`.
