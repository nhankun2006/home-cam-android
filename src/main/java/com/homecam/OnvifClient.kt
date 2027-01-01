package com.homecam

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.EOFException
import java.io.IOException
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class OnvifConfig(
    val host: String,
    val port: Int = 5000,
    val user: String,
    val password: String
) {
    val deviceServiceUrl: String
        get() = "http://$host:$port/onvif/device_service"

    companion object {
        fun fromRtspUrl(rtspUrl: String, onvifPort: Int = 5000): OnvifConfig? {
            val raw = rtspUrl.trim()
            if (!raw.startsWith("rtsp://", ignoreCase = true)) return null
            val withoutScheme = raw.substring(7)
            val slashIdx = withoutScheme.indexOf('/')
            val authority = if (slashIdx >= 0) withoutScheme.substring(0, slashIdx) else withoutScheme
            val atIdx = authority.lastIndexOf('@')
            val hostPort: String
            var user = "admin"
            var pass = ""
            if (atIdx >= 0) {
                val userInfo = authority.substring(0, atIdx)
                hostPort = authority.substring(atIdx + 1)
                val colonIdx = userInfo.indexOf(':')
                if (colonIdx >= 0) {
                    user = decodePart(userInfo.substring(0, colonIdx))
                    pass = decodePart(userInfo.substring(colonIdx + 1))
                } else {
                    user = decodePart(userInfo)
                }
            } else {
                hostPort = authority
            }
            if (hostPort.isBlank()) return null
            val portColon = hostPort.lastIndexOf(':')
            val host = if (portColon > 0 && !hostPort.contains(']')) {
                hostPort.substring(0, portColon)
            } else {
                hostPort
            }
            if (host.isBlank()) return null
            return OnvifConfig(host = host, port = onvifPort.coerceIn(1, 65535), user = user, password = pass)
        }

        private fun decodePart(value: String): String = try {
            URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            value
        }
    }
}

data class OnvifDeviceInfo(
    val manufacturer: String,
    val model: String,
    val firmwareVersion: String,
    val serialNumber: String,
    val hardwareId: String
)

data class OnvifProfile(
    val token: String,
    val name: String,
    val hasPtz: Boolean
)

data class OnvifPreset(
    val token: String,
    val name: String
)

data class OnvifRecording(
    val token: String,
    val sourceName: String,
    val earliestTime: String,
    val latestTime: String,
    val replayUri: String? = null
)

data class OnvifEventItem(
    val timestamp: String,
    val topic: String,
    val message: String
)

data class OnvifCapabilities(
    val mediaXAddr: String? = null,
    val ptzXAddr: String? = null,
    val eventsXAddr: String? = null,
    val recordingXAddr: String? = null,
    val searchXAddr: String? = null,
    val replayXAddr: String? = null
)

sealed class OnvifResult<out T> {
    data class Ok<T>(val data: T) : OnvifResult<T>()
    data class Unsupported(val reason: String) : OnvifResult<Nothing>()
    data class Error(val reason: String) : OnvifResult<Nothing>()
}

class OnvifClient(private val config: OnvifConfig) {

    @Volatile
    private var cachedCaps: OnvifCapabilities? = null

    @Volatile
    private var workingUrl: String? = null

    @Volatile
    private var ptzStopSupported: Boolean = true

    private fun candidateUrls(preferred: String?): List<String> {
        val urls = LinkedHashSet<String>()
        workingUrl?.let { urls.add(it) }
        urls.add(config.deviceServiceUrl)
        if (!preferred.isNullOrBlank() && preferred.contains(config.host)) {
            urls.add(preferred)
        }
        return urls.toList()
    }

