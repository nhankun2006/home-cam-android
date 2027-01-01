package com.homecam

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import android.view.View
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

enum class ViewMode(val label: String) {
    BOTH("Cả 2"),
    TOP("Mắt trên"),
    BOTTOM("Mắt dưới");

    companion object {
        fun fromName(name: String?): ViewMode =
            entries.firstOrNull { it.name == name } ?: BOTH
    }
}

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

class MainActivity : ComponentActivity() {

    private val prefs by lazy {
        getSharedPreferences("camera_prefs", Context.MODE_PRIVATE)
    }

    private lateinit var rtspPlayer: RtspHevcPlayer

    private var activeSurface: Surface? = null
    private var streamState by mutableStateOf(StreamState.IDLE)
    private var statusDetail by mutableStateOf<String?>(null)
    private var videoWidth by mutableIntStateOf(1920)
    private var videoHeight by mutableIntStateOf(2160)
    private var fps by mutableIntStateOf(0)

    private var rtspBase by mutableStateOf("")
    private var currentCam by mutableIntStateOf(1)
    private var viewMode by mutableStateOf(ViewMode.BOTH)
    private var userWantsPlaying by mutableStateOf(true)
    private var isFullscreen by mutableStateOf(false)
    private var showControls by mutableStateOf(true)
    private var showSettings by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        rtspBase = prefs.getString("rtsp_base", BuildConfig.DEFAULT_RTSP_BASE).orEmpty()
        currentCam = prefs.getInt("cam_index", 1).coerceIn(1, 2)
        viewMode = ViewMode.fromName(prefs.getString("view_mode", ViewMode.BOTH.name))
        if (rtspBase.isBlank()) {
            showSettings = true
            userWantsPlaying = false
        }

