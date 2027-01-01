package com.homecam

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.PlayerView

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var loadingOverlay: View
    private lateinit var tvStatus: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvError: TextView
    private lateinit var etRtspBase: EditText
    private lateinit var btnTransport: TextView
    private lateinit var btnCam1: TextView
    private lateinit var btnCam2: TextView
    private lateinit var btnPlayStop: TextView

    private val prefs by lazy {
        getSharedPreferences("camera_prefs", Context.MODE_PRIVATE)
    }

    private var currentCam = 1
    private var useTcp = true
    private var isPlaying = false

    private fun currentRtspUrl(): String {
        val base = etRtspBase.text.toString().trim().trimEnd('/')
        if (base.isEmpty()) return ""
        return if (base.endsWith("/onvif1") || base.endsWith("/onvif2")) {
            base
        } else {
            "$base/onvif$currentCam"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        playerView = findViewById(R.id.playerView)
        loadingOverlay = findViewById(R.id.loadingOverlay)
        tvStatus = findViewById(R.id.tvStatus)
        tvTitle = findViewById(R.id.tvTitle)
        tvError = findViewById(R.id.tvError)
        etRtspBase = findViewById(R.id.etRtspBase)
        btnTransport = findViewById(R.id.btnTransport)
        btnCam1 = findViewById(R.id.btnCam1)
        btnCam2 = findViewById(R.id.btnCam2)
        btnPlayStop = findViewById(R.id.btnPlayStop)

        val defaultBase = BuildConfig.DEFAULT_RTSP_BASE
        val savedBase = prefs.getString("rtsp_base", defaultBase).orEmpty()
        useTcp = prefs.getBoolean("use_tcp", true)

        etRtspBase.setText(savedBase)
        etRtspBase.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                saveSettings()
                restartStream()
                true
            } else {
                false
            }
        }

        btnTransport.setOnClickListener {
            useTcp = !useTcp
            saveSettings()
            updateTransportButton()
            if (isPlaying) restartStream()
        }

        btnCam1.setOnClickListener { selectCamera(1) }
        btnCam2.setOnClickListener { selectCamera(2) }

        btnPlayStop.setOnClickListener {
            if (isPlaying) {
                stopStream()
            } else {
                saveSettings()
                startStream()
            }
        }

        updateTransportButton()
        updateCamButtons()
    }

    override fun onStart() {
        super.onStart()
        if (currentRtspUrl().isNotEmpty()) {
            startStream()
        } else {
            tvStatus.text = "Set URL"
            tvError.text = "Enter RTSP URL (URL-encode special characters like @ as %40) and press Play."
            tvError.visibility = View.VISIBLE
        }
    }

    override fun onStop() {
        super.onStop()
        stopStream()
    }

    private fun saveSettings() {
        prefs.edit()
            .putString("rtsp_base", etRtspBase.text.toString().trim())
            .putBoolean("use_tcp", useTcp)
            .apply()
    }

    private fun selectCamera(cam: Int) {
        if (cam == currentCam) return
        currentCam = cam
        tvTitle.text = "Home Cam $currentCam"
        updateCamButtons()
        if (isPlaying) restartStream()
    }

    private fun restartStream() {
        releasePlayer()
        startStream()
    }

    private fun updateTransportButton() {
        btnTransport.text = if (useTcp) "TCP" else "UDP"
        val color = if (useTcp) 0xFF00897B.toInt() else 0xFFFB8C00.toInt()
        btnTransport.backgroundTintList = ColorStateList.valueOf(color)
    }

    private fun updateCamButtons() {
        val activeColor = ColorStateList.valueOf(0xFF3F51B5.toInt())
        val inactiveColor = ColorStateList.valueOf(0xFF555555.toInt())
        if (currentCam == 1) {
            btnCam1.backgroundTintList = activeColor
            btnCam1.setTextColor(0xFFFFFFFF.toInt())
            btnCam2.backgroundTintList = inactiveColor
            btnCam2.setTextColor(0xFFBBBBBB.toInt())
        } else {
            btnCam2.backgroundTintList = activeColor
            btnCam2.setTextColor(0xFFFFFFFF.toInt())
            btnCam1.backgroundTintList = inactiveColor
            btnCam1.setTextColor(0xFFBBBBBB.toInt())
        }
    }

    private fun startStream() {
        val url = currentRtspUrl()
        if (url.isEmpty()) return

        isPlaying = true
        tvError.visibility = View.GONE
        loadingOverlay.visibility = View.VISIBLE
        tvStatus.text = "Connecting..."
        tvStatus.setTextColor(0xFFFFA726.toInt())
        btnPlayStop.text = "Stop"
        btnPlayStop.backgroundTintList = ColorStateList.valueOf(0xFFEF5350.toInt())

        initializePlayer(url)
    }

    private fun stopStream() {
        isPlaying = false
        loadingOverlay.visibility = View.GONE
        tvStatus.text = "Idle"
        tvStatus.setTextColor(0xFFB0B0B0.toInt())
        btnPlayStop.text = "Play"
        btnPlayStop.backgroundTintList = ColorStateList.valueOf(0xFF4CAF50.toInt())

        releasePlayer()
    }

    private fun initializePlayer(url: String) {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(500, 2000, 250, 500)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        player = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .build()
            .also { exoPlayer ->
                playerView.player = exoPlayer

                val mediaSource = RtspMediaSource.Factory()
                    .setForceUseRtpTcp(useTcp)
                    .setTimeoutMs(8000L)
                    .createMediaSource(MediaItem.fromUri(url))

                exoPlayer.setMediaSource(mediaSource)
                exoPlayer.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        when (playbackState) {
                            Player.STATE_BUFFERING -> {
                                loadingOverlay.visibility = View.VISIBLE
                                tvStatus.text = "Buffering..."
                                tvStatus.setTextColor(0xFFFFA726.toInt())
                            }
                            Player.STATE_READY -> {
                                loadingOverlay.visibility = View.GONE
                                tvError.visibility = View.GONE
                                tvStatus.text = "● Live (${if (useTcp) "TCP" else "UDP"})"
                                tvStatus.setTextColor(0xFF66BB6A.toInt())
                            }
                            Player.STATE_IDLE -> {
                                loadingOverlay.visibility = View.GONE
                                tvStatus.text = "Idle"
                                tvStatus.setTextColor(0xFFB0B0B0.toInt())
                            }
                            Player.STATE_ENDED -> {
                                loadingOverlay.visibility = View.GONE
                                tvStatus.text = "Ended"
                                tvStatus.setTextColor(0xFFEF5350.toInt())
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        loadingOverlay.visibility = View.GONE
                        tvStatus.text = "Error"
                        tvStatus.setTextColor(0xFFEF5350.toInt())
                        tvError.text = "RTSP error: ${error.errorCodeName} - ${error.message}"
                        tvError.visibility = View.VISIBLE
                    }
                })

                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
            }
    }

    private fun releasePlayer() {
        player?.release()
        player = null
        playerView.player = null
    }
}
