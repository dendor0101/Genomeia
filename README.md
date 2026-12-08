# Genomeia

A sim game about evolution and creating living organisms. Build a creature cell by cell
in the genome editor (bones, muscles, neurons, sensors), release it into the world and
watch it move, eat, survive and break apart under real soft-body physics.

Play: [itch.io](https://genomeia-project.itch.io/genomeia) · Community: [Discord (EN)](https://discord.com/invite/HRajjtbENs) · [Telegram (RU)](https://t.me/genomeia) · [YouTube](https://www.youtube.com/@Genomeia-project) · [TikTok](https://www.tiktok.com/@genomeia)

Status: **alpha**. Things change fast, and saves and genomes may break between versions.

## Platforms
Desktop (Windows/Linux/macOS, `lwjgl3`), Android, iOS (`ios-moe`), Web (`teavm`).

## Building
Requires JDK 21.

    ./gradlew --no-daemon :lwjgl3:run          # run the desktop game
    ./gradlew :lwjgl3:jar                      # build a runnable jar
    ./gradlew :android:assembleDebug           # Android APK
    ./gradlew :teavm:buildRelease              # web build

## Project layout
- `core` – simulation, genome editor, commands, UI
- `render` – everything that talks to the GPU (shaders in `assets/shaders`)
- `threads` – multithreading (worker pool, simulation thread)
- `lwjgl3`, `android`, `ios-moe`, `teavm` – platform launchers
- `docs/` – design notes (physics, web build, file formats, MCP)

## AI assistant (MCP)
The desktop game can be driven by Claude Code / Codex through MCP: see [docs/genome-mcp.md](docs/genome-mcp.md).

## License
GPL-3.0. Forks and mods must stay open source under the same license.
