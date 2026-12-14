---
name: pc-game-builder
description: Use when the user wants a PC game (Windows) made, fixed or packaged. Builds a complete pygame game in Python, crash-tests it headless, lets the user play it, and packages it as one standalone .exe.
---

# Build a PC game

Games are Python 3 + pygame, packaged with PyInstaller into a single Windows `.exe` that runs without Python.
The tools: `game_doctor`, `game_new_project`, `game_test`, `game_run`, `game_package`.

## 1. Check the toolchain (once per session)
Call `game_doctor`. If it says NOT READY and Python is installed, call `game_doctor(fix=true)` (creates the build
environment and installs pygame and PyInstaller, a few minutes). If Python is missing, ask the user to click
Settings > Build tools > **Set up PC games**.

## 2. Design before code
Write down (in your plan, briefly): the core loop in one sentence, controls, win/lose conditions, how difficulty
rises, and what makes it feel good (feedback on every action: particles, screen shake, sound, score popups).
Pick one strong visual style and a small palette. Keep the first version small and fun; add content after.

## 3. Create the project
`game_new_project(dir="games/<Name>", name="<Title>")` writes a playable starter:
- `main.py`: a `Game` class with scenes (menu, play, pause, game over), a fixed 960x540 canvas that scales to the
  window (`pygame.SCALED | pygame.RESIZABLE`), delta-time movement, particles, screen shake, generated sound
  effects (no sound files needed), a high score saved in `%APPDATA%/<Title>/save.json`, and `resource_path()`
  for files in `assets/` (works in the .exe).
- `game.json` (name, version) and `assets/`.
Replace the starter gameplay with the real game; keep the structure and the test hooks.

## 4. Write the game
- Movement uses `dt` (seconds) so speed is the same at any frame rate. Clamp `dt` (the starter caps it at 1/20).
- Load images and fonts once at start, through `resource_path("assets/...")`. Never use absolute paths.
- Keep every scene reachable: Enter/click starts, Esc pauses or quits, game over offers a restart.
- Art without files: draw with `pygame.draw` (shapes, gradients via lines), or generate surfaces at start.
- Keep the test hooks working: `MA_SMOKE_SECONDS` must quit cleanly with exit code 0, and `MA_AUTOPLAY=1` must
  start a game and make the player act (move toward goals, shoot, jump) so the main loop really runs.
- Split into modules (`entities.py`, `levels.py`) when `main.py` grows past ~600 lines.

## 5. Test (required)
1. `game_test(dir=...)` runs it headless for a few seconds while pressing keys and clicking. It must print PASSED. On FAILED, read the traceback, fix the
   first error in your code, and test again.
2. `game_run(dir=...)` opens the window so the user can play. Ask them how it feels and what to change.
3. After changes, `game_test` again.

## 6. Package
`game_package(dir=...)` builds `<dir>/dist/<Name>.exe` (one file, no console window, includes `assets/` and
`game.json`). For an icon, put `icon.ico` in the project folder first. Start the exe once with `start_process`
and check `process_status` shows it running (no traceback), then `stop_process`.

## 7. Report
Say what the game is and how to play, the full path of the .exe, and what could come next.

## Other kinds of game
- Browser game: a single `index.html` with a `<canvas>` and plain JavaScript; open it with `open_path`.
- Android game: use the android-apk-builder skill (a custom `View` with `onDraw`).
