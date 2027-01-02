package com.homecam

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

data class NvrDateSummary(
    val date: String,
    val count: Int,
    val eventCount: Int,
    val totalBytes: Long,
    val totalDurationSec: Double
)

data class NvrRecording(
    val id: Int,
    val camera: String,
    val startTime: String,
    val endTime: String,
    val durationSec: Double,
    val sizeBytes: Long,
    val codec: String,
    val eventType: String,
    val personCount: Int,
    val pinned: Boolean,
    val streamUrl: String,
    val thumbUrl: String
) {
    val isEvent: Boolean
        get() = eventType != "continuous"

    val startTimeMs: Long?
        get() = parseIsoTimestampMs(startTime)

    fun displayTimeRange(): String {
        val startMs = parseIsoTimestampMs(startTime)
        val endMs = parseIsoTimestampMs(endTime)
        if (startMs == null) return startTime
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        return if (endMs != null) {
            "${timeFmt.format(startMs)} – ${timeFmt.format(endMs)}"
        } else {
            timeFmt.format(startMs)
        }
    }

    fun displayShortTitle(): String {
        val startMs = parseIsoTimestampMs(startTime)
        val timePart = if (startMs != null) {
            SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault()).format(startMs)
        } else {
            "#$id"
        }
        return "$camera • $timePart"
    }
}

data class NvrRecordingPage(
    val total: Int,
    val items: List<NvrRecording>
)

sealed class NvrResult<out T> {
    data class Ok<T>(val data: T) : NvrResult<T>()
    data class Error(val reason: String) : NvrResult<Nothing>()
}

class NvrClient(rawBaseUrl: String) {
    private val candidates: List<String> = rawBaseUrl
        .split(",")
        .map { normalizeNvrBaseUrl(it) }
        .filter { it.isNotEmpty() }
        .distinct()

    val baseUrl: String
        get() = candidates.firstOrNull().orEmpty()

    private fun resolveActiveBaseUrl(): String {
        if (candidates.size <= 1) return baseUrl
        return HappyEyeballs.pickReachableUrl(candidates, timeoutMs = 2500)
    }

    suspend fun fetchDates(): NvrResult<List<NvrDateSummary>> = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) {
            return@withContext NvrResult.Error("Chưa cấu hình URL VPS NVR")
        }
        val activeBase = resolveActiveBaseUrl()
        when (val res = getJson("$activeBase/api/recordings/dates", activeBase)) {
            is NvrResult.Error -> res
            is NvrResult.Ok -> {
                try {
                    val arr = res.data.optJSONArray("dates")
                    val list = mutableListOf<NvrDateSummary>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val obj = arr.getJSONObject(i)
                            list.add(
                                NvrDateSummary(
                                    date = obj.optString("date"),
                                    count = obj.optInt("count", 0),
                                    eventCount = obj.optInt("event_count", 0),
                                    totalBytes = obj.optLong("total_bytes", 0L),
                                    totalDurationSec = obj.optDouble("total_duration_sec", 0.0)
                                )
                            )
                        }
                    }
                    NvrResult.Ok(list)
                } catch (e: Exception) {
                    NvrResult.Error("Lỗi đọc danh sách ngày: ${e.message}")
                }
            }
        }
    }

    suspend fun fetchRecordings(
        date: String? = null,
        eventsOnly: Boolean = false,
        camera: String? = null,
        limit: Int = 100,
        offset: Int = 0
    ): NvrResult<NvrRecordingPage> = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) {
            return@withContext NvrResult.Error("Chưa cấu hình URL VPS NVR")
        }
        val activeBase = resolveActiveBaseUrl()
        val params = mutableListOf<String>()
        if (!date.isNullOrBlank()) {
            params.add("date=${URLEncoder.encode(date, "UTF-8")}")
        }
        if (eventsOnly) {
            params.add("events_only=true")
        }
        if (!camera.isNullOrBlank()) {
            params.add("camera=${URLEncoder.encode(camera, "UTF-8")}")
        }
        params.add("limit=${limit.coerceIn(1, 500)}")
        params.add("offset=${offset.coerceAtLeast(0)}")

        val url = "$activeBase/api/recordings?${params.joinToString("&")}"
        when (val res = getJson(url, activeBase)) {
            is NvrResult.Error -> res
            is NvrResult.Ok -> {
                try {
                    val total = res.data.optInt("total", 0)
                    val arr = res.data.optJSONArray("items")
                    val items = mutableListOf<NvrRecording>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val obj = arr.getJSONObject(i)
                            val id = obj.optInt("id", -1)
                            if (id < 0) continue
                            val rawStreamUrl = obj.optString("stream_url", "/api/recordings/$id/stream")
                            val rawThumbUrl = obj.optString("thumb_url", "/api/recordings/$id/thumb")
                            val fullStreamUrl = resolveUrl(activeBase, rawStreamUrl)
                            val fullThumbUrl = resolveUrl(activeBase, rawThumbUrl)
                            items.add(
                                NvrRecording(
                                    id = id,
                                    camera = obj.optString("camera", "cam1"),
                                    startTime = obj.optString("start_time"),
                                    endTime = obj.optString("end_time"),
                                    durationSec = obj.optDouble("duration_sec", 0.0),
                                    sizeBytes = obj.optLong("size_bytes", 0L),
                                    codec = obj.optString("codec", "hevc"),
                                    eventType = obj.optString("event_type", "continuous"),
                                    personCount = obj.optInt("person_count", 0),
                                    pinned = obj.optBoolean("pinned", false),
                                    streamUrl = fullStreamUrl,
                                    thumbUrl = fullThumbUrl
                                )
                            )
                        }
                    }
                    NvrResult.Ok(NvrRecordingPage(total = total, items = items))
                } catch (e: Exception) {
                    NvrResult.Error("Lỗi đọc danh sách clip: ${e.message}")
                }
            }
        }
    }

    private fun getJson(urlStr: String, activeBase: String): NvrResult<JSONObject> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 10000
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code in 200..299) {
                NvrResult.Ok(JSONObject(body))
            } else {
                NvrResult.Error("VPS trả HTTP $code")
            }
        } catch (_: SocketTimeoutException) {
            NvrResult.Error("Hết thời gian kết nối VPS ($activeBase). Kiểm tra Tailscale.")
        } catch (_: UnknownHostException) {
            NvrResult.Error("Không tìm thấy host VPS ($activeBase).")
        } catch (_: ConnectException) {
            NvrResult.Error("Không kết nối được VPS ($activeBase). Kiểm tra Tailscale & dịch vụ NVR.")
        } catch (e: Exception) {
            NvrResult.Error("Lỗi kết nối VPS: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        private fun resolveUrl(baseUrl: String, raw: String): String = when {
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            raw.startsWith("/") -> "$baseUrl$raw"
            else -> "$baseUrl/$raw"
        }

        fun normalizeNvrBaseUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                "http://$trimmed"
            }
        }
    }
}

private fun parseIsoTimestampMs(raw: String): Long? {
    if (raw.isBlank()) return null
    val normalized = raw
        .replace(Regex("""(\.\d{3})\d+"""), "$1")
        .replace(Regex("""([+-]\d{2}):(\d{2})$"""), "$1$2")
        .replace("Z", "+0000")
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
        "yyyy-MM-dd'T'HH:mm:ssZ",
        "yyyy-MM-dd'T'HH:mm:ss"
    )
    for (pattern in patterns) {
        try {
            val fmt = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val date = fmt.parse(normalized)
            if (date != null) return date.time
        } catch (_: Exception) {
        }
    }
    return null
}
