import os
import io
import math
import time
import socket
import shutil
import base64
import collections
import http.client
import subprocess
import threading
import json
import hmac
import hashlib
import secrets
import struct
import tempfile
import zipfile
import urllib.error
import urllib.parse
import urllib.request
from datetime import timedelta
from flask import Flask, render_template, request, Response, jsonify, session, redirect, url_for
from PIL import Image, ImageGrab

try:
    from flask_sock import Sock
except ImportError:
    Sock = None

os.environ.setdefault("DISPLAY", ":1")
SERVER_START_TIME = time.time()
ROM_FILE = os.path.abspath(os.environ.get("ROM_FILE", "/data/roms/NRO.jar"))
BRIDGE_HOST = "127.0.0.1"
BRIDGE_PORT = 28888
MAX_SERVER_NUM = 50

# Y offset for cropping out the MicroEmulator window menu bar
MENU_BAR_OFFSET = 24
SCREEN_WIDTH = 240
SCREEN_HEIGHT = 360

def _resolve_persistent_path(env_key, filename):
    custom = (os.environ.get(env_key) or "").strip()
    if custom:
        return custom
    if os.path.exists("/data") and os.access("/data", os.W_OK):
        return os.path.join("/data", filename)
    return os.path.abspath(filename)

app = Flask(__name__)
app.secret_key = (os.environ.get("SESSION_SECRET") or "").strip() or secrets.token_hex(32)
app.permanent_session_lifetime = timedelta(days=14)
app.config['SESSION_COOKIE_HTTPONLY'] = True
app.config['SESSION_COOKIE_SAMESITE'] = 'Lax'
app.config['SESSION_COOKIE_SECURE'] = os.environ.get("SESSION_COOKIE_SECURE", "0").lower() in ("1", "true", "yes")
app.config['MAX_CONTENT_LENGTH'] = 64 * 1024 * 1024
app.config['SOCK_SERVER_OPTIONS'] = {'max_message_size': 16384, 'ping_interval': 25}
sock = Sock(app) if Sock is not None else None

x11_lock = threading.RLock()
restart_lock = threading.Lock()
login_attempts_lock = threading.Lock()
security_config_lock = threading.Lock()
notify_config_lock = threading.Lock()
profiles_lock = threading.RLock()

# Screenshot cache — tránh chụp lại mỗi request khi nhiều tab mở cùng lúc
_screenshot_cache: dict = {}  # keyed by fmt: {"jpeg": {"ts": 0.0, "data": bytes}}
_screenshot_cache_lock = threading.Lock()
_screenshot_capture_lock = threading.Lock()
_screenshot_cache_gen = 0

def invalidate_screenshot_cache():
    global _screenshot_cache_gen
    with _screenshot_cache_lock:
        _screenshot_cache.clear()
        _screenshot_cache_gen += 1

def get_json_dict(req=None):
    target = req if req is not None else request
    data = target.get_json(silent=True)
    return data if isinstance(data, dict) else {}

def _atomic_write_json(filepath, payload, mode=0o600, prefix="cfg-", ensure_ascii=True):
    temp_path = None
    try:
        target_dir = os.path.dirname(filepath) or "."
        os.makedirs(target_dir, exist_ok=True)
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", dir=target_dir, prefix=prefix, suffix=".tmp", delete=False
        ) as f:
            temp_path = f.name
            json.dump(payload, f, ensure_ascii=ensure_ascii, indent=2)
            f.flush()
            try:
                os.fsync(f.fileno())
            except OSError:
                pass
        if os.name == "posix" and mode is not None:
            try:
                os.chmod(temp_path, mode)
            except OSError:
                pass
        os.replace(temp_path, filepath)
        temp_path = None
        return True
    finally:
        if temp_path and os.path.exists(temp_path):
            try:
                os.unlink(temp_path)
            except OSError:
                pass

def _atomic_write_bytes(filepath, raw_bytes, mode=None, prefix="bin-"):
    temp_path = None
    try:
        target_dir = os.path.dirname(filepath) or "."
        os.makedirs(target_dir, exist_ok=True)
        with tempfile.NamedTemporaryFile(
            mode="wb", dir=target_dir, prefix=prefix, suffix=".tmp", delete=False
        ) as f:
            temp_path = f.name
            f.write(raw_bytes)
            f.flush()
            try:
                os.fsync(f.fileno())
            except OSError:
                pass
        if os.name == "posix" and mode is not None:
            try:
                os.chmod(temp_path, mode)
            except OSError:
                pass
        os.replace(temp_path, filepath)
        temp_path = None
    finally:
        if temp_path and os.path.exists(temp_path):
            try:
                os.unlink(temp_path)
            except OSError:
                pass

def safe_run(cmd, timeout=3):
    try:
        return subprocess.run(cmd, timeout=timeout, check=False)
    except subprocess.TimeoutExpired:
        print(f"[TIMEOUT] Lệnh timed out (được bỏ qua an toàn): {cmd}")
        return None
    except Exception as e:
        print(f"[ERROR] Lỗi thực thi lệnh {cmd}: {e}")
        return None

def _x11_grab_frame():
    """Chỉ chụp vùng màn hình Xvfb trên POSIX (hoặc khi bật FORCE_IMAGEGRAB=1 cho kiểm thử), tránh chụp nhầm màn hình Desktop Windows."""
    if os.name == "posix" or os.environ.get("FORCE_IMAGEGRAB") == "1":
        with x11_lock:
            return ImageGrab.grab(bbox=(0, MENU_BAR_OFFSET, SCREEN_WIDTH, MENU_BAR_OFFSET + SCREEN_HEIGHT))
    return None

def _grab_game_frame_rgb():
    """Chụp khung hình 240x360 dạng PIL RGB Image: ưu tiên X11 (nếu không đen), fallback sang Bridge JVM framebuffer."""
    try:
        raw_im = _x11_grab_frame()
        if raw_im is not None:
            try:
                rgb_im = raw_im.convert('RGB')
            finally:
                raw_im.close()
            if rgb_im.getextrema() != ((0, 0), (0, 0), (0, 0)):
                return rgb_im
            rgb_im.close()
    except Exception:
        pass

    try:
        req = urllib.request.Request("http://127.0.0.1:28888/api/game/screenshot", headers={"User-Agent": "NRO-Server"})
        with urllib.request.urlopen(req, timeout=1.5) as resp:
            if resp.status == 200:
                data = resp.read()
                if data and len(data) > 200:
                    with Image.open(io.BytesIO(data)) as im_src:
                        return im_src.convert('RGB')
    except Exception:
        pass
    return None

def _is_orange_btn(rgb):
    r, g, b = rgb[:3]
    return r > 180 and 100 < g < 185 and b < 90

def _is_launcher_screen(im):
    """Phát hiện màn hình Launcher trắng của MicroEmulator."""
    if im is None or im.width < 121 or im.height < 181:
        return False
    p_top = im.getpixel((10, 10))[:3]
    p_mid = im.getpixel((120, 180))[:3]
    return p_top == (255, 255, 255) and p_mid == (255, 255, 255)

def _is_download_data_screen(im):
    """Phát hiện màn hình 'Vui lòng tải dữ liệu để chơi' (nền đen + nút cam ở y~229..243, không có nút ở y=144/158)."""
    if im is None or im.width < 221 or im.height < 245:
        return False
    bg_l = im.getpixel((20, 20))[:3]
    bg_r = im.getpixel((220, 20))[:3]
    if max(bg_l) > 35 or max(bg_r) > 35:
        return False
    if _is_orange_btn(im.getpixel((120, 144))) or _is_orange_btn(im.getpixel((120, 158))):
        return False
    dl_pts = [(119, 229), (145, 234), (119, 243)]
    return sum(1 for pt in dl_pts if _is_orange_btn(im.getpixel(pt))) >= 2

def _trigger_launcher_start():
    """Khởi chạy MIDlet từ MicroEmulator Launcher ưu tiên qua Bridge (tránh click chuột / gửi Return trùng gây NPE)."""
    try:
        res = bridge_call("http://127.0.0.1:28888/api/game/auto_launch", timeout=1.5, retries=1)
        if isinstance(res, dict):
            if res.get("launched") or res.get("midlet_loaded") or res.get("launch_in_progress") or res.get("restarting_jvm"):
                invalidate_screenshot_cache()
                return True
            # Bridge is online and actively managing Launcher state; do not inject blind X11 Return.
            return False
    except Exception:
        pass
    if os.name == "posix":
        with x11_lock:
            focus_game_window()
            safe_run(["xdotool", "key", "Return"], timeout=1)
        invalidate_screenshot_cache()
        return True
    return False

