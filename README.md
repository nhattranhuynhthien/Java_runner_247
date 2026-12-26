# NRO Cloud Controller

MicroEmulator config and RMS saves are stored under `/data/.microemulator`. Mount a persistent volume at `/data` to retain the saved game account, server, and emulator setup across container replacement. On startup, the emulator copies legacy files from `/root/.microemulator` into this location when needed.

Ứng dụng chạy MicroEmulator 2.0.4 trên OpenJDK 8 trong Xvfb (`240×384`), điều khiển qua dashboard Flask (`gunicorn -k gthread`), `GameBridgeAgent` (`-javaagent` tại `127.0.0.1:28888`) và fallback `xdotool`. Màn hình game là `240×360` (cắt bỏ thanh menu `24 px` của MicroEmulator).

## Tính năng chính

- **Live Streaming & Điều khiển độ trễ thấp:** Luồng WebSocket 2 chiều (`/ws/control`) đẩy frame JPEG từ `GameBridgeAgent` (có `304 Not Modified` khi tĩnh, auto-idle 4 FPS khi đứng yên và `ack` backpressure), fallback tự động sang MJPEG (`/api/stream`) hoặc HTTP polling (`/api/screenshot`).
- **Giữ phím & Kéo/Thả cảm ứng thật:** Hỗ trợ `key_down` / `key_up` và `pointer_down` / `pointer_drag` / `pointer_up` cả trên D-Pad cảm ứng lẫn bàn phím PC, kèm reaper tự nhả phím sau `3.5s` nếu rớt mạng để không kẹt phím.
- **GameBridgeAgent & AutoFarm 24/7:** Đọc trực tiếp telemetry nhân vật (HP/KI, sức mạnh, tiềm năng, map/khu, hành trang, đồ SKH, bộ chiêu thức), nạp đăng nhập/đổi server trực tiếp trong JVM, Xmap và AutoFarm (TDLT / Tàn Sát / Lọc đồ / Goback).
- **Quản lý nhiều tài khoản & Cảnh báo:** Lưu profile tài khoản mã hóa (`enc:v1:`) và tự động theo dõi gửi cảnh báo kèm ảnh chụp màn hình qua Telegram Bot / Discord Webhook khi nhặt đồ SKH mới, đầy rương hoặc mất kết nối.

## ROM và dữ liệu

- Đặt game J2ME hợp lệ tại `roms/NRO.jar` trước khi build.
- Có thể tải JAR mới lên từ dashboard. File được lưu tại `/data/roms/NRO.jar` và được thay thế nguyên tử sau khi kiểm tra cấu trúc ZIP/JAR.
- Thư mục `/data` chứa ROM tải lên, danh sách profile mã hóa, trạng thái AutoFarm và thông tin đăng nhập đã băm. Gắn persistent volume vào `/data` nếu nền tảng hỗ trợ.
- Có thể đổi vị trí ROM bằng biến `ROM_FILE`.

## Đăng nhập & Bảo mật

Không còn mật khẩu mặc định. Trước khi chạy, đặt `ADMIN_PASSWORD` thành mật khẩu riêng dài tối thiểu 12 ký tự. Tài khoản mặc định là `admin`; có thể đổi tài khoản/mật khẩu trong dashboard. Sau lần đổi đầu tiên, thông tin băm được lưu trong `/data/security_config.json` và sẽ được ưu tiên hơn biến môi trường.

Ví dụ Docker:

```bash
docker build -t nro-cloud .
docker run -d --name nro -p 8080:8080 \
  -e ADMIN_PASSWORD='your-long-unique-password' \
  -e SESSION_SECRET='your-long-random-session-secret' \
  -v nro-data:/data nro-cloud
```

`SESSION_COOKIE_SECURE=1` bật cờ Secure cho cookie khi chạy sau HTTPS. Không bật nếu truy cập trực tiếp qua HTTP cục bộ.

## Chạy và deploy

- Dashboard: `http://localhost:8080`
- Health check: `GET /health` trả `OK` và không chụp ảnh màn hình; `GET /health/detailed` trả trạng thái emulator, bridge, Xvfb và RAM cgroup.
- Trên Render hoặc Hugging Face Spaces, cấu hình `ADMIN_PASSWORD` và `SESSION_SECRET` trong secrets/environment variables. Với Hugging Face Spaces, đặt `PORT=7860`.
- `supervisord.conf` chạy Gunicorn 1 worker với `--worker-class gthread --threads 24 --timeout 0` để giữ kết nối WebSocket ổn định.

### Biến môi trường tự động hóa (tùy chọn)

| Biến | Ý nghĩa |
|---|---|
| `NRO_USER`, `NRO_PASS` | Tài khoản game tự đăng nhập khi container khởi động. Sau khi đã vào game hoặc bạn đã đổi tài khoản, hệ thống kết nối lại bằng tài khoản dùng gần nhất. |
| `NRO_SERVER` | Số thứ tự máy chủ, ví dụ `7`. |
| `NRO_FARM_MAP`, `NRO_FARM_ZONE` | ID map và khu cần treo. Bỏ trống khu để giữ khu hiện tại. |
| `NRO_FARM_MODE` | `all` (mặc định), `ts` (Tàn Sát) hoặc `tdlt`. |
| `NRO_AUTO_FARM` | `1` bật farm cả khi không đặt map; `0` chỉ đăng nhập. |
| `NRO_AUTO_BUY_TDLT`, `NRO_TDLT_BUY_QTY` | Tự mua TDLT (`1`/`0`) và số lượng mỗi lần (1-20). |
| `NRO_AUTO_CLAIM_FREE_CHARM`, `NRO_FREE_CHARM_KEYWORDS` | Tự nhận bùa miễn phí hằng ngày (`1`/`0`) và từ khóa menu. |
| `NRO_TRASH_DROP` | Danh sách ID vật phẩm tự vứt, ví dụ `225,20`. |

Cài đặt đã lưu trong `/data` được ưu tiên hơn các biến farm, TDLT và bùa: nếu bạn đã đổi map hoặc bấm dừng treo trên web, khởi động lại vẫn giữ nguyên lựa chọn đó. Bùa miễn phí được ghi nhận riêng cho từng nhân vật.

## Build lại GameBridgeAgent

Docker dùng `bridge.jar` có sẵn trong repo và không biên dịch Java. Sau khi sửa `scripts/GameBridgeAgent.java`, chạy lệnh sau (cần JDK 9 trở lên) rồi commit cả hai file `bridge.jar`:

```bash
bash scripts/build_bridge.sh
```

## Vận hành

- Supervisor quản lý `xvfb`, `emulator` (`start_emu.sh` + `bridge.jar`) và `web`.
- Dashboard tự nhả toàn bộ phím đang giữ và ngừng polling/stream khi tab bị ẩn hoặc mất focus; tự kết nối lại khi tab hiện lại.
- Upload JAR giới hạn tối đa 64 MB và xác thực file có cấu trúc ZIP/JAR.
- Đăng nhập sai (kể cả qua `X-PIN` hay body JSON/form) bị giới hạn 5 lần trong 5 phút theo `remote_addr`; WebSocket `/ws/control` xác thực phiên, `Origin`/`Sec-Fetch-Site` và CSRF token trước khi nâng cấp kết nối.