    suspend fun getDeviceInfo(): OnvifResult<OnvifDeviceInfo> = withContext(Dispatchers.IO) {
        val body = "<tds:GetDeviceInformation/>"
        when (val res = callSoap(candidateUrls(null), body, "http://www.onvif.org/ver10/device/wsdl/GetDeviceInformation")) {
            is OnvifResult.Ok -> {
                val info = OnvifDeviceInfo(
                    manufacturer = extractTagText(res.data, "Manufacturer"),
                    model = extractTagText(res.data, "Model"),
                    firmwareVersion = extractTagText(res.data, "FirmwareVersion"),
                    serialNumber = extractTagText(res.data, "SerialNumber"),
                    hardwareId = extractTagText(res.data, "HardwareId")
                )
                Log.i(TAG, "DeviceInfo: ${info.manufacturer} ${info.model} fw=${info.firmwareVersion}")
                OnvifResult.Ok(info)
            }
            is OnvifResult.Unsupported -> res
            is OnvifResult.Error -> res
        }
    }

    suspend fun getCapabilities(): OnvifResult<OnvifCapabilities> = withContext(Dispatchers.IO) {
        val body = "<tds:GetCapabilities><tds:Category>All</tds:Category></tds:GetCapabilities>"
        when (val res = callSoap(candidateUrls(null), body, "http://www.onvif.org/ver10/device/wsdl/GetCapabilities")) {
            is OnvifResult.Ok -> {
                val caps = parseCapabilities(res.data)
                cachedCaps = caps
                Log.i(TAG, "Capabilities: media=${caps.mediaXAddr}, ptz=${caps.ptzXAddr}, events=${caps.eventsXAddr}, rec=${caps.recordingXAddr}")
                OnvifResult.Ok(caps)
            }
            is OnvifResult.Unsupported -> res
            is OnvifResult.Error -> res
        }
    }

    suspend fun getProfiles(): OnvifResult<List<OnvifProfile>> = withContext(Dispatchers.IO) {
        val body = "<trt:GetProfiles/>"
        val urls = candidateUrls(cachedCaps?.mediaXAddr)
        when (val res = callSoap(urls, body, "http://www.onvif.org/ver10/media/wsdl/GetProfiles")) {
            is OnvifResult.Ok -> {
                val profiles = parseProfiles(res.data)
                Log.i(TAG, "Profiles (${profiles.size}): ${profiles.joinToString { "${it.token}(ptz=${it.hasPtz})" }}")
                OnvifResult.Ok(profiles)
            }
            is OnvifResult.Unsupported -> res
            is OnvifResult.Error -> res
        }
    }

    suspend fun getStreamUri(profileToken: String): OnvifResult<String> = withContext(Dispatchers.IO) {
        val safeToken = escapeXml(profileToken)
        val body = """
            <trt:GetStreamUri>
              <trt:StreamSetup>
                <tt:Stream>RTP-Unicast</tt:Stream>
                <tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport>
              </trt:StreamSetup>
              <trt:ProfileToken>$safeToken</trt:ProfileToken>
            </trt:GetStreamUri>
        """.trimIndent()
        val urls = candidateUrls(cachedCaps?.mediaXAddr)
        when (val res = callSoap(urls, body, "http://www.onvif.org/ver10/media/wsdl/GetStreamUri")) {
            is OnvifResult.Ok -> {
                val uri = extractTagText(res.data, "Uri")
                if (uri.isNotBlank()) OnvifResult.Ok(uri) else OnvifResult.Error("Empty StreamUri")
            }
            is OnvifResult.Unsupported -> res
            is OnvifResult.Error -> res
        }
    }

    suspend fun continuousMove(
        profileToken: String,
        pan: Float,
        tilt: Float,
        zoom: Float,
        timeout: String? = "PT5S"
    ): OnvifResult<Unit> = withContext(Dispatchers.IO) {
        val p = String.format(Locale.US, "%.2f", pan.coerceIn(-1f, 1f))
        val t = String.format(Locale.US, "%.2f", tilt.coerceIn(-1f, 1f))
        val z = String.format(Locale.US, "%.2f", zoom.coerceIn(-1f, 1f))
        val timeoutXml = if (!timeout.isNullOrBlank()) "\n              <tptz:Timeout>${escapeXml(timeout)}</tptz:Timeout>" else ""
        val body = """
            <tptz:ContinuousMove>
              <tptz:ProfileToken>${escapeXml(profileToken)}</tptz:ProfileToken>
              <tptz:Velocity>
                <tt:PanTilt x="$p" y="$t"/>
                <tt:Zoom x="$z"/>
              </tptz:Velocity>$timeoutXml
            </tptz:ContinuousMove>
        """.trimIndent()
        val urls = candidateUrls(cachedCaps?.ptzXAddr)
        // Use the known-working URL first for lower PTZ latency.
        val targetUrls = if (workingUrl != null) listOf(workingUrl!!) else urls
        when (val res = callSoap(targetUrls, body, "http://www.onvif.org/ver20/ptz/wsdl/ContinuousMove")) {
            is OnvifResult.Ok -> {
                Log.d(TAG, "ContinuousMove($p, $t, $z, timeout=$timeout) OK")
                OnvifResult.Ok(Unit)
            }
            is OnvifResult.Unsupported -> res
            is OnvifResult.Error -> res
        }
    }