def _click_game_point(x, y, also_return=False, also_space=False):
    """Click a 240x360 canvas point via Bridge first, falling back to X11 on POSIX."""
    cx = max(0, min(SCREEN_WIDTH - 1, int(round(x))))
    cy = max(0, min(SCREEN_HEIGHT - 1, int(round(y))))
    try:
        res = bridge_call(f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/input_click?x={cx}&y={cy}", timeout=1.5, retries=1)
        if res and res.get("status") == "ok":
            if also_return:
                try:
                    bridge_call(f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/input_key?key=Return", timeout=1.0, retries=1)
                except Exception:
                    pass
            if also_space:
                try:
                    bridge_call(f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/input_key?key=space", timeout=1.0, retries=1)
                except Exception:
                    pass
            invalidate_screenshot_cache()
            return True
    except Exception:
        pass
    if os.name == "posix":
        with x11_lock:
            wid = focus_game_window()
            cmd = ["xdotool", "mousemove", str(cx), str(cy + MENU_BAR_OFFSET), "click", "1"]
            if wid:
                cmd = ["xdotool", "mousemove", "--window", wid, str(cx), str(cy + MENU_BAR_OFFSET), "click", "1"]
            safe_run(cmd, timeout=2)
            if also_return:
                safe_run(["xdotool", "key", "Return"], timeout=1)
            if also_space:
                safe_run(["xdotool", "key", "space"], timeout=1)
        invalidate_screenshot_cache()
        return True
    return False

def _trigger_download_data_click():
    """Bấm nút 'Tải dữ liệu' tại (120, 234) ưu tiên qua Bridge, fallback X11."""
    try:
        res = bridge_call(f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/input_click?x=120&y=234", timeout=1.5, retries=1)
        if res and res.get("status") == "ok":
            invalidate_screenshot_cache()
            return True
    except Exception:
        pass
    if os.name == "posix":
        with x11_lock:
            focus_game_window()
            safe_run(["xdotool", "mousemove", "120", str(234 + MENU_BAR_OFFSET), "click", "1"], timeout=1)
            safe_run(["xdotool", "key", "Return"], timeout=1)
        invalidate_screenshot_cache()
        return True
    return False

def _is_emulator_process_running():
    if os.name != "posix":
        return False
    for pattern in ("microemulator", "start_emu.sh"):
        try:
            p = subprocess.run(["pgrep", "-f", pattern], capture_output=True, text=True, timeout=2)
            if p.returncode == 0:
                return True
        except Exception:
            pass
    return False

def is_emulator_running():
    st = get_bridge_status()
    if st and st.get("bridge_online"):
        return True
    return _is_emulator_process_running()

def restart_emulator(clean_cache=False):
    with restart_lock:
        _input_bridge_client.close()
        _stream_bridge_client.close()
        if clean_cache:
            cleanup_corrupted_rms_cache()
        if os.name == "posix":
            sup_cmds = [
                ["supervisorctl", "-c", "/etc/supervisor/conf.d/supervisord.conf", "restart", "emulator"],
                ["supervisorctl", "restart", "emulator"],
                ["supervisorctl", "-c", "/etc/supervisor/conf.d/supervisord.conf", "start", "emulator"],
                ["supervisorctl", "start", "emulator"],
            ]
            for cmd in sup_cmds:
                res = safe_run(cmd, timeout=12)
                if res is not None and res.returncode == 0:
                    invalidate_screenshot_cache()
                    return True
            # Fallback if supervisorctl socket is unavailable: restart start_emu.sh directly
            safe_run(["pkill", "-f", "microemulator.jar"], timeout=3)
            for _ in range(10):
                if not _is_emulator_process_running():
                    break
                time.sleep(0.2)
            script_path = "/app/scripts/start_emu.sh"
            if not os.path.exists(script_path):
                script_path = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "scripts", "start_emu.sh"))
            if os.path.exists(script_path) and os.path.exists("/bin/bash"):
                emu_home = os.environ.get("MICROEMULATOR_HOME", "/data/.microemulator")
                user_home = os.path.dirname(emu_home) or "/data"
                subprocess.Popen(
                    ["/bin/bash", script_path],
                    env=dict(
                        os.environ,
                        DISPLAY=os.environ.get("DISPLAY", ":1"),
                        HOME=user_home,
                        MICROEMULATOR_HOME=emu_home,
                    ),
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    close_fds=True,
                    start_new_session=True,
                )
                invalidate_screenshot_cache()
                return True
        raise RuntimeError("Không thể khởi động lại tiến trình giả lập game.")

def _game_off_marker():
    return os.path.join(os.path.dirname(PROFILES_CONFIG_FILE) or ".", "game_off")

def is_game_off():
    """Người dùng đã bấm Tắt game. Lưu trên đĩa để khởi động lại máy chủ vẫn giữ trạng thái tắt."""
    return os.path.exists(_game_off_marker())

def set_game_off(off):
    if off:
        _atomic_write_bytes(_game_off_marker(), b"1", prefix="gameoff-")
    else:
        try:
            os.unlink(_game_off_marker())
        except FileNotFoundError:
            pass

def stop_emulator():
    """Tắt hẳn tiến trình game. Trả về True nếu không còn tiến trình nào chạy."""
    with restart_lock:
        _input_bridge_client.close()
        _stream_bridge_client.close()
        if os.name == "posix":
            for cmd in (
                ["supervisorctl", "-c", "/etc/supervisor/conf.d/supervisord.conf", "stop", "emulator"],
                ["supervisorctl", "stop", "emulator"],
            ):
                safe_run(cmd, timeout=15)
                if not _is_emulator_process_running():
                    break
            else:
                safe_run(["pkill", "-f", "microemulator.jar"], timeout=3)
                time.sleep(1.0)
        invalidate_screenshot_cache()
        return not _is_emulator_process_running()

def run_input_command(cmd, timeout=3):
    """Run a dashboard input command and fail visibly if X11 rejects it."""
    result = safe_run(cmd, timeout=timeout)
    if result is None or result.returncode != 0:
        raise RuntimeError("Không gửi được lệnh tới màn hình game. Hãy thử khởi động lại game.")
    return result

# Persistent administrator configuration
SECURITY_CONFIG_FILE = _resolve_persistent_path("SECURITY_CONFIG_FILE", "security_config.json")

def load_security_config():
    if os.path.exists(SECURITY_CONFIG_FILE):
        try:
            with open(SECURITY_CONFIG_FILE, "r", encoding="utf-8") as f:
                data = json.load(f)
                if isinstance(data, dict):
                    return data
        except Exception:
            pass
    return {}

def save_security_config(cfg):
    try:
        return _atomic_write_json(SECURITY_CONFIG_FILE, cfg, mode=0o600, prefix="security-")
    except Exception as e:
        print(f"[SECURITY] Lỗi lưu cấu hình: {e}")
        return False

def hash_secret(secret_str, salt=None):
    if not salt:
        salt = secrets.token_hex(16)
    hashed = hashlib.pbkdf2_hmac("sha256", str(secret_str).encode("utf-8"), salt.encode("utf-8"), 100000).hex()
    return hashed, salt

def get_admin_credentials():
    cfg = load_security_config()
    user = str(cfg.get("admin_user", os.environ.get("ADMIN_USER", "admin"))).strip() or "admin"
    return user, cfg

def _current_auth_version():
    """Return a short opaque digest of the active credential state for session invalidation."""
    admin_user, cfg = get_admin_credentials()
    if "hashed_password" in cfg and "salt" in cfg:
        material = f"file:{admin_user.lower()}:{cfg['hashed_password']}:{cfg['salt']}"
        return hashlib.sha256(material.encode("utf-8")).hexdigest()[:24]
    configured_password = os.environ.get("ADMIN_PASSWORD", "").strip()
    if configured_password:
        material = f"env:{admin_user.lower()}:{configured_password}"
        return hashlib.sha256(material.encode("utf-8")).hexdigest()[:24]
    return ""

def is_session_authenticated():
    if session.get("authenticated") is not True:
        return False
    cur_ver = _current_auth_version()
    if not cur_ver:
        return False
    sess_ver = str(session.get("auth_ver", ""))
    if not sess_ver:
        return False
    return hmac.compare_digest(sess_ver, cur_ver)

def _safe_str_equal(a, b):
    """So sánh hằng thời gian; mã hóa UTF-8 vì compare_digest ném TypeError với chuỗi ngoài ASCII."""
    return hmac.compare_digest(
        str(a).encode("utf-8", "surrogatepass"), str(b).encode("utf-8", "surrogatepass")
    )

def get_csrf_token():
    tok = session.get("csrf_token")
    if not isinstance(tok, str) or len(tok) < 32:
        tok = secrets.token_hex(32)
        session["csrf_token"] = tok
    return tok

def verify_credentials(candidate_user, candidate_pass):
    if not candidate_user or not candidate_pass:
        return False
    cand_user = str(candidate_user).strip().lower()
    cand_pass = str(candidate_pass).strip()

    admin_user, cfg = get_admin_credentials()
    if cand_user != admin_user.lower():
        return False

    if "hashed_password" in cfg and "salt" in cfg:
        calc_hash, _ = hash_secret(cand_pass, cfg["salt"])
        return hmac.compare_digest(calc_hash, cfg["hashed_password"])

    # If ADMIN_PASSWORD is set in environment
    configured_password = os.environ.get("ADMIN_PASSWORD", "").strip()
    if configured_password:
        return _safe_str_equal(cand_pass, configured_password)

    # No valid credentials configured — deny access to prevent unauthorized login
    return False

def update_credentials(new_user, new_pass):
    with security_config_lock:
        hashed, salt = hash_secret(str(new_pass).strip())
        cfg = load_security_config()
        cfg["admin_user"] = str(new_user).strip()
        cfg["hashed_password"] = hashed
        cfg["salt"] = salt
        cfg["updated_at"] = time.time()
        if not save_security_config(cfg):
            raise OSError("Could not persist administrator credentials")

# Temporary login rate limit
MAX_FAILED_ATTEMPTS = 5
LOGIN_WINDOW_SECONDS = 300
MAX_TRACKED_LOGIN_IPS = 2048
FAILED_LOGIN_ATTEMPTS = {}  # { ip: [timestamps] }

def get_client_ip(req):
    return req.remote_addr or "127.0.0.1"

def _prune_failed_attempts_locked(now):
    expired_ips = []
    for tracked_ip, stamps in FAILED_LOGIN_ATTEMPTS.items():
        recent = [t for t in stamps if now - t < LOGIN_WINDOW_SECONDS]
        if recent:
            FAILED_LOGIN_ATTEMPTS[tracked_ip] = recent
        else:
            expired_ips.append(tracked_ip)
    for tracked_ip in expired_ips:
        FAILED_LOGIN_ATTEMPTS.pop(tracked_ip, None)
    if len(FAILED_LOGIN_ATTEMPTS) > MAX_TRACKED_LOGIN_IPS:
        overflow = len(FAILED_LOGIN_ATTEMPTS) - MAX_TRACKED_LOGIN_IPS
        oldest_ips = sorted(FAILED_LOGIN_ATTEMPTS.keys(), key=lambda k: FAILED_LOGIN_ATTEMPTS[k][-1])[:overflow]
        for old_ip in oldest_ips:
            FAILED_LOGIN_ATTEMPTS.pop(old_ip, None)

def is_ip_rate_limited(ip):
    with login_attempts_lock:
        now = time.time()
        _prune_failed_attempts_locked(now)
        return len(FAILED_LOGIN_ATTEMPTS.get(ip, [])) >= MAX_FAILED_ATTEMPTS

def record_failed_attempt(ip):
    with login_attempts_lock:
        now = time.time()
        _prune_failed_attempts_locked(now)
        attempts = [t for t in FAILED_LOGIN_ATTEMPTS.get(ip, []) if now - t < LOGIN_WINDOW_SECONDS]
        attempts.append(now)
        FAILED_LOGIN_ATTEMPTS[ip] = attempts
        count = len(attempts)
        if count >= MAX_FAILED_ATTEMPTS:
            return True, 0
        return False, MAX_FAILED_ATTEMPTS - count

def reset_failed_attempts(ip):
    with login_attempts_lock:
        FAILED_LOGIN_ATTEMPTS.pop(ip, None)

@app.errorhandler(413)
def upload_too_large(_error):
    return jsonify({"error": "File tải lên vượt quá giới hạn 64 MB."}), 413

def _normalize_host(host_str, scheme=None):
    h = (host_str or "").strip().lower()
    if not h:
        return ""
    if scheme == "https" and h.endswith(":443"):
        return h[:-4]
    if scheme == "http" and h.endswith(":80"):
        return h[:-3]
    if scheme is None:
        if h.endswith(":443"):
            return h[:-4]
        if h.endswith(":80"):
            return h[:-3]
    return h

def _check_cross_origin_headers(req):
    """Return an error string if Fetch Metadata or Origin/Referer fails same-origin verification."""
    sec_fetch_site = (req.headers.get("Sec-Fetch-Site") or "").strip().lower()
    if sec_fetch_site and sec_fetch_site not in ("same-origin", "none"):
        return "Cross-origin request blocked (CSRF protection)."

    origin = req.headers.get("Origin")
    referer = req.headers.get("Referer")

    if origin or referer:
        allowed_hosts = set()
        raw_host = (req.host or "").strip().lower()
        if raw_host:
            allowed_hosts.add(raw_host)
            allowed_hosts.add(_normalize_host(raw_host))
        fwd_host = req.headers.get("X-Forwarded-Host", "")
        if fwd_host:
            for h in fwd_host.split(","):
                hs = h.strip().lower()
                if hs:
                    allowed_hosts.add(hs)
                    allowed_hosts.add(_normalize_host(hs))

        if origin:
            if origin.strip().lower() == "null":
                return "Cross-origin request blocked (CSRF protection)."
            parsed_origin = urllib.parse.urlparse(origin)
            origin_host = _normalize_host(parsed_origin.netloc, parsed_origin.scheme.lower())
            if not origin_host or origin_host not in allowed_hosts:
                return "Cross-origin request blocked (CSRF protection)."
        elif referer:
            parsed_ref = urllib.parse.urlparse(referer)
            ref_host = _normalize_host(parsed_ref.netloc, parsed_ref.scheme.lower())
            if not ref_host or ref_host not in allowed_hosts:
                return "Cross-origin request blocked (CSRF protection)."
    return None

def _validate_ws_request():
    """Enforce session/X-PIN auth, Origin/Fetch-Metadata checks, and CSRF token before WS upgrade."""
    sess_auth = is_session_authenticated()
    if not sess_auth:
        header_pin = request.headers.get("X-PIN") or request.headers.get("X-Auth-Token")
        if not header_pin or not check_pin(request):
            return jsonify({"error": "Unauthorized"}), 403

    origin_err = _check_cross_origin_headers(request)
    if origin_err:
        return jsonify({"error": origin_err}), 403

    if sess_auth:
        provided_csrf = str(request.args.get("csrf") or "")
        expected_csrf = str(session.get("csrf_token") or "")
        if not provided_csrf or not expected_csrf or not _safe_str_equal(provided_csrf, expected_csrf):
            return jsonify({"error": "Invalid CSRF token."}), 403
    return None

@app.before_request
def csrf_protect():
    """Chống tấn công CSRF cross-origin đối với các request thay đổi trạng thái dùng cookie session."""
    if request.path == "/ws/control":
        return _validate_ws_request()
    if request.method not in ("POST", "PUT", "DELETE", "PATCH"):
        return None
    sess_auth = is_session_authenticated()
    if (request.headers.get("X-PIN") or request.headers.get("X-Auth-Token")) and not sess_auth:
        return None

    origin_err = _check_cross_origin_headers(request)
    if origin_err:
        return jsonify({"error": origin_err}), 403

    # Verify per-session X-CSRF-Token when sent on authenticated mutating requests
    if sess_auth:
        provided_csrf = request.headers.get("X-CSRF-Token")
        if provided_csrf is None and request.mimetype == "application/x-www-form-urlencoded":
            provided_csrf = request.form.get("csrf_token")
        if provided_csrf is not None:
            expected_csrf = str(session.get("csrf_token") or "")
            if not expected_csrf or not _safe_str_equal(provided_csrf, expected_csrf):
                return jsonify({"error": "Invalid CSRF token."}), 403

    return None

@app.after_request
def add_security_headers(response):
    if request.path == "/ws/control":
        return response
    if request.method in ("POST", "PUT", "DELETE", "PATCH") and request.path.startswith("/api/"):
        invalidate_screenshot_cache()
        _frame_broadcaster.wake()
    if request.path.startswith("/api/") and "Cache-Control" not in response.headers:
        response.headers['Cache-Control'] = 'no-store'
    response.headers['X-Content-Type-Options'] = 'nosniff'
    response.headers['X-Frame-Options'] = 'DENY'
    response.headers['X-XSS-Protection'] = '1; mode=block'
    response.headers['Referrer-Policy'] = 'strict-origin-when-cross-origin'
    return response

ALLOWED_KEYS = {
    'Up', 'Down', 'Left', 'Right', 'Return', 'F1', 'F2', 'BackSpace', 'space', 'Escape', 'Tab',
    'asterisk', 'numbersign', 'KP_Enter', 'KP_Space'
} | {chr(c) for c in range(ord('a'), ord('z') + 1)} | {chr(c) for c in range(ord('A'), ord('Z') + 1)} | {chr(c) for c in range(ord('0'), ord('9') + 1)} | {'*', '#', '@', '.', '_', '-', '+', '/', ':', '!', '?', '$', '%', '&'}

KEY_MAP = {
    'up': 'Up',
    'down': 'Down',
    'left': 'Left',
    'right': 'Right',
    'ok': 'Return',
    'select': 'Return',
    'return': 'Return',
    'enter': 'Return',
    'space': 'space',
    'escape': 'Escape',
    'f1': 'F1',
    'f2': 'F2',
    'backspace': 'BackSpace',
    'star': 'asterisk',
    'hash': 'numbersign',
    ' ': 'space',
}

def check_pin(req):
    if is_session_authenticated():
        return True
    ip = get_client_ip(req)
    pin = req.headers.get("X-PIN") or req.headers.get("X-Auth-Token")
    if not pin and req.is_json:
        data = req.get_json(silent=True)
        if isinstance(data, dict):
            pin = data.get("pin") or data.get("password")
    if not pin:
        pin = req.form.get("pin") or req.form.get("password")
    if not pin:
        return False
    if is_ip_rate_limited(ip):
        return False
    user, _ = get_admin_credentials()
    if verify_credentials(user, pin):
        reset_failed_attempts(ip)
        return True
    record_failed_attempt(ip)
    return False

def get_game_window():
    for search_cmd in [
        ["xdotool", "search", "--onlyvisible", "--name", "MicroEmulator"],
        ["xdotool", "search", "--onlyvisible", "--class", "org-microemu-app-Main"],
        ["xdotool", "search", "--onlyvisible", "--class", "java"],
    ]:
        try:
            p = subprocess.run(search_cmd, capture_output=True, text=True, timeout=1)
            wids = p.stdout.strip().split()
            if wids:
                wid = wids[-1]
                subprocess.run(["xdotool", "windowfocus", wid], timeout=1, check=False)
                return wid
        except Exception:
            pass
    return None

def focus_game_window():
    return get_game_window()

def _read_cgroup_ram_info(host_total_mb=0):
    """Read container memory usage/limit from cgroup v2 or v1 so Docker/Render 512MB RAM is reported accurately."""
    def _read_int_file(path):
        try:
            with open(path, "r", encoding="utf-8") as f:
                raw = f.read().strip()
            if not raw or raw == "max":
                return None
            return int(raw)
        except Exception:
            return None

    def _read_stat_key(path, key):
        try:
            with open(path, "r", encoding="utf-8") as f:
                for line in f:
                    parts = line.split()
                    if len(parts) >= 2 and parts[0] == key:
                        return int(parts[1])
        except Exception:
            pass
        return 0

    # cgroup v2
    cg2_max = _read_int_file("/sys/fs/cgroup/memory.max")
    cg2_cur = _read_int_file("/sys/fs/cgroup/memory.current")
    if cg2_max is not None and cg2_cur is not None and 0 < cg2_max < (1 << 50):
        total_mb = max(1, cg2_max // (1024 * 1024))
        if not host_total_mb or total_mb <= host_total_mb:
            inactive_file = _read_stat_key("/sys/fs/cgroup/memory.stat", "inactive_file")
            used_bytes = max(0, cg2_cur - inactive_file)
            used_mb = used_bytes // (1024 * 1024)
            pct = round(min(100.0, (used_mb / total_mb * 100.0)), 1)
            return {"used_mb": used_mb, "total_mb": total_mb, "percent": pct}

    # cgroup v1
    cg1_max = _read_int_file("/sys/fs/cgroup/memory/memory.limit_in_bytes")
    cg1_cur = _read_int_file("/sys/fs/cgroup/memory/memory.usage_in_bytes")
    if cg1_max is not None and cg1_cur is not None and 0 < cg1_max < (1 << 50):
        total_mb = max(1, cg1_max // (1024 * 1024))
        if not host_total_mb or total_mb <= host_total_mb:
            inactive_file = _read_stat_key("/sys/fs/cgroup/memory/memory.stat", "total_inactive_file")
            used_bytes = max(0, cg1_cur - inactive_file)
            used_mb = used_bytes // (1024 * 1024)
            pct = round(min(100.0, (used_mb / total_mb * 100.0)), 1)
            return {"used_mb": used_mb, "total_mb": total_mb, "percent": pct}

    return None

def get_ram_info():
    try:
        mem_total = 0
        mem_available = 0
        if os.path.exists('/proc/meminfo'):
            with open('/proc/meminfo', 'r', encoding='utf-8') as f:
                for line in f:
                    if line.startswith('MemTotal:'):
                        mem_total = int(line.split()[1]) // 1024
                    elif line.startswith('MemAvailable:'):
                        mem_available = int(line.split()[1]) // 1024
        cg_info = _read_cgroup_ram_info(host_total_mb=mem_total)
        if cg_info is not None:
            return cg_info
        if mem_total > 0:
            mem_used = max(0, mem_total - mem_available)
            pct = round((mem_used / mem_total * 100), 1)
            return {"used_mb": mem_used, "total_mb": mem_total, "percent": pct}
    except Exception:
        pass
    return {"used_mb": 0, "total_mb": 512, "percent": 0}

_nro_socket_cache = {"ts": 0.0, "online": None}
_nro_socket_cache_lock = threading.Lock()
NRO_SOCKET_CACHE_TTL = 15.0

def check_nro_socket():
    host = (os.environ.get("NRO_SERVER_HOST") or "").strip() or "112.213.94.23"
    raw_port = (os.environ.get("NRO_SERVER_PORT") or "").strip()
    try:
        port = int(raw_port) if raw_port else 14445
    except ValueError:
        port = 14445
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        s.settimeout(1.0)
        s.connect((host, port))
        return True
    except Exception:
        return False
    finally:
        try:
            s.close()
        except Exception:
            pass

def _get_cached_nro_socket_status():
    now = time.time()
    with _nro_socket_cache_lock:
        if _nro_socket_cache["online"] is not None and (now - _nro_socket_cache["ts"]) < NRO_SOCKET_CACHE_TTL:
            return _nro_socket_cache["online"]
    online = check_nro_socket()
    with _nro_socket_cache_lock:
        _nro_socket_cache["ts"] = time.time()
        _nro_socket_cache["online"] = online
    return online

@app.route('/health', methods=['GET'])
def health():
    return "OK", 200

@app.route('/favicon.ico', methods=['GET'])
def favicon():
    return "", 204

@app.route('/health/detailed', methods=['GET'])
def health_detailed():
    """Health check nâng cao: trả trạng thái chi tiết emulator, bridge, Xvfb."""
    bridge_st = get_bridge_status()
    bridge_online = bool(bridge_st and bridge_st.get("bridge_online"))
    emu_running = bridge_online or _is_emulator_process_running()
    display_num = (os.environ.get("DISPLAY", ":1").lstrip(":").split(".")[0] or "1")
    xvfb_ok = os.path.exists(f"/tmp/.X11-unix/X{display_num}")
    uptime_sec = int(time.time() - SERVER_START_TIME)
    return jsonify({
        "web": "ok",
        "emulator": "running" if emu_running else "stopped",
        "bridge": "online" if bridge_online else "offline",
        "xvfb": "ok" if xvfb_ok else "error",
        "uptime_sec": uptime_sec,
        "ram": get_ram_info()
    })

@app.route('/api/ping', methods=['GET'])
def api_ping():
    """Endpoint siêu nhẹ để dashboard kiểm tra kết nối mà không tốn tài nguyên screenshot."""
    if not check_pin(request):
        return jsonify({"error": "Unauthorized"}), 403
    return jsonify({"pong": True, "ts": time.time()})

@app.route('/', methods=['GET'])
def index():
    token = get_csrf_token()
    if is_session_authenticated():
        return render_template('index.html', csrf_token=token)
    return render_template('login.html', csrf_token=token)

@app.route('/api/auth/login', methods=['POST'])
def auth_login():
    ip = get_client_ip(request)
    if is_ip_rate_limited(ip):
        return jsonify({
            "error": "Quá nhiều lần đăng nhập sai. Vui lòng đợi 5 phút rồi thử lại.",
            "locked": True
        }), 429

    data = get_json_dict()
    username = str(data.get("username", "")).strip()
    password = str(data.get("password", "")).strip()

    # Also support single pin field for fallback
    if not password and data.get("pin"):
        password = str(data.get("pin")).strip()
    if not username:
        admin_u, _ = get_admin_credentials()
        username = admin_u

    if not password:
        return jsonify({"error": "Vui lòng nhập tài khoản và mật khẩu quản trị!"}), 400

    _, sec_cfg = get_admin_credentials()
    if "hashed_password" not in sec_cfg and not os.environ.get("ADMIN_PASSWORD", "").strip():
        return jsonify({
            "error": "Máy chủ chưa cấu hình ADMIN_PASSWORD. Hãy đặt biến môi trường ADMIN_PASSWORD trước khi đăng nhập."
        }), 503

    if verify_credentials(username, password):
        reset_failed_attempts(ip)
        session["authenticated"] = True
        session["admin_user"] = username
        session["auth_ver"] = _current_auth_version()
        session["csrf_token"] = secrets.token_hex(32)
        session.permanent = True
        return jsonify({"status": "ok", "message": "Đăng nhập thành công"})
    else:
        is_limited, remaining = record_failed_attempt(ip)
        time.sleep(1.0)
        if is_limited:
            return jsonify({
                "error": "Quá nhiều lần đăng nhập sai. Vui lòng đợi 5 phút rồi thử lại.",
                "locked": True
            }), 429
        return jsonify({
            "error": "Tài khoản hoặc mật khẩu không chính xác!",
            "remaining": remaining
        }), 401

@app.route('/api/auth/logout', methods=['POST', 'GET'])
def auth_logout():
    if request.method == 'GET':
        sec_fetch_site = (request.headers.get("Sec-Fetch-Site") or "").strip().lower()
        if sec_fetch_site and sec_fetch_site not in ("same-origin", "none"):
            return jsonify({"error": "Cross-origin request blocked (CSRF protection)."}), 403
    session.clear()
    if request.method == 'GET':
        return redirect(url_for('index'))
    return jsonify({"status": "ok", "message": "Đã đăng xuất an toàn"})

def _change_credentials_impl(old_user, old_pass, new_user, new_pass):
    if not is_session_authenticated() and not check_pin(request):
        return jsonify({"error": "Unauthorized"}), 401

    old_user = str(old_user or "").strip()
    old_pass = str(old_pass or "").strip()
    new_user = str(new_user or "").strip()
    new_pass = str(new_pass or "").strip()

    if not old_user:
        curr_u, _ = get_admin_credentials()
        old_user = curr_u

    if not verify_credentials(old_user, old_pass):
        return jsonify({"error": "Tài khoản hoặc mật khẩu hiện tại không đúng!"}), 400

    if not new_user:
        return jsonify({"error": "Tài khoản mới không được để trống!"}), 400

    if len(new_pass) < 4:
        return jsonify({"error": "Mật khẩu mới phải có ít nhất 4 ký tự!"}), 400

    try:
        update_credentials(new_user, new_pass)
    except OSError:
        return jsonify({"error": "Không thể lưu thông tin đăng nhập. Hãy kiểm tra quyền ghi và volume /data."}), 500
    session["authenticated"] = True
    session["admin_user"] = new_user
    session["auth_ver"] = _current_auth_version()
    csrf_tok = get_csrf_token()
    session.permanent = True
    return jsonify({
        "status": "ok",
        "message": "Đã đổi tài khoản và mật khẩu thành công!",
        "csrf_token": csrf_tok
    })

@app.route('/api/auth/change_credentials', methods=['POST'])
def auth_change_credentials():
    data = get_json_dict()
    return _change_credentials_impl(
        data.get("old_user", ""),
        data.get("old_pass", ""),
        data.get("new_user", ""),
        data.get("new_pass", ""),
    )

# Backward compatibility alias
@app.route('/api/auth/change_pin', methods=['POST'])
def auth_change_pin():
    data = get_json_dict()
    curr_u, _ = get_admin_credentials()
    return _change_credentials_impl(
        curr_u,
        data.get("old_pin", ""),
        curr_u,
        data.get("new_pin", ""),
    )

@app.route('/api/auth/status', methods=['GET'])
def auth_status():
    if not is_session_authenticated():
        return jsonify({"authenticated": False})

    admin_user, cfg = get_admin_credentials()
    is_default = ("hashed_password" not in cfg) and len(os.environ.get("ADMIN_PASSWORD", "").strip()) < 12
    return jsonify({
        "authenticated": True,
        "admin_user": admin_user,
        "is_default": is_default,
        "csrf_token": get_csrf_token()
    })

def capture_game_screenshot_bytes(quality=55, fmt='jpeg'):
    """Capture 240x360 game screenshot bytes (JVM Bridge framebuffer + X11 ImageGrab).
    fmt: 'jpeg' (default) hoặc 'webp' (nhỏ hơn ~30%, browsers hiện đại hỗ trợ).
    """
    def _encode(im, out_fmt, q):
        buf = io.BytesIO()
        if out_fmt == 'webp':
            im.save(buf, format='WEBP', quality=q, method=0)
        else:
            im.save(buf, format='JPEG', quality=q, optimize=False)
        return buf.getvalue()

    x11_rgb = None
    try:
        raw_im = _x11_grab_frame()
        if raw_im is not None:
            try:
                rgb_im = raw_im.convert('RGB')
            finally:
                if raw_im is not None:
                    try:
                        raw_im.close()
                    except Exception:
                        pass
            extrema = rgb_im.getextrema()
            x11_is_black = (extrema == ((0, 0), (0, 0), (0, 0)))
            if not x11_is_black:
                try:
                    return _encode(rgb_im, fmt, quality)
                finally:
                    rgb_im.close()
            # Keep black frame only as last-resort fallback; skip encoding until Bridge check fails
            x11_rgb = rgb_im
    except Exception:
        if x11_rgb is not None:
            try:
                x11_rgb.close()
            except Exception:
                pass
            x11_rgb = None

    # Direct JVM Canvas Framebuffer Screenshot from GameBridgeAgent (used when X11 is black or unavailable)
    try:
        req = urllib.request.Request("http://127.0.0.1:28888/api/game/screenshot", headers={"User-Agent": "NRO-Server"})
        with urllib.request.urlopen(req, timeout=1.5) as resp:
            if resp.status == 200:
                data = resp.read()
                if data and len(data) > 200:
                    if fmt == 'webp':
                        try:
                            with Image.open(io.BytesIO(data)) as im_src:
                                im_bridge = im_src.convert('RGB')
                            try:
                                result = _encode(im_bridge, 'webp', quality)
                            finally:
                                im_bridge.close()
                            if x11_rgb is not None:
                                x11_rgb.close()
                            return result
                        except Exception:
                            pass
                    if x11_rgb is not None:
                        x11_rgb.close()
                    return data
    except Exception:
        pass

    if x11_rgb is not None:
        try:
            return _encode(x11_rgb, fmt, quality)
        except Exception:
            pass
        finally:
            try:
                x11_rgb.close()
            except Exception:
                pass

    buf = io.BytesIO()
    blank = Image.new('RGB', (SCREEN_WIDTH, SCREEN_HEIGHT), color=(15, 20, 30))
    try:
        if fmt == 'webp':
            blank.save(buf, format='WEBP', quality=50)
        else:
            blank.save(buf, format='JPEG', quality=50)
    finally:
        blank.close()
    return buf.getvalue()


def get_cached_screenshot(quality=55, max_age=0.2, fmt='jpeg'):
    """Trả screenshot từ cache nếu chưa quá max_age giây; chống thundering herd khi nhiều tab/thread gọi đồng thời."""
    with _screenshot_cache_lock:
        cached = _screenshot_cache.get(fmt)
        if cached and (time.time() - cached["ts"]) < max_age:
            return cached["data"]

    with _screenshot_capture_lock:
        with _screenshot_cache_lock:
            cached = _screenshot_cache.get(fmt)
            if cached and (time.time() - cached["ts"]) < max_age:
                return cached["data"]
            capture_gen = _screenshot_cache_gen

        data = capture_game_screenshot_bytes(quality, fmt=fmt)

        with _screenshot_cache_lock:
            if _screenshot_cache_gen == capture_gen:
                _screenshot_cache[fmt] = {"ts": time.time(), "data": data}
        return data

@app.route('/api/screenshot', methods=['GET'])
def screenshot():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    is_download = request.args.get('download') == '1'
    if is_download:
        img_bytes = capture_game_screenshot_bytes(quality=90, fmt='jpeg')
    else:
        accept = request.headers.get('Accept', '')
        fmt = 'webp' if 'image/webp' in accept else 'jpeg'
        img_bytes = get_cached_screenshot(quality=55, fmt=fmt)

    mime = 'image/webp' if (len(img_bytes) >= 12 and img_bytes[:4] == b'RIFF' and img_bytes[8:12] == b'WEBP') else 'image/jpeg'
    response = Response(img_bytes, mimetype=mime)
    if is_download:
        response.headers['Content-Disposition'] = 'attachment; filename="NRO_Capture.jpg"'
    response.headers['Cache-Control'] = 'no-store, no-cache, must-revalidate, max-age=0'
    response.headers['Pragma'] = 'no-cache'
    return response

@app.route('/api/status', methods=['GET'])
def server_status():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    uptime_sec = int(time.time() - SERVER_START_TIME)
    days = uptime_sec // 86400
    hours = (uptime_sec % 86400) // 3600
    minutes = (uptime_sec % 3600) // 60
    if days > 0:
        uptime_human = f"{days}d {hours}h {minutes}m"
    elif hours > 0:
        uptime_human = f"{hours}h {minutes}m"
    else:
        uptime_human = f"{minutes}m {uptime_sec % 60}s"

    game_st = get_bridge_status()
    emu_running = bool(game_st and game_st.get("bridge_online")) or _is_emulator_process_running()

    rom_file = ROM_FILE
    if not os.path.exists(rom_file) and os.path.exists("/app/roms/NRO.jar"):
        rom_file = "/app/roms/NRO.jar"
    rom_info = {"name": "Không có", "size_kb": 0}
    if os.path.exists(rom_file):
        rom_info = {
            "name": os.path.basename(rom_file),
            "size_kb": round(os.path.getsize(rom_file) / 1024, 1)
        }

    return jsonify({
        "status": "online",
        "uptime": uptime_human,
        "uptime_sec": uptime_sec,
        "emulator_running": emu_running,
        "game_off": is_game_off(),
        "server_socket_online": _get_cached_nro_socket_status(),
        "ram": get_ram_info(),
        "rom": rom_info,
        "saved_account": read_rms_saved_info(),
        "game": game_st
    })

def type_text_reliably(value, wid=None):
    """
    Nhập văn bản vào game một cách tin cậy 100%:
    - Ưu tiên dán trực tiếp qua X11 Clipboard (Ctrl+V) để giữ nguyên vẹn ký tự @, số, ký tự đặc biệt.
    - Fallback: tách ký tự @ thành tổ hợp phím shift+2 để tránh lỗi xdotool nuốt mất @ trong Xvfb.
    """
    if not value:
        return

    # Cách 1: Clipboard paste (Ctrl+V) - MicroEmulator hỗ trợ native trong TextBox
    pasted = False
    for tool in [["xclip", "-selection", "clipboard"], ["xsel", "--clipboard", "--input"]]:
        p = None
        try:
            p = subprocess.Popen(
                tool,
                stdin=subprocess.PIPE,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                env=dict(os.environ, DISPLAY=os.environ.get("DISPLAY", ":1")),
            )
            p.communicate(input=value.encode('utf-8'), timeout=2)
            if p.returncode == 0:
                pasted = True
                break
        except subprocess.TimeoutExpired:
            if p is not None:
                try:
                    p.kill()
                    p.communicate(timeout=1)
                except Exception:
                    pass
        except Exception:
            pass

    if pasted:
        time.sleep(0.06)
        cmd_paste = ["xdotool", "key", "ctrl+v"]
        if wid:
            cmd_paste = ["xdotool", "key", "--window", wid, "ctrl+v"]
        run_input_command(cmd_paste, timeout=2)
        return

    # Cách 2: Gõ bằng xdotool (xử lý riêng ký tự @ bằng phím at trong X11/Xvfb)
    if "@" in value:
        parts = value.split("@")
        for i, part in enumerate(parts):
            if part:
                cmd = ["xdotool", "type", "--delay", "25", "--", part]
                if wid:
                    cmd = ["xdotool", "type", "--window", wid, "--delay", "25", "--", part]
                run_input_command(cmd, timeout=5)
                time.sleep(0.05)
            if i < len(parts) - 1:
                # Gõ phím @ chuẩn xác bằng xdotool key at
                cmd_at = ["xdotool", "key", "at"]
                if wid:
                    cmd_at = ["xdotool", "key", "--window", wid, "at"]
                run_input_command(cmd_at, timeout=2)
                time.sleep(0.05)
    else:
        cmd = ["xdotool", "type", "--delay", "20", "--", value]
        if wid:
            cmd = ["xdotool", "type", "--window", wid, "--delay", "20", "--", value]
        run_input_command(cmd, timeout=8)

class _BridgeKeepAliveClient:
    """Thread-safe persistent HTTP/1.1 Keep-Alive client for GameBridgeAgent loopback."""
    def __init__(self, host=BRIDGE_HOST, port=BRIDGE_PORT, timeout=1.5):
        self.host = host
        self.port = port
        self.timeout = timeout
        self._lock = threading.Lock()
        self._conn = None

    def close(self):
        with self._lock:
            if self._conn is not None:
                try:
                    self._conn.close()
                except Exception:
                    pass
                self._conn = None

    def request(self, path, method="GET", body=None, timeout=None):
        req_timeout = self.timeout if timeout is None else timeout
        with self._lock:
            last_err = None
            for attempt in range(2):
                conn = self._conn
                try:
                    if conn is None:
                        conn = http.client.HTTPConnection(self.host, self.port, timeout=req_timeout)
                        self._conn = conn
                    else:
                        conn.timeout = req_timeout
                    conn.request(method, path, body=body, headers={
                        "User-Agent": "NRO-Server",
                        "Connection": "keep-alive",
                    })
                    resp = conn.getresponse()
                    data = resp.read()
                    hdrs = {k.lower(): v for k, v in resp.getheaders()}
                    if hdrs.get("connection", "").lower() == "close":
                        try:
                            conn.close()
                        except Exception:
                            pass
                        self._conn = None
                    return resp.status, hdrs, data
                except (http.client.HTTPException, OSError, TimeoutError) as err:
                    last_err = err
                    try:
                        if conn is not None:
                            conn.close()
                    except Exception:
                        pass
                    self._conn = None
                    if attempt == 0:
                        continue
            raise last_err

_input_bridge_client = _BridgeKeepAliveClient(timeout=1.5)
_stream_bridge_client = _BridgeKeepAliveClient(timeout=1.0)

def _call_input_bridge_json(path, timeout=1.5):
    try:
        status, _, data = _input_bridge_client.request(path, timeout=timeout)
        if status == 200 and data:
            parsed = json.loads(data.decode("utf-8"))
            return isinstance(parsed, dict) and parsed.get("status") == "ok"
    except Exception:
        pass
    return False

class _FrameSubscriber:
    def __init__(self, fps=20, quality=62):
        self.fps = max(0, min(25, int(fps)))
        self.quality = max(35, min(85, int(quality)))
        self.force_refresh = False

class FrameBroadcaster:
    """Single-producer adaptive frame capture hub for WebSocket and MJPEG subscribers."""
    def __init__(self):
        self._cond = threading.Condition()
        self._wake_event = threading.Event()
        self._subscribers = set()
        self._worker = None
        self._stop_requested = False
        self._seq = 0
        self._latest_bytes = None
        self._bridge_seq = -1
        self._last_x11_digest = None
        self._last_change_ts = 0.0
        self._last_activity_ts = 0.0

    def subscribe(self, fps=20, quality=62):
        sub = _FrameSubscriber(fps=fps, quality=quality)
        with self._cond:
            self._subscribers.add(sub)
            self._last_activity_ts = time.monotonic()
            self._ensure_worker_locked()
            self._wake_event.set()
        return sub

    def unsubscribe(self, sub):
        with self._cond:
            self._subscribers.discard(sub)
            if not self._subscribers:
                self._wake_event.set()
                self._cond.notify_all()

    def update_subscriber(self, sub, fps=None, quality=None, force_refresh=False):
        with self._cond:
            if fps is not None:
                sub.fps = max(0, min(25, int(fps)))
            if quality is not None:
                sub.quality = max(35, min(85, int(quality)))
            if force_refresh:
                sub.force_refresh = True
            self._last_activity_ts = time.monotonic()
            self._wake_event.set()

    def wake(self):
        self._last_activity_ts = time.monotonic()
        self._wake_event.set()

    def get_latest(self):
        with self._cond:
            return self._seq, self._latest_bytes

    def wait_for_frame(self, last_seq, timeout=0.5):
        with self._cond:
            if self._seq > last_seq:
                return self._seq, self._latest_bytes
            self._cond.wait(timeout=timeout)
            return self._seq, self._latest_bytes

    def stop(self, timeout=2.0):
        worker = None
        with self._cond:
            self._stop_requested = True
            worker = self._worker
            self._wake_event.set()
            self._cond.notify_all()
        if worker is not None and worker.is_alive() and worker is not threading.current_thread():
            worker.join(timeout=timeout)
        with self._cond:
            self._stop_requested = False
            if self._worker is not None and not self._worker.is_alive():
                self._worker = None

    def _ensure_worker_locked(self):
        if self._worker is None or not self._worker.is_alive():
            self._stop_requested = False
            t = threading.Thread(target=self._worker_loop, name="NRO-Frame-Broadcaster", daemon=True)
            self._worker = t
            t.start()

    def _capture_next_frame(self, quality, force=False):
        # 1. Primary: GameBridgeAgent /api/game/frame with delta 304 support over Keep-Alive
        try:
            since = -1 if force else self._bridge_seq
            status, hdrs, body = _stream_bridge_client.request(
                f"/api/game/frame?q={quality}&since={since}",
                timeout=1.0,
            )
            if status == 304:
                return None, True
            if status == 200 and body and len(body) > 200:
                try:
                    self._bridge_seq = int(hdrs.get("x-frame-seq", self._bridge_seq + 1))
                except (ValueError, TypeError):
                    self._bridge_seq += 1
                return body, False
        except Exception:
            pass

        # 2. Fallback: X11 screen grab on POSIX / FORCE_IMAGEGRAB
        try:
            raw_im = _x11_grab_frame()
            if raw_im is not None:
                try:
                    rgb_im = raw_im.convert("RGB")
                finally:
                    raw_im.close()
                try:
                    if rgb_im.getextrema() != ((0, 0), (0, 0), (0, 0)):
                        buf = io.BytesIO()
                        rgb_im.save(buf, format="JPEG", quality=quality, optimize=False)
                        data = buf.getvalue()
                        digest = hashlib.blake2b(data, digest_size=8).digest()
                        if not force and digest == self._last_x11_digest and self._latest_bytes is not None:
                            return None, True
                        self._last_x11_digest = digest
                        return data, False
                finally:
                    rgb_im.close()
        except Exception:
            pass

        # 3. Initial dark placeholder only when no frame has ever been produced
        if self._latest_bytes is None:
            buf = io.BytesIO()
            blank = Image.new("RGB", (SCREEN_WIDTH, SCREEN_HEIGHT), color=(15, 20, 30))
            try:
                blank.save(buf, format="JPEG", quality=50, optimize=False)
            finally:
                blank.close()
            return buf.getvalue(), False
        return None, True

    def _worker_loop(self):
        while True:
            with self._cond:
                if self._stop_requested or not self._subscribers:
                    self._worker = None
                    return
                active_fps = max((s.fps for s in self._subscribers if s.fps > 0), default=0)
                has_force = any(s.force_refresh for s in self._subscribers)
                max_q = max((s.quality for s in self._subscribers), default=62)
                if has_force:
                    for s in self._subscribers:
                        s.force_refresh = False

            if active_fps <= 0 and not has_force:
                self._wake_event.wait(timeout=0.5)
                self._wake_event.clear()
                continue

            frame_bytes, _unchanged = self._capture_next_frame(max_q, force=has_force)
            now = time.monotonic()
            if frame_bytes is not None:
                with self._cond:
                    self._seq += 1
                    self._latest_bytes = frame_bytes
                    self._last_change_ts = now
                    self._cond.notify_all()

            idle_elapsed = now - max(self._last_change_ts, self._last_activity_ts)
            eff_fps = min(active_fps, 4) if (active_fps > 0 and idle_elapsed > 1.5) else max(active_fps, 4)
            wait_sec = 1.0 / max(1, eff_fps)
            self._wake_event.wait(timeout=wait_sec)
            self._wake_event.clear()

_frame_broadcaster = FrameBroadcaster()
_ws_clients = collections.deque()
_ws_clients_lock = threading.Lock()
MAX_WS_CLIENTS = 4
_mjpeg_clients = 0
_mjpeg_clients_lock = threading.Lock()
MAX_MJPEG_CLIENTS = 2

def _normalize_allowed_key(raw_input):
    raw_val = "space" if raw_input == " " else str(raw_input or "").strip()
    key_to_send = KEY_MAP.get(raw_val.lower(), raw_val)
    if not key_to_send or (key_to_send not in ALLOWED_KEYS and key_to_send not in KEY_MAP.values()):
        return None, None
    return raw_val, key_to_send

def _parse_clamped_coords(data):
    raw_x = float(data.get("x", 0))
    raw_y = float(data.get("y", 0))
    if not (math.isfinite(raw_x) and math.isfinite(raw_y)):
        raise ValueError("Invalid coordinates")
    x = max(0, min(SCREEN_WIDTH - 1, int(round(raw_x))))
    y = max(0, min(SCREEN_HEIGHT - 1, int(round(raw_y))))
    return x, y

def dispatch_key_down(raw_val, key_to_send):
    if _call_input_bridge_json(f"/api/game/input_key_down?key={urllib.parse.quote(raw_val)}"):
        invalidate_screenshot_cache()
        _frame_broadcaster.wake()
        return "bridge"
    if os.name == "posix":
        with x11_lock:
            focus_game_window()
            run_input_command(["xdotool", "keydown", key_to_send], timeout=2)
        invalidate_screenshot_cache()
        _frame_broadcaster.wake()
        return "x11"
    raise RuntimeError("GameBridge chưa sẵn sàng để nhấn giữ phím.")

def dispatch_key_up(raw_val, key_to_send):
    if _call_input_bridge_json(f"/api/game/input_key_up?key={urllib.parse.quote(raw_val)}"):
        invalidate_screenshot_cache()
        _frame_broadcaster.wake()
        return "bridge"
    if os.name == "posix":
        with x11_lock:
            focus_game_window()
            safe_run(["xdotool", "keyup", key_to_send], timeout=2)
        invalidate_screenshot_cache()
        _frame_broadcaster.wake()
        return "x11"
    return "noop"

def dispatch_pointer_down(x, y):
    if _call_input_bridge_json(f"/api/game/input_pointer_down?x={x}&y={y}"):
        invalidate_screenshot_cache()
        _frame_broadcaster.wake()
        return "bridge"
    if os.name == "posix":
        with x11_lock:
            focus_game_window()
            run_input_command(["xdotool", "mousemove", str(x), str(y + MENU_BAR_OFFSET), "mousedown", "1"], timeout=2)
        invalidate_screenshot_cache()
        _frame_broadcaster.wake()
        return "x11"
    raise RuntimeError("GameBridge chưa sẵn sàng để chạm màn hình.")

def dispatch_pointer_drag(x, y):
    if _call_input_bridge_json(f"/api/game/input_pointer_drag?x={x}&y={y}"):
        invalidate_screenshot_cache()
        _frame_broadcaster.wake()
        return "bridge"
    if os.name == "posix":
        with x11_lock:
            focus_game_window()
            run_input_command(["xdotool", "mousemove", str(x), str(y + MENU_BAR_OFFSET)], timeout=2)
        invalidate_screenshot_cache()
        _frame_broadcaster.wake()
        return "x11"
    raise RuntimeError("GameBridge chưa sẵn sàng để kéo cảm ứng.")

def dispatch_pointer_up(x, y):
    if _call_input_bridge_json(f"/api/game/input_pointer_up?x={x}&y={y}"):
        invalidate_screenshot_cache()
        _frame_broadcaster.wake()
        return "bridge"
    if os.name == "posix":
        with x11_lock:
            focus_game_window()
            safe_run(["xdotool", "mousemove", str(x), str(y + MENU_BAR_OFFSET), "mouseup", "1"], timeout=2)
        invalidate_screenshot_cache()
        _frame_broadcaster.wake()
        return "x11"
    return "noop"

def dispatch_release_all(keys=None):
    _call_input_bridge_json("/api/game/input_release_all", timeout=1.0)
    if os.name == "posix":
        with x11_lock:
            safe_run(["xdotool", "mouseup", "1"], timeout=1)
            for k in (keys or []):
                _, mapped = _normalize_allowed_key(k)
                if mapped:
                    safe_run(["xdotool", "keyup", mapped], timeout=1)
    invalidate_screenshot_cache()
    _frame_broadcaster.wake()

@app.route('/api/input', methods=['POST'])
def handle_input():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    data = get_json_dict()
    action = data.get("action")

    try:
        if action in ("key", "key_down", "key_up"):
            raw_val, key_to_send = _normalize_allowed_key(data.get("value", ""))
            if not raw_val:
                return jsonify({"error": f"Invalid key: {str(data.get('value', '')).strip()}"}), 400

            if action == "key_down":
                method = dispatch_key_down(raw_val, key_to_send)
                return jsonify({"status": "ok", "method": method})
            if action == "key_up":
                method = dispatch_key_up(raw_val, key_to_send)
                return jsonify({"status": "ok", "method": method})

            # 1. Primary: Dispatch key directly into JVM via GameBridgeAgent
            try:
                url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/input_key?key={urllib.parse.quote(raw_val)}"
                res = bridge_call(url, timeout=1.5, retries=1)
                if res and res.get("status") == "ok":
                    return jsonify({"status": "ok", "method": "bridge"})
            except Exception:
                pass

            # 2. Fallback: X11 xdotool
            with x11_lock:
                focus_game_window()
                run_input_command(["xdotool", "key", key_to_send], timeout=2)
            return jsonify({"status": "ok", "method": "x11"})

        elif action in ("click", "pointer_down", "pointer_drag", "pointer_up"):
            try:
                x, y = _parse_clamped_coords(data)
            except (ValueError, TypeError, OverflowError):
                return jsonify({"error": "Invalid coordinates"}), 400

            if action == "pointer_down":
                return jsonify({"status": "ok", "method": dispatch_pointer_down(x, y)})
            if action == "pointer_drag":
                return jsonify({"status": "ok", "method": dispatch_pointer_drag(x, y)})
            if action == "pointer_up":
                return jsonify({"status": "ok", "method": dispatch_pointer_up(x, y)})

            # 1. Primary: Dispatch pointer click directly into JVM via GameBridgeAgent (exact 240x360 canvas coordinates)
            try:
                url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/input_click?x={x}&y={y}"
                res = bridge_call(url, timeout=1.5, retries=1)
                if res and res.get("status") == "ok":
                    return jsonify({"status": "ok", "method": "bridge"})
            except Exception:
                pass

            # 2. Fallback: X11 xdotool
            with x11_lock:
                focus_game_window()
                run_input_command(["xdotool", "mousemove", str(x), str(y + MENU_BAR_OFFSET), "click", "1"], timeout=2)
            return jsonify({"status": "ok", "method": "x11"})

        elif action == "release_all":
            keys = data.get("keys") if isinstance(data.get("keys"), list) else None
            dispatch_release_all(keys)
            return jsonify({"status": "ok"})

        elif action == "text":
            value = str(data.get("value", ""))
            if len(value) > 1024:
                return jsonify({"error": "Text input too long (max 1024 chars)"}), 400
            field_hint = str(data.get("field", ""))
            submit = str(data.get("submit", ""))
            if not submit:
                if data.get("f2") is True:
                    submit = "f2"
                elif data.get("enter") is True:
                    submit = "enter"

            # 1. Primary: Set text directly on active TField (nro.au) inside JVM
            try:
                query = (
                    f"text={urllib.parse.quote(value)}"
                    f"&field={urllib.parse.quote(field_hint)}"
                    f"&submit={urllib.parse.quote(submit)}"
                )
                url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/input_text?{query}"
                res = bridge_call(url, timeout=2.0, retries=1)
                if res and res.get("status") == "ok":
                    return jsonify({"status": "ok", "method": "bridge"})
            except Exception:
                pass

            # 2. Fallback: X11 clipboard / xdotool
            with x11_lock:
                wid = focus_game_window()
                if value:
                    type_text_reliably(value, wid=wid)
                time.sleep(0.08)
                if submit == "f2":
                    run_input_command(["xdotool", "key", "F2"], timeout=2)
                elif submit == "enter":
                    run_input_command(["xdotool", "key", "Return"], timeout=2)
            return jsonify({"status": "ok", "method": "x11"})

        elif action == "clear_text":
            # 1. Primary: Clear active TField directly inside JVM
            try:
                res = bridge_call(f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/clear_text", timeout=1.5, retries=1)
                if res and res.get("status") == "ok":
                    return jsonify({"status": "ok", "method": "bridge"})
            except Exception:
                pass

            # 2. Fallback: X11 BackSpace repeat
            with x11_lock:
                focus_game_window()
                run_input_command(["xdotool", "key", "--repeat", "45", "--delay", "8", "BackSpace"], timeout=3)
            return jsonify({"status": "ok", "method": "x11"})

        elif action == "anti_stuck":
            dispatch_release_all()
            if is_game_off():
                return jsonify({"status": "ok", "message": "Game đang tắt. Bấm Mở game để chơi tiếp."})
            # 0. Nếu tiến trình game chưa bật, tự động khởi động lại ngay
            if not is_emulator_running():
                try:
                    restart_emulator(clean_cache=False)
                    return jsonify({"status": "ok", "message": "Đã tự động khởi động lại tiến trình game!"})
                except Exception:
                    pass

            # 1. Xử lý chống kẹt bên trong JVM (auto-launch Launcher, dừng Xmap đang treo, đóng hộp thoại in-game nro.Q.bo)
            try:
                bridge_call(f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/anti_stuck", timeout=1.5, retries=1)
            except Exception:
                pass

            # 2. Hỗ trợ đóng hộp thoại đang mở trên X11 an toàn (không ném lỗi nếu X11 đang bận)
            with x11_lock:
                focus_game_window()
                safe_run(["xdotool", "mousemove", "80", str(274 + MENU_BAR_OFFSET), "click", "1"], timeout=1)
                safe_run(["xdotool", "mousemove", "120", str(255 + MENU_BAR_OFFSET), "click", "1"], timeout=1)
                safe_run(["xdotool", "mousemove", "120", str(285 + MENU_BAR_OFFSET), "click", "1"], timeout=1)
                safe_run(["xdotool", "key", "F1"], timeout=1)
                safe_run(["xdotool", "key", "Escape"], timeout=1)
            return jsonify({"status": "ok"})

        else:
            return jsonify({"error": "Invalid action"}), 400

    except subprocess.TimeoutExpired:
        return jsonify({"error": "Action timed out"}), 504
    except Exception as e:
        return jsonify({"error": str(e)}), 500

@app.route('/api/stream', methods=['GET'])
def stream_mjpeg():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    global _mjpeg_clients
    with _mjpeg_clients_lock:
        if _mjpeg_clients >= MAX_MJPEG_CLIENTS:
            return jsonify({"error": "Quá nhiều luồng stream đang mở."}), 429
        _mjpeg_clients += 1

    try:
        fps = max(1, min(25, int(request.args.get("fps", 12))))
    except (ValueError, TypeError):
        fps = 12
    try:
        q = max(35, min(85, int(request.args.get("q", 62))))
    except (ValueError, TypeError):
        q = 62

    def _generate():
        global _mjpeg_clients
        sub = _frame_broadcaster.subscribe(fps=fps, quality=q)
        last_seq = 0
        try:
            seq, initial_bytes = _frame_broadcaster.get_latest()
            if initial_bytes:
                last_seq = seq
                yield (
                    b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                    + str(len(initial_bytes)).encode("ascii")
                    + b"\r\n\r\n"
                    + initial_bytes
                    + b"\r\n"
                )
            while True:
                new_seq, frame_bytes = _frame_broadcaster.wait_for_frame(last_seq, timeout=1.0)
                if new_seq > last_seq and frame_bytes:
                    last_seq = new_seq
                    yield (
                        b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                        + str(len(frame_bytes)).encode("ascii")
                        + b"\r\n\r\n"
                        + frame_bytes
                        + b"\r\n"
                    )
        finally:
            _frame_broadcaster.unsubscribe(sub)
            with _mjpeg_clients_lock:
                _mjpeg_clients = max(0, _mjpeg_clients - 1)

    return Response(
        _generate(),
        mimetype="multipart/x-mixed-replace; boundary=frame",
        headers={
            "Cache-Control": "no-store, no-cache, must-revalidate, max-age=0",
            "Pragma": "no-cache",
            "X-Accel-Buffering": "no",
        },
    )

def _handle_ws_control(ws):
    try:
        init_fps = max(0, min(25, int(request.args.get("fps", 20))))
    except (ValueError, TypeError):
        init_fps = 20
    try:
        init_q = max(35, min(85, int(request.args.get("q", 62))))
    except (ValueError, TypeError):
        init_q = 62

    stop_event = threading.Event()
    send_lock = threading.Lock()
    flow_cond = threading.Condition()
    flow_state = {"in_flight": 0, "last_sent_at": 0.0, "force_send": False}
    held_keys = set()
    pointer_state = {"down": False}

    with _ws_clients_lock:
        while len(_ws_clients) >= MAX_WS_CLIENTS:
            old_ws, old_stop, old_cond = _ws_clients.popleft()
            old_stop.set()
            with old_cond:
                old_cond.notify_all()
            try:
                if getattr(old_ws, "connected", False):
                    old_ws.close()
            except Exception:
                pass
        entry = (ws, stop_event, flow_cond)
        _ws_clients.append(entry)

    sub = _frame_broadcaster.subscribe(fps=init_fps, quality=init_q)
    if init_fps <= 0:
        _frame_broadcaster.update_subscriber(sub, force_refresh=True)
        flow_state["force_send"] = True

    def _safe_send(payload):
        with send_lock:
            ws.send(payload)

    def _sender_loop():
        last_seq = 0
        try:
            seq0, init_bytes = _frame_broadcaster.get_latest()
            if init_bytes and not stop_event.is_set():
                _safe_send(init_bytes)
                last_seq = seq0
                with flow_cond:
                    flow_state["in_flight"] = 1
                    flow_state["last_sent_at"] = time.monotonic()

            while not stop_event.is_set():
                with flow_cond:
                    while not stop_event.is_set():
                        now_m = time.monotonic()
                        if flow_state["in_flight"] < 2 or (now_m - flow_state["last_sent_at"] > 1.5):
                            break
                        flow_cond.wait(timeout=0.2)
                    if stop_event.is_set():
                        break
                    want_force = flow_state["force_send"]
                    flow_state["force_send"] = False

                if sub.fps <= 0 and not want_force:
                    with flow_cond:
                        if not stop_event.is_set() and sub.fps <= 0 and not flow_state["force_send"]:
                            flow_cond.wait(timeout=0.2)
                    continue

                new_seq, frame_bytes = _frame_broadcaster.wait_for_frame(last_seq, timeout=0.4)
                if stop_event.is_set():
                    break
                if (new_seq > last_seq or want_force) and frame_bytes:
                    _safe_send(frame_bytes)
                    last_seq = max(last_seq, new_seq)
                    with flow_cond:
                        flow_state["in_flight"] = min(2, flow_state["in_flight"] + 1)
                        flow_state["last_sent_at"] = time.monotonic()
        except Exception:
            stop_event.set()
            with flow_cond:
                flow_cond.notify_all()

    sender_thread = threading.Thread(target=_sender_loop, name="NRO-WS-Sender", daemon=True)
    sender_thread.start()

    try:
        while not stop_event.is_set():
            try:
                raw = ws.receive(timeout=1.0)
            except Exception:
                break
            if raw is None:
                continue
            if isinstance(raw, bytes):
                try:
                    raw = raw.decode("utf-8")
                except UnicodeDecodeError:
                    continue
            if not isinstance(raw, str) or len(raw) > 4096:
                continue
            try:
                msg = json.loads(raw)
            except ValueError:
                continue
            if not isinstance(msg, dict):
                continue

            t = msg.get("t")
            if t == "ack":
                with flow_cond:
                    flow_state["in_flight"] = max(0, flow_state["in_flight"] - 1)
                    flow_cond.notify_all()
            elif t == "cfg":
                try:
                    new_fps = int(msg.get("fps", sub.fps))
                except (ValueError, TypeError):
                    new_fps = sub.fps
                try:
                    new_q = int(msg.get("q", sub.quality))
                except (ValueError, TypeError):
                    new_q = sub.quality
                _frame_broadcaster.update_subscriber(sub, fps=new_fps, quality=new_q)
                with flow_cond:
                    flow_cond.notify_all()
            elif t == "refresh":
                _frame_broadcaster.update_subscriber(sub, force_refresh=True)
                with flow_cond:
                    flow_state["force_send"] = True
                    flow_cond.notify_all()
            elif t == "ping":
                try:
                    _safe_send(json.dumps({"t": "pong", "ts": msg.get("ts")}))
                except Exception:
                    break
            elif t in ("kd", "kh"):
                raw_val, key_to_send = _normalize_allowed_key(msg.get("k", ""))
                if raw_val:
                    held_keys.add(raw_val)
                    try:
                        dispatch_key_down(raw_val, key_to_send)
                    except Exception:
                        pass
            elif t == "ku":
                raw_val, key_to_send = _normalize_allowed_key(msg.get("k", ""))
                if raw_val:
                    held_keys.discard(raw_val)
                    try:
                        dispatch_key_up(raw_val, key_to_send)
                    except Exception:
                        pass
            elif t in ("pd", "pm", "pu"):
                try:
                    x, y = _parse_clamped_coords(msg)
                except (ValueError, TypeError, OverflowError):
                    continue
                if t == "pd":
                    pointer_state["down"] = True
                    try:
                        dispatch_pointer_down(x, y)
                    except Exception:
                        pass
                elif t == "pm":
                    pointer_state["down"] = True
                    try:
                        dispatch_pointer_drag(x, y)
                    except Exception:
                        pass
                else:
                    pointer_state["down"] = False
                    try:
                        dispatch_pointer_up(x, y)
                    except Exception:
                        pass
            elif t == "ra":
                keys_snapshot = list(held_keys)
                held_keys.clear()
                pointer_state["down"] = False
                dispatch_release_all(keys_snapshot)
    finally:
        stop_event.set()
        with flow_cond:
            flow_cond.notify_all()
        _frame_broadcaster.unsubscribe(sub)
        sender_thread.join(timeout=1.0)
        with _ws_clients_lock:
            try:
                _ws_clients.remove(entry)
            except ValueError:
                pass
        if held_keys or pointer_state["down"]:
            keys_snapshot = list(held_keys)
            held_keys.clear()
            pointer_state["down"] = False
            try:
                dispatch_release_all(keys_snapshot)
            except Exception:
                pass

if sock is not None:
    sock.route('/ws/control')(_handle_ws_control)

def is_chat_box_open():
    """Kiểm tra xem hộp thoại Chat có đang mở trên màn hình game hay không."""
    try:
        im = _grab_game_frame_rgb()
        if im is not None:
            try:
                # Nút OK tại (80, 274) có màu cam đặc trưng (r > 190, 100 < g < 185, b < 100)
                r, g, b = im.getpixel((80, 274))[:3]
                if r > 190 and 100 < g < 185 and b < 100:
                    return True
            finally:
                im.close()
    except Exception:
        pass
    return False

class BridgeError(RuntimeError):
    """Structured error raised when GameBridge returns an HTTP error or invalid JSON."""
    def __init__(self, message, status_code=503):
        super().__init__(message)
        self.status_code = status_code

def _is_retryable_bridge_error(err):
    if isinstance(err, (ConnectionRefusedError, ConnectionResetError, BrokenPipeError, TimeoutError, socket.timeout, http.client.RemoteDisconnected)):
        return True
    if isinstance(err, urllib.error.HTTPError):
        return err.code == 503
    if isinstance(err, urllib.error.URLError):
        return True
    err_str = str(err)
    return ("Connection refused" in err_str or "timed out" in err_str or "RemoteDisconnected" in err_str)

def bridge_call(url, data=b"", timeout=3.5, retries=6):
    """Gửi yêu cầu HTTP tới GameBridgeAgent nội bộ với cơ chế tự động thử lại khi game vừa khởi động."""
    req = urllib.request.Request(url, data=data, headers={"User-Agent": "NRO-Server"})
    last_err = None
    attempts = max(1, int(retries))
    for attempt in range(attempts):
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                res_bytes = resp.read()
                if resp.status == 200:
                    try:
                        parsed = json.loads(res_bytes.decode("utf-8"))
                    except (UnicodeDecodeError, json.JSONDecodeError) as je:
                        raise BridgeError(f"Phản hồi JSON không hợp lệ từ GameBridge: {je}", status_code=502) from je
                    if not isinstance(parsed, dict):
                        raise BridgeError("Phản hồi từ GameBridge không đúng định dạng JSON object.", status_code=502)
                    return parsed
                raise BridgeError(f"HTTP {resp.status} từ GameBridge", status_code=resp.status)
        except urllib.error.HTTPError as he:
            body_bytes = b""
            try:
                body_bytes = he.read() or b""
            except Exception:
                pass
            finally:
                try:
                    he.close()
                except Exception:
                    pass
            err_msg = f"HTTP {he.code} từ GameBridge"
            if body_bytes:
                try:
                    err_json = json.loads(body_bytes.decode("utf-8", errors="replace"))
                    if isinstance(err_json, dict) and err_json.get("error"):
                        err_msg = str(err_json["error"])
                except Exception:
                    snippet = body_bytes.decode("utf-8", errors="replace").strip()
                    if snippet:
                        err_msg = f"HTTP {he.code}: {snippet[:200]}"
            last_err = BridgeError(err_msg, status_code=he.code)
            if attempt < attempts - 1 and he.code == 503:
                time.sleep(min(0.3 * (2 ** attempt), 3.0))
            else:
                break
        except BridgeError as be:
            last_err = be
            break
        except Exception as e:
            last_err = e
            if attempt < attempts - 1 and _is_retryable_bridge_error(e):
                time.sleep(min(0.3 * (2 ** attempt), 3.0))  # exponential backoff: 0.3s, 0.6s, 1.2s, 2.4s, capped 3.0s
            else:
                break
    raise last_err

def send_via_bridge(cmd):
    """Gửi lệnh trực tiếp vào JVM qua GameBridgeAgent nội bộ nếu có."""
    try:
        url = f"http://127.0.0.1:28888/api/game/cmd?cmd={urllib.parse.quote(cmd)}"
        res = bridge_call(url, timeout=2.0, retries=2)
        return bool(res and res.get("status") == "ok")
    except Exception:
        pass
    return False

def send_mod_actions_via_bridge(cmd):
    """Execute mod commands through the JVM handler only; never type into game chat."""
    url = f"http://127.0.0.1:28888/api/game/mod_action?cmd={urllib.parse.quote(cmd)}"
    result = bridge_call(url, timeout=3.0, retries=3)
    if not isinstance(result, dict) or result.get("status") != "ok":
        raise BridgeError(
            (result.get("error") if isinstance(result, dict) else None) or "GameBridge rejected the mod action.",
            status_code=400,
        )
    return result

def configure_punch_via_bridge():
    """Ask the Hùng Hero bridge to add this character's actual punch skill to Auto."""
    result = bridge_call("http://127.0.0.1:28888/api/game/configure_punch", timeout=2.5, retries=2)
    if not isinstance(result, dict) or result.get("status") != "ok":
        raise BridgeError(
            (result.get("error") if isinstance(result, dict) else None) or "Hùng Hero không xác nhận được chiêu Đấm.",
            status_code=502,
        )
    return result

def get_bridge_status():
    """Lấy trạng thái game thời gian thực từ JVM Bridge."""
    try:
        req = urllib.request.Request("http://127.0.0.1:28888/api/game/status", headers={"User-Agent": "NRO-Server"})
        with urllib.request.urlopen(req, timeout=1.5) as resp:
            if resp.status == 200:
                parsed = json.loads(resp.read().decode('utf-8'))
                if isinstance(parsed, dict):
                    return parsed
    except Exception:
        pass
    return None

def send_chat_command(c, wid=None):
    """
    Gửi một lệnh chat vào game một cách tin cậy 100%:
    1. Ưu tiên qua GameBridgeAgent (tức thì, 0 độ trễ, không lỗi giao diện).
    2. Fallback: dùng xdotool với phím xác nhận F1 (Left Softkey) và độ trễ 1.15s
       để tôn trọng giới hạn cooldown 1000ms trong mã nguồn Dragonboy.
    """
    if send_via_bridge(c):
        return True

    # Fallback xdotool
    with x11_lock:
        chat_open = is_chat_box_open()
        if not chat_open:
            # Dragonboy chat trigger: Phím '#' (numbersign) hoặc 'Return'
            cmd_open = ["xdotool", "key", "numbersign"]
            if wid:
                cmd_open = ["xdotool", "key", "--window", wid, "numbersign"]
            safe_run(cmd_open, timeout=2)
            time.sleep(0.35)
            if not is_chat_box_open():
                cmd_open_ret = ["xdotool", "key", "Return"]
                if wid:
                    cmd_open_ret = ["xdotool", "key", "--window", wid, "Return"]
                safe_run(cmd_open_ret, timeout=1)
                time.sleep(0.3)

        # Xóa sạch ô chat bằng click (X) và BackSpace
        cmd_click_clear = ["xdotool", "mousemove", "211", str(246 + MENU_BAR_OFFSET), "click", "1"]
        safe_run(cmd_click_clear, timeout=1)
        time.sleep(0.08)

        cmd_clear = ["xdotool", "key", "--repeat", "35", "--delay", "6", "BackSpace"]
        if wid:
            cmd_clear = ["xdotool", "key", "--window", wid, "--repeat", "35", "--delay", "6", "BackSpace"]
        safe_run(cmd_clear, timeout=1)
        time.sleep(0.08)

        # Gõ lệnh
        cmd_type = ["xdotool", "type", "--delay", "25", "--", c]
        if wid:
            cmd_type = ["xdotool", "type", "--window", wid, "--delay", "25", "--", c]
        safe_run(cmd_type, timeout=3)
        time.sleep(0.18)

        # Xác nhận lệnh: Trong Dragonboy, nút OK là Left Softkey (F1) hoặc click (80, 274)
        cmd_click_ok = ["xdotool", "mousemove", "80", str(274 + MENU_BAR_OFFSET), "click", "1"]
        safe_run(cmd_click_ok, timeout=2)
        time.sleep(0.1)

        # Gửi Return và F1 (F1 = Left Softkey trong MicroEmulator)
        safe_run(["xdotool", "key", "Return"], timeout=1)
        safe_run(["xdotool", "key", "F1"], timeout=1)

        # Chờ tối thiểu 1.15s vì Dragonboy có chat cooldown 1000ms
        time.sleep(0.5)
        if is_chat_box_open():
            safe_run(cmd_click_ok, timeout=1)
            safe_run(["xdotool", "key", "F1"], timeout=1)
            time.sleep(0.65)
        else:
            time.sleep(0.65)

    return True

@app.route('/api/quick_cmd', methods=['POST'])
def handle_quick_cmd():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    data = get_json_dict()
    raw_cmd = str(data.get("cmd", "")).strip()
    if not raw_cmd:
        return jsonify({"error": "Command is empty"}), 400

    cmds = [c.strip() for c in raw_cmd.replace(';', ',').split(',') if c.strip()]

    # Custom commands also go through the JVM bridge; never open the chat UI as fallback.
    if send_via_bridge(raw_cmd):
        return jsonify({"status": "ok", "method": "bridge", "sent_cmd": raw_cmd, "executed": cmds})
    return jsonify({"error": "GameBridge chưa sẵn sàng. Hãy khởi động lại game rồi thử lại."}), 503

@app.route('/api/mod_action', methods=['POST'])
def handle_mod_action():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    data = get_json_dict()
    raw_cmd = str(data.get("cmd", "")).strip().lower()
    if not raw_cmd:
        return jsonify({"error": "Missing mod action."}), 400

    allowed = {"cd", "locdo", "anhat", "gb", "s20", "kvt", "nb", "cflag", "xdh", "annguoi", "anquai", "anitem", "alogin", "sz", "checklag", "ahs", "cs", "xmap", "ts", "tdlt", "ats"}
    cmds = [cmd.strip() for cmd in raw_cmd.replace(";", ",").split(",") if cmd.strip()]
    if not cmds:
        return jsonify({"error": "Missing mod action."}), 400

    def is_valid_skill_cmd(c):
        if not c.startswith("skill"):
            return False
        parts = c[5:].split()
        if len(parts) == 1:
            return parts[0].isdigit() and 1 <= int(parts[0]) <= 10
        if len(parts) == 2:
            return parts[0].isdigit() and parts[1].isdigit() and 1 <= int(parts[0]) <= 10 and 1 <= int(parts[1]) <= 10
        return False

    def is_valid_zone_cmd(c):
        return c.startswith("k") and c[1:].isdigit() and 0 <= int(c[1:]) <= 99

    if any(cmd not in allowed and not is_valid_zone_cmd(cmd) and not is_valid_skill_cmd(cmd) for cmd in cmds):
        return jsonify({"error": "Unsupported mod action."}), 400

    try:
        result = send_mod_actions_via_bridge(",".join(cmds))
        return jsonify({"status": "ok", "method": "game_bridge", "executed": cmds, "details": result})
    except BridgeError as e:
        if 400 <= e.status_code < 500:
            return jsonify({"error": str(e)}), e.status_code
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), e.status_code
    except Exception as e:
        err_msg = str(e)
        if "Connection refused" in err_msg:
            err_msg = "GameBridge đang khởi động. Vui lòng bấm lại sau 2 giây..."
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {err_msg}"}), 503

@app.route('/api/assign_skill', methods=['POST'])
def handle_assign_skill():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    data = get_json_dict()
    try:
        skill_id = int(data.get("id"))
    except (ValueError, TypeError):
        return jsonify({"error": "ID chiêu thức không hợp lệ!"}), 400
    if skill_id < 0 or skill_id > 999:
        return jsonify({"error": "ID chiêu thức ngoài phạm vi hợp lệ!"}), 400

    mode = str(data.get("mode", "toggle") or "toggle").strip().lower()
    if mode not in ("toggle", "add", "remove", "set", "primary"):
        return jsonify({"error": "Chế độ gán chiêu không hợp lệ!"}), 400

    try:
        slot = int(data.get("slot", 1) or 1)
    except (ValueError, TypeError):
        slot = 1
    if slot < 1 or slot > 10:
        return jsonify({"error": "Ô Auto Skill phải từ 1 đến 10!"}), 400

    try:
        url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/assign_skill?id={skill_id}&mode={urllib.parse.quote(mode)}&slot={slot}"
        res_data = bridge_call(url, timeout=3.0, retries=2)
        if not isinstance(res_data, dict) or res_data.get("status") != "ok":
            return jsonify({"error": (res_data.get("error") if isinstance(res_data, dict) else None) or "Không thể gán chiêu thức."}), 400
        return jsonify({"status": "ok", "id": skill_id, "mode": mode, "slot": slot})
    except BridgeError as e:
        return jsonify({"error": str(e)}), e.status_code
    except Exception as e:
        err_msg = str(e)
        if "Connection refused" in err_msg:
            err_msg = "GameBridge đang khởi động. Vui lòng bấm lại sau 2 giây..."
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {err_msg}"}), 503

@app.route('/api/clean_bag', methods=['POST'])
def handle_clean_bag():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    try:
        url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/clean_bag"
        res_data = bridge_call(url, timeout=4.0, retries=2)
        if not isinstance(res_data, dict):
            return jsonify({"error": "Không nhận được phản hồi từ GameBridge."}), 502
        return jsonify(res_data)
    except BridgeError as e:
        return jsonify({"error": str(e)}), e.status_code
    except Exception as e:
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), 503

@app.route('/api/auto_clean', methods=['POST'])
def handle_auto_clean():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    data = get_json_dict()
    enabled = bool(data.get("enabled", True))
    try:
        url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/set_auto_clean?enabled={'true' if enabled else 'false'}"
        res_data = bridge_call(url, timeout=3.0, retries=2)
        if not isinstance(res_data, dict) or res_data.get("status") != "ok":
            return jsonify({"error": "Không cập nhật được chế độ tự dọn đồ rác."}), 502
        return jsonify(res_data)
    except BridgeError as e:
        return jsonify({"error": str(e)}), e.status_code
    except Exception as e:
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), 503

@app.route('/api/trash/set', methods=['POST'])
def handle_trash_set():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    data = get_json_dict()
    try:
        item_id = int(data.get("id"))
    except (ValueError, TypeError):
        return jsonify({"error": "ID vật phẩm không hợp lệ!"}), 400
    if item_id < 0 or item_id > 65535:
        return jsonify({"error": "ID vật phẩm ngoài phạm vi!"}), 400
    name = str(data.get("name") or f"Item #{item_id}").strip()[:80]
    action = str(data.get("action") or "sell").strip().lower()
    if action not in ("sell", "drop"):
        return jsonify({"error": "Hành động chỉ hỗ trợ sell hoặc drop!"}), 400
    try:
        q = urllib.parse.urlencode({"id": item_id, "name": name, "action": action})
        url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/trash_set?{q}"
        res_data = bridge_call(url, timeout=3.0, retries=2)
        if not isinstance(res_data, dict) or res_data.get("status") != "ok":
            return jsonify({"error": (res_data.get("error") if isinstance(res_data, dict) else None) or "Không thêm được vào danh sách rác."}), 400
        return jsonify(res_data)
    except BridgeError as e:
        return jsonify({"error": str(e)}), e.status_code
    except Exception as e:
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), 503

@app.route('/api/trash/remove', methods=['POST'])
def handle_trash_remove():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    data = get_json_dict()
    try:
        item_id = int(data.get("id"))
    except (ValueError, TypeError):
        return jsonify({"error": "ID vật phẩm không hợp lệ!"}), 400
    try:
        url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/trash_remove?id={item_id}"
        res_data = bridge_call(url, timeout=3.0, retries=2)
        if not isinstance(res_data, dict) or res_data.get("status") != "ok":
            return jsonify({"error": "Không xóa được vật phẩm khỏi danh sách rác."}), 502
        return jsonify(res_data)
    except BridgeError as e:
        return jsonify({"error": str(e)}), e.status_code
    except Exception as e:
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), 503

@app.route('/api/box_transfer', methods=['POST'])
def handle_box_transfer():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    data = get_json_dict()
    direction = str(data.get("direction") or "").strip().lower()
    if direction not in ("to_box", "from_box"):
        return jsonify({"error": "Hướng chuyển không hợp lệ (to_box / from_box)!"}), 400
    try:
        slot = int(data.get("slot", 0) or 0)
    except (ValueError, TypeError):
        return jsonify({"error": "Vị trí ô không hợp lệ!"}), 400
    if slot < 1 or slot > 200:
        return jsonify({"error": "Vị trí ô ngoài phạm vi!"}), 400
    try:
        item_id = int(data.get("id", -1))
    except (ValueError, TypeError):
        item_id = -1
    try:
        q = urllib.parse.urlencode({"direction": direction, "slot": slot, "id": item_id})
        url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/box_transfer?{q}"
        res_data = bridge_call(url, timeout=4.0, retries=2)
        if not isinstance(res_data, dict) or res_data.get("status") != "ok":
            return jsonify({"error": (res_data.get("error") if isinstance(res_data, dict) else None) or "Không thể chuyển rương lúc này."}), 400
        return jsonify(res_data)
    except BridgeError as e:
        return jsonify({"error": str(e)}), e.status_code
    except Exception as e:
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), 503

