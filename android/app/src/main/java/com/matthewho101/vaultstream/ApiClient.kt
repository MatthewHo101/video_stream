package com.matthewho101.vaultstream

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiException(val statusCode: Int, message: String) : IOException(message)

object ApiClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    val sharedHttpClient: OkHttpClient = OkHttpClient.Builder()
        .cache(null)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    suspend fun getStatus(baseUrl: String): VaultStatus = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${normalizeBaseUrl(baseUrl)}/api/status")
            .get()
            .build()
        val body = executeForString(request)
        parseStatus(JSONObject(body))
    }

    suspend fun unlock(baseUrl: String, password: String): VaultStatus = withContext(Dispatchers.IO) {
        val payload = JSONObject().put("password", password).toString()
        val request = Request.Builder()
            .url("${normalizeBaseUrl(baseUrl)}/api/unlock")
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        val body = executeForString(request)
        parseStatus(JSONObject(body))
    }

    suspend fun lock(baseUrl: String): VaultStatus = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${normalizeBaseUrl(baseUrl)}/api/lock")
            .post("{}".toRequestBody(jsonMediaType))
            .build()
        val body = executeForString(request)
        parseStatus(JSONObject(body))
    }

    suspend fun listFiles(baseUrl: String, relPath: String): DirectoryListing =
        withContext(Dispatchers.IO) {
            val encodedPath = Uri.encode(relPath)
            val request = Request.Builder()
                .url("${normalizeBaseUrl(baseUrl)}/api/files?path=$encodedPath")
                .get()
                .build()
            val obj = JSONObject(executeForString(request))
            val arr = obj.optJSONArray("items")
            val items = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        add(
                            VaultItem(
                                name = item.getString("name"),
                                path = item.getString("path"),
                                isDir = item.optBoolean("is_dir", false),
                                category = item.optString("category", "other"),
                                size = item.optLong("size", 0L),
                                mtime = item.optLong("mtime", 0L),
                                mimeType = item.optString("mime_type", "application/octet-stream"),
                                hasSubtitle = item.optBoolean("has_subtitle", false),
                                hasThumbnail = item.optBoolean("has_thumbnail", false),
                            )
                        )
                    }
                }
            }
            DirectoryListing(
                path = obj.optString("path", ""),
                parent = obj.optString("parent", ""),
                items = items,
            )
        }

    suspend fun createStreamToken(baseUrl: String, relPath: String): StreamTokenResult =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().put("path", relPath).toString()
            val request = Request.Builder()
                .url("${normalizeBaseUrl(baseUrl)}/api/stream-token")
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            val obj = JSONObject(executeForString(request))
            StreamTokenResult(
                token = obj.getString("token"),
                url = obj.getString("url"),
            )
        }

    suspend fun fetchBytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).get().build()
        sharedHttpClient.newCall(request).execute().use { resp ->
            val raw = resp.body?.bytes() ?: ByteArray(0)
            if (!resp.isSuccessful) {
                throw ApiException(resp.code, extractDetail(raw.decodeToString(), resp.code))
            }
            raw
        }
    }

    fun buildStreamUrl(baseUrl: String, relPath: String, token: String? = null): String {
        val base = normalizeBaseUrl(baseUrl)
        val encodedPath = Uri.encode(relPath)
        return if (token.isNullOrBlank()) {
            "$base/api/stream?path=$encodedPath"
        } else {
            "$base/api/stream?path=$encodedPath&token=${Uri.encode(token)}"
        }
    }

    fun buildSubtitleUrl(baseUrl: String, relPath: String): String {
        return "${normalizeBaseUrl(baseUrl)}/api/subtitle?path=${Uri.encode(relPath)}"
    }

    fun buildThumbnailUrl(baseUrl: String, relPath: String, width: Int = 360): String {
        return "${normalizeBaseUrl(baseUrl)}/api/thumbnail?path=${Uri.encode(relPath)}&w=$width"
    }

    fun buildHlsPlaylistUrl(
        baseUrl: String,
        relPath: String,
        quality: String,
        token: String? = null,
    ): String {
        val base = normalizeBaseUrl(baseUrl)
        val encodedPath = Uri.encode(relPath)
        val encodedQuality = Uri.encode(quality)
        return if (token.isNullOrBlank()) {
            "$base/api/hls/playlist.m3u8?path=$encodedPath&quality=$encodedQuality"
        } else {
            "$base/api/hls/playlist.m3u8?path=$encodedPath&quality=$encodedQuality&token=${Uri.encode(token)}"
        }
    }

    private fun executeForString(request: Request): String {
        sharedHttpClient.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ApiException(resp.code, extractDetail(text, resp.code))
            }
            return text
        }
    }

    private fun extractDetail(body: String, statusCode: Int): String {
        return try {
            val obj = JSONObject(body)
            obj.optString("detail").ifBlank { "HTTP $statusCode" }
        } catch (_: Exception) {
            body.ifBlank { "HTTP $statusCode" }
        }
    }

    private fun parseStatus(obj: JSONObject): VaultStatus {
        return VaultStatus(
            locked = obj.optBoolean("locked", true),
            unlocked = obj.optBoolean("unlocked", false),
            idleTimeoutMinutes = obj.optInt("idle_timeout_minutes", 30),
            activeStreams = obj.optInt("active_streams", 0),
            readOnly = obj.optBoolean("read_only", true),
            cipherConfigured = obj.optBoolean("cipher_configured", false),
        )
    }
}