    suspend fun stopPtz(profileToken: String): OnvifResult<Unit> = withContext(Dispatchers.IO) {
        if (!ptzStopSupported) {
            return@withContext continuousMove(profileToken, 0f, 0f, 0f, timeout = null)
        }
        val body = """
            <tptz:Stop>
              <tptz:ProfileToken>${escapeXml(profileToken)}</tptz:ProfileToken>
              <tptz:PanTilt>true</tptz:PanTilt>
              <tptz:Zoom>true</tptz:Zoom>
            </tptz:Stop>
        """.trimIndent()
        val urls = candidateUrls(cachedCaps?.ptzXAddr)
        // Only try the primary working endpoint first to avoid multi-round-trip lag on release.
        val primaryOnly = listOf(urls.first())
        when (val res = callSoap(primaryOnly, body, "http://www.onvif.org/ver20/ptz/wsdl/Stop")) {
            is OnvifResult.Ok -> {
                Log.d(TAG, "PTZ Stop OK")
                OnvifResult.Ok(Unit)
            }
            // Yoosee firmware closes the socket on tptz:Stop; remember it and send zero-velocity move directly.
            is OnvifResult.Unsupported -> {
                ptzStopSupported = false
                Log.d(TAG, "PTZ Stop unsupported -> caching fallback to ContinuousMove(0,0,0)")
                continuousMove(profileToken, 0f, 0f, 0f, timeout = null)
            }
            is OnvifResult.Error -> {
                Log.d(TAG, "PTZ Stop fallback -> ContinuousMove(0,0,0)")
                continuousMove(profileToken, 0f, 0f, 0f, timeout = null)
            }
        }
    }

    suspend fun relativeMove(
        profileToken: String,
        pan: Float,
        tilt: Float,
        zoom: Float
    ): OnvifResult<Unit> = withContext(Dispatchers.IO) {
        val p = String.format(Locale.US, "%.2f", pan.coerceIn(-1f, 1f))
        val t = String.format(Locale.US, "%.2f", tilt.coerceIn(-1f, 1f))
        val z = String.format(Locale.US, "%.2f", zoom.coerceIn(-1f, 1f))
        val body = """
            <tptz:RelativeMove>
              <tptz:ProfileToken>${escapeXml(profileToken)}</tptz:ProfileToken>
              <tptz:Translation>
                <tt:PanTilt x="$p" y="$t"/>
                <tt:Zoom x="$z"/>
              </tptz:Translation>
            </tptz:RelativeMove>
        """.trimIndent()
        val urls = candidateUrls(cachedCaps?.ptzXAddr)
        when (val res = callSoap(urls, body, "http://www.onvif.org/ver20/ptz/wsdl/RelativeMove")) {
            is OnvifResult.Ok -> OnvifResult.Ok(Unit)
            is OnvifResult.Unsupported -> OnvifResult.Unsupported("RelativeMove không được firmware hỗ trợ")
            is OnvifResult.Error -> res
        }
    }