@app.route('/api/auto_farm', methods=['POST'])
def handle_auto_farm():
    """
    Tự động hóa hoàn toàn chức năng Treo Map & Auto Up SKH:
    1. Tự động bay map bằng Xmap (nếu có chọn map cụ thể).
    2. Chờ nhân vật bay tới map rồi đổi khu (zone) mong muốn.
    3. Tự động kích hoạt GỘP CẢ TDLT VÀ TÀN SÁT (không lo hết đậu/hết vé, nhân vật vẫn đánh liên tục):
       Lọc đồ SKH (locdo), Auto nhặt (anhat), Giữ map (gb), Chạy x5 (s20), Giảm đồ họa (xdh), Ẩn người (annguoi).
    """
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    data = get_json_dict()
    map_val = str(data.get("map", "")).strip()
    zone_val = str(data.get("zone", "")).strip()
    mode = str(data.get("mode", "all") or "all").strip().lower()
    if mode not in ("all", "tdlt", "ts"):
        return jsonify({"error": "Chế độ auto không hợp lệ (chỉ hỗ trợ all, tdlt, ts)."}), 400

    if data.get("resume") is True:
        # Vào treo lại: dùng map/khu/chế độ của lần treo gần nhất mà bridge vẫn giữ sau khi dừng
        st = get_bridge_status()
        if not st or not st.get("bridge_online"):
            return jsonify({"error": "Chưa kết nối được với game. Vui lòng thử lại sau vài giây."}), 503
        if st.get("autofarm_active"):
            return jsonify({"status": "ok", "message": "Nhân vật đang treo rồi."})
        try:
            last_map = int(st.get("autofarm_map", -1))
            last_zone = int(st.get("autofarm_zone", -1))
        except (ValueError, TypeError):
            last_map = last_zone = -1
        if last_map < 0:
            return jsonify({"error": "Chưa có lần treo nào để vào lại. Hãy chọn một chế độ treo trước."}), 409
        map_val = str(last_map)
        zone_val = str(last_zone) if last_zone >= 0 else ""
        mode = str(st.get("autofarm_mode") or "all").lower()
        if mode not in ("all", "tdlt", "ts"):
            mode = "all"

    punch_skill = {}
    pre_connect_failed = False
    try:
        punch_skill = configure_punch_via_bridge() or {}
    except Exception as e:
        pre_connect_failed = _is_retryable_bridge_error(e)
        print(f"[AUTO_FARM] Pre-configure punch note (will retry inside AutoFarm worker): {e}")

    try:
        query = f"map={urllib.parse.quote(map_val)}&zone={urllib.parse.quote(zone_val)}&mode={urllib.parse.quote(mode)}"
        url = f"http://127.0.0.1:28888/api/game/auto_farm?{query}"
        res_data = bridge_call(url, timeout=4.0, retries=1 if pre_connect_failed else 3)
        if not isinstance(res_data, dict) or res_data.get("status") != "ok":
            return jsonify({"error": (res_data.get("error") if isinstance(res_data, dict) else None) or "GameBridge từ chối lệnh Auto Farm."}), 502
        skill_num = punch_skill.get('skill', 1)
        traveling = bool(res_data.get('traveling'))
        target_map = res_data.get('map', map_val)
        if mode == "tdlt":
            mode_desc = "Chỉ TDLT (đã tắt Tàn Sát, tự dùng vé TĐLT + Goback + Auto Reconnect)"
        elif mode == "ts":
            mode_desc = "Chỉ Tàn Sát (đã tắt TDLT, đánh liên tục + Goback + Auto Reconnect)"
        else:
            mode_desc = "Combo TDLT + Tàn Sát 24/7 (Goback + TDLT + Tàn Sát + Auto Reconnect)"
        prefix = f"🚀 Đang bay Xmap tới Map {target_map} rồi tự động bật " if traveling else f"Đã gán chiêu đánh (skill{skill_num}) và bật "
        return jsonify({
            "status": "ok",
            "method": "bridge",
            "traveling": traveling,
            "message": f"{prefix}{mode_desc}!",
            "details": res_data
        })
    except BridgeError as e:
        if 400 <= e.status_code < 500:
            return jsonify({"error": str(e)}), e.status_code
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), e.status_code
    except Exception as e:
        err_msg = str(e)
        if "Connection refused" in err_msg:
            err_msg = "GameBridge đang khởi động. Vui lòng bấm lại sau 2 giây..."
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {err_msg}"}), 503

