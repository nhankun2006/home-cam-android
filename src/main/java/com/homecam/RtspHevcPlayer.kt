package com.homecam

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern

enum class StreamState {
    IDLE,
    CONNECTING,
    LIVE,
    RECONNECTING,
    ERROR
}

private data class RtspEndpoint(
    val host: String,
    val port: Int,
    val path: String,
    val user: String,
    val password: String
) {
    val requestUri: String
        get() = "rtsp://${HappyEyeballs.formatHostForUrl(host)}:$port$path"
}

private data class RtspResponse(
    val statusLine: String,
    val statusCode: Int,
    val headers: Map<String, String>,
    val body: ByteArray
)

private data class SdpVideoInfo(
    val mimeType: String,
    val controlUri: String,
    val sps: ByteArray? = null,
    val pps: ByteArray? = null,
    val vps: ByteArray? = null
)

private data class SdpAudioInfo(
    val encoding: String, // "PCMA" or "PCMU"
    val payloadType: Int,
    val sampleRate: Int,
    val channels: Int,
    val controlUri: String
)

private data class SdpMediaInfo(
    val video: SdpVideoInfo,
    val audio: SdpAudioInfo?
)

class RtspHevcPlayer(
    private val onStateChanged: (StreamState, String?) -> Unit,
    private val onVideoSizeChanged: (Int, Int) -> Unit,
    private val onFpsUpdated: (Int) -> Unit,
    private val onAudioTrackChanged: (Boolean, String?) -> Unit = { _, _ -> }
) {
    private val generation = AtomicInteger(0)
    private val recorderLock = Any()

    @Volatile
    private var activeHandle: SessionHandle? = null

    @Volatile
    private var activeThread: Thread? = null

    @Volatile
    private var recordingFile: File? = null

    @Volatile
    private var activeMuxer: MuxerSession? = null

    @Volatile
    private var lastVideoWidth: Int = DEFAULT_WIDTH

    @Volatile
    private var lastVideoHeight: Int = DEFAULT_HEIGHT

    @Volatile
    private var audioEnabled: Boolean = true

    fun setAudioEnabled(enabled: Boolean) {
        audioEnabled = enabled
    }

    private class SessionHandle(val id: Int) {
        val running = AtomicBoolean(true)

        @Volatile
        var socket: Socket? = null

        fun cancel() {
            running.set(false)
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private class MuxerSession(
        val file: File,
        val mimeType: String,
        val isHevc: Boolean,
        val width: Int,
        val height: Int,
        val csd: ByteArray
    ) {
        private var muxer: MediaMuxer? = null
        private var trackIndex = -1
        private var started = false
        private var hasWrittenSample = false
        private var basePtsUs = -1L
        private var lastWrittenPtsUs = -1L
        private val bufferInfo = MediaCodec.BufferInfo()

        fun start(): Boolean {
            return try {
                file.parentFile?.mkdirs()
                val m = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val fmt = MediaFormat.createVideoFormat(mimeType, width, height)
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                trackIndex = m.addTrack(fmt)
                m.start()
                muxer = m
                started = true
                Log.i(TAG, "MP4 recorder started: ${file.name} (${width}x${height}, $mimeType)")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start MediaMuxer: ${e.message}", e)
                try {
                    muxer?.release()
                } catch (_: Exception) {
                }
                muxer = null
                started = false
                false
            }
        }

        fun writeNal(nal: ByteArray, ptsUs: Long, isKeyFrame: Boolean, paramSets: ByteArray?) {
            val m = muxer ?: return
            if (!started || trackIndex < 0) return
            if (!hasWrittenSample && !isKeyFrame) return

            val outBytes = if (isKeyFrame && paramSets != null && paramSets.isNotEmpty()) {
                ByteArray(paramSets.size + START_CODE.size + nal.size).also { arr ->
                    System.arraycopy(paramSets, 0, arr, 0, paramSets.size)
                    System.arraycopy(START_CODE, 0, arr, paramSets.size, START_CODE.size)
                    System.arraycopy(nal, 0, arr, paramSets.size + START_CODE.size, nal.size)
                }
            } else {
                ByteArray(START_CODE.size + nal.size).also { arr ->
                    System.arraycopy(START_CODE, 0, arr, 0, START_CODE.size)
                    System.arraycopy(nal, 0, arr, START_CODE.size, nal.size)
                }
            }

            if (basePtsUs < 0L) basePtsUs = ptsUs
            var relPts = (ptsUs - basePtsUs).coerceAtLeast(0L)
            if (relPts <= lastWrittenPtsUs) {
                relPts = lastWrittenPtsUs + 1_000L
            }
            lastWrittenPtsUs = relPts

            bufferInfo.set(
                0,
                outBytes.size,
                relPts,
                if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            )
            try {
                m.writeSampleData(trackIndex, ByteBuffer.wrap(outBytes), bufferInfo)
                hasWrittenSample = true
            } catch (e: Exception) {
                Log.w(TAG, "MediaMuxer write error: ${e.message}")
            }
        }

        fun stop(): File? {
            val m = muxer
            muxer = null
            var validFile = false
            if (m != null) {
                try {
                    if (started && hasWrittenSample) {
                        m.stop()
                        validFile = file.exists() && file.length() > 0L
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "MediaMuxer stop warning: ${e.message}")
                }
                try {
                    m.release()
                } catch (_: Exception) {
                }
            }
            started = false
            return if (validFile) {
                Log.i(TAG, "MP4 saved: ${file.name} (${file.length()} bytes)")
                file
            } else {
                if (file.exists()) file.delete()
                null
            }
        }
    }

    fun start(url: String, surface: Surface, rangeHeader: String = "npt=0.000-") {
        stopInternal(emitIdle = false, waitMs = 0L)

        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            onStateChanged(StreamState.ERROR, "RTSP URL is empty")
            return
        }

        val endpoint = try {
            parseRtspUrl(trimmed)
        } catch (e: Exception) {
            onStateChanged(StreamState.ERROR, "Invalid RTSP URL: ${e.message}")
            return
        }

        val id = generation.incrementAndGet()
        val handle = SessionHandle(id)
        activeHandle = handle

        val thread = Thread({
            runLoop(handle, endpoint, surface, rangeHeader)
        }, "RtspHevcPlayer-$id").apply {
            isDaemon = true
            start()
        }
        activeThread = thread
    }

    fun stop() {
        stopInternal(emitIdle = true, waitMs = 0L)
    }

    fun stopAndWait(timeoutMs: Long = 1500L) {
        stopInternal(emitIdle = true, waitMs = timeoutMs)
    }

    fun startRecording(outputFile: File): Boolean {
        synchronized(recorderLock) {
            if (activeHandle == null) return false
            stopRecordingLocked()
            recordingFile = outputFile
            return true
        }
    }

    fun stopRecording(): File? {
        synchronized(recorderLock) {
            return stopRecordingLocked()
        }
    }

    fun isRecording(): Boolean {
        synchronized(recorderLock) {
            return recordingFile != null
        }
    }

    private fun stopRecordingLocked(): File? {
        val mux = activeMuxer
        activeMuxer = null
        val pendingFile = recordingFile
        recordingFile = null
        return if (mux != null) {
            mux.stop()
        } else {
            if (pendingFile != null && pendingFile.exists() && pendingFile.length() == 0L) {
                pendingFile.delete()
            }
            null
        }
    }

    private fun stopInternal(emitIdle: Boolean, waitMs: Long) {
        generation.incrementAndGet()
        val previous = activeHandle
        val prevThread = activeThread
        activeHandle = null
        activeThread = null
        previous?.cancel()
        if (waitMs > 0L && prevThread != null && prevThread !== Thread.currentThread()) {
            try {
                prevThread.join(waitMs)
            } catch (_: InterruptedException) {
            }
        }
        synchronized(recorderLock) {
            stopRecordingLocked()
        }
        if (emitIdle) {
            onFpsUpdated(0)
            onAudioTrackChanged(false, null)
            onStateChanged(StreamState.IDLE, null)
        }
    }

    private fun emitState(handle: SessionHandle, state: StreamState, message: String? = null) {
        if (handle.running.get() && generation.get() == handle.id) {
            onStateChanged(state, message)
        }
    }

    private fun emitVideoSize(handle: SessionHandle, width: Int, height: Int) {
        if (handle.running.get() && generation.get() == handle.id && width > 0 && height > 0) {
            lastVideoWidth = width
            lastVideoHeight = height
            onVideoSizeChanged(width, height)
        }
    }

    private fun emitFps(handle: SessionHandle, fps: Int) {
        if (handle.running.get() && generation.get() == handle.id) {
            onFpsUpdated(fps)
        }
    }

    private fun emitAudioTrack(handle: SessionHandle, available: Boolean, label: String?) {
        if (handle.running.get() && generation.get() == handle.id) {
            onAudioTrackChanged(available, label)
        }
    }

    private fun runLoop(handle: SessionHandle, endpoint: RtspEndpoint, surface: Surface, rangeHeader: String) {
        var attempt = 0
        val backoffs = longArrayOf(1500L, 3000L, 5000L)

        while (handle.running.get() && generation.get() == handle.id) {
            if (!surface.isValid) {
                emitState(handle, StreamState.IDLE, null)
                return
            }

            if (attempt == 0) {
                emitState(handle, StreamState.CONNECTING, "Connecting to ${endpoint.host}:${endpoint.port}${endpoint.path}")
            }

            var codec: MediaCodec? = null
            var audioPlayer: G711AudioPlayer? = null
            var socket: Socket? = null
            var hadLiveFrames = false

            try {
                Log.i(TAG, "Connecting to ${endpoint.requestUri} (attempt ${attempt + 1})")
                socket = HappyEyeballs.connect(
                    host = endpoint.host,
                    port = endpoint.port,
                    timeoutMs = CONNECT_TIMEOUT_MS,
                    configureSocket = { s ->
                        s.tcpNoDelay = true
                        s.receiveBufferSize = 64 * 1024
                    },
                    isCancelled = { !handle.running.get() || generation.get() != handle.id }
                )
                handle.socket = socket
                socket.soTimeout = READ_TIMEOUT_MS

                val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
                val output = socket.getOutputStream()

                var cseq = 1
                var realm: String? = null
                var nonce: String? = null

                // 1. DESCRIBE (with Digest auth challenge handling)
                var descUri = endpoint.requestUri
                sendRtspRequest(
                    output = output,
                    method = "DESCRIBE",
                    uri = descUri,
                    cseq = cseq++,
                    headers = mapOf("Accept" to "application/sdp")
                )
                var descResp = readRtspResponse(input)
                Log.i(TAG, "DESCRIBE -> ${descResp.statusLine}")

                if (descResp.statusCode == 401) {
                    val authParams = parseDigestChallenge(descResp.headers["www-authenticate"])
                    realm = authParams.first
                    nonce = authParams.second
                    if (realm == null || nonce == null) {
                        throw IOException("Unsupported auth challenge: ${descResp.headers["www-authenticate"]}")
                    }
                    val auth = buildDigestAuth(endpoint.user, endpoint.password, realm, nonce, "DESCRIBE", descUri)
                    sendRtspRequest(
                        output = output,
                        method = "DESCRIBE",
                        uri = descUri,
                        cseq = cseq++,
                        headers = mapOf(
                            "Accept" to "application/sdp",
                            "Authorization" to auth
                        )
                    )
                    descResp = readRtspResponse(input)
                    Log.i(TAG, "DESCRIBE (auth) -> ${descResp.statusLine}")
                }

                if (descResp.statusCode !in 200..299) {
                    throw IOException("DESCRIBE failed: ${descResp.statusLine}")
                }

                val sdpText = descResp.body.toString(StandardCharsets.UTF_8)
                val mediaInfo = parseSdpMedia(sdpText, descUri)
                val videoInfo = mediaInfo.video
                val audioInfo = mediaInfo.audio
                Log.i(TAG, "SDP video: mime=${videoInfo.mimeType}, control=${videoInfo.controlUri}")
                if (audioInfo != null) {
                    Log.i(
                        TAG,
                        "SDP audio: ${audioInfo.encoding}/${audioInfo.sampleRate}ch${audioInfo.channels}, " +
                            "pt=${audioInfo.payloadType}, control=${audioInfo.controlUri}"
                    )
                } else {
                    Log.i(TAG, "SDP audio: none (or unsupported codec)")
                }

                // 2. SETUP video track TCP interleaved (accept response even if server omits "/TCP" in Transport)
                val setupHeaders = mutableMapOf(
                    "Transport" to "RTP/AVP/TCP;unicast;interleaved=0-1"
                )
                if (realm != null && nonce != null) {
                    setupHeaders["Authorization"] = buildDigestAuth(
                        endpoint.user, endpoint.password, realm, nonce, "SETUP", videoInfo.controlUri
                    )
                }
                sendRtspRequest(output, "SETUP", videoInfo.controlUri, cseq++, setupHeaders)
                var setupResp = readRtspResponse(input)
                Log.i(TAG, "SETUP -> ${setupResp.statusLine} | Transport=${setupResp.headers["transport"]}")

                if (setupResp.statusCode == 401) {
                    val authParams = parseDigestChallenge(setupResp.headers["www-authenticate"])
                    realm = authParams.first ?: realm
                    nonce = authParams.second ?: nonce
                    if (realm != null && nonce != null) {
                        setupHeaders["Authorization"] = buildDigestAuth(
                            endpoint.user, endpoint.password, realm, nonce, "SETUP", videoInfo.controlUri
                        )
                        sendRtspRequest(output, "SETUP", videoInfo.controlUri, cseq++, setupHeaders)
                        setupResp = readRtspResponse(input)
                        Log.i(TAG, "SETUP (auth) -> ${setupResp.statusLine} | Transport=${setupResp.headers["transport"]}")
                    }
                }

                if (setupResp.statusCode !in 200..299) {
                    throw IOException("SETUP failed: ${setupResp.statusLine}")
                }

                val videoChannel = parseInterleavedRtpChannel(setupResp.headers["transport"]) ?: 0
                val sessionHeader = setupResp.headers["session"]
                    ?: throw IOException("SETUP response missing Session header")
                val sessionId = sessionHeader.substringBefore(';').trim()
                if (sessionId.isEmpty()) {
                    throw IOException("Empty RTSP Session ID")
                }

                // 2b. Optional SETUP audio track (must follow video SETUP with the same Session for Yoosee)
                var activeAudioInfo: SdpAudioInfo? = null
                var audioChannel = -1
                if (audioInfo != null) {
                    try {
                        val audioSetupHeaders = mutableMapOf(
                            "Transport" to "RTP/AVP/TCP;unicast;interleaved=2-3",
                            "Session" to sessionId
                        )
                        if (realm != null && nonce != null) {
                            audioSetupHeaders["Authorization"] = buildDigestAuth(
                                endpoint.user, endpoint.password, realm, nonce, "SETUP", audioInfo.controlUri
                            )
                        }
                        sendRtspRequest(output, "SETUP", audioInfo.controlUri, cseq++, audioSetupHeaders)
                        var audioSetupResp = readRtspResponse(input)
                        Log.i(
                            TAG,
                            "SETUP audio -> ${audioSetupResp.statusLine} | Transport=${audioSetupResp.headers["transport"]}"
                        )
                        if (audioSetupResp.statusCode == 401) {
                            val authParams = parseDigestChallenge(audioSetupResp.headers["www-authenticate"])
                            realm = authParams.first ?: realm
                            nonce = authParams.second ?: nonce
                            if (realm != null && nonce != null) {
                                audioSetupHeaders["Authorization"] = buildDigestAuth(
                                    endpoint.user, endpoint.password, realm, nonce, "SETUP", audioInfo.controlUri
                                )
                                sendRtspRequest(output, "SETUP", audioInfo.controlUri, cseq++, audioSetupHeaders)
                                audioSetupResp = readRtspResponse(input)
                                Log.i(
                                    TAG,
                                    "SETUP audio (auth) -> ${audioSetupResp.statusLine} | Transport=${audioSetupResp.headers["transport"]}"
                                )
                            }
                        }
                        if (audioSetupResp.statusCode in 200..299) {
                            audioChannel = parseInterleavedRtpChannel(audioSetupResp.headers["transport"]) ?: 2
                            val player = G711AudioPlayer(
                                encoding = audioInfo.encoding,
                                sampleRate = audioInfo.sampleRate,
                                channels = audioInfo.channels
                            )
                            if (player.start()) {
                                audioPlayer = player
                                activeAudioInfo = audioInfo
                                emitAudioTrack(handle, true, "${audioInfo.encoding} ${audioInfo.sampleRate / 1000}kHz")
                            } else {
                                player.release()
                                emitAudioTrack(handle, false, null)
                            }
                        } else {
                            Log.w(TAG, "Audio SETUP failed (${audioSetupResp.statusLine}); continuing video-only")
                            emitAudioTrack(handle, false, null)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Audio SETUP error (${e.message}); continuing video-only")
                        emitAudioTrack(handle, false, null)
                    }
                } else {
                    emitAudioTrack(handle, false, null)
                }

                // 3. PLAY
                val playHeaders = mutableMapOf(
                    "Session" to sessionId,
                    "Range" to rangeHeader
                )
                if (realm != null && nonce != null) {
                    playHeaders["Authorization"] = buildDigestAuth(
                        endpoint.user, endpoint.password, realm, nonce, "PLAY", descUri
                    )
                }
                sendRtspRequest(output, "PLAY", descUri, cseq++, playHeaders)
                Log.i(TAG, "PLAY sent (session=$sessionId, range=$rangeHeader)")

                // 4. Read interleaved RTP stream and decode directly via MediaCodec
                val isHevc = videoInfo.mimeType == MediaFormat.MIMETYPE_VIDEO_HEVC
                val decoderState = DecoderState(
                    handle = handle,
                    surface = surface,
                    mimeType = videoInfo.mimeType,
                    isHevc = isHevc,
                    recorderLock = recorderLock,
                    getRecordingFile = { recordingFile },
                    getActiveMuxer = { activeMuxer },
                    setActiveMuxer = { activeMuxer = it },
                    getVideoSize = { lastVideoWidth to lastVideoHeight },
                    onFirstFrame = {
                        hadLiveFrames = true
                        attempt = 0
                        emitState(handle, StreamState.LIVE, null)
                    },
                    onSize = { w, h -> emitVideoSize(handle, w, h) },
                    onFps = { fps -> emitFps(handle, fps) }
                )

                // Seed parameter sets from SDP if provided
                videoInfo.vps?.let { decoderState.onNal(it, 0L) }
                videoInfo.sps?.let { decoderState.onNal(it, 0L) }
                videoInfo.pps?.let { decoderState.onNal(it, 0L) }

                val fuBuffer = ByteArrayOutputStream(64 * 1024)
                var fuActive = false
                var lastKeepAliveMs = SystemClock.elapsedRealtime()
                var baseRtpTs: Long = -1L
                var lastRtpTs: Long = 0L
                var wrappedPtsUs: Long = 0L
                var rtpPackets = 0L

                while (handle.running.get() && generation.get() == handle.id) {
                    val nowMs = SystemClock.elapsedRealtime()
                    if (nowMs - lastKeepAliveMs >= KEEP_ALIVE_INTERVAL_MS) {
                        val optHeaders = mutableMapOf("Session" to sessionId)
                        if (realm != null && nonce != null) {
                            optHeaders["Authorization"] = buildDigestAuth(
                                endpoint.user, endpoint.password, realm, nonce, "OPTIONS", descUri
                            )
                        }
                        sendRtspRequest(output, "OPTIONS", descUri, cseq++, optHeaders)
                        lastKeepAliveMs = nowMs
                    }

                    val firstByte = input.read()
                    if (firstByte == -1) {
                        throw EOFException("RTSP stream ended by camera")
                    }

                    when (firstByte) {
                        '$'.code -> {
                            val ch = readByteExact(input)
                            val lenHi = readByteExact(input)
                            val lenLo = readByteExact(input)
                            val packetLen = (lenHi shl 8) or lenLo
                            val packet = readExact(input, packetLen)

                            if (packetLen < 12) continue

                            val b0 = packet[0].toInt() and 0xFF
                            val hasPadding = (b0 and 0x20) != 0
                            val hasExt = (b0 and 0x10) != 0
                            val csrcCount = b0 and 0x0F

                            var offset = 12 + csrcCount * 4
                            if (offset > packetLen) continue
                            if (hasExt) {
                                if (offset + 4 > packetLen) continue
                                val extWords = ((packet[offset + 2].toInt() and 0xFF) shl 8) or
                                    (packet[offset + 3].toInt() and 0xFF)
                                offset += 4 + extWords * 4
                            }

                            var endOffset = packetLen
                            if (hasPadding) {
                                val padLen = packet[packetLen - 1].toInt() and 0xFF
                                if (padLen in 1..(endOffset - offset)) {
                                    endOffset -= padLen
                                }
                            }

                            if (ch == audioChannel && activeAudioInfo != null) {
                                if (endOffset > offset) {
                                    val pt = packet[1].toInt() and 0x7F
                                    if (pt == activeAudioInfo.payloadType || pt == 8 || pt == 0) {
                                        val isAlaw = if (pt == 8) true else if (pt == 0) false else activeAudioInfo.encoding == "PCMA"
                                        audioPlayer?.writeRtpPayload(
                                            packet = packet,
                                            offset = offset,
                                            length = endOffset - offset,
                                            isAlaw = isAlaw,
                                            enabled = audioEnabled
                                        )
                                    }
                                }
                                continue
                            }

                            if (ch != videoChannel) continue
                            rtpPackets++
                            if (endOffset - offset < 2) continue

                            val rtpTs = ((packet[4].toLong() and 0xFF) shl 24) or
                                ((packet[5].toLong() and 0xFF) shl 16) or
                                ((packet[6].toLong() and 0xFF) shl 8) or
                                (packet[7].toLong() and 0xFF)
                            val ptsUs = if (baseRtpTs < 0L) {
                                baseRtpTs = rtpTs
                                lastRtpTs = rtpTs
                                0L
                            } else {
                                var delta = rtpTs - lastRtpTs
                                if (delta < -0x8000_0000L) delta += 0x1_0000_0000L
                                if (delta > 0) {
                                    wrappedPtsUs += (delta * 1_000_000L) / 90_000L
                                    lastRtpTs = rtpTs
                                }
                                wrappedPtsUs
                            }

                            if (isHevc) {
                                val p0 = packet[offset].toInt() and 0xFF
                                val p1 = packet[offset + 1].toInt() and 0xFF
                                val nalType = (p0 shr 1) and 0x3F
                                when (nalType) {
                                    48 -> { // AP (Aggregation Packet)
                                        var p = offset + 2
                                        while (p + 2 <= endOffset) {
                                            val nLen = ((packet[p].toInt() and 0xFF) shl 8) or
                                                (packet[p + 1].toInt() and 0xFF)
                                            p += 2
                                            if (nLen > 0 && p + nLen <= endOffset) {
                                                val nal = packet.copyOfRange(p, p + nLen)
                                                decoderState.onNal(nal, ptsUs)
                                            }
                                            p += nLen
                                        }
                                    }
                                    49 -> { // FU (Fragmentation Unit)
                                        if (endOffset - offset < 3) continue
                                        val fuHdr = packet[offset + 2].toInt() and 0xFF
                                        val isStart = (fuHdr and 0x80) != 0
                                        val isEnd = (fuHdr and 0x40) != 0
                                        val fuType = fuHdr and 0x3F
                                        if (isStart) {
                                            fuBuffer.reset()
                                            val reconstructed0 = (p0 and 0x81) or (fuType shl 1)
                                            fuBuffer.write(reconstructed0)
                                            fuBuffer.write(p1)
                                            fuBuffer.write(packet, offset + 3, endOffset - offset - 3)
                                            fuActive = true
                                        } else if (fuActive) {
                                            fuBuffer.write(packet, offset + 3, endOffset - offset - 3)
                                        }
                                        if (isEnd && fuActive) {
                                            val nal = fuBuffer.toByteArray()
                                            fuBuffer.reset()
                                            fuActive = false
                                            decoderState.onNal(nal, ptsUs)
                                        }
                                    }
                                    else -> {
                                        val nal = packet.copyOfRange(offset, endOffset)
                                        decoderState.onNal(nal, ptsUs)
                                    }
                                }
                            } else {
                                // Basic H.264 depacketization (RFC 6184)
                                val p0 = packet[offset].toInt() and 0xFF
                                val nalType = p0 and 0x1F
                                when (nalType) {
                                    24 -> { // STAP-A
                                        var p = offset + 1
                                        while (p + 2 <= endOffset) {
                                            val nLen = ((packet[p].toInt() and 0xFF) shl 8) or
                                                (packet[p + 1].toInt() and 0xFF)
                                            p += 2
                                            if (nLen > 0 && p + nLen <= endOffset) {
                                                val nal = packet.copyOfRange(p, p + nLen)
                                                decoderState.onNal(nal, ptsUs)
                                            }
                                            p += nLen
                                        }
                                    }
                                    28 -> { // FU-A
                                        if (endOffset - offset < 2) continue
                                        val fuHdr = packet[offset + 1].toInt() and 0xFF
                                        val isStart = (fuHdr and 0x80) != 0
                                        val isEnd = (fuHdr and 0x40) != 0
                                        val fuType = fuHdr and 0x1F
                                        if (isStart) {
                                            fuBuffer.reset()
                                            fuBuffer.write((p0 and 0xE0) or fuType)
                                            fuBuffer.write(packet, offset + 2, endOffset - offset - 2)
                                            fuActive = true
                                        } else if (fuActive) {
                                            fuBuffer.write(packet, offset + 2, endOffset - offset - 2)
                                        }
                                        if (isEnd && fuActive) {
                                            val nal = fuBuffer.toByteArray()
                                            fuBuffer.reset()
                                            fuActive = false
                                            decoderState.onNal(nal, ptsUs)
                                        }
                                    }
                                    else -> {
                                        val nal = packet.copyOfRange(offset, endOffset)
                                        decoderState.onNal(nal, ptsUs)
                                    }
                                }
                            }
                        }

                        'R'.code -> {
                            val resp = readRtspResponseAfterFirstByte(input, 'R'.code)
                            if (resp.statusLine.startsWith("RTSP/")) {
                                Log.d(TAG, "RTSP inline response: ${resp.statusLine}")
                                if (resp.statusCode >= 400 && rtpPackets == 0L) {
                                    throw IOException("PLAY failed: ${resp.statusLine}")
                                }
                            }
                        }

                        else -> {
                            // Ignore stray bytes while resyncing to next '$' or 'R'
                        }
                    }

                    codec = decoderState.codec
                }

                decoderState.release()
            } catch (e: Exception) {
                if (!handle.running.get() || generation.get() != handle.id) {
                    Log.i(TAG, "Stream stopped cleanly")
                } else {
                    attempt++
                    val errMsg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    Log.w(TAG, "Stream error (attempt $attempt, hadLive=$hadLiveFrames): $errMsg", e)
                    emitFps(handle, 0)
                    emitAudioTrack(handle, false, null)
                    emitState(handle, StreamState.RECONNECTING, "Reconnecting #$attempt: $errMsg")
                }
            } finally {
                audioPlayer?.release()
                audioPlayer = null
                try {
                    codec?.stop()
                } catch (_: Exception) {
                }
                try {
                    codec?.release()
                } catch (_: Exception) {
                }
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                if (handle.socket === socket) {
                    handle.socket = null
                }
            }

            if (handle.running.get() && generation.get() == handle.id) {
                val delayMs = backoffs[minOf(attempt - 1, backoffs.size - 1).coerceAtLeast(0)]
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private class DecoderState(
        private val handle: SessionHandle,
        private val surface: Surface,
        private val mimeType: String,
        private val isHevc: Boolean,
        private val recorderLock: Any,
        private val getRecordingFile: () -> File?,
        private val getActiveMuxer: () -> MuxerSession?,
        private val setActiveMuxer: (MuxerSession?) -> Unit,
        private val getVideoSize: () -> Pair<Int, Int>,
        private val onFirstFrame: () -> Unit,
        private val onSize: (Int, Int) -> Unit,
        private val onFps: (Int) -> Unit
    ) {
        var codec: MediaCodec? = null
            private set

        private var vps: ByteArray? = null
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var cachedParamSets: ByteArray? = null
        private var videoWidth = 0
        private var videoHeight = 0
        private var waitingForKeyframe = true
        private var firstFrameReported = false
        private val bufferInfo = MediaCodec.BufferInfo()
        private var frameCount = 0
        private var fpsWindowStartMs = SystemClock.elapsedRealtime()

        private fun updateParamSets() {
            val s = sps ?: return
            val p = pps ?: return
            val out = ByteArrayOutputStream()
            if (isHevc) {
                val v = vps ?: return
                out.write(START_CODE)
                out.write(v)
            }
            out.write(START_CODE)
            out.write(s)
            out.write(START_CODE)
            out.write(p)
            cachedParamSets = out.toByteArray()
        }

        private fun recordIfActive(nal: ByteArray, ptsUs: Long, isKeyFrame: Boolean, isConfigNal: Boolean) {
            if (isConfigNal) return
            synchronized(recorderLock) {
                val targetFile = getRecordingFile() ?: return
                var mux = getActiveMuxer()
                if (mux == null) {
                    val csd = cachedParamSets ?: return
                    val (fallbackW, fallbackH) = getVideoSize()
                    val w = if (videoWidth > 0) videoWidth else fallbackW
                    val h = if (videoHeight > 0) videoHeight else fallbackH
                    val created = MuxerSession(
                        file = targetFile,
                        mimeType = mimeType,
                        isHevc = isHevc,
                        width = w,
                        height = h,
                        csd = csd
                    )
                    if (created.start()) {
                        setActiveMuxer(created)
                        mux = created
                    } else {
                        return
                    }
                }
                mux.writeNal(nal, ptsUs, isKeyFrame, cachedParamSets)
            }
        }

        fun onNal(nal: ByteArray, ptsUs: Long) {
            if (nal.isEmpty()) return

            if (isHevc) {
                val nalType = (nal[0].toInt() and 0xFF shr 1) and 0x3F
                when (nalType) {
                    32 -> {
                        vps = nal
                        updateParamSets()
                        maybeInitCodec()
                    }
                    33 -> {
                        sps = nal
                        updateParamSets()
                        maybeInitCodec()
                    }
                    34 -> {
                        pps = nal
                        updateParamSets()
                        maybeInitCodec()
                    }
                }

                val dec = codec ?: return
                val isKey = nalType in 19..21
                val isConfig = nalType in 32..34
                if (waitingForKeyframe) {
                    if (isKey) { // IDR_W_RADL, IDR_N_LP, CRA_NUT
                        waitingForKeyframe = false
                        Log.i(TAG, "Got HEVC keyframe (type=$nalType), starting render")
                    } else if (!isConfig) {
                        return
                    }
                }

                recordIfActive(nal, ptsUs, isKeyFrame = isKey, isConfigNal = isConfig)

                val flags = if (isConfig) {
                    MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                } else if (isKey) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                feedDecoder(dec, nal, ptsUs, flags)
            } else {
                val nalType = nal[0].toInt() and 0x1F
                when (nalType) {
                    7 -> {
                        sps = nal
                        updateParamSets()
                        maybeInitCodec()
                    }
                    8 -> {
                        pps = nal
                        updateParamSets()
                        maybeInitCodec()
                    }
                }

                val dec = codec ?: return
                val isKey = nalType == 5
                val isConfig = nalType == 7 || nalType == 8
                if (waitingForKeyframe) {
                    if (isKey) { // IDR
                        waitingForKeyframe = false
                        Log.i(TAG, "Got H264 keyframe, starting render")
                    } else if (!isConfig) {
                        return
                    }
                }

                recordIfActive(nal, ptsUs, isKeyFrame = isKey, isConfigNal = isConfig)

                val flags = when {
                    isConfig -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    isKey -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                    else -> 0
                }
                feedDecoder(dec, nal, ptsUs, flags)
            }
        }

        private fun maybeInitCodec() {
            if (codec != null || !surface.isValid) return
            val s = sps ?: return
            val p = pps ?: return
            val csd = ByteArrayOutputStream()
            if (isHevc) {
                val v = vps ?: return
                csd.write(START_CODE)
                csd.write(v)
            }
            csd.write(START_CODE)
            csd.write(s)
            csd.write(START_CODE)
            csd.write(p)

            val format = MediaFormat.createVideoFormat(mimeType, DEFAULT_WIDTH, DEFAULT_HEIGHT)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd.toByteArray()))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                } catch (_: Exception) {
                }
            }

            val dec = MediaCodec.createDecoderByType(mimeType)
            dec.configure(format, surface, null, 0)
            dec.start()
            codec = dec
            Log.i(TAG, "MediaCodec started for $mimeType (csd=${csd.size()} bytes)")
        }

        private fun feedDecoder(dec: MediaCodec, nal: ByteArray, ptsUs: Long, flags: Int) {
            drainOutputs(dec)

            var inputIndex = dec.dequeueInputBuffer(4_000L)
            if (inputIndex < 0) {
                drainOutputs(dec)
                inputIndex = dec.dequeueInputBuffer(4_000L)
            }
            if (inputIndex >= 0) {
                val buf = dec.getInputBuffer(inputIndex) ?: return
                buf.clear()
                val needed = START_CODE.size + nal.size
                if (buf.capacity() < needed) {
                    Log.w(TAG, "NAL larger than input buffer (${needed} > ${buf.capacity()}), dropping")
                    dec.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                    return
                }
                buf.put(START_CODE)
                buf.put(nal)
                dec.queueInputBuffer(inputIndex, 0, needed, ptsUs, flags)
            } else {
                Log.w(TAG, "Dropped NAL: no MediaCodec input buffer available")
            }

            drainOutputs(dec)
        }

        private fun drainOutputs(dec: MediaCodec) {
            var pendingIndex = -1
            var pendingHasData = false

            while (handle.running.get()) {
                val outIndex = dec.dequeueOutputBuffer(bufferInfo, 0L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = dec.outputFormat
                        val width = readFormatWidth(fmt)
                        val height = readFormatHeight(fmt)
                        Log.i(TAG, "MediaCodec output format changed: ${width}x${height}")
                        if (width > 0 && height > 0) {
                            videoWidth = width
                            videoHeight = height
                            onSize(width, height)
                        }
                    }
                    outIndex >= 0 -> {
                        // Drop stale queued frame if a newer decoded frame is already ready.
                        if (pendingIndex >= 0) {
                            dec.releaseOutputBuffer(pendingIndex, false)
                        }
                        pendingIndex = outIndex
                        pendingHasData = bufferInfo.size > 0
                    }
                    else -> break
                }
            }

            if (pendingIndex >= 0) {
                val render = surface.isValid && pendingHasData
                dec.releaseOutputBuffer(pendingIndex, render)
                if (render) {
                    if (!firstFrameReported) {
                        firstFrameReported = true
                        onFirstFrame()
                    }
                    frameCount++
                    val now = SystemClock.elapsedRealtime()
                    val elapsed = now - fpsWindowStartMs
                    if (elapsed >= 1000L) {
                        val fps = ((frameCount * 1000L) / elapsed).toInt()
                        onFps(fps)
                        frameCount = 0
                        fpsWindowStartMs = now
                    }
                }
            }
        }

        fun release() {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            codec = null
        }

        private fun readFormatWidth(fmt: MediaFormat): Int {
            return if (
                fmt.containsKey("crop-left") &&
                fmt.containsKey("crop-right")
            ) {
                fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
            } else if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                fmt.getInteger(MediaFormat.KEY_WIDTH)
            } else {
                0
            }
        }

        private fun readFormatHeight(fmt: MediaFormat): Int {
            return if (
                fmt.containsKey("crop-top") &&
                fmt.containsKey("crop-bottom")
            ) {
                fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
            } else if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                fmt.getInteger(MediaFormat.KEY_HEIGHT)
            } else {
                0
            }
        }
    }

    private class G711AudioPlayer(
        val encoding: String,
        private val sampleRate: Int,
        private val channels: Int
    ) {
        private var track: AudioTrack? = null
        private var pcmBuffer = ShortArray(640)
        private var wasEnabled = false

        fun start(): Boolean {
            return try {
                val channelMask = if (channels >= 2) {
                    AudioFormat.CHANNEL_OUT_STEREO
                } else {
                    AudioFormat.CHANNEL_OUT_MONO
                }
                val minBufBytes = AudioTrack.getMinBufferSize(
                    sampleRate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBufBytes <= 0) {
                    Log.w(TAG, "AudioTrack invalid minBufferSize=$minBufBytes for $sampleRate Hz")
                    return false
                }
                val targetBytes = maxOf(minBufBytes, (sampleRate / 10) * 2 * channels.coerceAtLeast(1))
                val audioTrack = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setBufferSizeInBytes(targetBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                audioTrack.play()
                track = audioTrack
                wasEnabled = true
                Log.i(TAG, "AudioTrack started: $encoding ${sampleRate}Hz ch=$channels buf=${targetBytes}B")
                true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start AudioTrack: ${e.message}", e)
                false
            }
        }

        fun writeRtpPayload(packet: ByteArray, offset: Int, length: Int, isAlaw: Boolean, enabled: Boolean) {
            val t = track ?: return
            if (!enabled) {
                if (wasEnabled) {
                    try {
                        t.pause()
                        t.flush()
                    } catch (_: Exception) {
                    }
                    wasEnabled = false
                }
                return
            }
            if (!wasEnabled) {
                try {
                    t.play()
                } catch (_: Exception) {
                }
                wasEnabled = true
            }
            if (pcmBuffer.size < length) {
                pcmBuffer = ShortArray(length)
            }
            val table = if (isAlaw) ALAW_TO_PCM else ULAW_TO_PCM
            for (i in 0 until length) {
                pcmBuffer[i] = table[packet[offset + i].toInt() and 0xFF]
            }
            try {
                t.write(pcmBuffer, 0, length, AudioTrack.WRITE_NON_BLOCKING)
            } catch (_: Exception) {
            }
        }

        fun release() {
            val t = track ?: return
            track = null
            try {
                t.pause()
                t.flush()
                t.stop()
            } catch (_: Exception) {
            }
            try {
                t.release()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "HomeCamRtsp"
        private const val CONNECT_TIMEOUT_MS = 6000
        private const val READ_TIMEOUT_MS = 8000
        private const val KEEP_ALIVE_INTERVAL_MS = 25_000L
        private const val DEFAULT_WIDTH = 1920
        private const val DEFAULT_HEIGHT = 1080
        private val START_CODE = byteArrayOf(0, 0, 0, 1)
        private val REALM_PATTERN = Pattern.compile("realm=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE)
        private val NONCE_PATTERN = Pattern.compile("nonce=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE)
        private val INTERLEAVED_PATTERN = Pattern.compile("interleaved=(\\d+)(?:-(\\d+))?", Pattern.CASE_INSENSITIVE)
        private val ALAW_TO_PCM = ShortArray(256) { decodeAlawSample(it) }
        private val ULAW_TO_PCM = ShortArray(256) { decodeUlawSample(it) }

        private fun decodeAlawSample(aVal: Int): Short {
            val v = (aVal xor 0x55) and 0xFF
            var t = (v and 0x0F) shl 4
            val seg = (v and 0x70) ushr 4
            when (seg) {
                0 -> t += 8
                1 -> t += 0x108
                else -> {
                    t += 0x108
                    t = t shl (seg - 1)
                }
            }
            return (if ((v and 0x80) != 0) t else -t).toShort()
        }

        private fun decodeUlawSample(uVal: Int): Short {
            val v = uVal.inv() and 0xFF
            var t = (((v and 0x0F) shl 3) + 0x84) shl ((v and 0x70) ushr 4)
            t -= 0x84
            return (if ((v and 0x80) != 0) -t else t).toShort()
        }

        private fun parseInterleavedRtpChannel(transport: String?): Int? {
            if (transport.isNullOrBlank()) return null
            val m = INTERLEAVED_PATTERN.matcher(transport)
            return if (m.find()) m.group(1)?.toIntOrNull() else null
        }

        private fun parseRtspUrl(raw: String): RtspEndpoint {
            if (!raw.startsWith("rtsp://", ignoreCase = true)) {
                throw IllegalArgumentException("URL must start with rtsp://")
            }
            val withoutScheme = raw.substring(7)
            val slashIdx = withoutScheme.indexOf('/')
            val authority = if (slashIdx >= 0) withoutScheme.substring(0, slashIdx) else withoutScheme
            val path = if (slashIdx >= 0) withoutScheme.substring(slashIdx) else "/"

            val atIdx = authority.lastIndexOf('@')
            val hostPort: String
            var user = ""
            var pass = ""
            if (atIdx >= 0) {
                val userInfo = authority.substring(0, atIdx)
                hostPort = authority.substring(atIdx + 1)
                val colonIdx = userInfo.indexOf(':')
                if (colonIdx >= 0) {
                    user = urlDecode(userInfo.substring(0, colonIdx))
                    pass = urlDecode(userInfo.substring(colonIdx + 1))
                } else {
                    user = urlDecode(userInfo)
                }
            } else {
                hostPort = authority
            }

            if (hostPort.isBlank()) {
                throw IllegalArgumentException("Missing host")
            }

            val host: String
            val port: Int
            if (hostPort.startsWith("[")) {
                val closeBracket = hostPort.indexOf(']')
                if (closeBracket < 0) {
                    throw IllegalArgumentException("Unclosed IPv6 bracket in host")
                }
                host = hostPort.substring(1, closeBracket)
                val remainder = hostPort.substring(closeBracket + 1)
                port = if (remainder.startsWith(":")) {
                    remainder.substring(1).toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid port")
                } else if (remainder.isEmpty()) {
                    554
                } else {
                    throw IllegalArgumentException("Invalid host/port syntax")
                }
            } else {
                val portColon = hostPort.lastIndexOf(':')
                if (portColon > 0) {
                    host = hostPort.substring(0, portColon)
                    port = hostPort.substring(portColon + 1).toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid port")
                } else {
                    host = hostPort
                    port = 554
                }
            }

            return RtspEndpoint(
                host = host,
                port = port,
                path = if (path.startsWith('/')) path else "/$path",
                user = user,
                password = pass
            )
        }

        private fun urlDecode(value: String): String {
            return try {
                URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
            } catch (_: Exception) {
                value
            }
        }

        private fun md5Hex(value: String): String {
            val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        private fun parseDigestChallenge(header: String?): Pair<String?, String?> {
            if (header.isNullOrBlank()) return null to null
            val realmMatcher = REALM_PATTERN.matcher(header)
            val nonceMatcher = NONCE_PATTERN.matcher(header)
            val realm = if (realmMatcher.find()) realmMatcher.group(1) else null
            val nonce = if (nonceMatcher.find()) nonceMatcher.group(1) else null
            return realm to nonce
        }

        private fun buildDigestAuth(
            user: String,
            password: String,
            realm: String,
            nonce: String,
            method: String,
            uri: String
        ): String {
            val ha1 = md5Hex("$user:$realm:$password")
            val ha2 = md5Hex("$method:$uri")
            val response = md5Hex("$ha1:$nonce:$ha2")
            return "Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\", response=\"$response\""
        }

        private fun sendRtspRequest(
            output: OutputStream,
            method: String,
            uri: String,
            cseq: Int,
            headers: Map<String, String> = emptyMap()
        ) {
            val sb = StringBuilder()
            sb.append(method).append(' ').append(uri).append(" RTSP/1.0\r\n")
            sb.append("CSeq: ").append(cseq).append("\r\n")
            sb.append("User-Agent: HomeCamAndroid/1.0\r\n")
            for ((k, v) in headers) {
                sb.append(k).append(": ").append(v).append("\r\n")
            }
            sb.append("\r\n")
            output.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
            output.flush()
        }

        private fun readRtspResponse(input: BufferedInputStream): RtspResponse {
            val first = readByteExact(input)
            return readRtspResponseAfterFirstByte(input, first)
        }

        private fun readRtspResponseAfterFirstByte(input: BufferedInputStream, firstByte: Int): RtspResponse {
            val headerBytes = ByteArrayOutputStream(512)
            headerBytes.write(firstByte)
            var matched = 0
            while (headerBytes.size() < 16_384) {
                val b = readByteExact(input)
                headerBytes.write(b)
                matched = when {
                    matched == 0 && b == '\r'.code -> 1
                    matched == 1 && b == '\n'.code -> 2
                    matched == 2 && b == '\r'.code -> 3
                    matched == 3 && b == '\n'.code -> 4
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (matched == 4) break
            }

            val headerText = headerBytes.toString(StandardCharsets.UTF_8.name())
            val lines = headerText.split("\r\n")
            val statusLine = lines.firstOrNull().orEmpty().trim()
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (contentLength in 1..65_536) readExact(input, contentLength) else ByteArray(0)
            return RtspResponse(statusLine, statusCode, headers, body)
        }

        private fun parseSdpMedia(sdp: String, baseUri: String): SdpMediaInfo {
            var section = "" // "video" or "audio"
            var mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC
            var videoControl: String? = null
            var vps: ByteArray? = null
            var sps: ByteArray? = null
            var pps: ByteArray? = null

            var audioPt = -1
            var audioControl: String? = null
            var audioEncoding: String? = null
            var audioSampleRate = 8000
            var audioChannels = 1

            for (rawLine in sdp.lines()) {
                val line = rawLine.trim()
                when {
                    line.startsWith("m=video") -> section = "video"
                    line.startsWith("m=audio") -> {
                        section = "audio"
                        val parts = line.split(Regex("\\s+"))
                        if (parts.size >= 4) {
                            audioPt = parts[3].toIntOrNull() ?: -1
                            when (audioPt) {
                                8 -> {
                                    audioEncoding = "PCMA"
                                    audioSampleRate = 8000
                                    audioChannels = 1
                                }
                                0 -> {
                                    audioEncoding = "PCMU"
                                    audioSampleRate = 8000
                                    audioChannels = 1
                                }
                            }
                        }
                    }
                    line.startsWith("m=") -> section = ""
                    section == "video" && line.startsWith("a=rtpmap:") -> {
                        val upper = line.uppercase(Locale.ROOT)
                        if (upper.contains("H265/") || upper.contains("HEVC/")) {
                            mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC
                        } else if (upper.contains("H264/") || upper.contains("AVC/")) {
                            mimeType = MediaFormat.MIMETYPE_VIDEO_AVC
                        }
                    }
                    section == "video" && line.startsWith("a=control:") -> {
                        videoControl = line.substringAfter("a=control:").trim()
                    }
                    section == "video" && line.startsWith("a=fmtp:") -> {
                        if (mimeType == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                            vps = extractSdpBase64Param(line, "sprop-vps=")
                            sps = extractSdpBase64Param(line, "sprop-sps=")
                            pps = extractSdpBase64Param(line, "sprop-pps=")
                        } else {
                            val pair = extractSdpBase64ParamRaw(line, "sprop-parameter-sets=")
                            if (pair != null) {
                                val parts = pair.split(',')
                                if (parts.isNotEmpty()) sps = safeBase64Decode(parts[0])
                                if (parts.size > 1) pps = safeBase64Decode(parts[1])
                            }
                        }
                    }
                    section == "audio" && line.startsWith("a=rtpmap:") -> {
                        val body = line.substringAfter("a=rtpmap:").trim()
                        val spaceIdx = body.indexOf(' ')
                        if (spaceIdx > 0) {
                            val pt = body.substring(0, spaceIdx).toIntOrNull()
                            val spec = body.substring(spaceIdx + 1).trim()
                            val parts = spec.split('/')
                            val enc = parts.getOrNull(0)?.uppercase(Locale.ROOT)
                            val rate = parts.getOrNull(1)?.toIntOrNull() ?: 8000
                            val ch = parts.getOrNull(2)?.toIntOrNull() ?: 1
                            if (enc == "PCMA" || enc == "PCMU") {
                                if (audioPt < 0 || pt == audioPt || audioEncoding == null) {
                                    audioPt = pt ?: audioPt
                                    audioEncoding = enc
                                    audioSampleRate = rate.coerceIn(8000, 48000)
                                    audioChannels = ch.coerceIn(1, 2)
                                }
                            }
                        }
                    }
                    section == "audio" && line.startsWith("a=control:") -> {
                        audioControl = line.substringAfter("a=control:").trim()
                    }
                }
            }

            val resolvedVideoControl = resolveControlUri(baseUri, videoControl, "track1")
            val videoInfo = SdpVideoInfo(
                mimeType = mimeType,
                controlUri = resolvedVideoControl,
                sps = sps,
                pps = pps,
                vps = vps
            )
            val audioInfo = if (audioEncoding != null && audioPt >= 0) {
                SdpAudioInfo(
                    encoding = audioEncoding,
                    payloadType = audioPt,
                    sampleRate = audioSampleRate,
                    channels = audioChannels,
                    controlUri = resolveControlUri(baseUri, audioControl, "track2")
                )
            } else {
                null
            }
            return SdpMediaInfo(video = videoInfo, audio = audioInfo)
        }

        private fun resolveControlUri(baseUri: String, control: String?, fallbackTrack: String): String {
            return when {
                control.isNullOrBlank() || control == "*" -> "$baseUri/$fallbackTrack"
                control.startsWith("rtsp://", ignoreCase = true) -> control
                else -> "${baseUri.trimEnd('/')}/${control.trimStart('/')}"
            }
        }

        private fun extractSdpBase64Param(fmtp: String, key: String): ByteArray? {
            return extractSdpBase64ParamRaw(fmtp, key)?.let { safeBase64Decode(it) }
        }

        private fun extractSdpBase64ParamRaw(fmtp: String, key: String): String? {
            val idx = fmtp.indexOf(key, ignoreCase = true)
            if (idx < 0) return null
            val start = idx + key.length
            val end = fmtp.indexOf(';', start)
            return (if (end >= 0) fmtp.substring(start, end) else fmtp.substring(start)).trim()
        }

        private fun safeBase64Decode(b64: String): ByteArray? {
            return try {
                android.util.Base64.decode(b64.trim(), android.util.Base64.DEFAULT)
            } catch (_: Exception) {
                null
            }
        }

        private fun readByteExact(input: BufferedInputStream): Int {
            val b = input.read()
            if (b == -1) throw EOFException("Unexpected end of RTSP stream")
            return b
        }

        private fun readExact(input: BufferedInputStream, count: Int): ByteArray {
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(out, offset, count - offset)
                if (read == -1) throw EOFException("Unexpected EOF while reading $count bytes")
                offset += read
            }
            return out
        }
    }
}
