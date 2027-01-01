# Home Cam (Android)

App Android siêu nhẹ để xem trực tiếp luồng **RTSP** từ camera trong nhà (Yoosee / H.265) bằng **Media3 ExoPlayer** — không cần backend, không cần đăng nhập, không cần Android Studio hay emulator.

## Cấu hình

Tạo hoặc chỉnh `local.properties` (file này đã nằm trong `.gitignore` nên không bị push lên Git):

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
adb logcat | grep -iE 'ExoPlayer|Rtsp|MediaCodec|homecam'
```

## Tính năng

- Mở thẳng live stream (mặc định **TCP**, buffer độ trễ thấp).
- Nút chuyển nhanh **TCP / UDP**, **Cam 1** (`/onvif1`), **Cam 2** (`/onvif2`), **Play / Stop**.
- Thanh sửa URL RTSP ngay trên app, tự lưu vào `SharedPreferences`.