        rtspPlayer = RtspHevcPlayer(
            onStateChanged = { state, message ->
                runOnUiThread {
                    streamState = state
                    statusDetail = message
                    updateKeepScreenOn(userWantsPlaying && state != StreamState.IDLE)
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
            }
        )

        setContent {
            MaterialTheme(colorScheme = HomeCamColorScheme) {
                HomeCamScreen(
                    streamState = streamState,
                    statusDetail = statusDetail,
                    videoWidth = videoWidth,
                    videoHeight = videoHeight,
                    fps = fps,
                    rtspBase = rtspBase,
                    currentCam = currentCam,
                    viewMode = viewMode,
                    isPlaying = userWantsPlaying,
                    isFullscreen = isFullscreen,
                    showControls = showControls,
                    showSettings = showSettings,
                    onToggleControls = { showControls = !showControls },
                    onToggleFullscreen = {
                        isFullscreen = !isFullscreen
                        applySystemBars(isFullscreen)
                        if (isFullscreen) showSettings = false
                    },
                    onToggleSettings = {
                        showSettings = !showSettings
                        if (showSettings) showControls = true
                    },
                    onViewModeSelected = { mode ->
                        viewMode = mode
                        savePrefs()
                    },
                    onCamSelected = { cam ->
                        if (cam != currentCam) {
                            currentCam = cam
                            savePrefs()
                            if (userWantsPlaying) restartStream()
                        }
                    },
                    onTogglePlay = {
                        if (userWantsPlaying) {
                            userWantsPlaying = false
                            rtspPlayer.stop()
                            updateKeepScreenOn(false)
                        } else {
                            userWantsPlaying = true
                            restartStream()
                        }
                    },
                    onSaveRtspBase = { newBase ->
                        rtspBase = newBase.trim()
                        savePrefs()
                        showSettings = false
                        if (rtspBase.isNotBlank()) {
                            userWantsPlaying = true
                            restartStream()
                        } else {
                            userWantsPlaying = false
                            rtspPlayer.stop()
                        }
                    },
                    onSurfaceReady = { surface ->
                        activeSurface = surface
                        if (userWantsPlaying && currentRtspUrl().isNotEmpty()) {
                            rtspPlayer.start(currentRtspUrl(), surface)
                        }
                    },
                    onSurfaceDestroyed = {
                        rtspPlayer.stop()
                        activeSurface?.release()
                        activeSurface = null
                    }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        applySystemBars(isFullscreen)
        val surface = activeSurface
        if (userWantsPlaying && surface != null && surface.isValid && currentRtspUrl().isNotEmpty()) {
            rtspPlayer.start(currentRtspUrl(), surface)
            updateKeepScreenOn(true)
        }
    }

    override fun onStop() {
        super.onStop()
        rtspPlayer.stop()
        updateKeepScreenOn(false)
    }

    override fun onDestroy() {
        super.onDestroy()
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
            .putInt("cam_index", currentCam)
            .putString("view_mode", viewMode.name)
            .apply()
    }

    private fun restartStream() {
        val url = currentRtspUrl()
        if (url.isEmpty()) {
            streamState = StreamState.ERROR
            statusDetail = "Enter RTSP URL (URL-encode @ as %40)"
            showSettings = true
            return
        }
        val surface = activeSurface
        if (surface != null && surface.isValid) {
            rtspPlayer.start(url, surface)
            updateKeepScreenOn(true)
        } else {
            streamState = StreamState.CONNECTING
            statusDetail = "Initializing video surface..."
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
    currentCam: Int,
    viewMode: ViewMode,
    isPlaying: Boolean,
    isFullscreen: Boolean,
    showControls: Boolean,
    showSettings: Boolean,
    onToggleControls: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onToggleSettings: () -> Unit,
    onViewModeSelected: (ViewMode) -> Unit,
    onCamSelected: (Int) -> Unit,
    onTogglePlay: () -> Unit,
    onSaveRtspBase: (String) -> Unit,
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit
) {
    var draftUrl by remember(rtspBase) { mutableStateOf(rtspBase) }
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }

    LaunchedEffect(viewMode, videoWidth, videoHeight, textureViewRef) {
        textureViewRef?.let { applyCropTransform(it, viewMode) }
    }

    DisposableEffect(Unit) {
        onDispose {
            textureViewRef = null
        }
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
        // Video surface with dual-lens aspect-ratio fit + GPU Matrix crop
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            val safeW = videoWidth.coerceAtLeast(1).toFloat()
            val safeH = videoHeight.coerceAtLeast(1).toFloat()
            val targetAspect = when (viewMode) {
                ViewMode.BOTH -> safeW / safeH
                ViewMode.TOP, ViewMode.BOTTOM -> safeW / (safeH / 2f)
            }

            val containerW = maxWidth
            val containerH = maxHeight
            val containerAspect = if (containerH.value > 0f) containerW.value / containerH.value else 1f
            val fittedModifier = if (containerAspect > targetAspect) {
                Modifier
                    .height(containerH)
                    .width(containerH * targetAspect)
            } else {
                Modifier
                    .width(containerW)
                    .height(containerW / targetAspect)
            }

            AndroidView(
                modifier = fittedModifier,
                factory = { ctx ->
                    TextureView(ctx).apply {
                        isOpaque = true
                        addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                            (v as? TextureView)?.let { applyCropTransform(it, viewMode) }
                        }
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(
                                surfaceTexture: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                applyCropTransform(this@apply, viewMode)
                                onSurfaceReady(Surface(surfaceTexture))
                            }

                            override fun onSurfaceTextureSizeChanged(
                                surfaceTexture: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                applyCropTransform(this@apply, viewMode)
                            }

                            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                                onSurfaceDestroyed()
                                return true
                            }

                            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
                        }
                        textureViewRef = this
                    }
                },
                update = { view ->
                    textureViewRef = view
                    applyCropTransform(view, viewMode)
                }
            )
        }

        // Loading / reconnecting indicator
        if (streamState == StreamState.CONNECTING || streamState == StreamState.RECONNECTING) {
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
            visible = showControls,
            enter = fadeIn() + slideInVertically { -it / 2 },
            exit = fadeOut() + slideOutVertically { -it / 2 },
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color(0xCC0A0D12), Color.Transparent)
                        )
                    )
                    .then(if (isFullscreen) Modifier.padding(top = 12.dp) else Modifier.safeDrawingPadding())
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Home Cam $currentCam",
                                color = Color.White,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(Modifier.width(8.dp))
                            StatusPill(streamState = streamState)
                        }
                        if (streamState == StreamState.LIVE) {
                            Text(
                                text = "${videoWidth}×${videoHeight} • ${fps} fps • ${viewMode.label}",
                                color = Color(0xFFB8C0CC),
                                fontSize = 11.sp
                            )
                        } else if (!statusDetail.isNullOrBlank() && streamState == StreamState.ERROR) {
                            Text(
                                text = statusDetail,
                                color = Color(0xFFFF8A80),
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HudChipButton(
                            label = if (showSettings) "Close" else "URL",
                            active = showSettings,
                            onClick = onToggleSettings
                        )
                        HudChipButton(
                            label = if (isFullscreen) "Exit" else "Full",
                            active = isFullscreen,
                            onClick = onToggleFullscreen
                        )
                    }
                }
            }
        }

        // Bottom HUD controls + collapsible RTSP editor
        AnimatedVisibility(
            visible = showControls || showSettings,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color(0xDD0A0D12), Color(0xF00A0D12))
                        )
                    )
                    .then(if (isFullscreen) Modifier.padding(bottom = 12.dp) else Modifier.safeDrawingPadding())
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (streamState == StreamState.ERROR && !statusDetail.isNullOrBlank()) {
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

                AnimatedVisibility(visible = showSettings) {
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
                                keyboardActions = KeyboardActions(onDone = { onSaveRtspBase(draftUrl) }),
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
                                horizontalArrangement = Arrangement.End
                            ) {
                                Button(
                                    onClick = { onSaveRtspBase(draftUrl) },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4F8EF7))
                                ) {
                                    Text("Save & Connect")
                                }
                            }
                        }
                    }
                }

                // Dual-lens crop segmented row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xBB161C24))
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    ViewMode.entries.forEach { mode ->
                        val selected = mode == viewMode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (selected) Color(0xFF4F8EF7) else Color.Transparent)
                                .clickable { onViewModeSelected(mode) }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = mode.label,
                                color = if (selected) Color.White else Color(0xFFC2CAD6),
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }

                // Camera switch + Play/Stop row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CamButton(
                        label = "Cam 1 (/onvif1)",
                        active = currentCam == 1,
                        onClick = { onCamSelected(1) },
                        modifier = Modifier.weight(1f)
                    )
                    CamButton(
                        label = "Cam 2 (/onvif2)",
                        active = currentCam == 2,
                        onClick = { onCamSelected(2) },
                        modifier = Modifier.weight(1f)
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isPlaying) Color(0xFFDC4C4C) else Color(0xFF2E9E5B))
                            .clickable(onClick = onTogglePlay)
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isPlaying) "Stop" else "Play",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPill(streamState: StreamState) {
    val (dotColor, text, bgColor) = when (streamState) {
        StreamState.LIVE -> Triple(Color(0xFF4CAF50), "LIVE", Color(0x334CAF50))
        StreamState.CONNECTING -> Triple(Color(0xFFFFB74D), "CONNECT", Color(0x33FFB74D))
        StreamState.RECONNECTING -> Triple(Color(0xFFFFB74D), "RETRY", Color(0x33FFB74D))
        StreamState.ERROR -> Triple(Color(0xFFEF5350), "ERROR", Color(0x33EF5350))
        StreamState.IDLE -> Triple(Color(0xFF9EA7B3), "IDLE", Color(0x339EA7B3))
    }

    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(bgColor)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = text,
            color = dotColor,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold
        )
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
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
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

private fun applyCropTransform(textureView: TextureView, viewMode: ViewMode) {
    val height = textureView.height.toFloat()
    val matrix = Matrix()
    when (viewMode) {
        ViewMode.BOTH -> Unit
        ViewMode.TOP -> {
            matrix.setScale(1f, 2f, 0f, 0f)
        }
        ViewMode.BOTTOM -> {
            matrix.setScale(1f, 2f)
            if (height > 0f) {
                matrix.postTranslate(0f, -height)
            }
        }
    }
    textureView.setTransform(matrix)
}