@app.route('/api/xmap', methods=['POST'])
def handle_xmap():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    data = get_json_dict()
    map_val = str(data.get("map", "")).strip()
    if not map_val.isdigit() or not (0 <= int(map_val) <= 999):
        return jsonify({"error": "Vui lòng chọn một Map cụ thể trong danh sách để bay!"}), 400
    map_id = int(map_val)
    try:
        url = f"http://127.0.0.1:28888/api/game/xmap?map={map_id}"
        res_data = bridge_call(url, timeout=3.0, retries=2)
        if res_data.get("status") == "ok":
            return jsonify({
                "status": "ok",
                "map": map_id,
                "message": f"🚀 Đã kích hoạt Xmap bay tới Map {map_id}!"
            })
        return jsonify({"error": f"Không thể kích hoạt Xmap: {res_data.get('error', 'Lỗi')}"}), 500
    except BridgeError as e:
        if 400 <= e.status_code < 500:
            return jsonify({"error": str(e)}), e.status_code
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), e.status_code
    except Exception as e:
        err_msg = str(e)
        if "Connection refused" in err_msg:
            err_msg = "GameBridge đang khởi động. Vui lòng bấm lại sau 2 giây..."
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {err_msg}"}), 503

@app.route('/api/stop_farm', methods=['POST'])
def handle_stop_farm():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    try:
        url = "http://127.0.0.1:28888/api/game/stop_farm"
        res_data = bridge_call(url, timeout=3.0, retries=2)
        if not isinstance(res_data, dict) or res_data.get("status") != "ok":
            return jsonify({"error": (res_data.get("error") if isinstance(res_data, dict) else None) or "Không thể dừng Auto Farm."}), 502
        return jsonify({
            "status": "ok",
            "message": "Đã dừng toàn bộ Auto & khôi phục hiển thị đồ họa!",
            "details": res_data
        })
    except BridgeError as e:
        if 400 <= e.status_code < 500:
            return jsonify({"error": str(e)}), e.status_code
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), e.status_code
    except Exception as e:
        err_msg = str(e)
        if "Connection refused" in err_msg:
            err_msg = "GameBridge đang khởi động. Vui lòng bấm lại sau 2 giây..."
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {err_msg}"}), 503

