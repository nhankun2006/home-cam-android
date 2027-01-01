# ONVIF Support & Hardware Notes

## Verified Hardware (`192.168.1.168`)

- **Device**: `Technology IPC` (Yoosee 2-lens, firmware `46.00.53`, hardware `Ver 2.1`)
- **RTSP**: TCP port `554` (`/onvif1` → `1920×2160` stacked dual-lens H.265, `/onvif2` → substream)
- **ONVIF**: TCP port `5000` (`/onvif/device_service`), WS-Security `UsernameToken` `PasswordDigest` (SHA-1)

## Firmware Quirks Discovered

1. **Shifted `XAddr` values in `GetCapabilities`**:
   - Yoosee reports `Media` pointing to `/onvif/ptz_service`, `PTZ` pointing to `/onvif/deviceio_service`, `Events` pointing to `/onvif/media_service`, and `DeviceIO` referencing an unrelated LAN IP (`192.168.1.33`).
   - `OnvifClient` ignores XAddrs whose host doesn't match the configured camera IP and always falls back to `http://<host>:<port>/onvif/device_service`.
2. **`tptz:Stop` closes the TCP socket**:
   - `tptz:ContinuousMove` returns `HTTP 200 OK`, whereas `tptz:Stop` terminates the connection without a response.
   - `OnvifClient.stopPtz()` automatically falls back to `ContinuousMove(0, 0, 0)` so the camera stops reliably on button release.
3. **Profile G Recording & Events**:
   - Camera closes the socket on `GetPresets`, `CreatePullPointSubscription`, `GetRecordings`, and `FindRecordings`.
   - `OnvifClient` classifies socket-close / `EOFException` / `ActionNotSupported` cleanly as `OnvifResult.Unsupported`.
   - For immediate event recording and playback on Yoosee, the app includes built-in local HEVC `.mp4` recording (`MediaMuxer`) and in-app playback (`MediaPlayer`).

## Why SD Card Playback Cannot Be Extracted Directly (Yoosee fw `46.00.53`)

Verified against `192.168.1.168`:
- **ONVIF Profile G / Events**: `GetRecordings`, `FindRecordings`, `GetReplayUri`, and `CreatePullPointSubscription` all close the TCP socket without a response.
- **FTP (port `21`)**: `inetd` accepts the connection but immediately fails with `inetd: can't execute '/sbin/ftpd': No such file or directory`.
- **HTTP (`80` / `8080` / `8899`)**: closed; `GET /` on port `5000` returns empty response.
- **RTSP (port `554`)**: serves live streams only (no playback URI or `clock=` archive support advertised in `OPTIONS`).
- Yoosee SD card playback is exposed only over Gwelltimes/Yoosee's proprietary encrypted P2P protocol (used by the official Yoosee app).

**Practical alternatives**:
1. Record clips directly in the app using **REC** and play them back under **Events → Đã ghi**.
2. Run a lightweight local NVR/event recorder (e.g. `~/Documents/home-cam-ai` with `ffmpeg`/YOLO) on a laptop/mini-PC/Pi to store motion/person clips and serve them back to this app.
3. Use the official Yoosee app or remove the microSD card to read older camera-recorded files.

## ONVIF Compatibility Matrix

| Feature | SOAP Action | Yoosee `46.00.53` | Standard ONVIF Cameras |
| :--- | :--- | :--- | :--- |
| Device Info | `tds:GetDeviceInformation` | ✅ OK | ✅ OK |
| Capabilities | `tds:GetCapabilities` | ✅ OK (shifted XAddrs) | ✅ OK |
| Profiles | `trt:GetProfiles` | ✅ OK (`IPCProfilesToken0/1`) | ✅ OK |
| Stream URI | `trt:GetStreamUri` | ✅ OK (`rtsp://...:554/onvif1`) | ✅ OK |
| PTZ Move | `tptz:ContinuousMove` | ✅ OK | ✅ OK |
| PTZ Stop | `tptz:Stop` | ⚠️ Fallback `ContinuousMove(0,0,0)` | ✅ OK |
| PTZ Home / Presets | `GotoHomePosition`, `Get/Set/Goto/RemovePreset` | ❌ Closed by fw | ✅ OK |
| System Reboot | `tds:SystemReboot` | Implemented (best-effort) | ✅ OK |
| Events (PullPoint) | `CreatePullPointSubscription`, `PullMessages` | ❌ Closed by fw | ✅ OK |
| Recording / Replay (Profile G) | `GetRecordings`, `FindRecordings`, `GetReplayUri` | ❌ Closed by fw | ✅ OK |
| Live Audio (1-way) | RTSP `track2` (`m=audio`) | ✅ `/onvif1`: `PCMA/16000` (❌ `/onvif2`: no audio) | ✅ `PCMA`/`PCMU` |
| Two-Way Audio (Talkback) | RTSP `backchannel` / `GetAudioOutputs` | ❌ Ignored / closed by fw | Depends on camera |
| Local Event Recording & Playback | Android `MediaMuxer` + `MediaPlayer` | ✅ Works locally (`.mp4`, video-only) | ✅ Works locally (`.mp4`, video-only) |

## Audio Hardware Notes (`192.168.1.168`, fw `46.00.53`)

- **1-way live audio (`/onvif1`)**: SDP advertises `m=audio 0 RTP/AVP 8` / `a=rtpmap:8 PCMA/16000` on `track2` (note: ONVIF `GetProfiles` misreports `G711 / 8 kHz`, while actual SDP and RTP timing are **16 kHz**, 320 bytes / 20 ms per packet). `track2` must be `SETUP` **after** `track1` using the same `Session`.
- **Substream (`/onvif2`)**: video only (no `m=audio`).
- **2-way talkback**: `DESCRIBE` with `Require: www.onvif.org/ver20/backchannel` returns no backchannel track; ONVIF `GetAudioDecoderConfigurations`, `GetAudioOutputConfigurations`, and `GetAudioOutputs` close the TCP socket immediately.

## Architecture

- [`OnvifClient.kt`](../src/main/java/com/homecam/OnvifClient.kt): Lightweight zero-dependency SOAP/WS-Security client using `HttpURLConnection` and `XmlPullParser`.
- [`RtspHevcPlayer.kt`](../src/main/java/com/homecam/RtspHevcPlayer.kt): Direct TCP-interleaved RTSP H.265/H.264 player with `MediaCodec` rendering, replay `Range` header support, and `MediaMuxer` `.mp4` recording.
- [`MainActivity.kt`](../src/main/java/com/homecam/MainActivity.kt): Jetpack Compose UI with full dual-lens view, PTZ panel, Events/Playback panel, and ONVIF settings.