    suspend fun gotoHome(profileToken: String): OnvifResult<Unit> = withContext(Dispatchers.IO) {
        val body = "<tptz:GotoHomePosition><tptz:ProfileToken>${escapeXml(profileToken)}</tptz:ProfileToken></tptz:GotoHomePosition>"
        val urls = candidateUrls(cachedCaps?.ptzXAddr)
        when (val res = callSoap(urls, body, "http://www.onvif.org/ver20/ptz/wsdl/GotoHomePosition")) {
            is OnvifResult.Ok -> OnvifResult.Ok(Unit)
            is OnvifResult.Unsupported -> OnvifResult.Unsupported("GotoHomePosition không được firmware hỗ trợ")
            is OnvifResult.Error -> res
        }
    }

    suspend fun getPresets(profileToken: String): OnvifResult<List<OnvifPreset>> = withContext(Dispatchers.IO) {
        val body = "<tptz:GetPresets><tptz:ProfileToken>${escapeXml(profileToken)}</tptz:ProfileToken></tptz:GetPresets>"
        val urls = candidateUrls(cachedCaps?.ptzXAddr)
        when (val res = callSoap(urls, body, "http://www.onvif.org/ver20/ptz/wsdl/GetPresets")) {
            is OnvifResult.Ok -> OnvifResult.Ok(parsePresets(res.data))
            is OnvifResult.Unsupported -> OnvifResult.Unsupported("GetPresets không được firmware hỗ trợ")
            is OnvifResult.Error -> res
        }
    }

    suspend fun setPreset(profileToken: String, name: String): OnvifResult<String> = withContext(Dispatchers.IO) {
        val body = """
            <tptz:SetPreset>
              <tptz:ProfileToken>${escapeXml(profileToken)}</tptz:ProfileToken>
              <tptz:PresetName>${escapeXml(name)}</tptz:PresetName>
            </tptz:SetPreset>
        """.trimIndent()
        val urls = candidateUrls(cachedCaps?.ptzXAddr)
        when (val res = callSoap(urls, body, "http://www.onvif.org/ver20/ptz/wsdl/SetPreset")) {
            is OnvifResult.Ok -> OnvifResult.Ok(extractTagText(res.data, "PresetToken"))
            is OnvifResult.Unsupported -> OnvifResult.Unsupported("SetPreset không được firmware hỗ trợ")
            is OnvifResult.Error -> res
        }
    }

    suspend fun gotoPreset(profileToken: String, presetToken: String): OnvifResult<Unit> = withContext(Dispatchers.IO) {
        val body = """
            <tptz:GotoPreset>
              <tptz:ProfileToken>${escapeXml(profileToken)}</tptz:ProfileToken>
              <tptz:PresetToken>${escapeXml(presetToken)}</tptz:PresetToken>
            </tptz:GotoPreset>
        """.trimIndent()
        val urls = candidateUrls(cachedCaps?.ptzXAddr)
        when (val res = callSoap(urls, body, "http://www.onvif.org/ver20/ptz/wsdl/GotoPreset")) {
            is OnvifResult.Ok -> OnvifResult.Ok(Unit)
            is OnvifResult.Unsupported -> OnvifResult.Unsupported("GotoPreset không được firmware hỗ trợ")
            is OnvifResult.Error -> res
        }
    }

    suspend fun removePreset(profileToken: String, presetToken: String): OnvifResult<Unit> = withContext(Dispatchers.IO) {
        val body = """
            <tptz:RemovePreset>
              <tptz:ProfileToken>${escapeXml(profileToken)}</tptz:ProfileToken>
              <tptz:PresetToken>${escapeXml(presetToken)}</tptz:PresetToken>
            </tptz:RemovePreset>
        """.trimIndent()
        val urls = candidateUrls(cachedCaps?.ptzXAddr)
        when (val res = callSoap(urls, body, "http://www.onvif.org/ver20/ptz/wsdl/RemovePreset")) {
            is OnvifResult.Ok -> OnvifResult.Ok(Unit)
            is OnvifResult.Unsupported -> OnvifResult.Unsupported("RemovePreset không được firmware hỗ trợ")
            is OnvifResult.Error -> res
        }
    }

