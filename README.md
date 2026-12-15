# Mobile Agent

An AI agent that runs on your Android phone, plus a desktop version for Windows. You chat with it in plain language. It plans the work, uses tools, and builds things. It can make files, run commands, search the web, generate images and video, control the phone's screen, and build working Android apps (APKs) and PC games.

It runs on **your own models**: Ollama on your PC, any OpenAI-compatible server, or a small model that runs on the phone itself. Nothing goes to a paid cloud service unless you point it at one.

**Downloads:** see [Releases](../../releases). `MobileAgent-1.4.1.apk` is for Android 8.0 and up. `MobileAgent-Desktop-1.1.0.exe` is a single Windows exe that needs no install.

---

## Tested on

| | |
|---|---|
| GPU | NVIDIA GeForce RTX 4070, 12 GB VRAM |
| RAM | 32 GB |
| OS | Windows 11 |
| Model server | Ollama |
| Main test model | `qwen4:35b-a3b`. It's larger than 12 GB, so Ollama splits it between the GPU and system RAM. It still ran full agent tasks end to end. |

On this setup the agent wrote and ran code, built and signed an Android APK, and built, tested and packaged a pygame game as an .exe.

---

## Features

### Android app (1.4.1)

**Tabs:**
- Chat
- Image(needs ComfyUI installed)
- Video(needs ComfyUI installed)
- Library (Media and Files)
- Settings (General, MCP servers and Skills)

The background shows the lab room.

**Agent**
- Plans with a visible task list, runs tools step by step, and shows each tool call and its result.
- Works with models that have native tool calling and with models that don't. For models without it, tool calls written in the text (JSON, `<tool_call>` tags, Qwen3-Coder's format) are picked up automatically.
- Long chats are compacted so they fit the context window. Repeated tool calls are caught, and a run can be stopped or continued.
- Three approval modes:
  - **Ask for every change**
  - **Ask for risky actions** (the default): edits inside the workspace run freely, but shell commands, installs, deletes and anything outside the workspace ask first.
  - **Full autonomy**
- A floating bubble stays on top of other apps while the agent works in the background.
- Web pages and downloaded content are passed to the model marked as untrusted.

**Tools (about 55)**
- Files: read, write, edit, search, move, copy, delete, zip and unzip, download.
- Web: web search, fetch a page, HTTP requests.
- Shell, including a full Linux sandbox through **Termux**.
- Phone: device info, clipboard, notifications, open apps, files and links, install APKs.
- Screen control through the accessibility service: read the screen, tap, type, swipe, press keys, take screenshots. The agent can operate other apps.
- **ComfyUI** on your PC: text to image, image to video, and your own workflows. Two image workflows and the MiniMax video workflow come bundled.
- **MCP servers:** add remote MCP servers and their tools become agent tools.
- **Skills:** instruction packs (SKILL.md) that teach the agent a workflow. Bundled skills:
  - Android APK builder
  - Skill creator
  - MCP server creator
  - Web research
  - Unslop (design cleanup)

**Builds Android apps on the phone.** With Termux set up, the agent builds signed APKs on the device itself:
- Apps are Java + XML using the Android framework only. There is no AndroidX: the build chain doesn't include it, so apps use `android.app.Activity`.
- Every build runs a crash check first (missing classes, AndroidX imports, manifest problems).
- Each app gets a crash reporter, so a crash is saved and can be fixed on the next run.

**Offline model on the phone.** One tap downloads a Qwen3 model (0.6B, 1.7B or 4B) and runs it with llama.cpp in Termux. No PC needed.

### Desktop app (1.1.0)

The same agent as a Windows app in one exe. See [desktop/README.md](desktop/README.md).
- Connects to Ollama or any OpenAI-compatible endpoint.
- **Builds Android APKs on the PC.** It uses the JDK and Android SDK. If they're missing, a "Set up Android" button installs them. The app installs and launches the APK on a USB phone or emulator and reads its crash logs.
- **Builds PC games.** It uses Python and pygame. It runs an automatic play test that presses keys and catches crashes, then packages the game as a single .exe with PyInstaller.
- **Plays and fixes games with your mouse and keyboard.**
  - The agent sees the screen and plays the game itself: menus, movement, jumps, timed key combos.
  - It finds bugs by playing, fixes the code, then replays to confirm the fix.
  - Real-time games can be paused while the model thinks.
  - Text-only models get each screenshot described by a vision model.
  - It only clicks inside the chosen game window, and it stops the moment you move your mouse.
