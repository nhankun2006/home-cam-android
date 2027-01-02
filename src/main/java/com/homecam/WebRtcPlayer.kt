package com.homecam

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Lightweight WebRTC P2P player backed by Android System WebView.
 *
 * - Signaling (SDP offer/answer, a few KB) goes over HTTPS to go2rtc exposed via
 *   Tailscale Funnel (no Tailscale app required on the phone).
 * - Media (video/audio) negotiates directly peer-to-peer using ICE + STUN
 *   across both IPv4 and IPv6.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebRtcPlayerView(
    baseUrl: String,
    streamName: String,
    isPlaying: Boolean,
    audioEnabled: Boolean,
    modifier: Modifier = Modifier,
    onStateChanged: (StreamState, String?) -> Unit,
    onVideoSizeChanged: (Int, Int) -> Unit,
    onTap: () -> Unit
) {
    val cleanBase = remember(baseUrl) { normalizeWebRtcBaseUrl(baseUrl) }
    val cleanStream = remember(streamName) { streamName.trim().ifEmpty { "cam1" } }
    val encodedStream = remember(cleanStream) { URLEncoder.encode(cleanStream, "UTF-8") }

    val webViewHolder = remember { arrayOfNulls<WebView>(1) }

    val bridge = remember(onStateChanged, onVideoSizeChanged, onTap) {
        object {
            @JavascriptInterface
            fun onState(state: String, detail: String?) {
                val mapped = when (state.uppercase()) {
                    "LIVE" -> StreamState.LIVE
                    "CONNECTING" -> StreamState.CONNECTING
                    "RECONNECTING" -> StreamState.RECONNECTING
                    "ERROR" -> StreamState.ERROR
                    else -> StreamState.IDLE
                }
                webViewHolder[0]?.post { onStateChanged(mapped, detail) }
            }

            @JavascriptInterface
            fun onVideoSize(width: Int, height: Int) {
                if (width > 0 && height > 0) {
                    webViewHolder[0]?.post { onVideoSizeChanged(width, height) }
                }
            }

            @JavascriptInterface
            fun onTapVideo() {
                webViewHolder[0]?.post { onTap() }
            }
        }
    }

    LaunchedEffect(cleanBase, encodedStream, isPlaying) {
        val wv = webViewHolder[0] ?: return@LaunchedEffect
        if (!isPlaying || cleanBase.isEmpty()) {
            wv.evaluateJavascript("if (window.stopStream) window.stopStream();", null)
            if (cleanBase.isEmpty()) {
                onStateChanged(StreamState.ERROR, "Chưa cấu hình go2rtc Funnel URL")
            } else {
                onStateChanged(StreamState.IDLE, "Đã tạm dừng WebRTC")
            }
            return@LaunchedEffect
        }
        val html = buildWebRtcHtml(
            baseUrl = cleanBase,
            encodedStream = encodedStream,
            audioEnabled = audioEnabled
        )
        wv.loadDataWithBaseURL(
            "$cleanBase/",
            html,
            "text/html",
            "UTF-8",
            null
        )
    }

    LaunchedEffect(audioEnabled) {
        val wv = webViewHolder[0] ?: return@LaunchedEffect
        wv.evaluateJavascript(
            "if (window.setAudioEnabled) window.setAudioEnabled(${if (audioEnabled) "true" else "false"});",
            null
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewHolder[0]?.let { wv ->
                wv.evaluateJavascript("if (window.stopStream) window.stopStream();", null)
                wv.stopLoading()
                wv.destroy()
            }
            webViewHolder[0] = null
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                setBackgroundColor(AndroidColor.BLACK)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                webChromeClient = WebChromeClient()
                webViewClient = WebViewClient()
                addJavascriptInterface(bridge, "HomeCamBridge")
                webViewHolder[0] = this

                if (isPlaying && cleanBase.isNotEmpty()) {
                    val html = buildWebRtcHtml(
                        baseUrl = cleanBase,
                        encodedStream = encodedStream,
                        audioEnabled = audioEnabled
                    )
                    loadDataWithBaseURL(
                        "$cleanBase/",
                        html,
                        "text/html",
                        "UTF-8",
                        null
                    )
                }
            }
        }
    )
}

fun normalizeWebRtcBaseUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty()) return ""
    return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
        trimmed
    } else {
        "https://$trimmed"
    }
}

