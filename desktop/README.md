# Mobile Agent desktop

A standalone Windows app (one .exe, no install) with the same agent as the phone app, running on your PC.

**Run:** `output\MobileAgent-Desktop-1.1.0.exe`. It needs the Microsoft Edge WebView2 runtime, which comes with Windows 10 and 11.

## Models
In Settings > Model:
- **Ollama**: the URL (default `http://localhost:11434`). Models are listed with their size. Context window and thinking mode are set here too.
- **OpenAI-compatible**: any server with `/v1/chat/completions` (OpenAI, OpenRouter, LM Studio, llama.cpp, vLLM, freellmapi…). Give the base URL (with or without `/v1`) and the API key, if the server needs one. `auto` is always offered, for routers like freellmapi.

Models without native tool calling switch to text tool calls automatically. Tool calls a model writes into its text are picked up too, including JSON, `<tool_call>` tags and Qwen3-Coder's `<function=…>` format.

## Build tools
Settings > Build tools shows what is installed.
- **Android APKs**: needs a JDK and the Android SDK (build-tools, a platform, platform-tools). If they are missing, **Set up Android** installs them. Clicking it accepts the Android SDK and Temurin licenses. Apps are Java + XML and use only the Android framework: no AndroidX, the same as the phone build chain. Every build runs the crash checks (apkcheck) first. `android_install` / `android_logs` test the app on a USB phone or an emulator.
- **PC games**: Python + pygame, packaged with PyInstaller into one .exe. **Set up PC games** (or the agent's `game_doctor fix=true`) creates a private environment in `%APPDATA%\MobileAgent\gamebuild-venv`.

## Playing and fixing games with the mouse and keyboard
The agent can see the screen and use your mouse and keyboard, so it can play-test a game for real. It opens the game, plays it, spots what's broken, fixes the code, and plays again to check the fix.
- **Tools:**
  - `window_focus` picks the window (the pid from `game_run`, or part of its title).
  - `screen_look` takes screenshots, including a short burst to see movement.
  - Input: `mouse_click`, `mouse_move`, `mouse_drag`, `mouse_scroll`, `key_press`, `type_text`, and `input_sequence` for timed inputs such as holding right for 500 ms and then jumping.
  - Each action returns a fresh screenshot.
- **Real-time games:**
  - Use `window_focus` with `pause_key` (for example `p`).
  - The game then runs only while the agent's inputs play, and stays paused while the model thinks.
- **Vision:**
  - A model that can see images, such as qwen3.6, qwen4, Qwen2.5-VL or GPT-4o, gets the screenshots directly.
  - A text-only model such as qwen3-coder gets a written description of each screenshot from a vision model, with coordinates. The app picks an installed vision model automatically, or you choose one in Settings > Agent > Vision model.
  - If you have no vision model: `ollama pull qwen2.5vl:7b`.
- **Safety:**
  - Turn it on or off in Settings > Agent.
  - The agent asks once per task before it takes the mouse and keyboard (unless approvals are off).
  - Clicks can only land inside the chosen window. Keys are sent only while that window is in front.
  - **Move your mouse and the agent stops at once.** Pushing the mouse into the top-left corner of the screen also stops it.
  - Held keys are always released when it stops.
- Screenshots are saved in `%APPDATA%\MobileAgent\shots`. They appear in the chat under each tool call; click one to enlarge it.

## ComfyUI (Image and Video tabs)
The Image and Video tabs work like the phone app's. They use the same bundled workflows: Krea 2 and Ming Image for images, MiniMax for image to video.
- ComfyUI on this PC: the default address `http://127.0.0.1:8188` works.
- ComfyUI on another PC: start it with `--listen 0.0.0.0` and allow port 8188 in that PC's firewall.
- Set the address, test it and import more workflows (API format JSON) in **Settings > MCP servers > ComfyUI**.
- Results are saved in `<workspace>/comfyui/output` and show in the chat and the Library.

## MCP servers
**Settings > MCP servers > Add server** accepts:
- a URL: Streamable HTTP (`…/mcp`) or the older SSE (`…/sse`), with an optional header for an API key;
- a command: a local stdio server, for example `npx -y @modelcontextprotocol/server-filesystem C:\Users\me\Documents`. Environment variables go in their own box.

Each server's tools become agent tools named `mcp_<server>__<tool>`. Servers reconnect when the app starts.
To have the agent build its own server, ask for example "create an MCP server that tracks my expenses". It copies a standard-library Python template to `<workspace>/mcp/<name>/server.py`, tests it with `--selftest` and adds it.
Logs from command servers are in `%APPDATA%\MobileAgent\mcp-logs`.

## Undo and attachments
- Every tool step that changed files (write, edit, delete, download, extract, new project) has an **Undo** button in the chat. It restores those files, and every later change in the chat, to how they were before. Files the agent created are deleted. Changes made by `run_command` or programs the agent started are not covered. Backups are kept for 14 days in `%APPDATA%\MobileAgent\checkpoints`.
- Attach files to a message with the **+** button, by dropping them on the chat or by pasting. They are saved to `<workspace>\inbox`.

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
