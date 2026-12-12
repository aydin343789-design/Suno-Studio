package com.aydin.sunostudio

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/** Uses the working Suno job API, but saves the resulting audio into the phone's Music folder. */
object SunoRemote {
    private const val BASE = "https://suno-studio-2.ai.studio"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    fun download(
        ctx: Context,
        pageUrl: String,
        onPreview: (String, String) -> Unit,
        onProgress: (Float, String) -> Unit
    ): Pair<Uri, String> {
        val jobId = startJob(pageUrl)
        onProgress(-1f, "در حال اتصال به سرویس دانلود Suno…")
        val done = awaitJob(jobId, onPreview, onProgress)
        val fileId = done.optString("fileId").trim()
        val fileName = Store.safeName(
            done.optString("fileName").ifBlank { "Suno-${System.currentTimeMillis()}.mp3" },
            "Suno.mp3"
        )
        if (fileId.isBlank()) throw IllegalStateException("سرویس Suno شناسهٔ فایل خروجی را برنگرداند.")

        val ext = fileName.substringAfterLast('.', "").lowercase()
        val temp = File(ctx.cacheDir, "suno_remote_${System.currentTimeMillis()}.${ext.ifBlank { "mp3" }}")
        try {
            downloadFile(fileId, temp) { p ->
                onProgress(if (p < 0f) -1f else 0.88f + p * 0.07f, "در حال دریافت فایل روی گوشی…")
            }
            if (!temp.exists() || temp.length() < 1000L) {
                throw IllegalStateException("فایل برگشتی از سرویس Suno خالی یا ناقص است.")
            }
            onProgress(0.96f, "در حال ذخیره در Music/Suno Studio…")
            val uri = Store.publish(ctx, temp, fileName, Store.Kind.AUDIO) { p ->
                onProgress(0.96f + p * 0.04f, "در حال ذخیره در گوشی…")
            }
            onProgress(1f, "ذخیره کامل شد.")
            return Pair(uri, fileName)
        } finally {
            temp.delete()
        }
    }

    private fun startJob(pageUrl: String): String {
        val c = URL("$BASE/api/suno/start").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 25000
            c.readTimeout = 35000
            c.doOutput = true
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Origin", BASE)
            c.setRequestProperty("Referer", "$BASE/")
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val body = JSONObject().put("url", pageUrl).toString().toByteArray(Charsets.UTF_8)
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val message = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                throw IllegalStateException(message.ifBlank { "سرویس Suno پاسخ HTTP $code داد." })
            }
            val jobId = JSONObject(text).optString("jobId").trim()
            if (jobId.isBlank()) throw IllegalStateException("سرویس Suno شناسهٔ عملیات را برنگرداند.")
            return jobId
        } finally {
            c.disconnect()
        }
    }

    private fun awaitJob(
        jobId: String,
        onPreview: (String, String) -> Unit,
        onProgress: (Float, String) -> Unit
    ): JSONObject {
        val c = URL("$BASE/api/jobs/${Uri.encode(jobId)}/events").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 25000
            c.readTimeout = 600000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Origin", BASE)
            c.setRequestProperty("Referer", "$BASE/")
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            c.setRequestProperty("Accept", "text/event-stream")
            val code = c.responseCode
            if (code !in 200..299) {
                val text = c.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw IllegalStateException("دریافت وضعیت دانلود Suno ناموفق بود (HTTP $code). ${text.take(120)}")
            }
            BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val event = try {
                        JSONObject(line.substringAfter("data:").trim())
                    } catch (_: Exception) {
                        continue
                    }
                    when (event.optString("type")) {
                        "preview" -> onPreview(
                            event.optString("title").ifBlank { "Suno" },
                            event.optString("meta").ifBlank { "Suno" }
                        )
                        "progress" -> onProgress(
                            event.optDouble("progress", -1.0).toFloat(),
                            event.optString("message").ifBlank { "در حال دریافت آهنگ از Suno…" }
                        )
                        "done" -> return event
                        "error" -> throw IllegalStateException(
                            event.optString("message").ifBlank { "دانلود Suno ناموفق بود." }
                        )
                    }
                }
            }
            throw IllegalStateException("ارتباط با سرویس Suno پیش از پایان دانلود قطع شد.")
        } finally {
            c.disconnect()
        }
    }

    private fun downloadFile(fileId: String, dest: File, onProgress: (Float) -> Unit) {
        val c = URL("$BASE/api/files/${Uri.encode(fileId)}?download=1").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 25000
            c.readTimeout = 180000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Origin", BASE)
            c.setRequestProperty("Referer", "$BASE/")
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            c.setRequestProperty("Accept", "*/*")
            val code = c.responseCode
            if (code !in 200..299) {
                val text = c.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val message = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                throw IllegalStateException(message.ifBlank { "دریافت فایل Suno ناموفق بود (HTTP $code)." })
            }
            val type = (c.contentType ?: "").lowercase()
            if (type.contains("text/html") || type.contains("application/json")) {
                throw IllegalStateException("سرویس Suno به‌جای فایل صوتی، پاسخ متنی فرستاد.")
            }
            val total = c.contentLengthLong
            var copied = 0L
            c.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        copied += n
                        if (total > 0L) onProgress((copied.toFloat() / total).coerceIn(0f, 1f))
                    }
                    output.flush()
                }
            }
        } finally {
            c.disconnect()
        }
    }
}
