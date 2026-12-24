#!/bin/bash
set -e

# Keep MicroEmulator configuration and RMS data on persistent /data volume,
# falling back cleanly to /tmp when /data is read-only or unavailable.
EMU_HOME="${MICROEMULATOR_HOME:-/data/.microemulator}"
if ! mkdir -p "$EMU_HOME" 2>/dev/null || [ ! -w "$EMU_HOME" ]; then
    echo "[EMU] WARNING: $EMU_HOME is not writable; falling back to /tmp/nro-data/.microemulator" >&2
    EMU_HOME="/tmp/nro-data/.microemulator"
    mkdir -p "$EMU_HOME"
fi
EMU_USER_HOME="$(dirname "$EMU_HOME")"

if [ -d "/root/.microemulator" ] && [ ! -L "/root/.microemulator" ]; then
    cp -rn /root/.microemulator/. "$EMU_HOME/" 2>/dev/null || true
fi
if [ -f "/app/config2.xml" ]; then
    cp -f /app/config2.xml "$EMU_HOME/config2.xml" 2>/dev/null || true
fi
export HOME="$EMU_USER_HOME"
export MICROEMULATOR_HOME="$EMU_HOME"

echo "[EMU] Waiting for Xvfb :1..."
for i in $(seq 1 50); do
    if [ -e "/tmp/.X11-unix/X1" ]; then
        break
    fi
    sleep 0.2
done

if [ ! -e "/tmp/.X11-unix/X1" ]; then
    if ! pgrep -f "Xvfb :1" >/dev/null 2>&1; then
        echo "[EMU] Cleaning stale X1 lock and starting fallback Xvfb :1..."
        rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 2>/dev/null || true
        /usr/bin/Xvfb :1 -screen 0 240x384x24 -ac -nolisten tcp >/dev/null 2>&1 &
    fi
    for i in $(seq 1 25); do
        if [ -e "/tmp/.X11-unix/X1" ]; then
            break
        fi
        sleep 0.2
    done
fi

if [ ! -e "/tmp/.X11-unix/X1" ]; then
    echo "[EMU] ERROR: Xvfb :1 socket /tmp/.X11-unix/X1 did not become ready in time." >&2
    exit 1
fi

export DISPLAY=:1
JAR_FILE="${ROM_FILE:-/data/roms/NRO.jar}"
if [ ! -f "$JAR_FILE" ] && [ -f "/app/roms/NRO.jar" ]; then
    JAR_FILE="/app/roms/NRO.jar"
fi

setxkbmap -display :1 -layout us 2>/dev/null || true

# Locate precompiled Java 8 GameBridgeAgent jar
AGENT_JAR=""
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
for bpath in \
    "/app/bridge.jar" \
    "/app/scripts/bridge.jar" \
    "$SCRIPT_DIR/../bridge.jar" \
    "$SCRIPT_DIR/bridge.jar" \
    "./bridge.jar" \
    "./scripts/bridge.jar" \
    "/data/bridge.jar"; do
    if [ -f "$bpath" ]; then
        echo "[EMU] Loading GameBridgeAgent from $bpath"
        AGENT_JAR="$bpath"
        break
    fi
done

if [ -z "$AGENT_JAR" ]; then
    echo "[EMU] WARNING: bridge.jar not found in any standard directory! GameBridge HTTP API will not start." >&2
fi

JAVA_XMX="${JAVA_XMX:-220m}"
JAVA_XMS="${JAVA_XMS:-64m}"
JAVA_OPTS=(
    "-Xmx${JAVA_XMX}"
    "-Xms${JAVA_XMS}"
    "-XX:+UseSerialGC"
    "-XX:TieredStopAtLevel=1"
    "-XX:MaxMetaspaceSize=96m"
    "-Xss512k"
    "-XX:MinHeapFreeRatio=15"
    "-XX:MaxHeapFreeRatio=35"
    "-Duser.home=${EMU_USER_HOME}"
    "-Dsun.java2d.opengl=false"
    "-Dsun.java2d.pmoffscreen=false"
    "-Dsun.java2d.xrender=false"
)
if [ -n "$AGENT_JAR" ]; then
    JAVA_OPTS+=("-javaagent:${AGENT_JAR}")
fi

