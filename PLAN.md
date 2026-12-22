# NRO Cloud Controller: implementation notes

## Runtime

- Docker runs Ubuntu 22.04, OpenJDK 8 JRE, MicroEmulator 2.0.4, Xvfb, Flask/Gunicorn (`gthread`, `--threads 24 --timeout 0`), `flask-sock`, and Supervisor.
- Xvfb is `240×384×24`: the `240×360` game canvas plus the emulator's `24 px` menu area. Screenshot capture crops the menu area and returns the `240×360` canvas.
- `GameBridgeAgent` (`-javaagent` compiled to Java 8 bytecode `bridge.jar`) exposes an HTTP/1.1 Keep-Alive loopback API on `127.0.0.1:28888` for direct JVM input, reusable framebuffer JPEG capture with 64-bit pixel delta `304 Not Modified`, AutoFarm/Xmap control, and live character/SKH/skill telemetry.
- Supervisor owns Xvfb, emulator, and web process lifecycles. Gunicorn uses one worker because game input, framebuffer operations, and `FrameBroadcaster` share one X display and JVM instance.
- `PORT` is inherited from the environment, defaulting to `8080`. Hugging Face Spaces can set it to `7860`.

## Streaming and Low-Latency Controls

- Primary transport is bidirectional WebSocket `/ws/control` backed by a single-producer `FrameBroadcaster` (adaptive up to 20 FPS when active, throttled to 4 FPS when screen is idle > 1.5s, 0% CPU when paused or no subscribers) and `ack`-based flow control so stale frames are dropped rather than queued.
- Automatic fallbacks remain available via `/api/stream` (MJPEG) and `/api/screenshot` (WebP/JPEG polling).
- Hold-to-move keys (`key_down`/`key_up`) and touch drag (`pointer_down`/`pointer_drag`/`pointer_up`) dispatch directly into `DisplayAccess` / `nro.cr` without blocking sleeps, guarded by a 3.5s auto-release safety reaper (`TASK_INPUT_REAPER`) and automatic `release_all` on WebSocket disconnect, window blur, or tab hide.

## Authentication, Notifications, and Data

- No default password is accepted. Set `ADMIN_PASSWORD` to at least 12 characters for first login; use `SESSION_SECRET` for a stable session key.
- After credentials are changed in the dashboard, the PBKDF2 password hash is saved to `/data/security_config.json` and takes precedence over the environment password.
- The authenticated browser session is carried by an `HttpOnly`, `SameSite=Lax` cookie. WebSocket `/ws/control` enforces authentication, `Sec-Fetch-Site`/`Origin` host matching, and per-session `csrf` token validation before upgrade.
- Failed login and PIN attempts (headers, JSON, or form payloads) are limited in memory to five attempts per remote address in a rolling five-minute window. Forwarded client-IP headers are not trusted automatically.
- Saved multi-account profiles are encrypted (`enc:v1:`) at rest using a local key under `/data/.profile_key`; Telegram/Discord alerts validate webhook hosts and use `Counter` multiset diffing for duplicate SKH drops.
- Uploads are limited to 64 MB, must be ZIP/JAR files, and replace the active ROM atomically. Uploaded ROMs are saved under `/data/roms/NRO.jar` unless `ROM_FILE` is set.
- Mount persistent storage at `/data` to retain uploaded ROMs, RMS saves, AutoFarm state, notification settings, encrypted profiles, and changed credentials across container replacement.

## Dashboard behavior

- Canvas rendering (`createImageBitmap`) and status polling pause and release held controls when the document is hidden or blurred, and resume when it becomes visible.
- `/health` returns `OK` without accessing X11; `/health/detailed` reports emulator, bridge, Xvfb, and cgroup RAM metrics.
- Keep X11 input injection behind authenticated routes and keep command arguments as arrays rather than shell strings.