    suspend fun reboot(): OnvifResult<String> = withContext(Dispatchers.IO) {
        val body = "<tds:SystemReboot/>"
        when (val res = callSoap(candidateUrls(null), body, "http://www.onvif.org/ver10/device/wsdl/SystemReboot")) {
            is OnvifResult.Ok -> OnvifResult.Ok(extractTagText(res.data, "Message").ifBlank { "Rebooting camera..." })
            is OnvifResult.Unsupported -> OnvifResult.Unsupported("SystemReboot không được firmware hỗ trợ")
            is OnvifResult.Error -> res
        }
    }

    suspend fun getRecordings(): OnvifResult<List<OnvifRecording>> = withContext(Dispatchers.IO) {
        val recUrls = candidateUrls(cachedCaps?.recordingXAddr)
        val recRes = callSoap(recUrls, "<trc:GetRecordings/>", "http://www.onvif.org/ver10/recording/wsdl/GetRecordings")
        if (recRes is OnvifResult.Ok) {
            val list = parseRecordings(recRes.data)
            val withReplay = list.map { rec ->
                val uri = when (val r = getReplayUri(rec.token)) {
                    is OnvifResult.Ok -> r.data
                    else -> null
                }
                rec.copy(replayUri = uri)
            }
            return@withContext OnvifResult.Ok(withReplay)
        }

        // Fallback to ONVIF Search (Profile G)
        val searchUrls = candidateUrls(cachedCaps?.searchXAddr)
        val findBody = """
            <tse:FindRecordings>
              <tse:Scope/>
              <tse:MaxMatches>20</tse:MaxMatches>
              <tse:KeepAliveTime>PT30S</tse:KeepAliveTime>
            </tse:FindRecordings>
        """.trimIndent()
        when (val findRes = callSoap(searchUrls, findBody, "http://www.onvif.org/ver10/search/wsdl/FindRecordings")) {
            is OnvifResult.Ok -> {
                val searchToken = extractTagText(findRes.data, "SearchToken")
                if (searchToken.isBlank()) {
                    return@withContext OnvifResult.Ok(emptyList())
                }
                val resultsBody = """
                    <tse:GetRecordingSearchResults>
                      <tse:SearchToken>${escapeXml(searchToken)}</tse:SearchToken>
                      <tse:MaxResults>20</tse:MaxResults>
                      <tse:WaitTime>PT5S</tse:WaitTime>
                    </tse:GetRecordingSearchResults>
                """.trimIndent()
                when (val sr = callSoap(searchUrls, resultsBody, "http://www.onvif.org/ver10/search/wsdl/GetRecordingSearchResults")) {
                    is OnvifResult.Ok -> {
                        val list = parseRecordings(sr.data).map { rec ->
                            val uri = when (val r = getReplayUri(rec.token)) {
                                is OnvifResult.Ok -> r.data
                                else -> null
                            }
                            rec.copy(replayUri = uri)
                        }
                        OnvifResult.Ok(list)
                    }
                    is OnvifResult.Unsupported -> OnvifResult.Unsupported("ONVIF Profile G Recording không được firmware hỗ trợ")
                    is OnvifResult.Error -> sr
                }
            }
            is OnvifResult.Unsupported -> OnvifResult.Unsupported("ONVIF Profile G Recording không được firmware hỗ trợ")
            is OnvifResult.Error -> findRes
        }
    }

    suspend fun getReplayUri(recordingToken: String): OnvifResult<String> = withContext(Dispatchers.IO) {
        val body = """
            <trp:GetReplayUri>
              <trp:StreamSetup>
                <tt:Stream>RTP-Unicast</tt:Stream>
                <tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport>
              </trp:StreamSetup>
              <trp:RecordingToken>${escapeXml(recordingToken)}</trp:RecordingToken>
            </trp:GetReplayUri>
        """.trimIndent()
        val urls = candidateUrls(cachedCaps?.replayXAddr)
        when (val res = callSoap(urls, body, "http://www.onvif.org/ver10/replay/wsdl/GetReplayUri")) {
            is OnvifResult.Ok -> {
                val uri = extractTagText(res.data, "Uri")
                if (uri.isNotBlank()) OnvifResult.Ok(uri) else OnvifResult.Error("Empty ReplayUri")
            }
            is OnvifResult.Unsupported -> res
            is OnvifResult.Error -> res
        }
    }

