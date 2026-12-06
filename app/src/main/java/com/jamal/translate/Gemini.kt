package com.jamal.translate

import android.content.ContentResolver
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class ApiException(val code: Int, msg: String) : RuntimeException(msg)

object Gemini {
    private const val BASE = "https://generativelanguage.googleapis.com"

    /** Text prompt plus optional inline media (base64). */
    fun generate(apiKey: String, model: String, prompt: String, mediaB64: String? = null, mime: String = "image/jpeg"): String {
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (mediaB64 != null) parts.put(JSONObject().put("inline_data",
            JSONObject().put("mime_type", mime).put("data", mediaB64)))
        return call(apiKey, model, parts, 8192)
    }

    /** Prompt plus a file reference: a YouTube link or the uri returned by uploadFile(). */
    fun generateWithFile(apiKey: String, model: String, prompt: String, fileUri: String, mime: String?): String {
        val fd = JSONObject().put("file_uri", fileUri)
        if (mime != null) fd.put("mime_type", mime)
        val parts = JSONArray().put(JSONObject().put("file_data", fd)).put(JSONObject().put("text", prompt))
        return call(apiKey, model, parts, 65536)
    }

    private fun call(apiKey: String, model: String, parts: JSONArray, maxTokens: Int): String {
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", JSONObject().put("temperature", 0.2).put("maxOutputTokens", maxTokens))
        val conn = open("$BASE/v1beta/models/$model:generateContent", apiKey, "POST")
        conn.readTimeout = 600000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val json = JSONObject(read(conn))
        val cands = json.optJSONArray("candidates") ?: throw RuntimeException("پاسخی دریافت نشد")
        val outParts = cands.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts")
            ?: throw RuntimeException("پاسخ خالی بود (${cands.getJSONObject(0).optString("finishReason")})")
        return buildString { for (i in 0 until outParts.length()) append(outParts.getJSONObject(i).optString("text")) }.trim()
    }

    /** Text-to-speech with a Gemini TTS model; returns raw 16-bit mono PCM at 24 kHz. */
    fun speak(apiKey: String, model: String, voice: String, text: String): ByteArray {
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts",
                JSONArray().put(JSONObject().put("text", "Read aloud naturally, at a lively pace:\n$text")))))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("voiceConfig", JSONObject()
                    .put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))))
        val conn = open("$BASE/v1beta/models/$model:generateContent", apiKey, "POST")
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val parts = JSONObject(read(conn)).getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts")
        for (i in 0 until parts.length()) {
            val d = parts.getJSONObject(i).optJSONObject("inlineData") ?: parts.getJSONObject(i).optJSONObject("inline_data")
            if (d != null) return android.util.Base64.decode(d.getString("data"), android.util.Base64.DEFAULT)
        }
        throw RuntimeException("صدایی دریافت نشد")
    }

    /** Uploads a local file to the Gemini Files API, waits until it is processed, returns its uri. */
    fun uploadFile(apiKey: String, cr: ContentResolver, uri: Uri, mime: String, size: Long,
                   onProgress: (String) -> Unit): String {
        val start = open("$BASE/upload/v1beta/files", apiKey, "POST")
        start.setRequestProperty("X-Goog-Upload-Protocol", "resumable")
        start.setRequestProperty("X-Goog-Upload-Command", "start")
        start.setRequestProperty("X-Goog-Upload-Header-Content-Length", size.toString())
        start.setRequestProperty("X-Goog-Upload-Header-Content-Type", mime)
        start.setRequestProperty("Content-Type", "application/json")
        start.outputStream.use { it.write(JSONObject().put("file", JSONObject().put("display_name", "video")).toString().toByteArray()) }
        if (start.responseCode !in 200..299) read(start)
        val uploadUrl = start.getHeaderField("X-Goog-Upload-URL") ?: throw RuntimeException("آدرس آپلود دریافت نشد")

        val up = URL(uploadUrl).openConnection() as HttpURLConnection
        up.requestMethod = "POST"; up.doOutput = true
        up.connectTimeout = 30000; up.readTimeout = 600000
        up.setFixedLengthStreamingMode(size)
        up.setRequestProperty("X-Goog-Upload-Offset", "0")
        up.setRequestProperty("X-Goog-Upload-Command", "upload, finalize")
        cr.openInputStream(uri)!!.use { ins ->
            up.outputStream.use { out ->
                val buf = ByteArray(256 * 1024); var sent = 0L; var n: Int
                while (ins.read(buf).also { n = it } > 0) {
                    out.write(buf, 0, n); sent += n
                    onProgress("در حال آپلود… ${sent * 100 / size}٪")
                }
            }
        }
        var file = JSONObject(read(up)).getJSONObject("file")
        while (file.optString("state") == "PROCESSING") {
            onProgress("جمنای در حال پردازش ویدیو است…")
            Thread.sleep(5000)
            file = JSONObject(read(open("$BASE/v1beta/${file.getString("name")}", apiKey, "GET")))
        }
        if (file.optString("state") == "FAILED") throw RuntimeException("پردازش ویدیو ناموفق بود")
        return file.getString("uri")
    }

    private fun open(url: String, apiKey: String, method: String) =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method; doOutput = method == "POST"
            connectTimeout = 30000; readTimeout = 120000
            setRequestProperty("x-goog-api-key", apiKey)
        }

    private fun read(conn: HttpURLConnection): String {
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
        if (code !in 200..299) {
            val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault(text)
            throw ApiException(code, "خطای $code: $msg")
        }
        return text
    }
}
