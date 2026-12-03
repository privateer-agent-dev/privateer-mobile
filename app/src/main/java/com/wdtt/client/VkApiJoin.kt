package com.wdtt.client

import android.content.Context
import android.provider.Settings
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.cancellation.CancellationException

/** Joins an existing call using the signed-in user's VK session (qWDTT v1.4.6). */
internal object VkApiJoin {
    private const val WEB_APP_ID = "6287487"
    private const val CALLS_APP_KEY = "CGMMEJLGDIHBABABA"
    private const val DEFAULT_CALLS_ENDPOINT = "https://calls.okcdn.ru/fb.do"

    suspend fun join(context: Context, hash: String): VkTurnCreds? = withContext(Dispatchers.IO) {
        try {
            val userAgent = WebSettings.getDefaultUserAgent(context)
            val accessToken = webToken(userAgent) ?: return@withContext null
            val call = post(
                "https://api.vk.ru/method/messages.getCallToken?v=5.275",
                "https://vk.ru", userAgent,
                mapOf("access_token" to accessToken),
            ).getJSONObject("response")
            val callToken = call.getString("token").also { require(it.isNotBlank()) }
            val endpoint = callsEndpoint(call.optString("api_base_url"))
            // Keep the same participant identity when refreshing TURN or reconnecting.
            val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            val deviceId = UUID.nameUUIDFromBytes("qwdtt:$androidId:$hash".toByteArray())
            val session = JSONObject()
                .put("version", 3)
                .put("device_id", deviceId.toString())
                .put("client_version", 1.1)
                .put("client_type", "SDK_JS")
                .put("auth_token", callToken)

            val sessionKey = post(
                endpoint, "https://vk.ru", userAgent,
                mapOf(
                    "method" to "auth.anonymLogin",
                    "format" to "JSON",
                    "application_key" to CALLS_APP_KEY,
                    "session_data" to session.toString(),
                ),
            ).getString("session_key").also { require(it.isNotBlank()) }

            val turn = post(
                endpoint, "https://vk.ru", userAgent,
                mapOf(
                    "method" to "vchat.joinConversationByLink",
                    "format" to "JSON",
                    "application_key" to CALLS_APP_KEY,
                    "session_key" to sessionKey,
                    "joinLink" to hash,
                    "isVideo" to "false",
                    "protocolVersion" to "5",
                    "capabilities" to "2F7F",
                ),
            ).getJSONObject("turn_server")
            parseTurn(turn)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Provider errors can echo request bodies, so never log the response or exception message.
            Log.i("VkApiJoin", "Background join unavailable: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun webToken(userAgent: String): String? {
        val cookies = CookieManager.getInstance()
        for (domain in listOf("vk.ru", "vk.com")) {
            val login = "https://login.$domain/"
            val cookie = cookies.getCookie(login)?.takeIf { it.isNotBlank() } ?: continue
            val token = try {
                post(
                    "$login?act=web_token", "https://$domain", userAgent,
                    mapOf("version" to "1", "app_id" to WEB_APP_ID, "access_token" to ""),
                    cookie,
                ).optJSONObject("data")?.optString("access_token")
            } catch (_: java.io.IOException) {
                null
            } catch (_: org.json.JSONException) {
                null
            }
            if (!token.isNullOrBlank()) return token
        }
        return null
    }

    private fun callsEndpoint(value: String): String {
        val uri = runCatching { URI(value) }.getOrNull() ?: return DEFAULT_CALLS_ENDPOINT
        val host = uri.host?.lowercase().orEmpty()
        val trusted = host.endsWith(".okcdn.ru") || host.endsWith(".ok.ru") || host == "ok.ru"
        if (!trusted || uri.scheme != "https" || uri.userInfo != null ||
            (uri.port != -1 && uri.port != 443) || uri.rawQuery != null || uri.rawFragment != null
        ) return DEFAULT_CALLS_ENDPOINT
        return uri.toASCIIString().trimEnd('/') + "/fb.do"
    }

    private fun post(
        url: String,
        origin: String,
        userAgent: String,
        fields: Map<String, String>,
        cookie: String? = null,
    ): JSONObject {
        val body = fields.entries.joinToString("&") { (name, value) ->
            "$name=${URLEncoder.encode(value, "UTF-8")}"
        }.toByteArray()
        val connection = URI(url).toURL().openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Origin", origin)
            connection.setRequestProperty("Referer", "$origin/")
            if (cookie != null) connection.setRequestProperty("Cookie", cookie)
            connection.outputStream.use { it.write(body) }
            if (connection.responseCode !in 200..299) throw java.io.IOException("VK HTTP request failed")
            return connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally {
            connection.disconnect()
        }
    }

    private fun parseTurn(turn: JSONObject): VkTurnCreds? {
        val username = turn.optString("username")
        val password = turn.optString("credential").ifBlank { turn.optString("password") }
        val urls = buildList {
            val addresses = turn.optJSONArray("urls")
            if (addresses != null) {
                for (index in 0 until addresses.length()) {
                    addresses.optString(index).takeIf { it.isNotBlank() }?.let(::add)
                }
            }
            turn.optString("url").takeIf { it.isNotBlank() }?.let(::add)
        }
        if (username.isBlank() || password.isBlank() || urls.isEmpty()) return null
        return VkTurnCreds(username, password, urls)
    }
}
