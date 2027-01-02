package com.homecam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.util.LruCache
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private val HomeCamColorScheme = darkColorScheme(
    primary = Color(0xFF4F8EF7),
    secondary = Color(0xFF26A69A),
    background = Color(0xFF000000),
    surface = Color(0xFF14181F),
    onPrimary = Color.White,
    onSecondary = Color.White,
    onBackground = Color.White,
    onSurface = Color(0xFFECEFF4)
)

private enum class ActivePanel { NONE, PTZ, PLAYBACK, SETTINGS }
private enum class PlaybackTab { VPS, LOCAL }
private enum class LiveTransport { RTSP, WEBRTC }

class MainActivity : ComponentActivity() {

    private val prefs by lazy {
        getSharedPreferences("camera_prefs", Context.MODE_PRIVATE)
    }

    private lateinit var rtspPlayer: RtspHevcPlayer
    private var mediaPlayer: MediaPlayer? = null
    private var activeSurface: Surface? = null
    private var onvifClient: OnvifClient? = null

    private var streamState by mutableStateOf(StreamState.IDLE)
    private var statusDetail by mutableStateOf<String?>(null)
    private var videoWidth by mutableIntStateOf(1920)
    private var videoHeight by mutableIntStateOf(2160)
    private var fps by mutableIntStateOf(0)

    private var rtspBase by mutableStateOf("")
    private var nvrBase by mutableStateOf("")
    private var webrtcBase by mutableStateOf("")
    private var webrtcStream by mutableStateOf("cam1")
    private var liveTransport by mutableStateOf(LiveTransport.RTSP)
    private var onvifPort by mutableIntStateOf(5000)
    private var currentCam by mutableIntStateOf(1)
    private var userWantsPlaying by mutableStateOf(true)
    private var audioEnabled by mutableStateOf(true)
    private var hasAudioTrack by mutableStateOf(false)
    private var audioCodecLabel by mutableStateOf<String?>(null)
    private var isFullscreen by mutableStateOf(false)
    private var showControls by mutableStateOf(true)
    private var activePanel by mutableStateOf(ActivePanel.NONE)

    // Recording state
    private var isRecording by mutableStateOf(false)
    private var recordStartedAtMs by mutableStateOf(0L)
    private var localRecordings by mutableStateOf<List<File>>(emptyList())

    // Playback state (local MP4 or remote VPS MP4)
    private var playbackClip by mutableStateOf<File?>(null)
    private var playbackRemoteRecording by mutableStateOf<NvrRecording?>(null)
    private var isPlaybackPaused by mutableStateOf(false)
    private var isPlaybackBuffering by mutableStateOf(false)
    private var playbackPositionMs by mutableIntStateOf(0)
    private var playbackDurationMs by mutableIntStateOf(0)

    // VPS NVR state
    private var nvrDates by mutableStateOf<List<NvrDateSummary>>(emptyList())
    private var nvrSelectedDate by mutableStateOf<String?>(null)
    private var nvrEventsOnly by mutableStateOf(false)
    private var nvrRecordings by mutableStateOf<List<NvrRecording>>(emptyList())
    private var nvrTotal by mutableIntStateOf(0)
    private var nvrMessage by mutableStateOf<String?>(null)
    private var isLoadingNvr by mutableStateOf(false)

    // ONVIF state (PTZ & device info only)
    private var onvifDeviceInfo by mutableStateOf<OnvifDeviceInfo?>(null)
    private var onvifProfiles by mutableStateOf<List<OnvifProfile>>(emptyList())
    private var onvifProfileToken by mutableStateOf("IPCProfilesToken0")
    private var onvifStatus by mutableStateOf<String?>(null)
    private var onvifPresets by mutableStateOf<List<OnvifPreset>>(emptyList())
    private var ptzSpeed by mutableFloatStateOf(0.8f)
    private var ptzMoveJob: Job? = null
    private var ptzStopJob: Job? = null
    private val ptzGeneration = AtomicLong(0L)
    private var showRebootDialog by mutableStateOf(false)