if [ -f "$JAR_FILE" ]; then
    # Auto-confirm Launcher Start in case MicroEmulator stops at the MIDlet selection screen.
    # Tracks EMU_PID (which becomes the exec'd Java process) so the helper exits immediately if Java stops.
    EMU_PID="$$"
    (
        set +e
        sleep 2
        for i in $(seq 1 45); do
            kill -0 "$EMU_PID" 2>/dev/null || break
            sleep 1
            kill -0 "$EMU_PID" 2>/dev/null || break

            STATUS_JSON="$(curl -s -m 1 http://127.0.0.1:28888/api/game/status 2>/dev/null || true)"
            if printf '%s' "$STATUS_JSON" | grep -Eq '"midlet_loaded"[[:space:]]*:[[:space:]]*true'; then
                break
            fi

            if [ -n "$STATUS_JSON" ]; then
                # Let GameBridgeAgent handle EDT launch cleanly; never spam Return while bridge is online.
                if printf '%s' "$STATUS_JSON" | grep -Eq '"launch_in_progress"[[:space:]]*:[[:space:]]*true'; then
                    continue
                fi
                curl -s -m 1 http://127.0.0.1:28888/api/game/auto_launch >/dev/null 2>&1 || true
                continue
            fi

            # Only fall back to X11 Return if GameBridgeAgent HTTP API is completely unreachable.
            # Never send F2 (Right Softkey) blindly because in DragonBoy F2 triggers Exit (notifyDestroyed).
            if [ "$i" -ge 15 ] && command -v xdotool >/dev/null 2>&1; then
                WID="$(DISPLAY=:1 xdotool search --onlyvisible --name "MicroEmulator" 2>/dev/null | tail -n 1)"
                if [ -z "$WID" ]; then
                    WID="$(DISPLAY=:1 xdotool search --onlyvisible --class "org-microemu-app-Main" 2>/dev/null | tail -n 1)"
                fi
                if [ -n "$WID" ]; then
                    DISPLAY=:1 xdotool windowfocus "$WID" 2>/dev/null || true
                    DISPLAY=:1 xdotool key Return 2>/dev/null || true
                fi
            fi
        done
    ) &

    # Hide floating red/yellow circular shortcut button icons (x1/button/btn_*.png) without modifying the source ROM.
    # Set HIDE_MOD_BUTTONS=0 to restore them.
    if [ "${HIDE_MOD_BUTTONS:-1}" = "1" ] && command -v python3 >/dev/null 2>&1; then
        PATCHED_JAR="/tmp/nro_run.jar"
        if python3 - "$JAR_FILE" "$PATCHED_JAR" <<'PYEOF'
import os, struct, sys, zipfile, zlib

src, dst = sys.argv[1], sys.argv[2]
tmp_dst = f"{dst}.{os.getpid()}.tmp"
def make_chunk(chunk_type, data):
    return struct.pack(">I", len(data)) + chunk_type + data + struct.pack(">I", zlib.crc32(chunk_type + data) & 0xFFFFFFFF)

ihdr = struct.pack(">IIBBBBB", 1, 1, 8, 6, 0, 0, 0) # 1x1 8-bit RGBA
idat = zlib.compress(b"\x00\x00\x00\x00\x00")        # filter 0 + transparent pixel
transparent_png = b"\x89PNG\r\n\x1a\n" + make_chunk(b"IHDR", ihdr) + make_chunk(b"IDAT", idat) + make_chunk(b"IEND", b"")

targets = {
    "x1/button/btn_B.png", "x1/button/btn_C.png", "x1/button/btn_G.png",
    "x1/button/btn_J.png", "x1/button/btn_K.png", "x1/button/btn_L.png",
    "x1/button/btn_P.png", "x1/button/btn_S.png", "x1/button/btn_X.png",
    "x1/button/btn_Z.png",
}
replaced = 0
try:
    with zipfile.ZipFile(src, "r") as zin, zipfile.ZipFile(tmp_dst, "w") as zout:
        for info in zin.infolist():
            out_info = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            out_info.compress_type = info.compress_type
            out_info.external_attr = info.external_attr
            if info.filename in targets:
                data = transparent_png
                replaced += 1
            else:
                data = zin.read(info.filename)
            zout.writestr(out_info, data)
    if replaced == 0:
        os.unlink(tmp_dst)
        sys.exit(2)
    os.replace(tmp_dst, dst)
except Exception:
    if os.path.exists(tmp_dst):
        try:
            os.unlink(tmp_dst)
        except OSError:
            pass
    raise
print(f"[EMU] Hidden {replaced} floating shortcut button icon(s) -> {dst}")
PYEOF
        then
            JAR_FILE="$PATCHED_JAR"
        else
            rm -f "$PATCHED_JAR" 2>/dev/null || true
        fi
    fi

    echo "[EMU] Starting game ROM: $JAR_FILE"
    exec java "${JAVA_OPTS[@]}" -jar /app/microemulator.jar --rms file "$JAR_FILE"
fi

echo "[EMU] No ROM found at $JAR_FILE; starting MicroEmulator launcher."
exec java "${JAVA_OPTS[@]}" -jar /app/microemulator.jar --rms file