- **Same tabs as the phone:** Chat, Image, Video, Library (Media, Files) and Settings (General, MCP servers, Skills).
- **ComfyUI:** the Image and Video tabs, plus agent tools for images, image to video and your own workflows. It uses ComfyUI on the same PC (`http://127.0.0.1:8188`) or on another one.
- **MCP servers:** add servers by URL (Streamable HTTP or SSE) or by command (local stdio servers such as `npx …` or `uvx …`). The agent can also write its own server in Python.
- **Undo and attachments:** Undo on any step that changed files puts them back, as on the phone. Attach files with +, drag and drop, or paste.
- 55 tools. Its skills include an Android APK builder, a PC game builder and an MCP server creator.
- The UI runs on a local server that only accepts connections from this PC and needs a new random token on each launch.

---

## Connecting to Ollama

### Desktop app (Ollama on the same PC)
1. Install [Ollama](https://ollama.com) and pull a model, for example:
   ```
   ollama pull qwen4:35b-a3b
   ```
2. Open Mobile Agent and go to **Settings > Model**.
3. Choose **Ollama**. The URL is already `http://localhost:11434`.
4. Pick a model from the list. Each model's size is shown.

### Phone app (Ollama on your PC, phone on the same Wi-Fi)
By default Ollama only listens on the PC itself, so the phone can't reach it until you change that.

1. On the PC, set the environment variable `OLLAMA_HOST` to `0.0.0.0`: Easiest(In Ollama setting, expose ollama to the network)
   ```
   setx OLLAMA_HOST 0.0.0.0
   ```
   Then quit Ollama from the tray and start it again.
2. Allow port **11434** through Windows Firewall, for private networks.
3. Find the PC's IP address with `ipconfig`. It looks like `192.168.1.20`.
4. In the app, go to **Settings > Model**, choose **Ollama**, and enter `http://192.168.1.20:11434`. You can also type just the IP; the app adds `http://` and `:11434`.
5. The model list fills in once the phone can reach Ollama.

If it can't connect, the app shows these same steps in the error message.

### OpenAI-compatible servers
Choose **OpenAI-compatible** in Settings, then give the base URL and an API key if the server needs one. This works with:
- OpenAI
- OpenRouter
- LM Studio
- llama.cpp `llama-server`
- vLLM
- freellmapi
- Ollama's own `/v1` endpoint

`/v1` is added if you leave it out. An **auto** model option is always offered, for routers like freellmapi that pick a model themselves.

### Context window and model tips
- The agent's system prompt and tool list are large. Use a context window of **16K or more**. The desktop app uses 16384 by default with Ollama.
- Models trained for tool use work best: qwen4:35b-a3b, Qwen3 and Qwen2.5 instruct models, Llama 3.1.
- On a 12 GB card, models up to about 14B fit fully in VRAM and run fastest. 30–35B mixture-of-experts models such as `qwen4:35b-a3b` also work, but Ollama splits them between the GPU and system RAM, so they're slower.

### ComfyUI (Image and Video tabs)
Start ComfyUI on the PC with `--listen 0.0.0.0` and allow port **8188** in the firewall. Then enter `http://<PC-IP>:8188` in the Image tab.

---

## Building from source

### Android app (`app/`)
Kotlin + Jetpack Compose, package `com.mobileagent.app`, min SDK 26, target SDK 35. You need JDK 17:
```
./gradlew assembleRelease
```
Release signing reads `keystore.properties` from the project root. That file isn't in this repo; create your own:
```
storeFile=keystore/mobileagent-release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

### Desktop app (`desktop/`)
Python 3.13, pywebview and PyInstaller:
```
cd desktop
python -m venv .venv
.venv\Scripts\pip install pywebview pyinstaller
.venv\Scripts\python build.py
```
