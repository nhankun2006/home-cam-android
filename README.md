# Home Cam (Android)

App Android siêu nhẹ (**Kotlin + Jetpack Compose**) để xem trực tiếp luồng **RTSP H.265/HEVC** từ camera IP nhà (Yoosee 2 mắt / `HIipCamera`) — không cần backend, không cần Android Studio hay emulator.

APK debug chỉ ~8.4 MB nhờ bỏ Media3/ExoPlayer và tự đọc RTP H.265 qua TCP interleaved đẩy thẳng vào hardware `MediaCodec`.

## Tính năng

- **Direct RTSP TCP-interleaved client (`RtspHevcPlayer.kt`)**:
  - Xử lý Digest Auth (`realm="HIipCamera"`), URL-decode ký tự đặc biệt (`%40` -> `@`).
  - Vượt qua quirk Yoosee khi server trả `Transport: RTP/AVP;...;interleaved=0-1` (thiếu `/TCP`).
  - Depacketize RTP H.265 (RFC 7798: single, AP, FU; có hỗ trợ cơ bản H.264) → đẩy Annex-B NAL vào `MediaCodec` (`video/hevc`, low-latency).
  - Gửi keep-alive `OPTIONS` mỗi 25s và **auto-reconnect** (backoff 1.5s → 3s → 5s) khi rớt Wi-Fi / timeout.
- **Tối ưu xem 2 mắt camera từ 1 luồng `/onvif1` (`1920×2160`)**:
  - Chuyển nhanh **Cả 2** / **Mắt trên** / **Mắt dưới** bằng `TextureView` + GPU `Matrix` crop (tiết kiệm pin & băng thông).
- **UI Jetpack Compose**:
  - Chế độ **toàn màn hình (Full / Exit)** và **xoay ngang/dọc mượt** không ngắt stream.
  - Chạm vào video để ẩn/hiện HUD điều khiển.
  - Nút chuyển **Cam 1 (`/onvif1`)**, **Cam 2 (`/onvif2`)**, **Play / Stop**.
  - Thanh sửa **RTSP URL** ẩn/hiện qua nút **URL**, tự lưu vào `SharedPreferences`.
  - Hiển thị trạng thái (`LIVE` / `CONNECT` / `RETRY` / `ERROR`), độ phân giải và FPS thực tế.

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
adb logcat | grep -iE 'HomeCamRtsp|MediaCodec|AndroidRuntime|FATAL'
```