    private val recordingsDir: File
        get() = File(getExternalFilesDir("recordings") ?: filesDir, "").apply { mkdirs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        HappyEyeballs.init(applicationContext)

        rtspBase = prefs.getString("rtsp_base", BuildConfig.DEFAULT_RTSP_BASE).orEmpty()
        nvrBase = prefs.getString("nvr_base", BuildConfig.DEFAULT_NVR_BASE).orEmpty()
            .ifBlank { BuildConfig.DEFAULT_NVR_BASE }
        webrtcBase = prefs.getString("webrtc_base", BuildConfig.DEFAULT_WEBRTC_BASE).orEmpty()
        webrtcStream = prefs.getString("webrtc_stream", BuildConfig.DEFAULT_WEBRTC_STREAM).orEmpty()
            .ifBlank { "cam1" }
        val savedTransport = prefs.getString("live_transport", null)
        liveTransport = when {
            savedTransport == "WEBRTC" -> LiveTransport.WEBRTC
            savedTransport == "RTSP" -> LiveTransport.RTSP
            webrtcBase.isNotBlank() && rtspBase.isBlank() -> LiveTransport.WEBRTC
            else -> LiveTransport.RTSP
        }
        onvifPort = prefs.getInt("onvif_port", 5000).coerceIn(1, 65535)
        currentCam = prefs.getInt("cam_index", 1).coerceIn(1, 2)
        audioEnabled = prefs.getBoolean("audio_enabled", true)
        if ((liveTransport == LiveTransport.RTSP && rtspBase.isBlank()) ||
            (liveTransport == LiveTransport.WEBRTC && webrtcBase.isBlank())
        ) {
            activePanel = ActivePanel.SETTINGS
            userWantsPlaying = false
        }

        refreshLocalRecordings()

        rtspPlayer = RtspHevcPlayer(
            onStateChanged = { state, message ->
                runOnUiThread {
                    streamState = state
                    statusDetail = message
                    if (state != StreamState.LIVE && isRecording && !rtspPlayer.isRecording()) {
                        isRecording = false
                    }
                    updateKeepScreenOn(
                        (userWantsPlaying && state != StreamState.IDLE) ||
                            playbackClip != null ||
                            playbackRemoteRecording != null
                    )
                }
            },
            onVideoSizeChanged = { width, height ->
                runOnUiThread {
                    videoWidth = width
                    videoHeight = height
                }
            },
            onFpsUpdated = { newFps ->
                runOnUiThread {
                    fps = newFps
                }
            },
            onAudioTrackChanged = { available, label ->
                runOnUiThread {
                    hasAudioTrack = available
                    audioCodecLabel = label
                }
            }
        )
        rtspPlayer.setAudioEnabled(audioEnabled)

        connectOnvif()

        setContent {
            // Update playback progress periodically while playing local or VPS MP4
            val isMediaPlayback = playbackClip != null || playbackRemoteRecording != null
            LaunchedEffect(playbackClip, playbackRemoteRecording, isPlaybackPaused) {
                while (playbackClip != null || playbackRemoteRecording != null) {
                    val mp = mediaPlayer
                    if (mp != null && !isPlaybackBuffering) {
                        try {
                            playbackDurationMs = mp.duration.coerceAtLeast(0)
                            playbackPositionMs = mp.currentPosition.coerceAtLeast(0)
                        } catch (_: Exception) {
                        }
                    }
                    delay(250L)
                }
            }

            MaterialTheme(colorScheme = HomeCamColorScheme) {
                HomeCamScreen(
                    streamState = streamState,
                    statusDetail = statusDetail,
                    videoWidth = videoWidth,
                    videoHeight = videoHeight,
                    fps = fps,
                    rtspBase = rtspBase,
                    nvrBase = nvrBase,
                    webrtcBase = webrtcBase,
                    webrtcStream = webrtcStream,
                    liveTransport = liveTransport,
                    onvifPort = onvifPort,
                    currentCam = currentCam,
                    isPlaying = userWantsPlaying,
                    audioEnabled = audioEnabled,
                    hasAudioTrack = hasAudioTrack,
                    audioCodecLabel = audioCodecLabel,
                    isRecording = isRecording,
                    recordStartedAtMs = recordStartedAtMs,
                    isFullscreen = isFullscreen,
                    showControls = showControls,
                    activePanel = activePanel,
                    playbackClip = playbackClip,
                    playbackRemoteRecording = playbackRemoteRecording,
                    isPlaybackPaused = isPlaybackPaused,
                    isPlaybackBuffering = isPlaybackBuffering,
                    playbackPositionMs = playbackPositionMs,
                    playbackDurationMs = playbackDurationMs,
                    localRecordings = localRecordings,
                    nvrDates = nvrDates,
                    nvrSelectedDate = nvrSelectedDate,
                    nvrEventsOnly = nvrEventsOnly,
                    nvrRecordings = nvrRecordings,
                    nvrTotal = nvrTotal,
                    nvrMessage = nvrMessage,
                    isLoadingNvr = isLoadingNvr,
                    onvifDeviceInfo = onvifDeviceInfo,
                    onvifProfileToken = onvifProfileToken,
                    onvifStatus = onvifStatus,
                    onvifPresets = onvifPresets,
                    ptzSpeed = ptzSpeed,
                    onToggleControls = { showControls = !showControls },
                    onToggleFullscreen = {
                        isFullscreen = !isFullscreen
                        applySystemBars(isFullscreen)
                        if (isFullscreen) activePanel = ActivePanel.NONE
                    },
                    onTogglePanel = { panel ->
                        activePanel = if (activePanel == panel) ActivePanel.NONE else panel
                        if (activePanel != ActivePanel.NONE) showControls = true
                        if (activePanel == ActivePanel.PLAYBACK) {
                            refreshLocalRecordings()
                            if (nvrRecordings.isEmpty() && !isLoadingNvr) {
                                loadNvrRecordings(refreshDates = true)
                            }
                        }
                    },
                    onCamSelected = { cam ->
                        if (cam != currentCam || isMediaPlayback) {
                            currentCam = cam
                            savePrefs()
                            returnToLive(forceStart = true)
                        }
                    },
                    onTogglePlay = {
                        if (playbackClip != null || playbackRemoteRecording != null) {
                            togglePlaybackPause()
                        } else if (userWantsPlaying) {
                            stopAllRecording()
                            userWantsPlaying = false
                            rtspPlayer.stop()
                            updateKeepScreenOn(false)
                        } else {
                            userWantsPlaying = true
                            restartStream()
                        }
                    },
                    onToggleRecord = { toggleRecording() },
                    onToggleAudio = {
                        audioEnabled = !audioEnabled
                        rtspPlayer.setAudioEnabled(audioEnabled)
                        savePrefs()
                    },
                    onSaveSettings = { newBase, newNvrBase, newWebRtcBase, newWebRtcStream, newTransport, newPort ->
                        rtspBase = newBase.trim()
                        nvrBase = NvrClient.normalizeNvrBaseUrl(newNvrBase)
                        webrtcBase = normalizeWebRtcBaseUrl(newWebRtcBase)
                        webrtcStream = newWebRtcStream.trim().ifBlank { "cam1" }
                        liveTransport = newTransport
                        onvifPort = newPort.coerceIn(1, 65535)
                        savePrefs()
                        activePanel = ActivePanel.NONE
                        connectOnvif()
                        nvrDates = emptyList()
                        nvrSelectedDate = null
                        nvrRecordings = emptyList()
                        nvrTotal = 0
                        nvrMessage = null
                        val hasLiveTarget = if (liveTransport == LiveTransport.WEBRTC) {
                            webrtcBase.isNotBlank()
                        } else {
                            rtspBase.isNotBlank()
                        }
                        if (hasLiveTarget) {
                            returnToLive(forceStart = true)
                        } else {
                            stopAllRecording()
                            userWantsPlaying = false
                            rtspPlayer.stop()
                        }
                    },
                    onWebRtcStateChanged = { state, message ->
                        if (liveTransport == LiveTransport.WEBRTC &&
                            playbackClip == null && playbackRemoteRecording == null
                        ) {
                            streamState = state
                            statusDetail = message
                            updateKeepScreenOn(userWantsPlaying && state != StreamState.IDLE)
                        }
                    },
                    onWebRtcVideoSizeChanged = { w, h ->
                        if (liveTransport == LiveTransport.WEBRTC &&
                            playbackClip == null && playbackRemoteRecording == null &&
                            w > 0 && h > 0
                        ) {
                            videoWidth = w
                            videoHeight = h
                        }
                    },
                    onPtzMove = { pan, tilt, zoom -> movePtz(pan, tilt, zoom) },
                    onPtzStop = { stopPtz() },
                    onPtzHome = { gotoHomePtz() },
                    onPtzSpeedChange = { ptzSpeed = it },
                    onLoadPresets = { loadPresets() },
                    onSavePreset = { savePreset() },
                    onGotoPreset = { gotoPreset(it) },
                    onRequestReboot = { showRebootDialog = true },
                    onPlayLocalClip = { playLocalClip(it) },
                    onDeleteLocalClip = { deleteLocalClip(it) },
                    onSeekPlayback = { ms ->
                        try {
                            mediaPlayer?.seekTo(ms)
                            playbackPositionMs = ms
                        } catch (_: Exception) {
                        }
                    },
                    onReturnToLive = { returnToLive(forceStart = true) },
                    onRefreshNvr = { loadNvrRecordings(refreshDates = true) },
                    onSelectNvrDate = { date ->
                        nvrSelectedDate = date
                        loadNvrRecordings(refreshDates = false)
                    },
                    onToggleNvrEventsOnly = {
                        nvrEventsOnly = !nvrEventsOnly
                        loadNvrRecordings(refreshDates = false)
                    },
                    onPlayNvrRecording = { rec -> playRemoteRecording(rec) },
                    onSurfaceReady = { surface ->
                        activeSurface = surface
                        val clip = playbackClip
                        val remote = playbackRemoteRecording
                        if (clip != null) {
                            startMediaPlayerOnSurface(clip.absolutePath, isRemote = false, surface = surface)
                        } else if (remote != null) {
                            startMediaPlayerOnSurface(remote.streamUrl, isRemote = true, surface = surface)
                        } else if (liveTransport == LiveTransport.RTSP && userWantsPlaying && currentRtspUrl().isNotEmpty()) {
                            rtspPlayer.start(currentRtspUrl(), surface)
                        }
                    },
                    onSurfaceDestroyed = {
                        stopAllRecording()
                        releaseMediaPlayer()
                        rtspPlayer.stop()
                        activeSurface?.release()
                        activeSurface = null
                    }
                )

                if (showRebootDialog) {
                    AlertDialog(
                        onDismissRequest = { showRebootDialog = false },
                        title = { Text("Khởi động lại camera?") },
                        text = { Text("Gửi lệnh ONVIF SystemReboot tới camera.") },
                        confirmButton = {
                            Button(
                                onClick = {
                                    showRebootDialog = false
                                    rebootCamera()
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC4C4C))
                            ) {
                                Text("Reboot")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showRebootDialog = false }) {
                                Text("Huỷ")
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        applySystemBars(isFullscreen)
        val surface = activeSurface
        if (surface != null && surface.isValid) {
            val clip = playbackClip
            val remote = playbackRemoteRecording
            if (clip != null) {
                startMediaPlayerOnSurface(clip.absolutePath, isRemote = false, surface = surface)
            } else if (remote != null) {
                startMediaPlayerOnSurface(remote.streamUrl, isRemote = true, surface = surface)
                updateKeepScreenOn(true)
            } else if (liveTransport == LiveTransport.RTSP && userWantsPlaying && currentRtspUrl().isNotEmpty()) {
                rtspPlayer.start(currentRtspUrl(), surface)
                updateKeepScreenOn(true)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        ptzGeneration.incrementAndGet()
        ptzMoveJob?.cancel()
        ptzMoveJob = null
        ptzStopJob?.cancel()
        ptzStopJob = null
        stopAllRecording()
        releaseMediaPlayer()
        rtspPlayer.stop()
        updateKeepScreenOn(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAllRecording()
        releaseMediaPlayer()
        rtspPlayer.stop()
        activeSurface?.release()
        activeSurface = null
    }

    private fun currentRtspUrl(): String {
        val base = rtspBase.trim().trimEnd('/')
        if (base.isEmpty()) return ""
        return if (base.endsWith("/onvif1") || base.endsWith("/onvif2")) {
            base
        } else {
            "$base/onvif$currentCam"
        }
    }

    private fun savePrefs() {
        prefs.edit()
            .putString("rtsp_base", rtspBase.trim())
            .putString("nvr_base", nvrBase.trim())
            .putString("webrtc_base", webrtcBase.trim())
            .putString("webrtc_stream", webrtcStream.trim())
            .putString("live_transport", liveTransport.name)
            .putInt("onvif_port", onvifPort)
            .putInt("cam_index", currentCam)
            .putBoolean("audio_enabled", audioEnabled)
            .apply()
    }

    private fun restartStream() {
        if (liveTransport == LiveTransport.WEBRTC) {
            stopAllRecording()
            rtspPlayer.stop()
            releaseMediaPlayer()
            if (webrtcBase.isBlank()) {
                streamState = StreamState.ERROR
                statusDetail = "Chưa cấu hình go2rtc Funnel URL"
                activePanel = ActivePanel.SETTINGS
            } else {
                streamState = StreamState.CONNECTING
                statusDetail = "Bắt tay WebRTC qua Funnel..."
                updateKeepScreenOn(true)
            }
            return
        }
        val url = currentRtspUrl()
        if (url.isEmpty()) {
            streamState = StreamState.ERROR
            statusDetail = "Enter RTSP URL (URL-encode @ as %40)"
            activePanel = ActivePanel.SETTINGS
            return
        }
        val surface = activeSurface
        if (surface != null && surface.isValid) {
            releaseMediaPlayer()
            rtspPlayer.start(url, surface)
            updateKeepScreenOn(true)
        } else {
            streamState = StreamState.CONNECTING
            statusDetail = "Initializing video surface..."
        }
    }

    private fun returnToLive(forceStart: Boolean) {
        releaseMediaPlayer()
        playbackClip = null
        playbackRemoteRecording = null
        isPlaybackBuffering = false
        playbackPositionMs = 0
        playbackDurationMs = 0
        isPlaybackPaused = false
        if (forceStart) {
            userWantsPlaying = true
            restartStream()
        }
    }

    private fun toggleRecording() {
        if (playbackClip != null || playbackRemoteRecording != null) {
            onvifStatus = "Chỉ ghi được khi đang xem Live"
            return
        }
        if (isRecording) {
            val saved = rtspPlayer.stopRecording()
            isRecording = false
            refreshLocalRecordings()
            onvifStatus = if (saved != null) {
                "Đã lưu: ${saved.name} (${formatSizeMb(saved.length())})"
            } else {
                "Chưa ghi được keyframe nào"
            }
        } else {
            if (streamState != StreamState.LIVE) {
                onvifStatus = "Chờ luồng LIVE rồi mới ghi"
                return
            }
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(recordingsDir, "cam${currentCam}_$ts.mp4")
            if (rtspPlayer.startRecording(outFile)) {
                isRecording = true
                recordStartedAtMs = System.currentTimeMillis()
                onvifStatus = "Đang ghi sự kiện: ${outFile.name}"
            } else {
                onvifStatus = "Không khởi tạo được bộ ghi MP4"
            }
        }
    }

    private fun stopAllRecording() {
        if (isRecording || rtspPlayer.isRecording()) {
            rtspPlayer.stopRecording()
            isRecording = false
            refreshLocalRecordings()
        }
    }

    private fun refreshLocalRecordings() {
        val files = recordingsDir
            .listFiles { f -> f.isFile && f.extension.equals("mp4", ignoreCase = true) && f.length() > 0L }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        localRecordings = files
    }

    private fun playLocalClip(file: File) {
        if (!file.exists()) {
            refreshLocalRecordings()
            return
        }
        stopAllRecording()
        playbackRemoteRecording = null
        playbackClip = file
        isPlaybackPaused = false
        isPlaybackBuffering = false
        playbackPositionMs = 0
        playbackDurationMs = 0
        activePanel = ActivePanel.NONE
        showControls = true

        val surface = activeSurface
        if (surface != null && surface.isValid) {
            rtspPlayer.stopAndWait(1500L)
            startMediaPlayerOnSurface(file.absolutePath, isRemote = false, surface = surface)
        }
    }

    private fun playRemoteRecording(rec: NvrRecording) {
        if (rec.streamUrl.isBlank()) {
            nvrMessage = "Bản ghi #${rec.id} không có stream URL"
            return
        }
        stopAllRecording()
        playbackClip = null
        playbackRemoteRecording = rec
        isPlaybackPaused = false
        isPlaybackBuffering = true
        playbackPositionMs = 0
        playbackDurationMs = (rec.durationSec * 1000).toInt().coerceAtLeast(0)
        activePanel = ActivePanel.NONE
        showControls = true

        val surface = activeSurface
        if (surface != null && surface.isValid) {
            rtspPlayer.stopAndWait(1500L)
            startMediaPlayerOnSurface(rec.streamUrl, isRemote = true, surface = surface)
        }
    }

    private fun startMediaPlayerOnSurface(source: String, isRemote: Boolean, surface: Surface) {
        releaseMediaPlayer()
        isPlaybackBuffering = isRemote
        try {
            val mp = MediaPlayer().apply {
                if (isRemote) {
                    setDataSource(this@MainActivity, Uri.parse(source))
                } else {
                    setDataSource(source)
                }
                setSurface(surface)
                setOnVideoSizeChangedListener { _, w, h ->
                    if (w > 0 && h > 0) {
                        this@MainActivity.videoWidth = w
                        this@MainActivity.videoHeight = h
                    }
                }
                setOnPreparedListener { player ->
                    isPlaybackBuffering = false
                    playbackDurationMs = player.duration.coerceAtLeast(0)
                    player.start()
                    isPlaybackPaused = false
                    updateKeepScreenOn(true)
                }
                setOnInfoListener { _, what, _ ->
                    when (what) {
                        MediaPlayer.MEDIA_INFO_BUFFERING_START -> isPlaybackBuffering = true
                        MediaPlayer.MEDIA_INFO_BUFFERING_END,
                        MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> isPlaybackBuffering = false
                    }
                    false
                }
                setOnCompletionListener {
                    isPlaybackBuffering = false
                    isPlaybackPaused = true
                    playbackPositionMs = playbackDurationMs
                }
                setOnErrorListener { _, what, extra ->
                    isPlaybackBuffering = false
                    val msg = "Lỗi phát clip ($what/$extra)"
                    onvifStatus = msg
                    if (isRemote) nvrMessage = msg
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (e: Exception) {
            isPlaybackBuffering = false
            val msg = "Không mở được clip: ${e.message}"
            onvifStatus = msg
            if (isRemote) nvrMessage = msg
        }
    }

    private fun togglePlaybackPause() {
        val mp = mediaPlayer ?: return
        try {
            if (mp.isPlaying) {
                mp.pause()
                isPlaybackPaused = true
            } else {
                mp.start()
                isPlaybackPaused = false
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseMediaPlayer() {
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            try {
                mp.stop()
            } catch (_: Exception) {
            }
            try {
                mp.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun deleteLocalClip(file: File) {
        if (playbackClip?.absolutePath == file.absolutePath) {
            returnToLive(forceStart = true)
        }
        if (file.exists()) file.delete()
        refreshLocalRecordings()
    }

    private fun loadNvrRecordings(refreshDates: Boolean) {
        val client = NvrClient(nvrBase)
        if (client.baseUrl.isEmpty()) {
            nvrMessage = "Chưa cấu hình URL VPS NVR (vào nút URL để nhập)."
            return
        }
        isLoadingNvr = true
        nvrMessage = "Đang tải clip từ VPS..."
        lifecycleScope.launch {
            var targetDate = nvrSelectedDate
            if (refreshDates || targetDate == null) {
                when (val datesRes = client.fetchDates()) {
                    is NvrResult.Ok -> {
                        nvrDates = datesRes.data
                        if (datesRes.data.isEmpty()) {
                            nvrSelectedDate = null
                            nvrRecordings = emptyList()
                            nvrTotal = 0
                            nvrMessage = "Chưa có bản ghi nào trên VPS."
                            isLoadingNvr = false
                            return@launch
                        }
                        if (targetDate == null || datesRes.data.none { it.date == targetDate }) {
                            targetDate = datesRes.data.first().date
                            nvrSelectedDate = targetDate
                        }
                    }
                    is NvrResult.Error -> {
                        nvrMessage = datesRes.reason
                        isLoadingNvr = false
                        return@launch
                    }
                }
            }

            when (
                val recRes = client.fetchRecordings(
                    date = targetDate,
                    eventsOnly = nvrEventsOnly,
                    limit = 100,
                    offset = 0
                )
            ) {
                is NvrResult.Ok -> {
                    nvrRecordings = recRes.data.items
                    nvrTotal = recRes.data.total
                    nvrMessage = when {
                        recRes.data.items.isNotEmpty() -> null
                        nvrEventsOnly -> "Không có sự kiện trong ngày ${targetDate.orEmpty()}."
                        else -> "Không có clip nào trong ngày ${targetDate.orEmpty()}."
                    }
                }
                is NvrResult.Error -> {
                    nvrMessage = recRes.reason
                }
            }
            isLoadingNvr = false
        }
    }

    private fun connectOnvif() {
        val cfg = OnvifConfig.fromRtspUrl(currentRtspUrl(), onvifPort)
        if (cfg == null) {
            onvifClient = null
            onvifDeviceInfo = null
            onvifProfiles = emptyList()
            onvifStatus = null
            return
        }
        val client = OnvifClient(cfg)
        onvifClient = client
        onvifStatus = "Đang kết nối ONVIF :$onvifPort..."

        lifecycleScope.launch {
            when (val info = client.getDeviceInfo()) {
                is OnvifResult.Ok -> {
                    onvifDeviceInfo = info.data
                    onvifStatus = "ONVIF OK: ${info.data.manufacturer} ${info.data.model} (${info.data.firmwareVersion})"
                }
                is OnvifResult.Unsupported -> onvifStatus = "ONVIF: ${info.reason}"
                is OnvifResult.Error -> onvifStatus = "ONVIF lỗi: ${info.reason}"
            }
            client.getCapabilities()
            when (val profs = client.getProfiles()) {
                is OnvifResult.Ok -> {
                    onvifProfiles = profs.data
                    val ptzProfile = profs.data.firstOrNull { it.hasPtz } ?: profs.data.firstOrNull()
                    if (ptzProfile != null) {
                        onvifProfileToken = ptzProfile.token
                    }
                }
                else -> Unit
            }
        }
    }

    private fun movePtz(pan: Float, tilt: Float, zoom: Float) {
        val client = onvifClient ?: run {
            onvifStatus = "ONVIF chưa sẵn sàng"
            return
        }
        val gen = ptzGeneration.incrementAndGet()
        ptzStopJob?.cancel()
        ptzStopJob = null
        ptzMoveJob?.cancel()
        ptzMoveJob = lifecycleScope.launch {
            val vx = pan * ptzSpeed
            val vy = tilt * ptzSpeed
            val vz = zoom * ptzSpeed
            val targetIntervalMs = 200L
            while (isActive && ptzGeneration.get() == gen) {
                val startedAt = System.currentTimeMillis()
                val res = client.continuousMove(onvifProfileToken, vx, vy, vz, timeout = "PT5S")
                if (ptzGeneration.get() != gen) break
                onvifStatus = when (res) {
                    is OnvifResult.Ok -> "PTZ move (${String.format(Locale.US, "%.1f", vx)}, ${String.format(Locale.US, "%.1f", vy)}, z=${String.format(Locale.US, "%.1f", vz)})"
                    is OnvifResult.Unsupported -> return@launch
                    is OnvifResult.Error -> "PTZ lỗi: ${res.reason}"
                }
                val elapsed = System.currentTimeMillis() - startedAt
                val waitMs = (targetIntervalMs - elapsed).coerceAtLeast(0L)
                if (waitMs > 0L) delay(waitMs)
            }
        }
    }

    private fun stopPtz() {
        val gen = ptzGeneration.incrementAndGet()
        ptzMoveJob?.cancel()
        ptzMoveJob = null
        ptzStopJob?.cancel()
        val client = onvifClient ?: return
        ptzStopJob = lifecycleScope.launch {
            val res = client.stopPtz(onvifProfileToken)
            if (ptzGeneration.get() == gen) {
                onvifStatus = when (res) {
                    is OnvifResult.Ok -> "PTZ stopped"
                    is OnvifResult.Unsupported -> res.reason
                    is OnvifResult.Error -> "PTZ stop lỗi: ${res.reason}"
                }
            }
        }
    }

    private fun gotoHomePtz() {
        val client = onvifClient ?: return
        lifecycleScope.launch {
            onvifStatus = when (val res = client.gotoHome(onvifProfileToken)) {
                is OnvifResult.Ok -> "PTZ -> Home"
                is OnvifResult.Unsupported -> res.reason
                is OnvifResult.Error -> "Home lỗi: ${res.reason}"
            }
        }
    }

    private fun loadPresets() {
        val client = onvifClient ?: return
        lifecycleScope.launch {
            when (val res = client.getPresets(onvifProfileToken)) {
                is OnvifResult.Ok -> {
                    onvifPresets = res.data
                    onvifStatus = if (res.data.isEmpty()) "Không có preset nào" else "Đã tải ${res.data.size} preset"
                }
                is OnvifResult.Unsupported -> onvifStatus = res.reason
                is OnvifResult.Error -> onvifStatus = "Presets lỗi: ${res.reason}"
            }
        }
    }

    private fun savePreset() {
        val client = onvifClient ?: return
        val name = "P${onvifPresets.size + 1}"
        lifecycleScope.launch {
            when (val res = client.setPreset(onvifProfileToken, name)) {
                is OnvifResult.Ok -> {
                    onvifStatus = "Đã lưu preset $name (${res.data})"
                    loadPresets()
                }
                is OnvifResult.Unsupported -> onvifStatus = res.reason
                is OnvifResult.Error -> onvifStatus = "Save preset lỗi: ${res.reason}"
            }
        }
    }

    private fun gotoPreset(token: String) {
        val client = onvifClient ?: return
        lifecycleScope.launch {
            onvifStatus = when (val res = client.gotoPreset(onvifProfileToken, token)) {
                is OnvifResult.Ok -> "Đã chuyển tới preset $token"
                is OnvifResult.Unsupported -> res.reason
                is OnvifResult.Error -> "GotoPreset lỗi: ${res.reason}"
            }
        }
    }

    private fun rebootCamera() {
        val client = onvifClient ?: return
        lifecycleScope.launch {
            onvifStatus = when (val res = client.reboot()) {
                is OnvifResult.Ok -> res.data
                is OnvifResult.Unsupported -> res.reason
                is OnvifResult.Error -> "Reboot lỗi: ${res.reason}"
            }
        }
    }

    private fun updateKeepScreenOn(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun applySystemBars(fullscreen: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
private fun HomeCamScreen(
    streamState: StreamState,
    statusDetail: String?,
    videoWidth: Int,
    videoHeight: Int,
    fps: Int,
    rtspBase: String,
    nvrBase: String,
    webrtcBase: String,
    webrtcStream: String,
    liveTransport: LiveTransport,
    onvifPort: Int,
    currentCam: Int,
    isPlaying: Boolean,
    audioEnabled: Boolean,
    hasAudioTrack: Boolean,
    audioCodecLabel: String?,
    isRecording: Boolean,
    recordStartedAtMs: Long,
    isFullscreen: Boolean,
    showControls: Boolean,
    activePanel: ActivePanel,
    playbackClip: File?,
    playbackRemoteRecording: NvrRecording?,
    isPlaybackPaused: Boolean,
    isPlaybackBuffering: Boolean,
    playbackPositionMs: Int,
    playbackDurationMs: Int,
    localRecordings: List<File>,
    nvrDates: List<NvrDateSummary>,
    nvrSelectedDate: String?,
    nvrEventsOnly: Boolean,
    nvrRecordings: List<NvrRecording>,
    nvrTotal: Int,
    nvrMessage: String?,
    isLoadingNvr: Boolean,
    onvifDeviceInfo: OnvifDeviceInfo?,
    onvifProfileToken: String,
    onvifStatus: String?,
    onvifPresets: List<OnvifPreset>,
    ptzSpeed: Float,
    onToggleControls: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onTogglePanel: (ActivePanel) -> Unit,
    onCamSelected: (Int) -> Unit,
    onTogglePlay: () -> Unit,
    onToggleRecord: () -> Unit,
    onToggleAudio: () -> Unit,
    onSaveSettings: (String, String, String, String, LiveTransport, Int) -> Unit,
    onWebRtcStateChanged: (StreamState, String?) -> Unit,
    onWebRtcVideoSizeChanged: (Int, Int) -> Unit,
    onPtzMove: (Float, Float, Float) -> Unit,
    onPtzStop: () -> Unit,
    onPtzHome: () -> Unit,
    onPtzSpeedChange: (Float) -> Unit,
    onLoadPresets: () -> Unit,
    onSavePreset: () -> Unit,
    onGotoPreset: (String) -> Unit,
    onRequestReboot: () -> Unit,
    onPlayLocalClip: (File) -> Unit,
    onDeleteLocalClip: (File) -> Unit,
    onSeekPlayback: (Int) -> Unit,
    onReturnToLive: () -> Unit,
    onRefreshNvr: () -> Unit,
    onSelectNvrDate: (String) -> Unit,
    onToggleNvrEventsOnly: () -> Unit,
    onPlayNvrRecording: (NvrRecording) -> Unit,
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit
) {
    var draftUrl by remember(rtspBase) { mutableStateOf(rtspBase) }
    var draftNvrUrl by remember(nvrBase) { mutableStateOf(nvrBase) }
    var draftWebRtcUrl by remember(webrtcBase) { mutableStateOf(webrtcBase) }
    var draftWebRtcStream by remember(webrtcStream) { mutableStateOf(webrtcStream) }
    var draftTransport by remember(liveTransport) { mutableStateOf(liveTransport) }
    var draftPort by remember(onvifPort) { mutableStateOf(onvifPort.toString()) }
    var playbackTab by remember { mutableStateOf(PlaybackTab.VPS) }
    var recElapsedSec by remember { mutableIntStateOf(0) }

    LaunchedEffect(isRecording, recordStartedAtMs) {
        while (isRecording) {
            recElapsedSec = ((System.currentTimeMillis() - recordStartedAtMs) / 1000L).toInt().coerceAtLeast(0)
            delay(500L)
        }
        recElapsedSec = 0
    }

    val isPlaybackMode = playbackClip != null || playbackRemoteRecording != null

    DisposableEffect(Unit) {
        onDispose {}
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onToggleControls
            )
    ) {
        // Full dual-lens video surface (always aspect-fitted, no crop)
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            val safeW = videoWidth.coerceAtLeast(1).toFloat()
            val safeH = videoHeight.coerceAtLeast(1).toFloat()
            val targetAspect = safeW / safeH
            val containerW = maxWidth
            val containerH = maxHeight
            val containerAspect = if (containerH.value > 0f) containerW.value / containerH.value else 1f
            val fittedModifier = if (containerAspect > targetAspect) {
                Modifier.height(containerH).width(containerH * targetAspect)
            } else {
                Modifier.width(containerW).height(containerW / targetAspect)
            }

            val useWebRtc = !isPlaybackMode && liveTransport == LiveTransport.WEBRTC
            val activeWebRtcStream = remember(webrtcStream, currentCam) {
                when {
                    currentCam == 2 && webrtcStream == "cam1" -> "cam2"
                    currentCam == 1 && webrtcStream == "cam2" -> "cam1"
                    else -> webrtcStream
                }
            }
            if (useWebRtc) {
                WebRtcPlayerView(
                    baseUrl = webrtcBase,
                    streamName = activeWebRtcStream,
                    isPlaying = isPlaying,
                    audioEnabled = audioEnabled,
                    modifier = fittedModifier,
                    onStateChanged = onWebRtcStateChanged,
                    onVideoSizeChanged = onWebRtcVideoSizeChanged,
                    onTap = onToggleControls
                )
            } else {
                AndroidView(
                    modifier = fittedModifier,
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            isOpaque = true
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                    onSurfaceReady(Surface(st))
                                }
                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    onSurfaceDestroyed()
                                    return true
                                }
                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                            }
                        }
                    }
                )
            }
        }

        // Loading / buffering / reconnecting overlay
        if ((!isPlaybackMode && (streamState == StreamState.CONNECTING || streamState == StreamState.RECONNECTING)) ||
            (isPlaybackMode && isPlaybackBuffering)
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xAA0D1117))
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(
                    color = if (!isPlaybackMode && streamState == StreamState.RECONNECTING) Color(0xFFFFB74D) else Color(0xFF4F8EF7),
                    strokeWidth = 2.5.dp,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = when {
                        isPlaybackMode -> "Đang tải clip từ VPS..."
                        streamState == StreamState.RECONNECTING -> "Reconnecting..."
                        else -> "Connecting..."
                    },
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                if (!isPlaybackMode && !statusDetail.isNullOrBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = statusDetail,
                        color = Color(0xFFB8C0CC),
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Top HUD bar
        AnimatedVisibility(
            visible = showControls || activePanel != ActivePanel.NONE,
            enter = fadeIn() + slideInVertically { -it / 2 },
            exit = fadeOut() + slideOutVertically { -it / 2 },
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(colors = listOf(Color(0xCC0A0D12), Color.Transparent)))
                    .then(if (isFullscreen) Modifier.padding(top = 12.dp) else Modifier.safeDrawingPadding())
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = when {
                                    playbackClip != null -> playbackClip.name
                                    playbackRemoteRecording != null -> playbackRemoteRecording.displayShortTitle()
                                    else -> "Home Cam $currentCam"
                                },
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Spacer(Modifier.width(6.dp))
                            StatusPill(
                                streamState = streamState,
                                isRecording = isRecording,
                                isPlayback = isPlaybackMode,
                                recElapsedSec = recElapsedSec
                            )
                        }
                        if (!isPlaybackMode && streamState == StreamState.LIVE) {
                            val audioSuffix = when {
                                !hasAudioTrack -> "No audio"
                                !audioEnabled -> "Muted"
                                !audioCodecLabel.isNullOrBlank() -> audioCodecLabel
                                else -> "Audio"
                            }
                            Text(
                                text = "${videoWidth}×${videoHeight} • ${fps} fps • $audioSuffix",
                                color = Color(0xFFB8C0CC),
                                fontSize = 11.sp
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        HudChipButton("PTZ", activePanel == ActivePanel.PTZ) { onTogglePanel(ActivePanel.PTZ) }
                        HudChipButton("Phát lại", activePanel == ActivePanel.PLAYBACK) { onTogglePanel(ActivePanel.PLAYBACK) }
                        HudChipButton("URL", activePanel == ActivePanel.SETTINGS) { onTogglePanel(ActivePanel.SETTINGS) }
                    }
                }
            }
        }

        // Bottom HUD controls + floating panels
        AnimatedVisibility(
            visible = showControls || activePanel != ActivePanel.NONE,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color(0xDD0A0D12), Color(0xF50A0D12))
                        )
                    )
                    .then(if (isFullscreen) Modifier.padding(bottom = 12.dp) else Modifier.safeDrawingPadding())
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!isPlaybackMode && streamState == StreamState.ERROR && !statusDetail.isNullOrBlank()) {
                    ComposeSurface(
                        color = Color(0xFF3E1919),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = statusDetail,
                            color = Color(0xFFFFB4AB),
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }

                // Active Panel: PTZ
                AnimatedVisibility(visible = activePanel == ActivePanel.PTZ) {
                    PtzPanel(
                        speed = ptzSpeed,
                        presets = onvifPresets,
                        status = onvifStatus,
                        onSpeedChange = onPtzSpeedChange,
                        onMove = onPtzMove,
                        onStop = onPtzStop,
                        onHome = onPtzHome,
                        onLoadPresets = onLoadPresets,
                        onSavePreset = onSavePreset,
                        onGotoPreset = onGotoPreset
                    )
                }

                // Active Panel: Playback (VPS + Local)
                AnimatedVisibility(visible = activePanel == ActivePanel.PLAYBACK) {
                    PlaybackPanel(
                        tab = playbackTab,
                        onTabChange = { playbackTab = it },
                        nvrDates = nvrDates,
                        nvrSelectedDate = nvrSelectedDate,
                        nvrEventsOnly = nvrEventsOnly,
                        nvrRecordings = nvrRecordings,
                        nvrTotal = nvrTotal,
                        nvrMessage = nvrMessage,
                        isLoadingNvr = isLoadingNvr,
                        playingRemoteId = playbackRemoteRecording?.id,
                        localRecordings = localRecordings,
                        onRefreshNvr = onRefreshNvr,
                        onSelectDate = onSelectNvrDate,
                        onToggleEventsOnly = onToggleNvrEventsOnly,
                        onPlayRemote = onPlayNvrRecording,
                        onPlayLocal = onPlayLocalClip,
                        onDeleteLocal = onDeleteLocalClip
                    )
                }

                // Active Panel: URL / VPS / ONVIF Settings
                AnimatedVisibility(visible = activePanel == ActivePanel.SETTINGS) {
                    ComposeSurface(
                        color = Color(0xFF151A22),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, Color(0xFF283140), RoundedCornerShape(14.dp))
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                HudChipButton(
                                    label = "RTSP (LAN/IPv6)",
                                    active = draftTransport == LiveTransport.RTSP
                                ) { draftTransport = LiveTransport.RTSP }
                                HudChipButton(
                                    label = "WebRTC P2P",
                                    active = draftTransport == LiveTransport.WEBRTC
                                ) { draftTransport = LiveTransport.WEBRTC }
                            }
                            if (draftTransport == LiveTransport.WEBRTC) {
                                Text(
                                    text = "go2rtc Funnel URL (signaling HTTPS, video P2P)",
                                    color = Color(0xFFB8C0CC),
                                    fontSize = 12.sp
                                )
                                OutlinedTextField(
                                    value = draftWebRtcUrl,
                                    onValueChange = { draftWebRtcUrl = it },
                                    singleLine = true,
                                    placeholder = { Text("https://laptop.tailxxxx.ts.net") },
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = Color(0xFF4F8EF7),
                                        unfocusedBorderColor = Color(0xFF384355),
                                        focusedTextColor = Color.White,
                                        unfocusedTextColor = Color.White
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text(
                                    text = "Stream name (trong go2rtc.yaml)",
                                    color = Color(0xFFB8C0CC),
                                    fontSize = 12.sp
                                )
                                OutlinedTextField(
                                    value = draftWebRtcStream,
                                    onValueChange = { draftWebRtcStream = it },
                                    singleLine = true,
                                    placeholder = { Text("cam1") },
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = Color(0xFF4F8EF7),
                                        unfocusedBorderColor = Color(0xFF384355),
                                        focusedTextColor = Color.White,
                                        unfocusedTextColor = Color.White
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                Text(
                                    text = "RTSP Base URL (encode @ as %40)",
                                    color = Color(0xFFB8C0CC),
                                    fontSize = 12.sp
                                )
                                OutlinedTextField(
                                    value = draftUrl,
                                    onValueChange = { draftUrl = it },
                                    singleLine = true,
                                    placeholder = { Text("rtsp://admin:pass%40@192.168.1.168:554") },
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = Color(0xFF4F8EF7),
                                        unfocusedBorderColor = Color(0xFF384355),
                                        focusedTextColor = Color.White,
                                        unfocusedTextColor = Color.White
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            Text(
                                text = "VPS NVR URL (phát lại qua Tailscale)",
                                color = Color(0xFFB8C0CC),
                                fontSize = 12.sp
                            )
                            OutlinedTextField(
                                value = draftNvrUrl,
                                onValueChange = { draftNvrUrl = it },
                                singleLine = true,
                                placeholder = { Text("http://100.122.199.127:8080") },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(
                                    onDone = {
                                        onSaveSettings(
                                            draftUrl,
                                            draftNvrUrl,
                                            draftWebRtcUrl,
                                            draftWebRtcStream,
                                            draftTransport,
                                            draftPort.toIntOrNull() ?: 5000
                                        )
                                    }
                                ),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = Color(0xFF4F8EF7),
                                    unfocusedBorderColor = Color(0xFF384355),
                                    focusedTextColor = Color.White,
                                    unfocusedTextColor = Color.White
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = draftPort,
                                    onValueChange = { draftPort = it.filter { ch -> ch.isDigit() } },
                                    singleLine = true,
                                    label = { Text("ONVIF Port") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = Color(0xFF4F8EF7),
                                        unfocusedBorderColor = Color(0xFF384355),
                                        focusedTextColor = Color.White,
                                        unfocusedTextColor = Color.White
                                    ),
                                    modifier = Modifier.width(120.dp)
                                )
                                Spacer(Modifier.weight(1f))
                                Button(
                                    onClick = onRequestReboot,
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF5A2A2A))
                                ) {
                                    Text("Reboot", fontSize = 12.sp)
                                }
                                Button(
                                    onClick = {
                                        onSaveSettings(
                                            draftUrl,
                                            draftNvrUrl,
                                            draftWebRtcUrl,
                                            draftWebRtcStream,
                                            draftTransport,
                                            draftPort.toIntOrNull() ?: 5000
                                        )
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4F8EF7))
                                ) {
                                    Text("Save", fontSize = 12.sp)
                                }
                            }
                            if (!onvifStatus.isNullOrBlank()) {
                                Text(text = onvifStatus, color = Color(0xFFB8C0CC), fontSize = 11.sp)
                            }
                        }
                    }
                }

                // Bottom Action Bar: Playback mode OR Live mode
                if (isPlaybackMode) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (playbackDurationMs > 0) {
                            Slider(
                                value = playbackPositionMs.toFloat().coerceIn(0f, playbackDurationMs.toFloat()),
                                onValueChange = { onSeekPlayback(it.toInt()) },
                                valueRange = 0f..playbackDurationMs.toFloat(),
                                colors = SliderDefaults.colors(
                                    thumbColor = Color(0xFF4F8EF7),
                                    activeTrackColor = Color(0xFF4F8EF7)
                                ),
                                modifier = Modifier.fillMaxWidth().height(24.dp)
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ActionBoxButton(
                                label = if (isPlaybackPaused) "Play" else "Pause",
                                color = Color(0xFF4F8EF7),
                                onClick = onTogglePlay
                            )
                            Text(
                                text = "${formatDuration(playbackPositionMs)} / ${formatDuration(playbackDurationMs)}",
                                color = Color(0xFFC2CAD6),
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f)
                            )
                            HudChipButton("Danh sách", false) { onTogglePanel(ActivePanel.PLAYBACK) }
                            ActionBoxButton(
                                label = "Live",
                                color = Color(0xFF2E9E5B),
                                onClick = onReturnToLive
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CamButton("Cam 1", currentCam == 1, { onCamSelected(1) }, Modifier.weight(1f))
                        CamButton("Cam 2", currentCam == 2, { onCamSelected(2) }, Modifier.weight(1f))
                        ActionBoxButton(
                            label = if (audioEnabled) "Mute" else "Sound",
                            color = when {
                                !hasAudioTrack && streamState == StreamState.LIVE -> Color(0xFF2B323D)
                                audioEnabled -> Color(0xFF26A69A)
                                else -> Color(0xFF2B323D)
                            },
                            onClick = onToggleAudio
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PtzPanel(
    speed: Float,
    presets: List<OnvifPreset>,
    status: String?,
    onSpeedChange: (Float) -> Unit,
    onMove: (Float, Float, Float) -> Unit,
    onStop: () -> Unit,
    onHome: () -> Unit,
    onLoadPresets: () -> Unit,
    onSavePreset: () -> Unit,
    onGotoPreset: (String) -> Unit
) {
    ComposeSurface(
        color = Color(0xE6151A22),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Color(0xFF283140), RoundedCornerShape(14.dp))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // D-Pad (hold to move, release to stop)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    HoldPtzButton("▲", onPress = { onMove(0f, 1f, 0f) }, onRelease = onStop)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        HoldPtzButton("◀", onPress = { onMove(-1f, 0f, 0f) }, onRelease = onStop)
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF3A2424))
                                .clickable(onClick = onStop),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("■", color = Color(0xFFFF8A80), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                        HoldPtzButton("▶", onPress = { onMove(1f, 0f, 0f) }, onRelease = onStop)
                    }
                    HoldPtzButton("▼", onPress = { onMove(0f, -1f, 0f) }, onRelease = onStop)
                }

                // Zoom, Home, Speed
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    horizontalAlignment = Alignment.End
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        HoldPtzButton("Z−", widthDp = 52, onPress = { onMove(0f, 0f, -1f) }, onRelease = onStop)
                        HoldPtzButton("Z+", widthDp = 52, onPress = { onMove(0f, 0f, 1f) }, onRelease = onStop)
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Speed:", color = Color(0xFFB8C0CC), fontSize = 11.sp)
                        listOf(0.4f, 0.8f, 1.0f).forEach { s ->
                            val selected = kotlin.math.abs(speed - s) < 0.05f
                            HudChipButton(
                                label = s.toString(),
                                active = selected,
                                onClick = { onSpeedChange(s) }
                            )
                        }
                    }
                }
            }

            // Presets row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HudChipButton("Load Presets", false, onLoadPresets)
                HudChipButton("Save Preset", false, onSavePreset)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(presets) { preset ->
                        HudChipButton(preset.name, false) { onGotoPreset(preset.token) }
                    }
                }
            }

            if (!status.isNullOrBlank()) {
                Text(
                    text = status,
                    color = Color(0xFFB8C0CC),
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun HoldPtzButton(
    label: String,
    widthDp: Int = 44,
    onPress: () -> Unit,
    onRelease: () -> Unit
) {
    var pressed by remember { mutableStateOf(false) }
    val currentOnPress by rememberUpdatedState(onPress)
    val currentOnRelease by rememberUpdatedState(onRelease)
    Box(
        modifier = Modifier
            .width(widthDp.dp)
            .height(44.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) Color(0xFF4F8EF7) else Color(0xFF232C3B))
            .border(1.dp, if (pressed) Color(0xFF82B1FF) else Color(0xFF39465C), RoundedCornerShape(10.dp))
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    currentOnPress()
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        pressed = false
                        currentOnRelease()
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun PlaybackPanel(
    tab: PlaybackTab,
    onTabChange: (PlaybackTab) -> Unit,
    nvrDates: List<NvrDateSummary>,
    nvrSelectedDate: String?,
    nvrEventsOnly: Boolean,
    nvrRecordings: List<NvrRecording>,
    nvrTotal: Int,
    nvrMessage: String?,
    isLoadingNvr: Boolean,
    playingRemoteId: Int?,
    localRecordings: List<File>,
    onRefreshNvr: () -> Unit,
    onSelectDate: (String) -> Unit,
    onToggleEventsOnly: () -> Unit,
    onPlayRemote: (NvrRecording) -> Unit,
    onPlayLocal: (File) -> Unit,
    onDeleteLocal: (File) -> Unit
) {
    ComposeSurface(
        color = Color(0xE6151A22),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 380.dp)
            .border(1.dp, Color(0xFF283140), RoundedCornerShape(14.dp))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0E1319))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val vpsLabel = if (nvrTotal > 0) "VPS ($nvrTotal)" else "VPS"
                PlaybackTabChip(vpsLabel, tab == PlaybackTab.VPS, Modifier.weight(1f)) {
                    onTabChange(PlaybackTab.VPS)
                }
                PlaybackTabChip("Trên máy (${localRecordings.size})", tab == PlaybackTab.LOCAL, Modifier.weight(1f)) {
                    onTabChange(PlaybackTab.LOCAL)
                }
            }

            if (tab == PlaybackTab.VPS) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LazyRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(nvrDates, key = { it.date }) { d ->
                            HudChipButton(
                                label = "${d.date.takeLast(5)} (${d.count})",
                                active = d.date == nvrSelectedDate
                            ) {
                                onSelectDate(d.date)
                            }
                        }
                    }
                    HudChipButton("Sự kiện", nvrEventsOnly) { onToggleEventsOnly() }
                    HudChipButton(if (isLoadingNvr) "..." else "Tải lại", false) {
                        if (!isLoadingNvr) onRefreshNvr()
                    }
                }