@app.route('/api/set_auto_buy_tdlt', methods=['POST'])
def handle_set_auto_buy_tdlt():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    data = get_json_dict()
    pref_raw = str(data.get("enabled", "auto") or "auto").strip().lower()
    if pref_raw not in ("auto", "on", "off", "true", "false", "1", "0"):
        return jsonify({"error": "Chế độ tự mua TDLT không hợp lệ (chỉ hỗ trợ auto, on, off)."}), 400
    params = [f"enabled={urllib.parse.quote(pref_raw)}"]
    if "qty" in data and data.get("qty") not in (None, ""):
        try:
            qty = int(data.get("qty"))
        except (ValueError, TypeError):
            return jsonify({"error": "Số lượng mua TDLT phải là số nguyên từ 1 đến 20."}), 400
        if qty < 1 or qty > 20:
            return jsonify({"error": "Số lượng mua TDLT phải từ 1 đến 20."}), 400
        params.append(f"qty={qty}")
    try:
        url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/set_auto_buy_tdlt?{'&'.join(params)}"
        res_data = bridge_call(url, timeout=3.0, retries=2)
        if not isinstance(res_data, dict) or res_data.get("status") != "ok":
            return jsonify({"error": (res_data.get("error") if isinstance(res_data, dict) else None) or "Không lưu được cài đặt tự mua TDLT."}), 502
        return jsonify(res_data)
    except BridgeError as e:
        return jsonify({"error": str(e)}), e.status_code
    except Exception as e:
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), 503

@app.route('/api/buy_tdlt', methods=['POST'])
def handle_buy_tdlt():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    data = get_json_dict()
    params = []
    if "qty" in data and data.get("qty") not in (None, ""):
        try:
            qty = int(data.get("qty"))
        except (ValueError, TypeError):
            return jsonify({"error": "Số lượng mua TDLT phải là số nguyên từ 1 đến 20."}), 400
        if qty < 1 or qty > 20:
            return jsonify({"error": "Số lượng mua TDLT phải từ 1 đến 20."}), 400
        params.append(f"qty={qty}")
    qs = f"?{'&'.join(params)}" if params else ""
    try:
        url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/buy_tdlt{qs}"
        res_data = bridge_call(url, timeout=4.0, retries=2)
        if not isinstance(res_data, dict):
            return jsonify({"error": "Không nhận được phản hồi từ GameBridge."}), 502
        return jsonify(res_data)
    except BridgeError as e:
        return jsonify({"error": str(e)}), e.status_code
    except Exception as e:
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), 503

@app.route('/api/set_auto_claim_free_charm', methods=['POST'])
def handle_set_auto_claim_free_charm():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    data = get_json_dict()
    params = []
    if "enabled" in data:
        raw_en = data.get("enabled")
        if isinstance(raw_en, bool):
            params.append(f"enabled={'on' if raw_en else 'off'}")
        else:
            en_str = str(raw_en or "").strip().lower()
            if en_str not in ("on", "off", "true", "false", "1", "0"):
                return jsonify({"error": "Trạng thái tự nhận bùa miễn phí không hợp lệ."}), 400
            params.append(f"enabled={urllib.parse.quote(en_str)}")
    if "keywords" in data and data.get("keywords") is not None:
        kw = str(data.get("keywords")).replace("\r", " ").replace("\n", " ").strip()[:240]
        params.append(f"keywords={urllib.parse.quote(kw)}")
    qs = f"?{'&'.join(params)}" if params else ""
    try:
        url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/set_auto_claim_free_charm{qs}"
        res_data = bridge_call(url, timeout=3.0, retries=2)
        if not isinstance(res_data, dict) or res_data.get("status") != "ok":
            return jsonify({"error": (res_data.get("error") if isinstance(res_data, dict) else None) or "Không lưu được cài đặt tự nhận bùa miễn phí."}), 502
        return jsonify(res_data)
    except BridgeError as e:
        return jsonify({"error": str(e)}), e.status_code
    except Exception as e:
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), 503

@app.route('/api/claim_free_charm', methods=['POST'])
def handle_claim_free_charm():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    data = get_json_dict()
    params = []
    if "keywords" in data and data.get("keywords") is not None:
        kw = str(data.get("keywords")).replace("\r", " ").replace("\n", " ").strip()[:240]
        if kw:
            params.append(f"keywords={urllib.parse.quote(kw)}")
    qs = f"?{'&'.join(params)}" if params else ""
    try:
        url = f"http://{BRIDGE_HOST}:{BRIDGE_PORT}/api/game/claim_free_charm{qs}"
        res_data = bridge_call(url, timeout=4.0, retries=2)
        if not isinstance(res_data, dict):
            return jsonify({"error": "Không nhận được phản hồi từ GameBridge."}), 502
        return jsonify(res_data)
    except BridgeError as e:
        return jsonify({"error": str(e)}), e.status_code
    except Exception as e:
        return jsonify({"error": f"GameBridge chưa sẵn sàng: {e}"}), 503

@app.route('/api/game_status', methods=['GET'])
def handle_game_status():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized"}), 403
    st = get_bridge_status()
    if st:
        return jsonify({"status": "ok", "game": st})
    return jsonify({"status": "offline", "game": None})

def get_menu_layout():
    """
    Tự động phân tích màn hình game để nhận diện bố cục Menu:
    - 5 nút (Đã có tài khoản): [Chơi tiếp, Chơi mới, Đổi tài khoản, Máy chủ, Cấu hình]
    - 4 nút (Mới khởi động game): [Chơi mới, Đổi tài khoản, Máy chủ, Cấu hình]
    """
    try:
        im = _grab_game_frame_rgb()
        if im is not None:
            try:
                # Kiểm tra pixel tại (120, 144)
                # Với layout 5 nút: (120, 144) là tâm nút 'Chơi tiếp' màu cam (r > 180, g > 110)
                # Với layout 4 nút: (120, 144) là hình nền phong cảnh tối phía trên các nút (r < 130)
                r, g, b = im.getpixel((120, 144))[:3]
                if r > 180 and g > 110:
                    return 5
            finally:
                im.close()
    except Exception as e:
        print(f"[LAYOUT] Lỗi kiểm tra bố cục menu: {e}")
    return 4

def dismiss_error_popup_if_any():
    """Tự động phát hiện và xử lý mọi màn hình trung gian: Launcher, Tải dữ liệu, Thông báo, Menu chính."""
    try:
        im = _grab_game_frame_rgb()
        if im is not None:
            try:
                # 1. Phát hiện màn hình Launcher chờ Start (nền trắng tinh góc trên và giữa)
                if _is_launcher_screen(im):
                    _trigger_launcher_start()
                    time.sleep(0.4)
                    return True

                # 2. Phát hiện màn hình 'Vui lòng tải dữ liệu để chơi' (nền đen + nút cam)
                if _is_download_data_screen(im):
                    _trigger_download_data_click()
                    time.sleep(1.0)
                    return True

                # 3. Phát hiện popup parchment nền giấy vàng (kiểm tra các điểm lề không dính chữ)
                parchment_pts = [(50, 260), (190, 260), (50, 280), (190, 280), (120, 270), (120, 220)]
                is_parchment = any(
                    im.getpixel(pt)[0] > 190 and im.getpixel(pt)[1] > 180 and im.getpixel(pt)[2] > 140
                    for pt in parchment_pts
                )
                if is_parchment:
                    # 3a. Kiểm tra nút [ Có ] tại (80, 320) (trong hộp thoại 'Bạn sẽ mất tài khoản đang chơi...')
                    r_co, g_co, b_co = im.getpixel((80, 320))[:3]
                    if r_co > 180 and 100 < g_co < 185 and b_co < 90:
                        _click_game_point(80, 320, also_return=True)
                        time.sleep(0.4)
                        return True

                    # 3b. Kiểm tra nút [ OK ] tại (119, 318) hoặc (119, 320) (trong hộp thoại 'Xin khởi động lại game...' hoặc thông báo lỗi)
                    r_ok, g_ok, b_ok = im.getpixel((119, 318))[:3]
                    if not (r_ok > 180 and 100 < g_ok < 185 and b_ok < 90):
                        r_ok, g_ok, b_ok = im.getpixel((119, 320))[:3]
                    if r_ok > 180 and 100 < g_ok < 185 and b_ok < 90:
                        _click_game_point(119, 318, also_return=True, also_space=True)
                        time.sleep(0.4)
                        return True

                    # 3c. Fallback nút OK ở giữa (120, 285)
                    _click_game_point(120, 285, also_return=True)
                    time.sleep(0.3)
                    return True

                # 4. Kiểm tra nút Đóng/OK màu cam tại (120, 255)
                r, g, b = im.getpixel((120, 255))[:3]
                if r > 180 and 100 < g < 185 and b < 100:
                    _click_game_point(120, 255, also_return=True)
                    time.sleep(0.3)
                    return True

                # 5. Tự động bấm 'Chơi tiếp' / 'Chơi TK' nếu đang ở Menu chính và không bị popup che
                r_ct, g_ct, b_ct = im.getpixel((120, 144))[:3]
                if r_ct > 180 and 100 < g_ct < 185 and b_ct < 90 and not is_parchment:
                    st = get_bridge_status()
                    if not st or not st.get("in_game"):
                        _click_game_point(120, 144, also_return=True)
                        time.sleep(0.5)
                        return True
            finally:
                im.close()
    except Exception as e:
        print(f"[POPUP] Lỗi kiểm tra popup: {e}")
    return False

