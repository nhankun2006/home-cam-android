# Home Cam (Android)

App Android siêu nhẹ (**Kotlin + Jetpack Compose**) để xem trực tiếp luồng **RTSP H.265/HEVC**, điều khiển **ONVIF PTZ / Preset / Device**, ghi clip sự kiện **MP4** và **xem lại (Playback)** — không cần backend, không cần Android Studio hay emulator.

## Tính năng

- **Xem trực tiếp cả 2 mắt camera** từ luồng `/onvif1` (`1920×2160` H.265, giữ nguyên tỷ lệ gốc, không crop).
- **Direct RTSP TCP-interleaved client (`RtspHevcPlayer.kt`)**:
  - Xử lý Digest Auth (`realm="HIipCamera"`), URL-decode ký tự đặc biệt (`%40` → `@`).
  - Vượt qua quirk Yoosee khi server trả `Transport: RTP/AVP;...;interleaved=0-1` (thiếu `/TCP`).
  - Decode video bằng hardware `MediaCodec` (`video/hevc`, low-latency), keep-alive `OPTIONS` mỗi 25s, **auto-reconnect**.
  - **Audio live 1 chiều (`AudioTrack`)**: tự `SETUP` `track2` (`interleaved=2-3`) sau video track, decode **G.711 A-law (`PCMA`) / μ-law (`PCMU`)** theo sample rate thực từ SDP (Yoosee `/onvif1` là `PCMA/16000`, `/onvif2` không có audio), kèm nút **Mute / Sound** (lưu trạng thái). *(Đàm thoại 2 chiều chưa hỗ trợ do firmware Yoosee không mở RTSP backchannel/ONVIF audio output; ghi `.mp4` qua `REC` hiện chỉ có video.)*
- **Điều khiển ONVIF đầy đủ (`OnvifClient.kt`)**:
  - Tự động kết nối ONVIF (`port 5000` mặc định, sửa được trong nút **URL**).
  - PTZ: D-Pad nhấn-giữ để xoay (`ContinuousMove` / `Stop` với fallback `ContinuousMove(0,0,0)` cho Yoosee), Zoom `Z− / Z+`, `Home`, chọn tốc độ (`0.3 / 0.6 / 1.0`).
  - Preset: tải danh sách, lưu preset mới, chuyển tới preset.
  - Device: hiển thị Manufacturer / Model / Firmware / Profile token và **Reboot camera** (có hộp thoại xác nhận).
- **Sự kiện & Playback (xem lại)**:
  - **Đã ghi (Local)**: bấm **REC** ngay trên thanh dưới để ghi luồng H.265 trực tiếp ra file `.mp4` (qua `MediaMuxer`), xem lại trong app bằng `MediaPlayer` với thanh tua (`Slider`), Play/Pause, xoá clip.
  - **ONVIF Profile G & Events**: hỗ trợ `GetRecordings` / `FindRecordings` / `GetReplayUri` và `CreatePullPointSubscription` / `PullMessages`. Với firmware không hỗ trợ (như Yoosee `46.00.53`), app thông báo rõ ràng.
- **UI Jetpack Compose**:
  - Chế độ **toàn màn hình (Full / Exit)**, xoay ngang/dọc mượt không ngắt stream.
  - Chạm vào video để ẩn/hiện HUD điều khiển.

Chi tiết tương thích & kiểm chứng ONVIF trên Yoosee: xem [docs/ONVIF.md](docs/ONVIF.md).

## Cấu hình

Tạo hoặc chỉnh `local.properties` (đã nằm trong `.gitignore`, **không** commit lên Git):

```properties
sdk.dir=/path/to/android-sdk
rtsp.base=rtsp://admin:your_password@192.168.1.168:554
```

> Lưu ý: nếu mật khẩu có ký tự đặc biệt như `@`, phải URL-encode thành `%40` (ví dụ `pass%40`).

## Build & cài lên điện thoại thật

```bash
./gradlew assembleDebug --no-daemon
adb install -r build/outputs/apk/debug/HomeCam-debug.apk
```

Xem log khi debug:

```bash
adb logcat | grep -iE 'HomeCamRtsp|HomeCamOnvif|MediaCodec|AndroidRuntime|FATAL'
```