                if (isLoadingNvr && nvrRecordings.isEmpty()) {
                    Row(
                        modifier = Modifier.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(
                            color = Color(0xFF4F8EF7),
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                        Text("Đang tải danh sách clip từ VPS...", color = Color(0xFFB8C0CC), fontSize = 12.sp)
                    }
                } else if (!nvrMessage.isNullOrBlank()) {
                    Text(nvrMessage, color = Color(0xFFFFCC80), fontSize = 11.sp)
                }

                if (nvrRecordings.isNotEmpty()) {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.heightIn(max = 260.dp)
                    ) {
                        items(nvrRecordings, key = { it.id }) { rec ->
                            val isPlayingThis = playingRemoteId == rec.id
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isPlayingThis) Color(0xFF233A59) else Color(0xFF1E2633))
                                    .border(
                                        width = 1.dp,
                                        color = if (isPlayingThis) Color(0xFF4F8EF7) else Color.Transparent,
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .clickable { onPlayRemote(rec) }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                NvrThumbnail(
                                    url = rec.thumbUrl,
                                    modifier = Modifier
                                        .width(72.dp)
                                        .height(54.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0xFF0E1319))
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = rec.displayTimeRange(),
                                            color = Color.White,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                        if (rec.isEvent) {
                                            Text(
                                                text = if (rec.personCount > 0) "Người (${rec.personCount})" else rec.eventType,
                                                color = Color(0xFFFFB74D),
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                        if (rec.pinned) {
                                            Text(
                                                text = "Ghim",
                                                color = Color(0xFF81C784),
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                    Text(
                                        text = "${rec.camera} • ${formatDuration((rec.durationSec * 1000).toInt())} • ${formatSizeMb(rec.sizeBytes)}",
                                        color = Color(0xFFB8C0CC),
                                        fontSize = 11.sp
                                    )
                                }
                                Text(
                                    text = if (isPlayingThis) "Đang phát" else "Phát",
                                    color = if (isPlayingThis) Color(0xFF64B5F6) else Color(0xFF81C784),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            } else {
                if (localRecordings.isEmpty()) {
                    Text(
                        text = "Chưa có clip nào đã lưu trên máy.",
                        color = Color(0xFFB8C0CC),
                        fontSize = 12.sp
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.heightIn(max = 200.dp)
                    ) {
                        items(localRecordings, key = { it.absolutePath }) { file ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF1E2633))
                                    .clickable { onPlayLocal(file) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(file.name, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    Text(
                                        text = "${formatSizeMb(file.length())} • ${SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault()).format(Date(file.lastModified()))}",
                                        color = Color(0xFFB8C0CC),
                                        fontSize = 11.sp
                                    )
                                }
                                HudChipButton("Xoá", false) { onDeleteLocal(file) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaybackTabChip(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) Color(0xFF4F8EF7) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (active) Color.White else Color(0xFFB8C0CC),
            fontSize = 12.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@Composable
private fun StatusPill(
    streamState: StreamState,
    isRecording: Boolean,
    isPlayback: Boolean,
    recElapsedSec: Int
) {
    val (dotColor, text, bgColor) = when {
        isRecording -> Triple(Color(0xFFFF5252), "REC ${formatDuration(recElapsedSec * 1000)}", Color(0x44FF5252))
        isPlayback -> Triple(Color(0xFF64B5F6), "PLAYBACK", Color(0x3364B5F6))
        streamState == StreamState.LIVE -> Triple(Color(0xFF4CAF50), "LIVE", Color(0x334CAF50))
        streamState == StreamState.CONNECTING -> Triple(Color(0xFFFFB74D), "CONNECT", Color(0x33FFB74D))
        streamState == StreamState.RECONNECTING -> Triple(Color(0xFFFFB74D), "RETRY", Color(0x33FFB74D))
        streamState == StreamState.ERROR -> Triple(Color(0xFFEF5350), "ERROR", Color(0x33EF5350))
        else -> Triple(Color(0xFF9EA7B3), "IDLE", Color(0x339EA7B3))
    }

    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(bgColor)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(dotColor))
        Text(text = text, color = dotColor, fontSize = 10.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun HudChipButton(label: String, active: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) Color(0xFF4F8EF7) else Color(0xAA1E2530))
            .border(1.dp, if (active) Color(0xFF6CA2FA) else Color(0xFF394456), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text = label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ActionBoxButton(label: String, color: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(color)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text = label, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun CamButton(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) Color(0xFF283C5E) else Color(0xBB181E27))
            .border(
                width = 1.dp,
                color = if (active) Color(0xFF4F8EF7) else Color(0xFF2E3847),
                shape = RoundedCornerShape(10.dp)
            )
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (active) Color.White else Color(0xFFB5BFCD),
            fontSize = 12.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private val nvrThumbCache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
}

@Composable
private fun NvrThumbnail(url: String, modifier: Modifier = Modifier) {
    var bitmap by remember(url) { mutableStateOf(nvrThumbCache.get(url)) }

    LaunchedEffect(url) {
        if (bitmap != null || url.isBlank()) return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 8000
                    requestMethod = "GET"
                }
                if (conn.responseCode in 200..299) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (bounds.outWidth / sample > 360 || bounds.outHeight / sample > 360) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            } finally {
                conn?.disconnect()
            }
        }
        if (loaded != null) {
            nvrThumbCache.put(url, loaded)
            bitmap = loaded
        }
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(text = "▶", color = Color(0xFF4A5568), fontSize = 14.sp)
        }
    }
}

private fun formatDuration(ms: Int): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val min = totalSec / 60
    val sec = totalSec % 60
    return String.format(Locale.US, "%02d:%02d", min, sec)
}

private fun formatSizeMb(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.2f MB", mb)
}