def emulator_ui_watchdog_worker():
    """
    Lightweight 24/7 background watchdog:
    1. Tự động khởi động lại tiến trình emulator nếu bị dừng hẳn (Game chưa bật).
    2. Tự động kích hoạt MIDlet nếu MicroEmulator đang dừng ở màn hình Launcher hoặc màn hình tải dữ liệu lần đầu.
    (Không tự ý đóng hộp thoại parchment hay tự bấm menu khi người dùng đang thao tác trong game).
    """
    time.sleep(15.0)
    last_restart_ts = 0.0
    last_dl_click_ts = 0.0
    down_streak = 0
    launcher_stuck_streak = 0
    white_screen_streak = 0
    bridge_dead_streak = 0
    while True:
        st = None
        try:
            now = time.time()
            if is_game_off():
                # Không tự bật lại khi người dùng đã tắt game; tắt nốt nếu máy chủ vừa khởi động lại
                down_streak = launcher_stuck_streak = white_screen_streak = bridge_dead_streak = 0
                if _is_emulator_process_running():
                    print("[WATCHDOG] Người dùng đã tắt game, dừng tiến trình giả lập.")
                    stop_emulator()
                time.sleep(4.0)
                continue
            if not is_emulator_running():
                down_streak += 1
                launcher_stuck_streak = 0
                white_screen_streak = 0
                bridge_dead_streak = 0
                if down_streak >= 2 and (now - last_restart_ts > 30.0):
                    last_restart_ts = now
                    down_streak = 0
                    print("[WATCHDOG] Phát hiện tiến trình giả lập chưa chạy, đang tự động khởi động lại...")
                    try:
                        restart_emulator(clean_cache=False)
                        _ensure_boot_autologin_running()
                    except Exception as re_err:
                        print(f"[WATCHDOG] Lỗi tự khởi động lại emulator: {re_err}")
                time.sleep(4.0)
                continue
            down_streak = 0

            st = get_bridge_status()
            if st is None:
                bridge_dead_streak += 1
                # Catch frozen JVM / Swing "Unable to start launcher MIDlet" dialog where emulator PID lives but bridge HTTP is gone
                if bridge_dead_streak >= 10 and (now - last_restart_ts > 45.0):
                    last_restart_ts = now
                    bridge_dead_streak = 0
                    launcher_stuck_streak = 0
                    white_screen_streak = 0
                    print("[WATCHDOG] GameBridge không phản hồi kéo dài (nghi lỗi Launcher NPE/treo JVM), đang khởi động lại emulator...")
                    try:
                        restart_emulator(clean_cache=False)
                        _ensure_boot_autologin_running()
                    except Exception as re_err:
                        print(f"[WATCHDOG] Lỗi restart emulator từ bridge treo: {re_err}")
                time.sleep(3.0)
                continue
            bridge_dead_streak = 0

            if st and (st.get("startup_error") or not st.get("midlet_loaded", True)):
                white_screen_streak = 0
                if st.get("startup_error"):
                    if now - last_restart_ts > 15.0:
                        print("[WATCHDOG] Phát hiện hộp lỗi 'Unable to start MIDlet', tự động restart emulator ngay...")
                        last_restart_ts = now
                        launcher_stuck_streak = 0
                        try:
                            restart_emulator(clean_cache=False)
                            _ensure_boot_autologin_running()
                        except Exception as re_err:
                            print(f"[WATCHDOG] Lỗi restart emulator từ startup_error: {re_err}")
                    time.sleep(3.0)
                    continue
                if not st.get("launch_in_progress"):
                    _trigger_launcher_start()
                launcher_stuck_streak += 1
                if launcher_stuck_streak >= 15 and (now - last_restart_ts > 45.0):
                    last_restart_ts = now
                    launcher_stuck_streak = 0
                    print("[WATCHDOG] MIDlet kẹt ở Launcher quá lâu (>30s), tự động restart emulator sạch...")
                    try:
                        restart_emulator(clean_cache=False)
                        _ensure_boot_autologin_running()
                    except Exception as re_err:
                        print(f"[WATCHDOG] Lỗi restart emulator từ Launcher: {re_err}")
                time.sleep(2.0)
                continue

            launcher_stuck_streak = 0
            if not st or not st.get("in_game"):
                im = _grab_game_frame_rgb()
                if im is not None:
                    try:
                        # Khi midlet_loaded=True, khung trắng thoáng qua thường là màn hình splash/loading game;
                        # chỉ restart nếu màn hình trắng kéo dài >60s mà chưa có danh sách máy chủ.
                        if _is_launcher_screen(im):
                            if not (st and st.get("servers")):
                                white_screen_streak += 1
                                if white_screen_streak >= 30 and (now - last_restart_ts > 60.0):
                                    last_restart_ts = now
                                    white_screen_streak = 0
                                    print("[WATCHDOG] Màn hình trắng kéo dài >60s sau khi nạp MIDlet, tự động restart emulator...")
                                    try:
                                        restart_emulator(clean_cache=False)
                                        _ensure_boot_autologin_running()
                                    except Exception as re_err:
                                        print(f"[WATCHDOG] Lỗi restart emulator từ màn hình trắng: {re_err}")
                            else:
                                white_screen_streak = 0
                        else:
                            white_screen_streak = 0
                            if (not (st and st.get("download_in_progress"))
                                    and _is_download_data_screen(im)
                                    and (now - last_dl_click_ts >= 15.0)):
                                last_dl_click_ts = now
                                print("[WATCHDOG] Phát hiện màn hình 'Vui lòng tải dữ liệu để chơi', tự động bấm Tải dữ liệu...")
                                _trigger_download_data_click()
                    finally:
                        im.close()
            else:
                white_screen_streak = 0
        except Exception:
            pass
        # Adaptive sleep: 2s nếu chưa in_game (theo dõi chặt hơn), 5s nếu đang chơi bình thường
        time.sleep(2.0 if not (st and st.get("in_game")) else 5.0)

# Bật khi người dùng tự chọn tài khoản/máy chủ trên web, để auto-login không ghi đè bằng NRO_USER/NRO_SERVER
_user_session_override = threading.Event()

def _resolve_autologin_target(st, entered_once, env_user, env_pass, env_server):
    """
    Lần vào game đầu tiên dùng tài khoản từ biến môi trường. Sau đó (hoặc khi người dùng đã tự chọn tài khoản)
    dùng phiên game đang lưu trong RMS: user/pass rỗng nghĩa là JVM tự lấy tài khoản đăng nhập gần nhất.
    """
    if (entered_once or _user_session_override.is_set()) and read_rms_saved_info()["has_saved"]:
        try:
            live_server = int(st.get("server_num") or 0)
        except (ValueError, TypeError):
            live_server = 0
        return "", "", live_server if live_server > 0 else env_server
    return env_user, env_pass, env_server

def boot_autologin_worker():
    """
    Tự động đăng nhập và duy trì kết nối / vào map treo sau khi container khởi động lại,
    bảo trì hoặc mất kết nối, dựa trên biến môi trường (không lưu mật khẩu vào Git hay log):
      - NRO_USER, NRO_PASS: tài khoản đăng nhập tự động (bắt buộc để kích hoạt)
      - NRO_SERVER: số thứ tự máy chủ (vd: 7 = Vũ trụ 7)
      - NRO_FARM_MAP: ID map cần treo (vd: 11; bỏ trống nếu chỉ auto-login)
      - NRO_FARM_ZONE: khu cần treo (vd: 5; mặc định -1 = giữ khu hiện tại)
      - NRO_FARM_MODE: all | ts | tdlt (mặc định all)
      - NRO_AUTO_FARM: "1" bật cả khi không đặt map, "0" chỉ login không tự bật farm
    """
    nro_user = (os.environ.get("NRO_USER") or "").strip()
    nro_pass = (os.environ.get("NRO_PASS") or "").strip()
    if not nro_user or not nro_pass:
        return

    try:
        nro_server = int((os.environ.get("NRO_SERVER") or "0").strip() or "0")
    except ValueError:
        nro_server = 0

    raw_map = (os.environ.get("NRO_FARM_MAP") or "").strip()
    try:
        farm_map = int(raw_map) if raw_map != "" else -1
    except ValueError:
        farm_map = -1

    raw_zone = (os.environ.get("NRO_FARM_ZONE") or "").strip()
    try:
        farm_zone = int(raw_zone) if raw_zone != "" else -1
    except ValueError:
        farm_zone = -1

    farm_mode = (os.environ.get("NRO_FARM_MODE") or "all").strip().lower()
    if farm_mode not in ("all", "ts", "tdlt"):
        farm_mode = "all"

    auto_farm_env = (os.environ.get("NRO_AUTO_FARM") or "").strip()
    want_farm = (auto_farm_env == "1") or (farm_map >= 0 and auto_farm_env != "0")

    print(f"[BOOT_AUTOLOGIN] Enabled (server={nro_server}, want_farm={want_farm}, map={farm_map}, zone={farm_zone}, mode={farm_mode}).")

    # Wait until bridge + MIDlet + server list are ready and keep supervising disconnects 24/7
    ready_since = 0.0
    dc_since = 0.0
    farm_armed = False
    entered_once = False
    attempt = 0
    while True:
        time.sleep(10.0 if entered_once and dc_since == 0.0 else 2.5)
        try:
            st = bridge_call("http://127.0.0.1:28888/api/game/status", timeout=2.5, retries=1)
        except Exception:
            ready_since = 0.0
            dc_since = 0.0
            continue

        if (not isinstance(st, dict)
                or not st.get("bridge_online")
                or not st.get("midlet_loaded")
                or st.get("startup_error")
                or st.get("launch_in_progress")):
            ready_since = 0.0
            dc_since = 0.0
            continue

        if st.get("in_game"):
            dc_since = 0.0
            entered_once = True
            if want_farm and not farm_armed and st.get("autofarm_saved"):
                # Người dùng đã chọn map hoặc đã bấm dừng: cài đặt đã lưu được ưu tiên hơn biến môi trường
                farm_armed = True
                print("[BOOT_AUTOLOGIN] In-game confirmed; keeping the saved AutoFarm choice.")
            elif want_farm and not farm_armed:
                cur_af_active = bool(st.get("autofarm_active"))
                cur_af_map = st.get("autofarm_map")
                cur_af_zone = st.get("autofarm_zone")
                map_mismatch = (farm_map >= 0 and cur_af_map != farm_map)
                zone_mismatch = (farm_zone >= 0 and cur_af_zone != farm_zone)
                if (not cur_af_active) or map_mismatch or zone_mismatch:
                    map_str = str(farm_map) if farm_map >= 0 else ""
                    zone_str = str(farm_zone) if farm_zone >= 0 else ""
                    query = (
                        f"map={urllib.parse.quote(map_str)}"
                        f"&zone={urllib.parse.quote(zone_str)}"
                        f"&mode={urllib.parse.quote(farm_mode)}"
                    )
                    try:
                        res = bridge_call(f"http://127.0.0.1:28888/api/game/auto_farm?{query}", timeout=4.0, retries=2)
                        if isinstance(res, dict) and res.get("status") == "ok":
                            farm_armed = True
                            print(f"[BOOT_AUTOLOGIN] In-game confirmed; started AutoFarm (map={map_str or 'current'}, zone={zone_str or 'any'}, mode={farm_mode}).")
                    except Exception as farm_err:
                        print(f"[BOOT_AUTOLOGIN] AutoFarm trigger retry note: {farm_err}")
                        time.sleep(5.0)
                else:
                    farm_armed = True
                    print(f"[BOOT_AUTOLOGIN] In-game confirmed; AutoFarm already active at map={cur_af_map}, zone={cur_af_zone}.")
            elif not want_farm and not farm_armed:
                farm_armed = True
                print("[BOOT_AUTOLOGIN] In-game confirmed; continuing background disconnect supervision.")
            continue

        # Do not hijack manual account switching or abort an active resource download
        if st.get("manual_account_switch") or st.get("download_in_progress"):
            ready_since = 0.0
            dc_since = 0.0
            continue

        servers = st.get("servers") or []
        if not servers:
            ready_since = 0.0
            continue

        now = time.time()
        if entered_once:
            # Let GameBridgeAgent's internal watchdog try first for ~40s before forcing env-var login fallback
            if dc_since == 0.0:
                dc_since = now
                continue
            if now - dc_since < 40.0:
                continue
        else:
            if ready_since == 0.0:
                ready_since = now
                continue
            # Give GameBridgeAgent watchdog time to auto-click "Tải dữ liệu" and download initial assets
            if now - ready_since < 12.0:
                continue

        attempt += 1
        login_user, login_pass, login_server = _resolve_autologin_target(
            st, entered_once, nro_user, nro_pass, nro_server
        )
        source = "env" if login_user else "saved_session"
        print(f"[BOOT_AUTOLOGIN] Triggering direct login (attempt #{attempt}, server={login_server}, source={source})...")
        ok = login_via_bridge(login_user, login_pass, login_server)
        if ok:
            # Wait up to 25s for login handshake & resource load to enter game
            for _ in range(10):
                time.sleep(2.5)
                try:
                    st_chk = bridge_call("http://127.0.0.1:28888/api/game/status", timeout=2.0, retries=1)
                    if isinstance(st_chk, dict) and st_chk.get("in_game"):
                        dc_since = 0.0
                        entered_once = True
                        break
                except Exception:
                    pass
            else:
                print("[BOOT_AUTOLOGIN] Not in-game yet after 25s; waiting 30s before retry...")
                time.sleep(30.0)
        else:
            time.sleep(15.0)

_boot_autologin_lock = threading.Lock()
_boot_autologin_thread = None

def _ensure_boot_autologin_running():
    """Khởi chạy lại boot_autologin_worker nếu có cấu hình NRO_USER/NRO_PASS và emulator vừa restart."""
    if not _should_start_background_workers():
        return
    if not ((os.environ.get("NRO_USER") or "").strip() and (os.environ.get("NRO_PASS") or "").strip()):
        return
    global _boot_autologin_thread
    with _boot_autologin_lock:
        if _boot_autologin_thread is not None and _boot_autologin_thread.is_alive():
            return
        _boot_autologin_thread = threading.Thread(target=boot_autologin_worker, daemon=True)
        _boot_autologin_thread.start()

def _should_start_background_workers():
    return not os.environ.get("PYTEST_CURRENT_TEST") and os.environ.get("DISABLE_BACKGROUND_WORKERS") != "1"

if _should_start_background_workers():
    _ui_watchdog_thread = threading.Thread(target=emulator_ui_watchdog_worker, daemon=True)
    _ui_watchdog_thread.start()
    _ensure_boot_autologin_running()

# =========================================================================
# J2ME Record Management System (RMS) - Quản lý Tài khoản & Máy chủ Tự Động
# =========================================================================

def get_all_suite_dirs():
    """
    Trả về danh sách tất cả các thư mục suite RMS của MicroEmulator để đảm bảo ghi đúng 100%.
    Bao gồm suite-Dragonboy250 v3.0, suite-null, và tất cả thư mục suite-* hiện có.
    Khi MICROEMULATOR_HOME được đặt tường minh, chỉ thao tác trong thư mục đó (tránh chạm vào $HOME của máy chủ/host).
    """
    explicit_home = (os.environ.get("MICROEMULATOR_HOME") or "").strip()
    if explicit_home:
        primary_home = explicit_home
        base_dirs = [primary_home]
    else:
        env_home = (os.environ.get("HOME") or "").strip()
        if os.name == "posix":
            primary_home = os.path.join(env_home or "/data", ".microemulator")
            base_dirs = [primary_home, "/root/.microemulator", os.path.expanduser("~/.microemulator")]
        else:
            primary_home = os.path.join(env_home or os.path.expanduser("~"), ".microemulator")
            base_dirs = [primary_home]

    seen_bases = set()
    unique_bases = []
    for base in base_dirs:
        if not base:
            continue
        norm = os.path.normpath(base)
        if norm not in seen_bases:
            seen_bases.add(norm)
            unique_bases.append(norm)

    suite_dirs = []
    for base in unique_bases:
        try:
            if os.path.exists(base):
                for name in sorted(os.listdir(base)):
                    suite_dir = os.path.join(base, name)
                    if name.startswith("suite-") and suite_dir not in suite_dirs:
                        suite_dirs.append(suite_dir)
            for name in ("suite-Dragonboy250 v3.0", "suite-null"):
                suite_dir = os.path.join(base, name)
                if suite_dir not in suite_dirs:
                    suite_dirs.append(suite_dir)
        except Exception:
            pass

    if not suite_dirs:
        suite_dirs.append(os.path.join(primary_home, "suite-Dragonboy250 v3.0"))

    for d in suite_dirs:
        try:
            os.makedirs(d, exist_ok=True)
        except Exception:
            pass
    return list(suite_dirs)

def get_rms_suite_dir():
    dirs = get_all_suite_dirs()
    explicit_home = (os.environ.get("MICROEMULATOR_HOME") or "").strip()
    primary_home = explicit_home or os.path.join(os.environ.get("HOME", "/data"), ".microemulator")
    return dirs[0] if dirs else os.path.join(primary_home, "suite-Dragonboy250 v3.0")

def cleanup_corrupted_rms_cache():
    """Xóa toàn bộ cache dữ liệu bị hỏng (CRC corruption) của Dragonboy, giữ nguyên tài khoản & máy chủ đã lưu."""
    suite_dirs = get_all_suite_dirs()
    preserved = {"vjacc.rs", "vjpass.rs", "vjsvselect.rs", "vjcheck.rs"}
    cleared = 0
    for sdir in suite_dirs:
        if not os.path.exists(sdir):
            continue
        try:
            for fname in os.listdir(sdir):
                if fname not in preserved:
                    fpath = os.path.join(sdir, fname)
                    if os.path.isfile(fpath) or os.path.islink(fpath):
                        os.remove(fpath)
                        cleared += 1
                    elif os.path.isdir(fpath):
                        shutil.rmtree(fpath, ignore_errors=True)
                        cleared += 1
        except Exception as e:
            print(f"[REPAIR] Lỗi dọn dẹp cache {sdir}: {e}")
    print(f"[REPAIR] Đã dọn sạch {cleared} file cache hỏng.")
    return cleared

def make_rs_bytes(store_name, records):
    """
    Tạo nội dung file .rs nhị phân MicroEmulator 2.0.4 tương thích 100%:
    - 2 bytes unsigned short (big-endian): độ dài tên store
    - tên store UTF-8 bytes
    - 4 bytes int (big-endian): version (1)
    - 8 bytes long (big-endian): lastModified (epoch ms)
    - 4 bytes int (big-endian): nextRecordID
    - Lặp từng record:
        - 4 bytes int: recordId
        - 4 bytes int: length
        - raw data bytes
    """
    name_bytes = store_name.encode('utf-8')
    buf = bytearray()
    buf += struct.pack('>H', len(name_bytes))
    buf += name_bytes
    version = 1
    last_modified = int(time.time() * 1000)
    next_rec_id = max(records.keys(), default=0) + 1
    buf += struct.pack('>i', version)
    buf += struct.pack('>q', last_modified)
    buf += struct.pack('>i', next_rec_id)
    for rec_id, rec_data in records.items():
        if isinstance(rec_data, str):
            rec_data = rec_data.encode('utf-8')
        elif isinstance(rec_data, int):
            rec_data = bytes([rec_data])
        buf += struct.pack('>i', rec_id)
        buf += struct.pack('>i', len(rec_data))
        buf += rec_data
    return bytes(buf)

def read_rs_records(filepath):
    """Đọc cấu trúc file .rs của MicroEmulator trả về (store_name, {id: bytes})."""
    if not os.path.exists(filepath):
        return None, {}
    try:
        with open(filepath, 'rb') as f:
            data = f.read()
        if len(data) < 18:
            return None, {}
        offset = 0
        name_len = struct.unpack_from('>H', data, offset)[0]
        offset += 2
        if offset + name_len + 16 > len(data):
            return None, {}
        store_name = data[offset:offset+name_len].decode('utf-8', errors='ignore')
        offset += name_len
        version, last_mod, next_id = struct.unpack_from('>iqi', data, offset)
        offset += 16
        records = {}
        while offset + 8 <= len(data):
            rec_id, rec_len = struct.unpack_from('>ii', data, offset)
            offset += 8
            if rec_len >= 0 and offset + rec_len <= len(data):
                records[rec_id] = data[offset:offset+rec_len]
                offset += rec_len
            else:
                break
        return store_name, records
    except Exception as e:
        print(f"[RMS] Lỗi đọc file {filepath}: {e}")
        return None, {}

