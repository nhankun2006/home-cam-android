package com.homecam

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.Bundle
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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

private enum class ActivePanel { NONE, PTZ, EVENTS, SETTINGS }
private enum class EventsTab { LOCAL, ONVIF }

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

    // Playback state (local MP4 or ONVIF Replay URI)
    private var playbackClip by mutableStateOf<File?>(null)
    private var playbackReplayLabel by mutableStateOf<String?>(null)
    private var playbackReplayUri by mutableStateOf<String?>(null)
    private var isLocalPlaybackPaused by mutableStateOf(false)
    private var playbackPositionMs by mutableIntStateOf(0)
    private var playbackDurationMs by mutableIntStateOf(0)

    // ONVIF state
    private var onvifDeviceInfo by mutableStateOf<OnvifDeviceInfo?>(null)
    private var onvifProfiles by mutableStateOf<List<OnvifProfile>>(emptyList())
    private var onvifProfileToken by mutableStateOf("IPCProfilesToken0")
    private var onvifStatus by mutableStateOf<String?>(null)
    private var onvifPresets by mutableStateOf<List<OnvifPreset>>(emptyList())
    private var onvifRecordings by mutableStateOf<List<OnvifRecording>>(emptyList())
    private var onvifEvents by mutableStateOf<List<OnvifEventItem>>(emptyList())
    private var onvifEventsMessage by mutableStateOf<String?>(null)
    private var isLoadingOnvifEvents by mutableStateOf(false)
    private var ptzSpeed by mutableFloatStateOf(0.6f)
    private var showRebootDialog by mutableStateOf(false)

    private val recordingsDir: File
        get() = File(getExternalFilesDir("recordings") ?: filesDir, "").apply { mkdirs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        rtspBase = prefs.getString("rtsp_base", BuildConfig.DEFAULT_RTSP_BASE).orEmpty()
        onvifPort = prefs.getInt("onvif_port", 5000).coerceIn(1, 65535)
        currentCam = prefs.getInt("cam_index", 1).coerceIn(1, 2)
        audioEnabled = prefs.getBoolean("audio_enabled", true)
        if (rtspBase.isBlank()) {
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
                    updateKeepScreenOn(userWantsPlaying && state != StreamState.IDLE || playbackClip != null)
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
            // Update playback progress periodically while playing local MP4
            LaunchedEffect(playbackClip, isLocalPlaybackPaused) {
                while (playbackClip != null) {
                    val mp = mediaPlayer
                    if (mp != null) {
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
                    playbackReplayLabel = playbackReplayLabel,
                    isLocalPlaybackPaused = isLocalPlaybackPaused,
                    playbackPositionMs = playbackPositionMs,
                    playbackDurationMs = playbackDurationMs,
                    localRecordings = localRecordings,
                    onvifDeviceInfo = onvifDeviceInfo,
                    onvifProfileToken = onvifProfileToken,
                    onvifStatus = onvifStatus,
                    onvifPresets = onvifPresets,
                    onvifRecordings = onvifRecordings,
                    onvifEvents = onvifEvents,
                    onvifEventsMessage = onvifEventsMessage,
                    isLoadingOnvifEvents = isLoadingOnvifEvents,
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
                        if (activePanel == ActivePanel.EVENTS) refreshLocalRecordings()
                    },
                    onCamSelected = { cam ->
                        if (cam != currentCam || playbackClip != null || playbackReplayUri != null) {
                            currentCam = cam
                            savePrefs()
                            returnToLive(forceStart = true)
                        }
                    },
                    onTogglePlay = {
                        if (playbackClip != null) {
                            toggleLocalPlaybackPause()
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
                    onSaveSettings = { newBase, newPort ->
                        rtspBase = newBase.trim()
                        onvifPort = newPort.coerceIn(1, 65535)
                        savePrefs()
                        activePanel = ActivePanel.NONE
                        connectOnvif()
                        if (rtspBase.isNotBlank()) {
                            returnToLive(forceStart = true)
                        } else {
                            stopAllRecording()
                            userWantsPlaying = false
                            rtspPlayer.stop()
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
                    onSeekLocalPlayback = { ms ->
                        try {
                            mediaPlayer?.seekTo(ms)
                            playbackPositionMs = ms
                        } catch (_: Exception) {
                        }
                    },
                    onReturnToLive = { returnToLive(forceStart = true) },
                    onRefreshOnvifEvents = { loadOnvifEventsAndRecordings() },
                    onPlayOnvifRecording = { rec -> playOnvifRecording(rec) },
                    onSurfaceReady = { surface ->
                        activeSurface = surface
                        val clip = playbackClip
                        if (clip != null) {
                            startMediaPlayerOnSurface(clip, surface)
                        } else if (playbackReplayUri != null) {
                            rtspPlayer.start(playbackReplayUri!!, surface)
                        } else if (userWantsPlaying && currentRtspUrl().isNotEmpty()) {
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
            if (clip != null) {
                startMediaPlayerOnSurface(clip, surface)
            } else if (playbackReplayUri != null) {
                rtspPlayer.start(playbackReplayUri!!, surface)
                updateKeepScreenOn(true)
            } else if (userWantsPlaying && currentRtspUrl().isNotEmpty()) {
                rtspPlayer.start(currentRtspUrl(), surface)
                updateKeepScreenOn(true)
            }
        }
    }

    override fun onStop() {
        super.onStop()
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
            .putInt("onvif_port", onvifPort)
            .putInt("cam_index", currentCam)
            .putBoolean("audio_enabled", audioEnabled)
            .apply()
    }

    private fun restartStream() {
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
        playbackReplayLabel = null
        playbackReplayUri = null
        playbackPositionMs = 0
        playbackDurationMs = 0
        isLocalPlaybackPaused = false
        if (forceStart) {
            userWantsPlaying = true
            restartStream()
        }
    }

    private fun toggleRecording() {
        if (playbackClip != null || playbackReplayUri != null) {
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
        playbackReplayLabel = null
        playbackReplayUri = null
        playbackClip = file
        isLocalPlaybackPaused = false
        playbackPositionMs = 0
        playbackDurationMs = 0
        activePanel = ActivePanel.NONE
        showControls = true

        val surface = activeSurface
        if (surface != null && surface.isValid) {
            rtspPlayer.stopAndWait(1500L)
            startMediaPlayerOnSurface(file, surface)
        }
    }

    private fun startMediaPlayerOnSurface(file: File, surface: Surface) {
        releaseMediaPlayer()
        try {
            val mp = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setSurface(surface)
                setOnVideoSizeChangedListener { _, w, h ->
                    if (w > 0 && h > 0) {
                        this@MainActivity.videoWidth = w
                        this@MainActivity.videoHeight = h
                    }
                }
                setOnPreparedListener { player ->
                    playbackDurationMs = player.duration.coerceAtLeast(0)
                    player.start()
                    isLocalPlaybackPaused = false
                    updateKeepScreenOn(true)
                }
                setOnCompletionListener {
                    isLocalPlaybackPaused = true
                    playbackPositionMs = playbackDurationMs
                }
                setOnErrorListener { _, what, extra ->
                    onvifStatus = "Lỗi phát clip ($what/$extra)"
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (e: Exception) {
            onvifStatus = "Không mở được clip: ${e.message}"
        }
    }

    private fun toggleLocalPlaybackPause() {
        val mp = mediaPlayer ?: return
        try {
            if (mp.isPlaying) {
                mp.pause()
                isLocalPlaybackPaused = true
            } else {
                mp.start()
                isLocalPlaybackPaused = false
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

    private fun playOnvifRecording(rec: OnvifRecording) {
        val uri = rec.replayUri
        if (uri.isNullOrBlank()) {
            onvifEventsMessage = "Bản ghi ${rec.token} không có Replay URI"
            return
        }
        stopAllRecording()
        releaseMediaPlayer()
        playbackClip = null
        playbackReplayLabel = rec.sourceName.ifBlank { rec.token }
        playbackReplayUri = uri
        activePanel = ActivePanel.NONE
        val surface = activeSurface
        if (surface != null && surface.isValid) {
            rtspPlayer.start(uri, surface)
            updateKeepScreenOn(true)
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
        lifecycleScope.launch {
            onvifStatus = when (val res = client.continuousMove(onvifProfileToken, pan * ptzSpeed, tilt * ptzSpeed, zoom * ptzSpeed)) {
                is OnvifResult.Ok -> "PTZ move (${String.format(Locale.US, "%.1f", pan * ptzSpeed)}, ${String.format(Locale.US, "%.1f", tilt * ptzSpeed)}, z=${String.format(Locale.US, "%.1f", zoom * ptzSpeed)})"
                is OnvifResult.Unsupported -> res.reason
                is OnvifResult.Error -> "PTZ lỗi: ${res.reason}"
            }
        }
    }

    private fun stopPtz() {
        val client = onvifClient ?: return
        lifecycleScope.launch {
            onvifStatus = when (val res = client.stopPtz(onvifProfileToken)) {
                is OnvifResult.Ok -> "PTZ stopped"
                is OnvifResult.Unsupported -> res.reason
                is OnvifResult.Error -> "PTZ stop lỗi: ${res.reason}"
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

    private fun loadOnvifEventsAndRecordings() {
        val client = onvifClient ?: run {
            onvifEventsMessage = "ONVIF chưa kết nối"
            return
        }
        isLoadingOnvifEvents = true
        onvifEventsMessage = "Đang tải sự kiện & bản ghi ONVIF..."
        lifecycleScope.launch {
            val recNotes = mutableListOf<String>()
            when (val recRes = client.getRecordings()) {
                is OnvifResult.Ok -> {
                    onvifRecordings = recRes.data
                    recNotes.add("Bản ghi ONVIF: ${recRes.data.size}")
                }
                is OnvifResult.Unsupported -> {
                    onvifRecordings = emptyList()
                    recNotes.add(recRes.reason)
                }
                is OnvifResult.Error -> {
                    recNotes.add("Lỗi Recording: ${recRes.reason}")
                }
            }
            when (val evRes = client.pollEvents()) {
                is OnvifResult.Ok -> {
                    onvifEvents = evRes.data
                    recNotes.add("Sự kiện ONVIF: ${evRes.data.size}")
                }
                is OnvifResult.Unsupported -> {
                    onvifEvents = emptyList()
                    recNotes.add(evRes.reason)
                }
                is OnvifResult.Error -> {
                    recNotes.add("Lỗi Events: ${evRes.reason}")
                }
            }
            if (onvifRecordings.isEmpty() && onvifEvents.isEmpty()) {
                recNotes.add("Gợi ý: bấm nút REC ở thanh dưới để ghi clip sự kiện trực tiếp trên máy và xem lại ở tab Đã ghi.")
            }
            onvifEventsMessage = recNotes.joinToString("\n")
            isLoadingOnvifEvents = false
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
    playbackReplayLabel: String?,
    isLocalPlaybackPaused: Boolean,
    playbackPositionMs: Int,
    playbackDurationMs: Int,
    localRecordings: List<File>,
    onvifDeviceInfo: OnvifDeviceInfo?,
    onvifProfileToken: String,
    onvifStatus: String?,
    onvifPresets: List<OnvifPreset>,
    onvifRecordings: List<OnvifRecording>,
    onvifEvents: List<OnvifEventItem>,
    onvifEventsMessage: String?,
    isLoadingOnvifEvents: Boolean,
    ptzSpeed: Float,
    onToggleControls: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onTogglePanel: (ActivePanel) -> Unit,
    onCamSelected: (Int) -> Unit,
    onTogglePlay: () -> Unit,
    onToggleRecord: () -> Unit,
    onToggleAudio: () -> Unit,
    onSaveSettings: (String, Int) -> Unit,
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
    onSeekLocalPlayback: (Int) -> Unit,
    onReturnToLive: () -> Unit,
    onRefreshOnvifEvents: () -> Unit,
    onPlayOnvifRecording: (OnvifRecording) -> Unit,
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit
) {
    var draftUrl by remember(rtspBase) { mutableStateOf(rtspBase) }
    var draftPort by remember(onvifPort) { mutableStateOf(onvifPort.toString()) }
    var eventsTab by remember { mutableStateOf(EventsTab.LOCAL) }
    var recElapsedSec by remember { mutableIntStateOf(0) }

    LaunchedEffect(isRecording, recordStartedAtMs) {
        while (isRecording) {
            recElapsedSec = ((System.currentTimeMillis() - recordStartedAtMs) / 1000L).toInt().coerceAtLeast(0)
            delay(500L)
        }
        recElapsedSec = 0
    }

    val isPlaybackMode = playbackClip != null || playbackReplayLabel != null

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

        // Loading / reconnecting overlay (live mode only)
        if (!isPlaybackMode && (streamState == StreamState.CONNECTING || streamState == StreamState.RECONNECTING)) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xAA0D1117))
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(
                    color = if (streamState == StreamState.RECONNECTING) Color(0xFFFFB74D) else Color(0xFF4F8EF7),
                    strokeWidth = 2.5.dp,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = if (streamState == StreamState.RECONNECTING) "Reconnecting..." else "Connecting...",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                if (!statusDetail.isNullOrBlank()) {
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
                                    playbackReplayLabel != null -> "Replay: $playbackReplayLabel"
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
                        HudChipButton("Events", activePanel == ActivePanel.EVENTS) { onTogglePanel(ActivePanel.EVENTS) }
                        HudChipButton("URL", activePanel == ActivePanel.SETTINGS) { onTogglePanel(ActivePanel.SETTINGS) }
                        HudChipButton(if (isFullscreen) "Exit" else "Full", isFullscreen, onToggleFullscreen)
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

                // Active Panel: Events & Playback
                AnimatedVisibility(visible = activePanel == ActivePanel.EVENTS) {
                    EventsPanel(
                        tab = eventsTab,
                        onTabChange = { eventsTab = it },
                        localRecordings = localRecordings,
                        onvifRecordings = onvifRecordings,
                        onvifEvents = onvifEvents,
                        onvifMessage = onvifEventsMessage,
                        isLoadingOnvif = isLoadingOnvifEvents,
                        onPlayLocal = onPlayLocalClip,
                        onDeleteLocal = onDeleteLocalClip,
                        onRefreshOnvif = onRefreshOnvifEvents,
                        onPlayOnvifRecording = onPlayOnvifRecording
                    )
                }

                // Active Panel: URL / ONVIF Settings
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
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(
                                    onDone = { onSaveSettings(draftUrl, draftPort.toIntOrNull() ?: 5000) }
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
                                    onClick = { onSaveSettings(draftUrl, draftPort.toIntOrNull() ?: 5000) },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4F8EF7))
                                ) {
                                    Text("Save", fontSize = 12.sp)
                                }
                            }
                            if (onvifDeviceInfo != null) {
                                Text(
                                    text = "${onvifDeviceInfo.manufacturer} ${onvifDeviceInfo.model} • FW ${onvifDeviceInfo.firmwareVersion} • Profile: $onvifProfileToken",
                                    color = Color(0xFF81C784),
                                    fontSize = 11.sp
                                )
                            } else if (!onvifStatus.isNullOrBlank()) {
                                Text(text = onvifStatus, color = Color(0xFFB8C0CC), fontSize = 11.sp)
                            }
                        }
                    }
                }

                // Bottom Action Bar: Playback mode OR Live mode
                if (isPlaybackMode) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (playbackClip != null && playbackDurationMs > 0) {
                            Slider(
                                value = playbackPositionMs.toFloat().coerceIn(0f, playbackDurationMs.toFloat()),
                                onValueChange = { onSeekLocalPlayback(it.toInt()) },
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
                            if (playbackClip != null) {
                                ActionBoxButton(
                                    label = if (isLocalPlaybackPaused) "Play" else "Pause",
                                    color = Color(0xFF4F8EF7),
                                    onClick = onTogglePlay
                                )
                                Text(
                                    text = "${formatDuration(playbackPositionMs)} / ${formatDuration(playbackDurationMs)}",
                                    color = Color(0xFFC2CAD6),
                                    fontSize = 12.sp,
                                    modifier = Modifier.weight(1f)
                                )
                            } else {
                                Text(
                                    text = "Đang phát lại bản ghi ONVIF",
                                    color = Color(0xFFC2CAD6),
                                    fontSize = 12.sp,
                                    modifier = Modifier.weight(1f)
                                )
                            }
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
                        ActionBoxButton(
                            label = if (isRecording) "Stop REC" else "REC",
                            color = if (isRecording) Color(0xFFD32F2F) else Color(0xFF4A2525),
                            onClick = onToggleRecord
                        )
                        ActionBoxButton(
                            label = if (isPlaying) "Stop" else "Play",
                            color = if (isPlaying) Color(0xFFDC4C4C) else Color(0xFF2E9E5B),
                            onClick = onTogglePlay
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
                        ActionBoxButton("Home", Color(0xFF283C5E), onHome)
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Speed:", color = Color(0xFFB8C0CC), fontSize = 11.sp)
                        listOf(0.3f, 0.6f, 1.0f).forEach { s ->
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
    Box(
        modifier = Modifier
            .width(widthDp.dp)
            .height(44.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) Color(0xFF4F8EF7) else Color(0xFF232C3B))
            .border(1.dp, if (pressed) Color(0xFF82B1FF) else Color(0xFF39465C), RoundedCornerShape(10.dp))
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        pressed = true
                        onPress()
                        tryAwaitRelease()
                        pressed = false
                        onRelease()
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun EventsPanel(
    tab: EventsTab,
    onTabChange: (EventsTab) -> Unit,
    localRecordings: List<File>,
    onvifRecordings: List<OnvifRecording>,
    onvifEvents: List<OnvifEventItem>,
    onvifMessage: String?,
    isLoadingOnvif: Boolean,
    onPlayLocal: (File) -> Unit,
    onDeleteLocal: (File) -> Unit,
    onRefreshOnvif: () -> Unit,
    onPlayOnvifRecording: (OnvifRecording) -> Unit
) {
    ComposeSurface(
        color = Color(0xE6151A22),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 260.dp)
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
                EventsTabChip("Đã ghi (${localRecordings.size})", tab == EventsTab.LOCAL, Modifier.weight(1f)) {
                    onTabChange(EventsTab.LOCAL)
                }
                EventsTabChip("ONVIF", tab == EventsTab.ONVIF, Modifier.weight(1f)) {
                    onTabChange(EventsTab.ONVIF)
                }
            }

            if (tab == EventsTab.LOCAL) {
                if (localRecordings.isEmpty()) {
                    Text(
                        text = "Chưa có clip nào. Bấm REC khi đang xem Live để ghi lại sự kiện.",
                        color = Color(0xFFB8C0CC),
                        fontSize = 12.sp
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.heightIn(max = 180.dp)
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
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("ONVIF Profile G & Events", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    HudChipButton(if (isLoadingOnvif) "Đang tải..." else "Tải sự kiện", false) {
                        if (!isLoadingOnvif) onRefreshOnvif()
                    }
                }
                if (!onvifMessage.isNullOrBlank()) {
                    Text(onvifMessage, color = Color(0xFFFFCC80), fontSize = 11.sp)
                }
                if (onvifRecordings.isNotEmpty() || onvifEvents.isNotEmpty()) {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.heightIn(max = 150.dp)
                    ) {
                        items(onvifRecordings) { rec ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF1E2D3D))
                                    .clickable { onPlayOnvifRecording(rec) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Bản ghi: ${rec.sourceName}", color = Color.White, fontSize = 12.sp)
                                    Text("${rec.earliestTime} → ${rec.latestTime}", color = Color(0xFFB8C0CC), fontSize = 10.sp)
                                }
                                Text("Phát", color = Color(0xFF81C784), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        items(onvifEvents) { ev ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF1E2633))
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(ev.topic, color = Color(0xFF90CAF9), fontSize = 11.sp, fontWeight = FontWeight.Medium)
                                Text("${ev.timestamp} • ${ev.message}", color = Color(0xFFB8C0CC), fontSize = 10.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EventsTabChip(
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