private fun buildWebRtcHtml(
    baseUrl: String,
    encodedStream: String,
    audioEnabled: Boolean
): String {
    val signalUrl = JSONObject.quote("$baseUrl/api/webrtc?src=$encodedStream")
    val mutedAttr = if (audioEnabled) "" else "muted"
    return """
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<style>
  html, body {
    margin: 0;
    padding: 0;
    width: 100%;
    height: 100%;
    background: #000;
    overflow: hidden;
  }
  video {
    width: 100%;
    height: 100%;
    object-fit: contain;
    background: #000;
  }
</style>
</head>
<body>
<video id="v" autoplay playsinline $mutedAttr></video>
<script>
(() => {
  const signalUrl = $signalUrl;
  const video = document.getElementById('v');
  let pc = null;
  let retryTimer = null;
  let statsTimer = null;
  let stopped = false;

  const notify = (state, detail) => {
    try {
      if (window.HomeCamBridge) HomeCamBridge.onState(state, detail || '');
    } catch (_) {}
  };

  video.addEventListener('click', () => {
    try { if (window.HomeCamBridge) HomeCamBridge.onTapVideo(); } catch (_) {}
  });
  video.addEventListener('loadedmetadata', () => {
    try {
      if (window.HomeCamBridge && video.videoWidth > 0 && video.videoHeight > 0) {
        HomeCamBridge.onVideoSize(video.videoWidth, video.videoHeight);
      }
    } catch (_) {}
  });
  video.addEventListener('resize', () => {
    try {
      if (window.HomeCamBridge && video.videoWidth > 0 && video.videoHeight > 0) {
        HomeCamBridge.onVideoSize(video.videoWidth, video.videoHeight);
      }
    } catch (_) {}
  });

  window.setAudioEnabled = (enabled) => {
    video.muted = !enabled;
    if (enabled) video.play().catch(() => {});
  };

  const cleanup = () => {
    if (retryTimer) { clearTimeout(retryTimer); retryTimer = null; }
    if (statsTimer) { clearInterval(statsTimer); statsTimer = null; }
    if (pc) {
      try { pc.close(); } catch (_) {}
      pc = null;
    }
    video.srcObject = null;
  };

  window.stopStream = () => {
    stopped = true;
    cleanup();
  };

  const scheduleReconnect = (reason) => {
    if (stopped) return;
    cleanup();
    notify('RECONNECTING', reason || 'Đang kết nối lại WebRTC...');
    retryTimer = setTimeout(start, 2500);
  };

  const reportActiveRoute = async (conn) => {
    try {
      const stats = await conn.getStats();
      let selectedPair = null;
      const localMap = new Map();
      const remoteMap = new Map();
      stats.forEach(s => {
        if (s.type === 'local-candidate') localMap.set(s.id, s);
        if (s.type === 'remote-candidate') remoteMap.set(s.id, s);
        if (s.type === 'candidate-pair' && (s.selected || s.nominated) && s.state === 'succeeded') {
          selectedPair = s;
        }
      });
      if (!selectedPair) return;
      const lc = localMap.get(selectedPair.localCandidateId);
      const rc = remoteMap.get(selectedPair.remoteCandidateId);
      const mode = (lc && lc.candidateType === 'relay') || (rc && rc.candidateType === 'relay')
        ? 'Relay (TURN)'
        : 'P2P';
      const ip = (rc && (rc.address || rc.ip)) || '';
      const fam = ip.includes(':') ? 'IPv6' : (ip ? 'IPv4' : '');
      const proto = (rc && rc.protocol ? rc.protocol.toUpperCase() : '');
      const label = [mode, fam, proto].filter(Boolean).join(' • ');
      notify('LIVE', label || 'WebRTC LIVE');
    } catch (_) {}
  };

  const waitIceGathering = (conn, maxMs) => new Promise(resolve => {
    if (conn.iceGatheringState === 'complete') return resolve();
    const timer = setTimeout(resolve, maxMs);
    const handler = () => {
      if (conn.iceGatheringState === 'complete') {
        clearTimeout(timer);
        conn.removeEventListener('icegatheringstatechange', handler);
        resolve();
      }
    };
    conn.addEventListener('icegatheringstatechange', handler);
  });

  async function start() {
    if (stopped) return;
    cleanup();
    notify('CONNECTING', 'Bắt tay WebRTC qua Funnel...');

    try {
      pc = new RTCPeerConnection({
        iceServers: [
          { urls: ['stun:stun.l.google.com:19302', 'stun:stun1.l.google.com:19302'] },
          { urls: ['stun:stun.cloudflare.com:3478'] }
        ],
        iceCandidatePoolSize: 2
      });

      pc.addTransceiver('video', { direction: 'recvonly' });
      pc.addTransceiver('audio', { direction: 'recvonly' });

      pc.ontrack = (ev) => {
        if (ev.streams && ev.streams[0]) {
          video.srcObject = ev.streams[0];
        } else {
          const ms = video.srcObject || new MediaStream();
          ms.addTrack(ev.track);
          video.srcObject = ms;
        }
        video.play().catch(() => {});
      };

      pc.onconnectionstatechange = () => {
        if (!pc || stopped) return;
        const st = pc.connectionState;
        if (st === 'connected') {
          notify('LIVE', 'WebRTC đã kết nối');
          reportActiveRoute(pc);
          if (!statsTimer) {
            statsTimer = setInterval(() => {
              if (pc && pc.connectionState === 'connected') reportActiveRoute(pc);
            }, 5000);
          }
        } else if (st === 'failed' || st === 'disconnected') {
          scheduleReconnect('WebRTC mất kết nối (' + st + ')');
        }
      };

      const offer = await pc.createOffer();
      await pc.setLocalDescription(offer);
      await waitIceGathering(pc, 2000);

      const res = await fetch(signalUrl, {
        method: 'POST',
        headers: { 'Content-Type': 'application/sdp' },
        body: pc.localDescription.sdp
      });
      if (!res.ok) {
        throw new Error('Signaling HTTP ' + res.status);
      }
      const answerSdp = await res.text();
      if (stopped || !pc) return;
      await pc.setRemoteDescription({ type: 'answer', sdp: answerSdp });
    } catch (e) {
      scheduleReconnect('Lỗi WebRTC: ' + (e && e.message ? e.message : e));
    }
  }

  start();
})();
</script>
</body>
</html>
""".trimIndent()
}