def write_rms_account(username, password="", server_num=0):
    """
    Ghi trực tiếp tài khoản, mật khẩu và máy chủ vào RecordStore RMS của game NRO:
    - vjacc.rs: tài khoản (username lowercase trim)
    - vjpass.rs: mật khẩu (password)
    - vjcheck.rs: ghi nhớ tài khoản (1)
    - vjsvselect.rs: máy chủ đã chọn (server_num - 1, trong đoạn 0..12)
    Ghi đồng bộ nguyên tử vào tất cả các thư mục suite RMS để đảm bảo emulator luôn nhận diện 100%.
    """
    clean_user = username.strip().lower()
    clean_pass = password.strip()

    bytes_acc = make_rs_bytes("vjacc", {1: clean_user})
    bytes_pass = make_rs_bytes("vjpass", {1: clean_pass}) if clean_pass else None
    bytes_check = make_rs_bytes("vjcheck", {1: 1})
    bytes_sv = None
    if server_num and int(server_num) > 0:
        sv_idx = max(0, min(MAX_SERVER_NUM - 1, int(server_num) - 1))
        bytes_sv = make_rs_bytes("vjsvselect", {1: sv_idx})

    suite_dirs = get_all_suite_dirs()
    for sdir in suite_dirs:
        try:
            os.makedirs(sdir, exist_ok=True)
            _atomic_write_bytes(os.path.join(sdir, "vjacc.rs"), bytes_acc, prefix="vjacc-")
            if bytes_pass:
                _atomic_write_bytes(os.path.join(sdir, "vjpass.rs"), bytes_pass, prefix="vjpass-")
            _atomic_write_bytes(os.path.join(sdir, "vjcheck.rs"), bytes_check, prefix="vjcheck-")
            if bytes_sv:
                _atomic_write_bytes(os.path.join(sdir, "vjsvselect.rs"), bytes_sv, prefix="vjsv-")
            print(f"[RMS] Đã ghi cấu hình thành công tại: {sdir}")
        except Exception as e:
            print(f"[RMS] Lỗi ghi cấu hình tại {sdir}: {e}")

    return True

def read_rms_saved_info():
    """Đọc thông tin tài khoản và máy chủ hiện được lưu trong RMS của game."""
    try:
        suite_dirs = get_all_suite_dirs()
        user = ""
        server = 7
        for sdir in suite_dirs:
            acc_path = os.path.join(sdir, "vjacc.rs")
            sv_path = os.path.join(sdir, "vjsvselect.rs")

            if not user and os.path.exists(acc_path):
                _, recs = read_rs_records(acc_path)
                if 1 in recs:
                    user = recs[1].decode('utf-8', errors='ignore')

            if os.path.exists(sv_path):
                _, recs = read_rs_records(sv_path)
                if 1 in recs and len(recs[1]) > 0:
                    server = int(recs[1][0]) + 1

            if user:
                break

        return {"username": user, "server": server, "has_saved": bool(user)}
    except Exception as e:
        print(f"[RMS] Lỗi đọc thông tin đã lưu: {e}")
        return {"username": "", "server": 7, "has_saved": False}

_auto_enter_lock = threading.Lock()
_auto_enter_cancel_event = None

def _spawn_auto_enter_worker():
    global _auto_enter_cancel_event
    with _auto_enter_lock:
        if _auto_enter_cancel_event is not None:
            _auto_enter_cancel_event.set()
        cancel_ev = threading.Event()
        _auto_enter_cancel_event = cancel_ev
    t = threading.Thread(target=auto_enter_game_worker, args=(cancel_ev,), daemon=True)
    t.start()
    return t

def auto_enter_game_worker(cancel_event=None):
    """
    Background worker:
    Sau khi nạp RMS và khởi động lại game:
    Theo dõi màn hình và phát hiện ngay khi Menu chính 5 nút (Đã có tài khoản) xuất hiện,
    tự động click nút 1 'Chơi TK' để vào game ngay lập tức!
    """
    print("[AUTO_LOGIN] Bắt đầu theo dõi màn hình để tự động vào game...")
    if cancel_event is not None:
        if cancel_event.wait(1.2):
            return
    else:
        time.sleep(1.2)
    start_t = time.time()
    entered = False

    while time.time() - start_t < 16:
        if cancel_event is not None and cancel_event.is_set():
            return
        try:
            dismiss_error_popup_if_any()
            layout = get_menu_layout()
            if layout == 5:
                elapsed = round(time.time() - start_t, 1)
                print(f"[AUTO_LOGIN] Phát hiện Menu 5 nút sau {elapsed}s. Tự động kích hoạt 'Chơi TK'...")
                _click_game_point(120, 144, also_return=True, also_space=True)
                print("[AUTO_LOGIN] Đã kích hoạt 'Chơi TK' thành công!")
                entered = True
                break
        except Exception as e:
            print(f"[AUTO_LOGIN] Lỗi theo dõi: {e}")
        if cancel_event is not None:
            if cancel_event.wait(0.3):
                return
        else:
            time.sleep(0.3)

    if not entered:
        print("[AUTO_LOGIN] Đã hết thời gian chờ menu (16s).")

@app.route('/api/open_account_dialog', methods=['POST'])
def handle_open_account_dialog():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    try:
        # 1. Ưu tiên mở trực tiếp màn hình LoginScr (nro.cJ) trong JVM và focus ô tài khoản
        try:
            res = bridge_call("http://127.0.0.1:28888/api/game/open_account_dialog", timeout=2.0, retries=2)
            if res and res.get("status") == "ok":
                return jsonify({"status": "ok", "method": "bridge", "message": "Đã mở màn hình Đổi tài khoản!"})
        except Exception:
            pass

        # 2. Fallback: Click qua X11
        with x11_lock:
            focus_game_window()
            layout = get_menu_layout()
            y_doi_tk = 202 if layout == 5 else 187
            cmd = ["xdotool", "mousemove", "120", str(y_doi_tk + MENU_BAR_OFFSET), "click", "1"]
            safe_run(cmd, timeout=2)
            time.sleep(0.5)

        return jsonify({"status": "ok", "method": "x11", "message": "Đã mở hộp thoại Đổi tài khoản!"})
    except Exception as e:
        return jsonify({"error": str(e)}), 500

def login_via_bridge(username="", password="", server_num=0):
    """Đăng nhập / đổi tài khoản hoặc đổi máy chủ trực tiếp trong JVM không cần khởi động lại Emulator."""
    try:
        query = (
            f"user={urllib.parse.quote(str(username or ''))}"
            f"&pass={urllib.parse.quote(str(password or ''))}"
            f"&server={int(server_num or 0)}"
        )
        url = f"http://127.0.0.1:28888/api/game/login?{query}"
        res = bridge_call(url, data=b"", timeout=4.0, retries=2)
        if isinstance(res, dict) and res.get("status") == "ok":
            return True
        if isinstance(res, dict) and res.get("error"):
            print(f"[DIRECT_LOGIN] Bridge login rejected: {res.get('error')}")
    except Exception as e:
        print(f"[DIRECT_LOGIN] Bridge login fallback note: {e}")
    return False

@app.route('/api/select_server', methods=['POST'])
def handle_select_server():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    data = get_json_dict()
    try:
        server_num = int(data.get("server", 0))
    except (ValueError, TypeError):
        server_num = 0

    if server_num < 1 or server_num > MAX_SERVER_NUM:
        return jsonify({"error": f"Vui lòng chọn máy chủ hợp lệ (1 - {MAX_SERVER_NUM})!"}), 400

    try:
        # 1. Ghi trực tiếp máy chủ vào tất cả thư mục RMS (vjsvselect.rs)
        sv_idx = server_num - 1
        sv_bytes = make_rs_bytes("vjsvselect", {1: sv_idx})
        for sdir in get_all_suite_dirs():
            try:
                sv_path = os.path.join(sdir, "vjsvselect.rs")
                _atomic_write_bytes(sv_path, sv_bytes, prefix="vjsv-")
            except Exception:
                pass
        _user_session_override.set()

        # 2. Ưu tiên đổi máy chủ & kết nối lại trực tiếp trong JVM (0s downtime, không dùng xdotool tránh xung đột)
        if login_via_bridge("", "", server_num):
            return jsonify({
                "status": "ok",
                "method": "direct_jvm",
                "message": f"Đã chuyển trực tiếp sang Máy chủ: Vũ trụ {server_num} (không cần khởi động lại game)!"
            })

        # 3. Fallback: Khởi động lại game nếu JVM Bridge chưa sẵn sàng
        set_game_off(False)
        restart_emulator()
        _spawn_auto_enter_worker()

        return jsonify({"status": "ok", "method": "restart", "message": f"Đã chuyển sang Máy chủ: Vũ trụ {server_num} thành công!"})
    except Exception as e:
        return jsonify({"error": str(e)}), 500

@app.route('/api/quick_login', methods=['POST'])
def handle_quick_login():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    data = get_json_dict()
    username = str(data.get("username", "")).strip()
    password = str(data.get("password", "")).strip()
    try:
        server_num = int(data.get("server", 0))
    except (ValueError, TypeError):
        return jsonify({"error": f"Máy chủ không hợp lệ (chỉ chấp nhận 0 - {MAX_SERVER_NUM})!"}), 400
    if server_num < 0 or server_num > MAX_SERVER_NUM:
        return jsonify({"error": f"Máy chủ không hợp lệ (chỉ chấp nhận 0 - {MAX_SERVER_NUM})!"}), 400
    auto_enter = bool(data.get("auto_enter", True))
    force_restart = bool(data.get("force_restart", False))

    if not username:
        return jsonify({"error": "Vui lòng nhập tài khoản (hoặc SĐT/Email)"}), 400

    if not password:
        password = _saved_profile_password(username, server_num)
        # Không có mật khẩu thì chỉ đăng nhập lại được đúng tài khoản game đang nhớ,
        # nếu không game sẽ dùng nhầm mật khẩu của tài khoản trước
        if not password and read_rms_saved_info()["username"].strip().lower() != username.lower():
            return jsonify({"error": "Tài khoản này chưa lưu mật khẩu. Vui lòng nhập mật khẩu."}), 400

    try:
        # 1. Ghi trực tiếp thông tin vào RMS trên đĩa để lưu bền vững
        write_rms_account(username, password, server_num)
        _user_session_override.set()

        # 2. Ưu tiên đăng nhập trực tiếp trong bộ nhớ JVM (không cần restart emulator, tránh xdotool click nhầm nút Hủy)
        if not force_restart and login_via_bridge(username, password, server_num):
            return jsonify({
                "status": "ok",
                "method": "direct_jvm",
                "message": "Đã nạp tài khoản & đăng nhập trực tiếp trong JVM! Đang kết nối vào thế giới..."
            })

        # 3. Fallback: Khởi động lại game để áp dụng tài khoản & máy chủ mới
        set_game_off(False)
        restart_emulator()

        if auto_enter:
            _spawn_auto_enter_worker()

        return jsonify({
            "status": "ok",
            "method": "restart",
            "message": "Đã lưu tài khoản & máy chủ vào hệ thống game! Đang tự động kết nối vào thế giới..."
        })
    except Exception as e:
        return jsonify({"error": str(e)}), 500

# =========================================================================
# HẠNG MỤC 4: Hệ Thống Thông Báo Telegram / Discord (Báo Đồ SKH, Đầy Rương)
# =========================================================================

NOTIFY_CONFIG_FILE = _resolve_persistent_path("NOTIFY_CONFIG_FILE", "notify_config.json")
PROFILES_CONFIG_FILE = _resolve_persistent_path("PROFILES_CONFIG_FILE", "account_profiles.json")
notify_lock = threading.Lock()
NOTIFY_HISTORY = []  # Lưu tối đa 20 thông báo gần nhất

DEFAULT_NOTIFY_CONFIG = {
    "enabled": True,
    "telegram_bot_token": "",
    "telegram_chat_id": "",
    "discord_webhook_url": "",
    "notify_skh": True,
    "notify_full_bag": True,
    "notify_disconnect": False
}

ALLOWED_DISCORD_WEBHOOK_HOSTS = {
    "discord.com",
    "discordapp.com",
    "ptb.discord.com",
    "canary.discord.com",
}

def _validate_discord_webhook_url(webhook_url):
    url = str(webhook_url or "").strip()
    if not url:
        return True, ""
    parsed = urllib.parse.urlparse(url)
    host = (parsed.hostname or "").lower()
    if parsed.scheme != "https" or host not in ALLOWED_DISCORD_WEBHOOK_HOSTS or not parsed.path.startswith("/api/webhooks/"):
        return False, "Discord Webhook URL không hợp lệ (chỉ chấp nhận https://discord.com/api/webhooks/...)."
    return True, ""

def _validate_telegram_token(bot_token):
    token = str(bot_token or "").strip()
    if not token:
        return True, ""
    if any(ch in token for ch in ("/", "?", "#", "\\", "\r", "\n")) or any(ch.isspace() for ch in token):
        return False, "Telegram Bot Token chứa ký tự không hợp lệ."
    return True, ""

def load_notify_config():
    cfg = dict(DEFAULT_NOTIFY_CONFIG)
    if os.path.exists(NOTIFY_CONFIG_FILE):
        try:
            with open(NOTIFY_CONFIG_FILE, "r", encoding="utf-8") as f:
                saved = json.load(f)
                if isinstance(saved, dict):
                    cfg.update(saved)
        except Exception as e:
            print(f"[NOTIFY] Lỗi đọc cấu hình: {e}")
    return cfg

def save_notify_config(cfg):
    with notify_config_lock:
        try:
            return _atomic_write_json(NOTIFY_CONFIG_FILE, cfg, mode=0o600, prefix="notify-", ensure_ascii=False)
        except Exception as e:
            print(f"[NOTIFY] Lỗi lưu cấu hình: {e}")
            return False

def _send_telegram(bot_token, chat_id, text, image_bytes=None):
    token = str(bot_token or "").strip()
    cid = str(chat_id or "").strip()
    if not token or not cid:
        return False, "Chưa cấu hình Telegram Bot Token hoặc Chat ID"
    ok_tok, err_tok = _validate_telegram_token(token)
    if not ok_tok:
        return False, err_tok

    try:
        if image_bytes:
            boundary = "----NROCloudBoundary" + secrets.token_hex(8)
            caption = text if len(text) <= 1024 else text[:1021] + "..."
            body = bytearray()
            for k, v in [("chat_id", cid), ("caption", caption)]:
                body += f"--{boundary}\r\n".encode("utf-8")
                body += f'Content-Disposition: form-data; name="{k}"\r\n\r\n'.encode("utf-8")
                body += f"{v}\r\n".encode("utf-8")
            body += f"--{boundary}\r\n".encode("utf-8")
            body += b'Content-Disposition: form-data; name="photo"; filename="nro_skh.jpg"\r\n'
            body += b"Content-Type: image/jpeg\r\n\r\n"
            body += image_bytes + b"\r\n"
            body += f"--{boundary}--\r\n".encode("utf-8")

            url = f"https://api.telegram.org/bot{token}/sendPhoto"
            req = urllib.request.Request(
                url,
                data=bytes(body),
                headers={
                    "Content-Type": f"multipart/form-data; boundary={boundary}",
                    "User-Agent": "NRO-Cloud-Bot"
                }
            )
            with urllib.request.urlopen(req, timeout=8.0) as resp:
                return resp.status == 200, "Đã gửi ảnh + tin nhắn Telegram"
        else:
            url = f"https://api.telegram.org/bot{token}/sendMessage"
            payload = urllib.parse.urlencode({"chat_id": cid, "text": text}).encode("utf-8")
            req = urllib.request.Request(url, data=payload, headers={"User-Agent": "NRO-Cloud-Bot"})
            with urllib.request.urlopen(req, timeout=8.0) as resp:
                return resp.status == 200, "Đã gửi tin nhắn Telegram"
    except Exception as e:
        return False, f"Lỗi Telegram: {e}"

def _send_discord(webhook_url, text, image_bytes=None):
    url = str(webhook_url or "").strip()
    if not url:
        return False, "Chưa cấu hình Discord Webhook URL"
    ok_url, err_url = _validate_discord_webhook_url(url)
    if not ok_url:
        return False, err_url

    try:
        if image_bytes:
            boundary = "----NRODiscordBoundary" + secrets.token_hex(8)
            payload_json = json.dumps({"content": text, "username": "NRO Cloud 24/7"}).encode("utf-8")
            body = bytearray()
            body += f"--{boundary}\r\n".encode("utf-8")
            body += b'Content-Disposition: form-data; name="payload_json"\r\n'
            body += b"Content-Type: application/json\r\n\r\n"
            body += payload_json + b"\r\n"
            body += f"--{boundary}\r\n".encode("utf-8")
            body += b'Content-Disposition: form-data; name="file"; filename="nro_skh.jpg"\r\n'
            body += b"Content-Type: image/jpeg\r\n\r\n"
            body += image_bytes + b"\r\n"
            body += f"--{boundary}--\r\n".encode("utf-8")

            req = urllib.request.Request(
                url,
                data=bytes(body),
                headers={
                    "Content-Type": f"multipart/form-data; boundary={boundary}",
                    "User-Agent": "NRO-Cloud-Bot"
                }
            )
            with urllib.request.urlopen(req, timeout=8.0) as resp:
                return resp.status in (200, 204), "Đã gửi ảnh + tin nhắn Discord"
        else:
            payload = json.dumps({"content": text, "username": "NRO Cloud 24/7"}).encode("utf-8")
            req = urllib.request.Request(
                url,
                data=payload,
                headers={"Content-Type": "application/json", "User-Agent": "NRO-Cloud-Bot"}
            )
            with urllib.request.urlopen(req, timeout=8.0) as resp:
                return resp.status in (200, 204), "Đã gửi tin nhắn Discord"
    except Exception as e:
        return False, f"Lỗi Discord: {e}"

def dispatch_notification(text, include_screenshot=True, cfg_override=None):
    cfg = cfg_override or load_notify_config()
    img_bytes = capture_game_screenshot_bytes(quality=65) if include_screenshot else None
    results = []

    if cfg.get("telegram_bot_token") and cfg.get("telegram_chat_id"):
        ok, msg = _send_telegram(cfg.get("telegram_bot_token"), cfg.get("telegram_chat_id"), text, img_bytes)
        results.append({"channel": "telegram", "ok": ok, "detail": msg})

    if cfg.get("discord_webhook_url"):
        ok, msg = _send_discord(cfg.get("discord_webhook_url"), text, img_bytes)
        results.append({"channel": "discord", "ok": ok, "detail": msg})

    with notify_lock:
        NOTIFY_HISTORY.insert(0, {
            "time": time.strftime("%H:%M:%S %d/%m"),
            "text": text,
            "results": results
        })
        del NOTIFY_HISTORY[20:]

    return results

def _diff_new_skh_items(known_counts, raw_skh):
    current_counts = collections.Counter(raw_skh)
    diff = current_counts - known_counts
    return list(diff.elements()), current_counts

def notification_monitor_worker():
    """Luồng chạy ngầm 24/7 theo dõi đồ SKH mới rớt vào hành trang, đầy rương & mất kết nối."""
    last_char = None
    known_skh_counts = collections.Counter()
    last_full_bag_alert_ts = 0.0
    last_disconnect_alert_ts = 0.0
    offline_since = None

    while True:
        try:
            time.sleep(10.0)
            cfg = load_notify_config()
            if not cfg.get("enabled", True):
                continue

            has_channel = bool(
                (cfg.get("telegram_bot_token") and cfg.get("telegram_chat_id"))
                or cfg.get("discord_webhook_url")
            )
            if not has_channel:
                continue

            st = get_bridge_status()
            if not st or not st.get("bridge_online"):
                continue

            in_game = bool(st.get("in_game"))
            char_name = str(st.get("char_name") or "").strip()

            if not in_game or not char_name:
                if st.get("autofarm_active"):
                    if offline_since is None:
                        offline_since = time.time()
                    elif (
                        cfg.get("notify_disconnect")
                        and time.time() - offline_since > 180
                        and time.time() - last_disconnect_alert_ts > 1800
                    ):
                        last_disconnect_alert_ts = time.time()
                        dispatch_notification(
                            "⚠️ [NRO CLOUD 24/7] Nhân vật đang ở ngoài màn hình chờ hơn 3 phút khi đang bật Auto! Hệ thống Watchdog đang thử kết nối lại.",
                            include_screenshot=True,
                            cfg_override=cfg
                        )
                continue

            offline_since = None
            raw_skh = [str(x) for x in (st.get("skh_items") or [])]

            # Nếu mới vào game hoặc vừa đổi nhân vật, đồng bộ danh sách SKH sẵn có để không báo nhầm đồ cũ
            if char_name != last_char:
                last_char = char_name
                known_skh_counts = collections.Counter(raw_skh)
                continue

            # 1. Phát hiện đồ SKH mới nhặt được (hỗ trợ nhiều món trùng tên bằng Counter)
            new_items, current_counts = _diff_new_skh_items(known_skh_counts, raw_skh)
            known_skh_counts = current_counts
            if new_items and cfg.get("notify_skh", True):
                map_name = st.get("map_name") or f"Map {st.get('map_id', '?')}"
                zone = st.get("zone", "?")
                items_str = "\n".join(f"✨ {it}" for it in new_items)
                msg = (
                    f"🎉 [NRO CLOUD - NHẶT ĐƯỢC ĐỒ SKH MỚI!]\n"
                    f"👤 Nhân vật: {char_name}\n"
                    f"📍 Vị trí: {map_name} (Khu {zone})\n"
                    f"🎁 Vật phẩm SKH mới:\n{items_str}\n"
                    f"🎒 Hành trang trống: {st.get('bag_free', '?')}/{st.get('bag_total', '?')} ô"
                )
                dispatch_notification(msg, include_screenshot=True, cfg_override=cfg)

            # 2. Phát hiện đầy hành trang (cooldown 30 phút)
            bag_total = int(st.get("bag_total") or 0)
            bag_free = int(st.get("bag_free") if st.get("bag_free") is not None else 99)
            if (
                cfg.get("notify_full_bag", True)
                and bag_total > 0
                and bag_free == 0
                and time.time() - last_full_bag_alert_ts > 1800
            ):
                last_full_bag_alert_ts = time.time()
                map_name = st.get("map_name") or f"Map {st.get('map_id', '?')}"
                msg = (
                    f"🎒 [NRO CLOUD - ĐẦY HÀNH TRANG!]\n"
                    f"👤 Nhân vật: {char_name}\n"
                    f"📍 Vị trí: {map_name} (Khu {st.get('zone', '?')})\n"
                    f"⚠️ Hành trang đã đầy ({st.get('bag_used')}/{bag_total} ô). Hãy kiểm tra hoặc bật Lọc Đồ (locdo)!"
                )
                dispatch_notification(msg, include_screenshot=True, cfg_override=cfg)

        except Exception as e:
            print(f"[NOTIFY_MONITOR] Error: {e}")

