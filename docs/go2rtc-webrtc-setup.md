# Cấu hình WebRTC P2P (go2rtc + Tailscale Funnel) — Bố mẹ KHÔNG cần cài Tailscale

Mô hình:
- **Signaling (bắt tay, chỉ vài KB):** Điện thoại → HTTPS `tailscale funnel` → `go2rtc` (`127.0.0.1:1984`) trên laptop.
- **Live stream (video + audio):** **P2P trực tiếp** qua WebRTC (ICE + STUN, hỗ trợ cả **IPv6** lẫn **IPv4 UDP hole-punching**) giữa laptop ↔ điện thoại.

> **IPv6 có cần mở firewall rule inbound không?**
> - **Thường là KHÔNG cần** với WebRTC: vì `go2rtc` chủ động gửi gói UDP outbound sang IPv6/IPv4 của điện thoại, modem sẽ tự mở lỗ tạm (stateful hole-punching) cho chiều ngược lại.
> - Chỉ khi nào app báo `Relay` / `failed` (do modem chặn UDP quá gắt) thì bạn mới cần mở **1 rule UDP inbound** tới port `8555` của laptop trên IPv6 Firewall.

---

## 1. Chạy go2rtc trên laptop

1. Copy [go2rtc.yaml.example](../go2rtc/go2rtc.yaml.example) thành `go2rtc.yaml`, sửa mật khẩu và IP camera (`192.168.1.168`).
2. Chạy `go2rtc` (tải binary 1 file duy nhất từ GitHub Releases của `AlexxIT/go2rtc`):
   ```bash
   ./go2rtc -config go2rtc.yaml
   ```
3. Kiểm tra local tại `http://127.0.0.1:1984`.

> **Mẹo bảo mật:** Đừng đặt tên stream là `cam1` khi mở ra Internet bằng Funnel. Hãy đổi thành chuỗi ngẫu nhiên khó đoán (ví dụ `home_9f3a8c2d`), rồi nhập đúng tên đó vào app Android (mục **URL → WebRTC P2P → Stream**).

---

## 2. Mở signaling bằng Tailscale Funnel (CHỈ laptop cần Tailscale)

```bash
tailscale funnel --bg 1984
tailscale funnel status
```

Tailscale sẽ cấp URL HTTPS công khai dạng:
```
https://<ten-laptop>.<tailnet>.ts.net
```

Bố mẹ **không** cần cài app Tailscale, không cần bật VPN.

---

## 3. Cấu hình trên App Android

Có 2 cách:
- **Trong app:** bấm **URL** → chọn **WebRTC P2P** → nhập:
  - **go2rtc Funnel URL:** `https://<ten-laptop>.<tailnet>.ts.net`
  - **Stream name:** `cam1` (hoặc tên stream bí mật của bạn)
  → bấm **Save**.
- **Hoặc gắn sẵn khi build APK cho bố mẹ** trong `local.properties`:
  ```properties
  webrtc.base=https://<ten-laptop>.<tailnet>.ts.net
  webrtc.stream=home_9f3a8c2d
  ```

---

## 4. Cách kiểm tra có thật sự chạy P2P không?

Khi xem ở chế độ **WebRTC P2P**, thanh trạng thái trong app sẽ tự đọc `RTCPeerConnection.getStats()` và hiện rõ:
- `P2P • IPv6 • UDP` → chạy thẳng P2P qua IPv6 (độ trễ thấp nhất).
- `P2P • IPv4 • UDP` → chạy thẳng P2P qua IPv4 UDP hole-punching.
- `Relay (TURN)` → không đục lỗ được, đang đi vòng relay.

> **Lưu ý H.265 (HEVC):** Camera Yoosee phát `/onvif1` bằng H.265. Nếu điện thoại bố mẹ có WebView cũ không giải mã được H.265 trong WebRTC (màn hình đen nhưng vẫn báo `P2P`), chỉ cần đổi tên stream sang `cam1_h264` (có sẵn trong `go2rtc.yaml.example`).
