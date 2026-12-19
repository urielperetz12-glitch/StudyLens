package com.studylens.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

class ApiException(message: String, val retryable: Boolean = false) : Exception(message)

/** Minimal Claude Messages API client: HttpURLConnection + org.json only. Call from a worker thread. */
object ClaudeClient {
    private const val API_URL = "https://api.anthropic.com/v1/messages"
    private const val API_VERSION = "2023-06-01"

    fun send(
        apiKey: String,
        model: String,
        system: String,
        userText: String,
        jpegBase64: String,
        maxTokens: Int = 4096
    ): String {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", maxTokens)
            // The static instructions are the same on every call, so mark them for
            // prompt caching: within ~5 min the server re-reads them at ~10% of the cost.
            // The image and history change every call and are sent normally.
            .put(
                "system", JSONArray().put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", system)
                        .put("cache_control", JSONObject().put("type", "ephemeral"))
                )
            )
            .put(
                "messages", JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "content", JSONArray()
                                .put(
                                    JSONObject()
                                        .put("type", "image")
                                        .put(
                                            "source", JSONObject()
                                                .put("type", "base64")
                                                .put("media_type", "image/jpeg")
                                                .put("data", jpegBase64)
                                        )
                                )
                                .put(JSONObject().put("type", "text").put("text", userText))
                        )
                )
            )
            .toString()
            .toByteArray(Charsets.UTF_8)

        var lastError: ApiException? = null
        for (attempt in 0 until 3) {
            if (attempt > 0) Thread.sleep(2000L * attempt)
            try {
                return post(apiKey, body)
            } catch (e: ApiException) {
                lastError = e
                if (!e.retryable) throw e
            }
        }
        throw lastError ?: ApiException("שגיאה לא ידועה")
    }

    private fun post(apiKey: String, body: ByteArray): String {
        val result: Pair<Int, String> = try {
            request(apiKey, body)
        } catch (e: UnknownHostException) {
            throw ApiException("אין חיבור לאינטרנט (לא ניתן להגיע ל-api.anthropic.com)", retryable = true)
        } catch (e: SocketTimeoutException) {
            throw ApiException("תם הזמן לתשובה מהשרת", retryable = true)
        } catch (e: IOException) {
            throw ApiException("שגיאת רשת: ${e.message ?: e.javaClass.simpleName}", retryable = true)
        }
        val code = result.first
        val response = result.second

        if (code !in 200..299) {
            val retry = code == 429 || code == 500 || code == 502 || code == 503 || code == 529
            throw ApiException(describeError(code, response), retryable = retry)
        }

        val json = try {
            JSONObject(response)
        } catch (e: Exception) {
            throw ApiException("תשובה לא תקינה מהשרת")
        }
        val content = json.optJSONArray("content") ?: JSONArray()
        val sb = StringBuilder()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            if (block.optString("type") == "text") sb.append(block.optString("text"))
        }
        if (json.optString("stop_reason") == "max_tokens") {
            sb.append("\n\n[התשובה נקטעה כי הייתה ארוכה מדי]")
        }
        val text = sb.toString().trim()
        if (text.isEmpty()) throw ApiException("המודל החזיר תשובה ריקה")
        return text
    }

    private fun request(apiKey: String, body: ByteArray): Pair<Int, String> {
        val conn = URL(API_URL).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.setRequestProperty("x-api-key", apiKey.trim())
            conn.setRequestProperty("anthropic-version", API_VERSION)
            conn.setRequestProperty("content-type", "application/json")
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return Pair(code, text)
        } finally {
            conn.disconnect()
        }
    }

    private fun describeError(code: Int, body: String): String {
        var type = ""
        var message = ""
        try {
            val err = JSONObject(body).optJSONObject("error")
            if (err != null) {
                type = err.optString("type")
                message = err.optString("message")
            }
        } catch (e: Exception) {
            // not JSON – keep the generic message
        }
        val hint = when (code) {
            400 -> "הבקשה לא תקינה"
            401 -> "ה-API key שגוי או לא פעיל"
            403 -> "אין הרשאה ל-API key הזה"
            404 -> "שם המודל לא נמצא – בדוק את שם המודל במסך הראשי"
            413 -> "התמונה גדולה מדי"
            429 -> "יותר מדי בקשות או שנגמרה המכסה – נסה שוב בעוד רגע"
            500, 502, 503 -> "שגיאת שרת זמנית"
            529 -> "השרת עמוס כרגע – נסה שוב בעוד רגע"
            else -> "שגיאת API"
        }
        val detail = listOf(type, message).filter { it.isNotBlank() }.joinToString(": ")
        return if (detail.isEmpty()) "$hint (קוד $code)" else "$hint (קוד $code)\n$detail"
    }
}