if _should_start_background_workers():
    _notify_thread = threading.Thread(target=notification_monitor_worker, daemon=True)
    _notify_thread.start()

@app.route('/api/notify_config', methods=['GET', 'POST'])
def handle_notify_config():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    if request.method == 'GET':
        cfg = load_notify_config()
        with notify_lock:
            history_snapshot = list(NOTIFY_HISTORY[:10])
        return jsonify({
            "status": "ok",
            "config": cfg,
            "history": history_snapshot
        })

    data = get_json_dict()
    tg_token = str(data.get("telegram_bot_token", "")).strip()
    tg_chat = str(data.get("telegram_chat_id", "")).strip()
    discord_url = str(data.get("discord_webhook_url", "")).strip()

    ok_tok, err_tok = _validate_telegram_token(tg_token)
    if not ok_tok:
        return jsonify({"error": err_tok}), 400
    ok_url, err_url = _validate_discord_webhook_url(discord_url)
    if not ok_url:
        return jsonify({"error": err_url}), 400

    cfg = load_notify_config()
    cfg["enabled"] = bool(data.get("enabled", True))
    cfg["telegram_bot_token"] = tg_token
    cfg["telegram_chat_id"] = tg_chat
    cfg["discord_webhook_url"] = discord_url
    cfg["notify_skh"] = bool(data.get("notify_skh", True))
    cfg["notify_full_bag"] = bool(data.get("notify_full_bag", True))
    cfg["notify_disconnect"] = bool(data.get("notify_disconnect", False))

    if save_notify_config(cfg):
        return jsonify({"status": "ok", "message": "Đã lưu cấu hình thông báo Telegram / Discord!", "config": cfg})
    return jsonify({"error": "Không thể lưu cấu hình thông báo"}), 500

@app.route('/api/notify_test', methods=['POST'])
def handle_notify_test():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    data = get_json_dict()
    cfg = load_notify_config()
    for k in ("telegram_bot_token", "telegram_chat_id", "discord_webhook_url"):
        if k in data:
            cfg[k] = str(data.get(k) or "").strip()

    ok_tok, err_tok = _validate_telegram_token(cfg.get("telegram_bot_token"))
    if not ok_tok:
        return jsonify({"error": err_tok}), 400
    ok_url, err_url = _validate_discord_webhook_url(cfg.get("discord_webhook_url"))
    if not ok_url:
        return jsonify({"error": err_url}), 400

    if not ((cfg.get("telegram_bot_token") and cfg.get("telegram_chat_id")) or cfg.get("discord_webhook_url")):
        return jsonify({"error": "Vui lòng nhập Telegram (Bot Token + Chat ID) hoặc Discord Webhook URL trước khi gửi thử!"}), 400

    st = get_bridge_status() or {}
    if st.get("in_game"):
        try:
            power_val = int(st.get("power") or 0)
        except (ValueError, TypeError):
            power_val = 0
        msg = (
            f"✅ [NRO CLOUD 24/7 - TEST THÔNG BÁO]\n"
            f"👤 Nhân vật: {st.get('char_name')}\n"
            f"📍 Vị trí: {st.get('map_name', 'Unknown')} [{st.get('map_id')}] - Khu {st.get('zone')}\n"
            f"💪 Sức mạnh: {power_val:,}\n"
            f"✨ Số món SKH hiện có: {st.get('skh_count', 0)} món"
        )
    else:
        msg = "✅ [NRO CLOUD 24/7 - TEST THÔNG BÁO]\nKết nối thông báo Telegram / Discord hoạt động tốt! Khi nhân vật nhặt được đồ SKH mới, hệ thống sẽ chụp ảnh màn hình và báo về đây ngay lập tức."

    results = dispatch_notification(msg, include_screenshot=True, cfg_override=cfg)
    any_ok = any(r.get("ok") for r in results)
    if any_ok:
        return jsonify({"status": "ok", "message": "Đã gửi tin nhắn & ảnh chụp màn hình thử nghiệm thành công!", "results": results})
    details = "; ".join(r.get("detail", "") for r in results)
    return jsonify({"error": f"Gửi thông báo thất bại: {details}", "results": results}), 400

# =========================================================================
# HẠNG MỤC 5: Quản Lý Danh Sách Tài Khoản (Multi-Account Profiles Manager)
# =========================================================================

def _get_profile_cipher_key():
    with profiles_lock:
        key_dir = os.path.dirname(PROFILES_CONFIG_FILE) or "."
        key_path = os.path.join(key_dir, ".profile_key")
        if os.path.exists(key_path):
            try:
                with open(key_path, "rb") as f:
                    raw = f.read()
                    if len(raw) >= 32:
                        return raw[:32]
            except Exception:
                pass
        new_key = secrets.token_bytes(32)
        try:
            os.makedirs(key_dir, exist_ok=True)
            flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL
            if hasattr(os, "O_BINARY"):
                flags |= os.O_BINARY
            try:
                fd = os.open(key_path, flags, 0o600)
                try:
                    os.write(fd, new_key)
                finally:
                    os.close(fd)
                if os.name == "posix":
                    try:
                        os.chmod(key_path, 0o600)
                    except OSError:
                        pass
                return new_key
            except FileExistsError:
                with open(key_path, "rb") as f:
                    raw = f.read()
                    if len(raw) >= 32:
                        return raw[:32]
                _atomic_write_bytes(key_path, new_key, mode=0o600, prefix="pkey-")
                return new_key
        except Exception:
            return hashlib.sha256(str(app.secret_key).encode("utf-8")).digest()

def _encrypt_profile_secret(plaintext):
    if not plaintext:
        return ""
    s = str(plaintext)
    if s.startswith("enc:v1:"):
        return s
    key = _get_profile_cipher_key()
    pt_bytes = s.encode("utf-8")
    nonce = secrets.token_bytes(16)
    stream = hashlib.pbkdf2_hmac("sha256", key, nonce, 10000, dklen=len(pt_bytes))
    ct_bytes = bytes(a ^ b for a, b in zip(pt_bytes, stream))
    mac = hmac.new(key, nonce + ct_bytes, hashlib.sha256).digest()[:16]
    token = base64.urlsafe_b64encode(nonce + mac + ct_bytes).decode("ascii")
    return f"enc:v1:{token}"

def _decrypt_profile_secret(stored):
    if not stored:
        return ""
    s = str(stored)
    if not s.startswith("enc:v1:"):
        return s
    try:
        raw = base64.urlsafe_b64decode(s[7:].encode("ascii"))
        if len(raw) < 32:
            return ""
        nonce, mac, ct_bytes = raw[:16], raw[16:32], raw[32:]
        key = _get_profile_cipher_key()
        expected_mac = hmac.new(key, nonce + ct_bytes, hashlib.sha256).digest()[:16]
        if not hmac.compare_digest(mac, expected_mac) or not ct_bytes:
            return ""
        stream = hashlib.pbkdf2_hmac("sha256", key, nonce, 10000, dklen=len(ct_bytes))
        return bytes(a ^ b for a, b in zip(ct_bytes, stream)).decode("utf-8")
    except Exception:
        return ""

def load_account_profiles():
    if os.path.exists(PROFILES_CONFIG_FILE):
        try:
            with open(PROFILES_CONFIG_FILE, "r", encoding="utf-8") as f:
                data = json.load(f)
                if isinstance(data, list):
                    result = []
                    for item in data:
                        if isinstance(item, dict):
                            p = dict(item)
                            if "password" in p:
                                p["password"] = _decrypt_profile_secret(p.get("password", ""))
                            result.append(p)
                    return result
        except Exception as e:
            print(f"[PROFILES] Lỗi đọc danh sách tài khoản: {e}")
    return []

def save_account_profiles(profiles):
    try:
        disk_profiles = []
        for item in profiles:
            if isinstance(item, dict):
                p = dict(item)
                if p.get("password"):
                    p["password"] = _encrypt_profile_secret(p["password"])
                disk_profiles.append(p)
        return _atomic_write_json(PROFILES_CONFIG_FILE, disk_profiles, mode=0o600, prefix="profiles-", ensure_ascii=False)
    except Exception as e:
        print(f"[PROFILES] Lỗi lưu danh sách tài khoản: {e}")
        return False

def _public_profiles(profiles):
    """Danh sách tài khoản gửi về trình duyệt: không kèm mật khẩu, chỉ báo đã lưu hay chưa."""
    return [
        {**{k: v for k, v in p.items() if k != "password"}, "has_password": bool(p.get("password"))}
        for p in profiles
    ]

def _saved_profile_password(username, server_num=0):
    """Mật khẩu đã lưu của tài khoản, ưu tiên bản lưu đúng máy chủ."""
    matches = [
        p for p in load_account_profiles()
        if p.get("password") and str(p.get("username", "")).strip().lower() == username.lower()
    ]
    matches.sort(key=lambda p: str(p.get("server")) != str(server_num))
    return str(matches[0]["password"]).strip() if matches else ""

@app.route('/api/profiles', methods=['GET', 'POST', 'DELETE'])
def handle_profiles():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    if request.method == 'GET':
        return jsonify({"status": "ok", "profiles": _public_profiles(load_account_profiles())})

    data = get_json_dict()

    if request.method == 'DELETE':
        prof_id = str(data.get("id") or request.args.get("id") or "").strip()
        if not prof_id:
            return jsonify({"error": "Thiếu ID tài khoản cần xóa"}), 400
        with profiles_lock:
            profiles = load_account_profiles()
            new_profiles = [p for p in profiles if str(p.get("id")) != prof_id]
            if not save_account_profiles(new_profiles):
                return jsonify({"error": "Không thể lưu danh sách tài khoản sau khi xóa"}), 500
        return jsonify({"status": "ok", "message": "Đã xóa tài khoản khỏi danh sách lưu!", "profiles": _public_profiles(new_profiles)})

    # POST: Thêm mới hoặc cập nhật tài khoản
    username = str(data.get("username", "")).strip()
    password = str(data.get("password", "")).strip()
    try:
        server = int(data.get("server", 7))
    except (ValueError, TypeError):
        server = 7
    if server < 0 or server > MAX_SERVER_NUM:
        server = 7
    label = str(data.get("label", "")).strip()
    fav_map = str(data.get("map", "0")).strip()
    fav_zone = str(data.get("zone", "5")).strip()
    prof_id = str(data.get("id", "")).strip()

    if not username:
        return jsonify({"error": "Vui lòng nhập tài khoản trước khi lưu!"}), 400

    if not label:
        label = f"{username} (VT{server if server > 0 else 7})"

    def _safe_server_int(val):
        try:
            return int(val)
        except (ValueError, TypeError):
            return 0

    with profiles_lock:
        profiles = load_account_profiles()
        updated = False
        for p in profiles:
            if (prof_id and str(p.get("id")) == prof_id) or (
                str(p.get("username", "")).lower() == username.lower() and _safe_server_int(p.get("server", 0)) == server
            ):
                p["label"] = label
                p["username"] = username
                if password:
                    p["password"] = password
                p["server"] = server
                p["map"] = fav_map
                p["zone"] = fav_zone
                updated = True
                break

        if not updated:
            profiles.append({
                "id": secrets.token_hex(6),
                "label": label,
                "username": username,
                "password": password,
                "server": server,
                "map": fav_map,
                "zone": fav_zone
            })

        saved_ok = save_account_profiles(profiles)

    if saved_ok:
        return jsonify({
            "status": "ok",
            "message": f"Đã lưu cấu hình tài khoản [{label}]!",
            "profiles": _public_profiles(profiles)
        })
    return jsonify({"error": "Không thể lưu danh sách tài khoản"}), 500

@app.route('/api/restart', methods=['POST'])
def restart_game():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    try:
        data = get_json_dict()
        clean_cache = bool(data.get("clean_cache", False))
        set_game_off(False)
        restart_emulator(clean_cache=clean_cache)
        msg = "Đã dọn cache và khởi động lại game thành công!" if clean_cache else "Đã khởi động lại game thành công!"
        return jsonify({"status": "ok", "message": msg})
    except Exception as e:
        return jsonify({"error": str(e)}), 500

def _login_after_power_on_worker():
    """Sau khi mở game: chờ game sẵn sàng rồi vào lại tài khoản đăng nhập gần nhất."""
    deadline = time.time() + 180
    while time.time() < deadline and not is_game_off():
        time.sleep(3.0)
        st = get_bridge_status()
        if not st or not st.get("midlet_loaded") or st.get("download_in_progress"):
            continue
        if st.get("in_game") or st.get("manual_account_switch"):
            return
        if st.get("servers") and login_via_bridge("", "", st.get("server_num") or 0):
            return

@app.route('/api/game_power', methods=['POST'])
def handle_game_power():
    """Tắt hẳn game (nhân vật thoát ra) hoặc mở lại. Cài đặt treo được giữ nguyên."""
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403
    turn_on = get_json_dict().get("on")
    if not isinstance(turn_on, bool):
        return jsonify({"error": "Thiếu lựa chọn tắt hay mở game."}), 400
    try:
        if not turn_on:
            set_game_off(True)
            if not stop_emulator():
                return jsonify({"error": "Game chưa tắt hẳn, hệ thống sẽ tự thử lại sau vài giây."}), 500
            return jsonify({"status": "ok", "message": "Đã tắt game. Nhân vật đã thoát."})

        if not is_game_off() and is_emulator_running():
            return jsonify({"status": "ok", "message": "Game đang mở rồi."})
        set_game_off(False)
        restart_emulator()
        if read_rms_saved_info()["has_saved"]:
            _user_session_override.set()
            threading.Thread(target=_login_after_power_on_worker, daemon=True).start()
        return jsonify({"status": "ok", "message": "Đang mở game và vào lại tài khoản gần nhất..."})
    except Exception as e:
        return jsonify({"error": str(e)}), 500

@app.route('/api/logs', methods=['GET'])
def get_logs():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    log_lines = []
    if os.name == "posix":
        for sup_cmd in (
            ["supervisorctl", "-c", "/etc/supervisor/conf.d/supervisord.conf", "status"],
            ["supervisorctl", "status"],
        ):
            try:
                p = subprocess.run(sup_cmd, capture_output=True, text=True, timeout=2)
                if p.stdout and p.stdout.strip():
                    log_lines.append("=== SUPERVISOR STATUS ===\n" + p.stdout.strip() + "\n\n")
                    break
            except Exception:
                pass

    log_candidates = ['/var/log/emulator.log', '/var/log/emulator_err.log', '/var/log/supervisord.log']
    extra_log = os.environ.get("EMULATOR_LOG_FILE", "").strip()
    if extra_log and extra_log not in log_candidates:
        log_candidates.insert(0, extra_log)

    for log_path in log_candidates:
        if os.path.exists(log_path):
            try:
                with open(log_path, 'r', encoding='utf-8', errors='ignore') as f:
                    recent = list(collections.deque(f, maxlen=300))
                if log_path.endswith("emulator.log"):
                    diag = [l for l in recent if any(tag in l for tag in ("[BRIDGE]", "[WATCHDOG]", "[EMU]", "Exception", "Error"))]
                    if diag:
                        log_lines.append("=== BRIDGE & EMU EVENTS ===\n")
                        log_lines.extend(diag[-35:])
                        log_lines.append("\n")
                    noisy_tail = [l for l in recent if "cmd -74" not in l][-25:]
                    if noisy_tail:
                        log_lines.append(f"=== {log_path} (tail) ===\n")
                        log_lines.extend(noisy_tail)
                        log_lines.append("\n")
                else:
                    tail = recent[-25:]
                    if tail:
                        log_lines.append(f"=== {log_path} ===\n")
                        log_lines.extend(tail)
                        log_lines.append("\n")
            except Exception:
                pass

    st = get_bridge_status()
    if st and st.get("bridge_online"):
        compact = {
            "midlet_loaded": st.get("midlet_loaded"),
            "launch_in_progress": st.get("launch_in_progress"),
            "startup_error": st.get("startup_error"),
            "download_in_progress": st.get("download_in_progress"),
            "in_game": st.get("in_game"),
            "reconnecting": st.get("reconnecting"),
            "reconnect_attempts": st.get("reconnect_attempts"),
            "disconnected_sec": st.get("disconnected_sec"),
            "manual_account_switch": st.get("manual_account_switch"),
            "autofarm_active": st.get("autofarm_active"),
            "autofarm_map": st.get("autofarm_map"),
            "autofarm_zone": st.get("autofarm_zone"),
            "autofarm_mode": st.get("autofarm_mode"),
            "auto_buy_tdlt": st.get("auto_buy_tdlt"),
            "buying_tdlt": st.get("buying_tdlt"),
            "tdlt_minutes": st.get("tdlt_minutes"),
            "last_tdlt_status": st.get("last_tdlt_status"),
            "auto_claim_free_charm": st.get("auto_claim_free_charm"),
            "claiming_free_charm": st.get("claiming_free_charm"),
            "free_charm_claimed_today": st.get("free_charm_claimed_today"),
            "free_charm_last_day": st.get("free_charm_last_day"),
            "last_free_charm_status": st.get("last_free_charm_status"),
            "char_name": st.get("char_name"),
            "server_num": st.get("server_num"),
            "server_name": st.get("server_name"),
            "server_host": st.get("server_host"),
            "server_port": st.get("server_port"),
            "servers_count": len(st.get("servers") or []),
            "map_id": st.get("map_id"),
            "map_name": st.get("map_name"),
            "zone": st.get("zone"),
            "cx": st.get("cx"),
            "cy": st.get("cy"),
            "xmap_running": st.get("xmap_running"),
            "target_map": st.get("target_map"),
            "xmap_debug": st.get("xmap_debug"),
        }
        log_lines.append(f"=== GAME BRIDGE LIVE ===\n{json.dumps(compact, ensure_ascii=False, indent=2)}\n")

    if not log_lines:
        log_lines = ["[LOG] Chưa có bản ghi log nào được tạo."]

    return jsonify({"status": "ok", "logs": "".join(log_lines[-120:])})

@app.route('/api/upload_rom', methods=['POST'])
def upload_rom():
    if not check_pin(request):
        return jsonify({"error": "Unauthorized. Invalid PIN."}), 403

    if 'file' not in request.files:
        return jsonify({"error": "Vui lòng chọn file .jar để tải lên!"}), 400

    f = request.files['file']
    if not f.filename or not f.filename.lower().endswith('.jar'):
        return jsonify({"error": "Chỉ chấp nhận file định dạng .jar!"}), 400

    rom_dir = os.path.dirname(ROM_FILE) or "."
    temp_path = None
    try:
        os.makedirs(rom_dir, exist_ok=True)
        with tempfile.NamedTemporaryFile(prefix="NRO-", suffix=".jar", dir=rom_dir, delete=False) as temp_file:
            temp_path = temp_file.name
            f.save(temp_file)
        if not zipfile.is_zipfile(temp_path):
            return jsonify({"error": "File tải lên không phải JAR/ZIP hợp lệ."}), 400
        if os.name == "posix":
            try:
                os.chmod(temp_path, 0o644)
            except OSError:
                pass
        os.replace(temp_path, ROM_FILE)
        temp_path = None
    except OSError as e:
        return jsonify({"error": f"Không thể lưu file JAR: {e}"}), 500
    finally:
        if temp_path and os.path.exists(temp_path):
            try:
                os.unlink(temp_path)
            except OSError:
                pass

    try:
        set_game_off(False)
        restart_emulator()
    except (subprocess.SubprocessError, RuntimeError, OSError):
        return jsonify({"error": "Đã lưu JAR nhưng không thể khởi động lại emulator."}), 500

    return jsonify({"status": "ok", "message": "Đã nạp file .jar thành công và đang khởi động lại game!"})

if __name__ == '__main__':
    port = int(os.environ.get("PORT", 8080))
    app.run(host="0.0.0.0", port=port, debug=False, threaded=True)