    suspend fun pollEvents(): OnvifResult<List<OnvifEventItem>> = withContext(Dispatchers.IO) {
        val urls = candidateUrls(cachedCaps?.eventsXAddr)
        val subBody = """
            <tev:CreatePullPointSubscription>
              <tev:InitialTerminationTime>PT60S</tev:InitialTerminationTime>
            </tev:CreatePullPointSubscription>
        """.trimIndent()
        val subRes = callSoap(
            urls,
            subBody,
            "http://www.onvif.org/ver10/events/wsdl/EventPortType/CreatePullPointSubscriptionRequest"
        )
        if (subRes !is OnvifResult.Ok) {
            return@withContext if (subRes is OnvifResult.Unsupported) {
                OnvifResult.Unsupported("ONVIF Events (PullPoint) không được firmware hỗ trợ")
            } else {
                subRes as OnvifResult.Error
            }
        }

        val subAddress = extractTagText(subRes.data, "Address")
        val pullUrls = candidateUrls(subAddress.ifBlank { null })
        val pullBody = """
            <tev:PullMessages>
              <tev:Timeout>PT2S</tev:Timeout>
              <tev:MessageLimit>20</tev:MessageLimit>
            </tev:PullMessages>
        """.trimIndent()
        val pullRes = callSoap(
            pullUrls,
            pullBody,
            "http://www.onvif.org/ver10/events/wsdl/PullPointSubscription/PullMessagesRequest"
        )
        // Best-effort unsubscribe
        callSoap(
            pullUrls,
            "<wsnt:Unsubscribe/>",
            "http://docs.oasis-open.org/wsn/bw-2/SubscriptionManager/UnsubscribeRequest"
        )
        when (pullRes) {
            is OnvifResult.Ok -> OnvifResult.Ok(parseEvents(pullRes.data))
            is OnvifResult.Unsupported -> OnvifResult.Unsupported("ONVIF PullMessages không được firmware hỗ trợ")
            is OnvifResult.Error -> pullRes
        }
    }

    private fun callSoap(
        urls: List<String>,
        bodyXml: String,
        soapAction: String
    ): OnvifResult<String> {
        val envelope = buildEnvelope(bodyXml)
        val payload = envelope.toByteArray(StandardCharsets.UTF_8)
        var lastResult: OnvifResult<String> = OnvifResult.Error("No ONVIF endpoint")

        for (urlStr in urls) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8; action=\"$soapAction\"")
                    setRequestProperty("SOAPAction", "\"$soapAction\"")
                    setFixedLengthStreamingMode(payload.size)
                }
                conn.outputStream.use { it.write(payload) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val respText = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()

                if (code in 200..299 && !respText.contains(":Fault") && !respText.contains("<Fault")) {
                    workingUrl = urlStr
                    return OnvifResult.Ok(respText)
                }

                if (respText.contains("ActionNotSupported", ignoreCase = true) ||
                    respText.contains("NotImplemented", ignoreCase = true) ||
                    code == 501
                ) {
                    lastResult = OnvifResult.Unsupported("Action không được camera hỗ trợ (HTTP $code)")
                } else {
                    val fault = extractTagText(respText, "Text").ifBlank { "HTTP $code" }
                    lastResult = OnvifResult.Error(fault)
                }
            } catch (e: EOFException) {
                lastResult = OnvifResult.Unsupported("Firmware đóng kết nối (không hỗ trợ lệnh này)")
            } catch (e: SocketException) {
                val msg = e.message.orEmpty()
                lastResult = if (msg.contains("reset", true) || msg.contains("closed", true)) {
                    OnvifResult.Unsupported("Firmware đóng kết nối (không hỗ trợ lệnh này)")
                } else {
                    OnvifResult.Error(msg.ifBlank { "Socket error" })
                }
            } catch (e: SocketTimeoutException) {
                lastResult = OnvifResult.Error("ONVIF timeout (${config.host}:${config.port})")
            } catch (e: IOException) {
                val msg = e.message.orEmpty()
                lastResult = if (msg.contains("unexpected end of stream", true) ||
                    msg.contains("end of file", true)
                ) {
                    OnvifResult.Unsupported("Firmware đóng kết nối (không hỗ trợ lệnh này)")
                } else {
                    OnvifResult.Error(msg.ifBlank { e.javaClass.simpleName })
                }
            } catch (e: Exception) {
                lastResult = OnvifResult.Error(e.message?.ifBlank { e.javaClass.simpleName } ?: "ONVIF error")
            } finally {
                conn?.disconnect()
            }
        }
        return lastResult
    }

    private fun buildEnvelope(bodyXml: String): String {
        val wsse = buildWsseHeader(config.user, config.password)
        return """<?xml version="1.0" encoding="UTF-8"?>
<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
  xmlns:tds="http://www.onvif.org/ver10/device/wsdl"
  xmlns:trt="http://www.onvif.org/ver10/media/wsdl"
  xmlns:tptz="http://www.onvif.org/ver20/ptz/wsdl"
  xmlns:tev="http://www.onvif.org/ver10/events/wsdl"
  xmlns:trc="http://www.onvif.org/ver10/recording/wsdl"
  xmlns:tse="http://www.onvif.org/ver10/search/wsdl"
  xmlns:trp="http://www.onvif.org/ver10/replay/wsdl"
  xmlns:wsnt="http://docs.oasis-open.org/wsn/b-2"
  xmlns:tt="http://www.onvif.org/ver10/schema">
  $wsse
  <s:Body>$bodyXml</s:Body>
</s:Envelope>"""
    }

    private fun buildWsseHeader(username: String, password: String): String {
        val nonceRaw = ByteArray(16)
        RANDOM.nextBytes(nonceRaw)
        val nonceB64 = Base64.encodeToString(nonceRaw, Base64.NO_WRAP)
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val created = fmt.format(Date())
        val md = MessageDigest.getInstance("SHA-1")
        md.update(nonceRaw)
        md.update(created.toByteArray(StandardCharsets.UTF_8))
        md.update(password.toByteArray(StandardCharsets.UTF_8))
        val digest = Base64.encodeToString(md.digest(), Base64.NO_WRAP)

        return """<s:Header>
    <Security s:mustUnderstand="1" xmlns="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd">
      <UsernameToken>
        <Username>${escapeXml(username)}</Username>
        <Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">$digest</Password>
        <Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">$nonceB64</Nonce>
        <Created xmlns="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd">$created</Created>
      </UsernameToken>
    </Security>
  </s:Header>"""
    }

    private fun parseCapabilities(xml: String): OnvifCapabilities {
        var media: String? = null
        var ptz: String? = null
        var events: String? = null
        var recording: String? = null
        var search: String? = null
        var replay: String? = null
        var section = ""

        walkXml(xml) { parser, event ->
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "Media", "PTZ", "Events", "Recording", "Search", "Replay" -> section = parser.name
                        "XAddr" -> {
                            val text = safeNextText(parser)
                            when (section) {
                                "Media" -> if (media == null) media = text
                                "PTZ" -> if (ptz == null) ptz = text
                                "Events" -> if (events == null) events = text
                                "Recording" -> if (recording == null) recording = text
                                "Search" -> if (search == null) search = text
                                "Replay" -> if (replay == null) replay = text
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == section) section = ""
                }
            }
        }
        return OnvifCapabilities(media, ptz, events, recording, search, replay)
    }

    private fun parseProfiles(xml: String): List<OnvifProfile> {
        val list = mutableListOf<OnvifProfile>()
        var currentToken: String? = null
        var currentName = ""
        var hasPtz = false
        var depth = 0

        walkXml(xml) { parser, event ->
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "Profiles") {
                        currentToken = parser.getAttributeValue(null, "token")
                        currentName = ""
                        hasPtz = false
                        depth = parser.depth
                    } else if (currentToken != null) {
                        if (parser.name == "Name" && parser.depth == depth + 1) {
                            currentName = safeNextText(parser)
                        } else if (parser.name == "PTZConfiguration") {
                            hasPtz = true
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "Profiles" && currentToken != null) {
                        list.add(OnvifProfile(currentToken!!, currentName.ifBlank { currentToken!! }, hasPtz))
                        currentToken = null
                    }
                }
            }
        }
        return list
    }

    private fun parsePresets(xml: String): List<OnvifPreset> {
        val list = mutableListOf<OnvifPreset>()
        var currentToken: String? = null
        var currentName = ""

        walkXml(xml) { parser, event ->
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "Preset" -> {
                            currentToken = parser.getAttributeValue(null, "token")
                            currentName = ""
                        }
                        "Name" -> if (currentToken != null) {
                            currentName = safeNextText(parser)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "Preset" && currentToken != null) {
                        list.add(OnvifPreset(currentToken!!, currentName.ifBlank { "Preset $currentToken" }))
                        currentToken = null
                    }
                }
            }
        }
        return list
    }

    private fun parseRecordings(xml: String): List<OnvifRecording> {
        val list = mutableListOf<OnvifRecording>()
        var inRec = false
        var token = ""
        var source = ""
        var earliest = ""
        var latest = ""

        walkXml(xml) { parser, event ->
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "RecordingItem", "RecordingInformation" -> {
                            inRec = true
                            token = ""
                            source = ""
                            earliest = ""
                            latest = ""
                        }
                        "RecordingToken" -> if (inRec) token = safeNextText(parser)
                        "SourceId", "Name" -> if (inRec && source.isBlank()) source = safeNextText(parser)
                        "EarliestRecording" -> if (inRec) earliest = safeNextText(parser)
                        "LatestRecording" -> if (inRec) latest = safeNextText(parser)
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (inRec && (parser.name == "RecordingItem" || parser.name == "RecordingInformation")) {
                        if (token.isNotBlank()) {
                            list.add(OnvifRecording(token, source.ifBlank { token }, earliest, latest))
                        }
                        inRec = false
                    }
                }
            }
        }
        return list
    }

    private fun parseEvents(xml: String): List<OnvifEventItem> {
        val list = mutableListOf<OnvifEventItem>()
        var inMsg = false
        var topic = ""
        var timestamp = ""
        val details = mutableListOf<String>()

        walkXml(xml) { parser, event ->
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "NotificationMessage" -> {
                            inMsg = true
                            topic = ""
                            timestamp = ""
                            details.clear()
                        }
                        "Topic" -> if (inMsg) topic = safeNextText(parser)
                        "Message" -> if (inMsg) {
                            timestamp = parser.getAttributeValue(null, "UtcTime").orEmpty()
                        }
                        "SimpleItem" -> if (inMsg) {
                            val name = parser.getAttributeValue(null, "Name").orEmpty()
                            val value = parser.getAttributeValue(null, "Value").orEmpty()
                            if (name.isNotBlank()) details.add("$name=$value")
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (inMsg && parser.name == "NotificationMessage") {
                        list.add(
                            OnvifEventItem(
                                timestamp = timestamp.ifBlank { "-" },
                                topic = topic.ifBlank { "Event" },
                                message = details.joinToString(", ")
                            )
                        )
                        inMsg = false
                    }
                }
            }
        }
        return list
    }

    private fun extractTagText(xml: String, localName: String): String {
        var found = ""
        walkXml(xml) { parser, event ->
            if (found.isEmpty() && event == XmlPullParser.START_TAG && parser.name == localName) {
                found = safeNextText(parser).trim()
            }
        }
        return found
    }

    private fun safeNextText(parser: XmlPullParser): String = try {
        parser.nextText().orEmpty()
    } catch (_: Exception) {
        ""
    }

    private fun walkXml(xml: String, block: (XmlPullParser, Int) -> Unit) {
        if (xml.isBlank()) return
        try {
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                block(parser, event)
                event = parser.next()
            }
        } catch (e: Exception) {
            Log.w(TAG, "XML parse warning: ${e.message}")
        }
    }

    private fun escapeXml(value: String): String =
        value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

    companion object {
        private const val TAG = "HomeCamOnvif"
        private const val TIMEOUT_MS = 4000
        private val RANDOM = SecureRandom()
    }
}
