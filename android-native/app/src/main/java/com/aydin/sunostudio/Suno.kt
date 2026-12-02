package com.aydin.sunostudio

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class SunoInfo(
    val id: String,
    val title: String,
    val artist: String,
    val image: String,
    val candidates: List<String>,
    val page: String,
    val web: SunoWeb?,
    val audioUrl: String = "",
    val duration: Long = 0L
)

/**
 * دانلودر Suno — پورت کامل روش برنامهٔ Sophy Studio به کاتلین.
 * همهٔ مراحل روی خود گوشی انجام می‌شود و هیچ سرور واسطه‌ای وجود ندارد:
 *
 *  ۱) استخراج شناسهٔ آهنگ (UUID) از لینک (پشتیبانی از لینک کوتاه suno.com/s/…)
 *  ۲) خواندن اطلاعات آهنگ از  studio-api-prod.suno.com/api/clip/{id}
 *  ۳) دریافت صدا:
 *       الف) audio_url (اگر forbidden نباشد)
 *       ب) cdn1.suno.ai/{id}.mp3
 *       ج) استریم رمزشدهٔ CloudFront (m4a) + کلیدهای mango/rights و رمزگشایی
 *          AES-256-GCM (باز کردن key/iv)  و  AES-128-CTR (خود فایل) روی گوشی
 *  ۴) تبدیل به MP3 با FFmpeg داخلی برنامه (۳۲۰kbps)؛ در صورت نبودن FFmpeg، ذخیرهٔ فایل اصلی.
 *  ۵) در آخرین مرحله، به‌عنوان پشتیبان، موتور yt-dlp داخل برنامه.
 */
object Suno {
    private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val SHORT = Regex("suno\\.(?:com|ai)/s/([A-Za-z0-9_-]+)", RegexOption.IGNORE_CASE)
    private val SONG_IN_TEXT = Regex(
        "suno\\.(?:com|ai)(?:\\\\?/)song(?:\\\\?/)([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})",
        RegexOption.IGNORE_CASE
    )

    private const val API = "https://studio-api-prod.suno.com"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    private const val MIN_AUDIO_BYTES = 50_000L

    private fun hostOk(host: String): Boolean {
        val h = host.lowercase()
        return h == "suno.com" || h.endsWith(".suno.com") || h == "suno.ai" || h.endsWith(".suno.ai")
    }

    fun normalizeUrl(raw: String): String? {
        val text = Net.extractUrl(raw)
        if (text.isBlank()) return null
        // شناسهٔ خالی آهنگ (UUID) هم پذیرفته می‌شود
        if (UUID.matchEntire(text.trim()) != null) return "https://suno.com/song/" + text.trim().lowercase()
        val url = try {
            URL(Net.withScheme(text))
        } catch (_: Exception) {
            return null
        }
        if (!hostOk(url.host)) return null
        val q = if (url.query != null) "?" + url.query else ""
        return "https://" + url.host + url.path + q
    }

    // ------------------------------------------------------------------------------------------
    // ۱ و ۲) شناسایی آهنگ و خواندن اطلاعات
    // ------------------------------------------------------------------------------------------

    private fun httpGetText(url: String, accept: String): Triple<Int, String, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = true
            c.connectTimeout = 20000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", DESKTOP_UA)
            c.setRequestProperty("Accept", accept)
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = stream?.use { s ->
                val buf = java.io.ByteArrayOutputStream()
                val tmp = ByteArray(16 * 1024)
                var total = 0
                while (total < 600_000) {
                    val n = s.read(tmp)
                    if (n < 0) break
                    buf.write(tmp, 0, n)
                    total += n
                }
                buf.toString("UTF-8")
            } ?: ""
            return Triple(code, c.url.toString(), body)
        } finally {
            c.disconnect()
        }
    }

    /** لینک کوتاه suno.com/s/… را به شناسهٔ آهنگ تبدیل می‌کند. */
    private fun resolveShort(code: String): String? {
        val (status, finalUrl, body) = httpGetText("https://suno.com/s/$code", "text/html,*/*;q=0.8")
        UUID.find(finalUrl.substringBefore('?'))?.let { return it.value.lowercase() }
        if (status in 200..299) {
            SONG_IN_TEXT.find(body)?.let { return it.groupValues[1].lowercase() }
            UUID.find(body)?.let { return it.value.lowercase() }
        }
        return null
    }

    private fun fixCdn(u: String): String = u.replace("cdn2.suno.ai", "cdn1.suno.ai")

    fun resolve(act: Activity, page: String): SunoInfo {
        var id = UUID.find(page.substringBefore('?'))?.value?.lowercase() ?: ""
        if (id.isEmpty()) {
            val short = SHORT.find(page)?.groupValues?.get(1)
            if (short != null) {
                id = try {
                    resolveShort(short) ?: ""
                } catch (e: Exception) {
                    throw IllegalStateException(
                        "باز کردن لینک کوتاه Suno ممکن نشد: " + (e.message ?: e.javaClass.simpleName).take(100) +
                            "\nاینترنت/VPN را بررسی کنید یا لینک کامل suno.com/song/… را وارد کنید."
                    )
                }
            }
        }
        if (id.isEmpty()) {
            throw IllegalStateException("شناسهٔ آهنگ از لینک پیدا نشد. لینک را به شکل suno.com/song/… یا suno.com/s/… وارد کنید.")
        }

        val json = try {
            val (status, _, body) = httpGetText("$API/api/clip/$id", "application/json")
            if (status == 404) throw IllegalStateException("این آهنگ در Suno پیدا نشد؛ شاید پاک شده یا لینک اشتباه است.")
            if (status !in 200..299) {
                throw IllegalStateException("سرور Suno پاسخ نامعتبر داد (HTTP $status). چند لحظه بعد دوباره تلاش کنید.")
            }
            try {
                JSONObject(body)
            } catch (_: Exception) {
                throw IllegalStateException("پاسخ اطلاعات آهنگ از Suno قابل‌خواندن نبود.")
            }
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException(
                "اتصال به Suno برقرار نشد: " + (e.message ?: e.javaClass.simpleName).take(100) +
                    "\nاینترنت یا VPN خود را بررسی کنید."
            )
        }

        val cid = json.optString("id", id).ifBlank { id }.lowercase()
        val title = json.optString("title", "").trim()
        val artist = json.optString("display_name", "").trim()
        val imageRaw = json.optString("image_url", "").ifBlank { json.optString("image_large_url", "") }
        val image = if (imageRaw.isNotBlank()) fixCdn(imageRaw) else "https://cdn1.suno.ai/image_$cid.jpeg"
        val audioUrl = json.optString("audio_url", "")
        val duration = json.optJSONObject("metadata")?.optDouble("duration", 0.0)?.toLong() ?: 0L

        val streams = ArrayList<String>()
        val mediaUrls = json.optJSONArray("media_urls")
        if (mediaUrls != null) {
            for (i in 0 until mediaUrls.length()) {
                val u = mediaUrls.optJSONObject(i)?.optString("url", "").orEmpty()
                if (u.startsWith("https://") && !streams.contains(u)) streams.add(u)
            }
        }
        val defaultStream = "https://d2lwuy8qc234o3.cloudfront.net/1/clip/$cid.m4a"
        if (!streams.contains(defaultStream)) streams.add(defaultStream)

        return SunoInfo(
            id = cid,
            title = title.ifBlank { "Suno-" + cid.take(8) },
            artist = artist,
            image = image,
            candidates = streams,
            page = "https://suno.com/song/$cid",
            web = null,
            audioUrl = audioUrl,
            duration = duration
        )
    }

    // ------------------------------------------------------------------------------------------
    // ۳) دریافت صدا
    // ------------------------------------------------------------------------------------------

    /** Blocking. progress < 0 means "indeterminate". Returns (uri, file name). */
    fun download(ctx: Context, info: SunoInfo, onProgress: (Float, String) -> Unit): Pair<Uri, String> {
        val stamp = System.currentTimeMillis()
        val rawFile = File(ctx.cacheDir, "suno_$stamp.raw")
        val audioFile = File(ctx.cacheDir, "suno_$stamp.audio")
        val mp3File = File(ctx.cacheDir, "suno_$stamp.mp3")
        val errors = ArrayList<String>()
        var converted: File? = null
        try {
            onProgress(0f, "در حال دریافت فایل صوتی…")
            val ext = obtainAudio(info, rawFile, audioFile, errors, onProgress)
            if (ext != null) {
                val base = Store.safeName(info.title, "Suno-" + info.id.take(8))

                // فایل از قبل MP3 است
                if (ext == "mp3") {
                    val name = "$base.mp3"
                    onProgress(1f, "در حال ذخیره…")
                    return Pair(Store.publish(ctx, audioFile, name, Store.Kind.AUDIO), name)
                }

                // تبدیل به MP3 (۳۲۰kbps) با FFmpeg داخل برنامه
                val src = File(ctx.cacheDir, "suno_$stamp.$ext")
                converted = src
                audioFile.renameTo(src)
                onProgress(0f, "در حال تبدیل به MP3…")
                val err = try {
                    Mp3.runFfmpeg(ctx, src, mp3File, 320, info.duration * 1000L) { p, _ ->
                        onProgress(p, "در حال تبدیل به MP3…")
                    }
                } catch (t: Throwable) {
                    t.message ?: t.javaClass.simpleName
                }
                if (err == null && mp3File.length() > 1000L) {
                    val name = "$base.mp3"
                    onProgress(1f, "در حال ذخیره…")
                    return Pair(Store.publish(ctx, mp3File, name, Store.Kind.AUDIO), name)
                }
                errors.add("تبدیل به MP3: " + (err ?: "خروجی خالی بود").takeLast(100))

                // پشتیبان: ذخیرهٔ فایل اصلی (بدون تبدیل)
                val name = "$base.$ext"
                onProgress(1f, "در حال ذخیره…")
                return Pair(Store.publish(ctx, src, name, Store.Kind.AUDIO), name)
            }

            // پشتیبان نهایی: موتور yt-dlp داخل برنامه (روی خود گوشی)
            if (Engine.state == Engine.State.READY) {
                onProgress(-1f, "تلاش با موتور دانلود داخلی…")
                try {
                    val f = Media.download(ctx, info.page, 0, true, "suno-$stamp") { fr, _ ->
                        if (fr >= 0f) onProgress(fr, "دریافت با موتور دانلود داخلی…")
                    }
                    try {
                        val name = Store.safeName(info.title, "Suno-" + info.id.take(8)) + "." + f.extension.lowercase()
                        val uri = Store.publish(ctx, f, name, Store.Kind.AUDIO)
                        return Pair(uri, name)
                    } finally {
                        f.parentFile?.deleteRecursively()
                    }
                } catch (e: Throwable) {
                    errors.add("yt-dlp: " + (e.message ?: "").lines().lastOrNull { it.isNotBlank() }.orEmpty().take(110))
                }
            }

            throw IllegalStateException(
                "دانلود انجام نشد.\n" + errors.distinct().joinToString("\n") +
                    "\nاینترنت/VPN را بررسی کنید و دوباره تلاش کنید."
            )
        } finally {
            rawFile.delete()
            audioFile.delete()
            mp3File.delete()
            converted?.delete()
        }
    }

    /**
     * سه مرحلهٔ Sophy برای گرفتن صدای سالم. خروجی: پسوند فایل معتبر (در [audioFile])، یا null.
     */
    private fun obtainAudio(
        info: SunoInfo,
        rawFile: File,
        audioFile: File,
        errors: MutableList<String>,
        onProgress: (Float, String) -> Unit
    ): String? {
        val msg = "در حال دریافت فایل صوتی…"

        // ۱) audio_url مستقیم (اگر forbidden نباشد)
        if (info.audioUrl.startsWith("http") && !info.audioUrl.contains("forbidden")) {
            val e = fetchTo(info.audioUrl, audioFile, true) { p -> onProgress(p, msg) }
            val ext = if (e == null) validAudio(audioFile) else null
            if (ext != null) return ext
            errors.add("لینک مستقیم: " + (e ?: "فایل صوتی معتبر نبود"))
        }

        // ۲) cdn1 mp3
        run {
            val e = fetchTo("https://cdn1.suno.ai/${info.id}.mp3", audioFile, true) { p -> onProgress(p, msg) }
            val ext = if (e == null) validAudio(audioFile) else null
            if (ext != null) return ext
            errors.add("CDN: " + (e ?: "فایل صوتی معتبر نبود"))
        }

        // ۳) استریم رمزشدهٔ CloudFront + رمزگشایی روی گوشی
        var rights: Rights? = null
        for (stream in info.candidates) {
            onProgress(0f, msg)
            val e = fetchTo(stream, rawFile, false) { p -> onProgress(p * 0.9f, msg) }
            if (e != null) {
                errors.add("استریم: $e")
                continue
            }
            // اگر فایل از قبل سالم بود
            val clear = validAudio(rawFile)
            if (clear != null) {
                rawFile.copyTo(audioFile, overwrite = true)
                return clear
            }
            try {
                onProgress(0.92f, "در حال رمزگشایی فایل صوتی…")
                if (rights == null) rights = fetchRights(info.id)
                decryptCtr(rawFile, audioFile, rights)
                val ext = validAudio(audioFile)
                if (ext != null) return ext
                errors.add("رمزگشایی: فایل خروجی معتبر نبود")
            } catch (t: Throwable) {
                errors.add("رمزگشایی: " + (t.message ?: t.javaClass.simpleName).take(110))
            }
        }
        return null
    }

    private class Rights(val key: ByteArray, val iv: ByteArray)

    /** درخواست کلیدهای mango/rights و باز کردن key و iv (AES-256-GCM با SHA-256 از glt). */
    private fun fetchRights(id: String): Rights {
        val c = URL("$API/api/mango/rights").openConnection() as HttpURLConnection
        val body: String
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 20000
            c.readTimeout = 30000
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("User-Agent", DESKTOP_UA)
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("Origin", "https://suno.com")
            c.setRequestProperty("Referer", "https://suno.com/")
            val payload = JSONObject().put(
                "content_params",
                JSONObject().put("content_id", id).put("content_type", "clip")
            ).toString()
            c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            if (code !in 200..299) throw IllegalStateException("سرور کلید Suno خطا داد (HTTP $code)")
            body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(64_000) }
        } finally {
            c.disconnect()
        }
        val j = JSONObject(body)
        val glt = j.getString("glt")
        val userKey = MessageDigest.getInstance("SHA-256").digest(glt.toByteArray(Charsets.UTF_8))

        fun unwrap(b64: String, label: String): ByteArray {
            val raw = Base64.decode(b64, Base64.DEFAULT)
            if (raw.size < 28) throw IllegalStateException("دادهٔ $label کوتاه است")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(userKey, "AES"), GCMParameterSpec(128, raw, 0, 12))
            cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
            return cipher.doFinal(raw, 12, raw.size - 12)
        }

        val key = unwrap(j.getString("key"), "key")
        val iv = unwrap(j.getString("iv"), "iv")
        if (key.size != 16) throw IllegalStateException("طول کلید نامعتبر (${key.size})")
        if (iv.size != 16) throw IllegalStateException("طول IV نامعتبر (${iv.size})")
        return Rights(key, iv)
    }

    /** رمزگشایی AES-128-CTR به‌صورت جریانی (بدون بارگذاری کل فایل در حافظه). */
    private fun decryptCtr(src: File, dest: File, rights: Rights) {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(rights.key, "AES"), IvParameterSpec(rights.iv))
        src.inputStream().use { input ->
            dest.outputStream().use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    val out = cipher.update(buf, 0, n)
                    if (out != null) output.write(out)
                }
                val last = cipher.doFinal()
                if (last != null && last.isNotEmpty()) output.write(last)
                output.flush()
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // ابزارها
    // ------------------------------------------------------------------------------------------

    private fun validAudio(f: File): String? {
        if (!f.exists() || f.length() < MIN_AUDIO_BYTES) return null
        return sniffExtension(f)
    }

    /** دریافت یک فایل از آدرس. null یعنی موفق، در غیر این صورت متن کوتاه خطا. */
    private fun fetchTo(urlStr: String, dest: File, rejectText: Boolean, onProgress: (Float) -> Unit): String? {
        val c: HttpURLConnection = try {
            URL(urlStr).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return e.message ?: "آدرس نامعتبر"
        }
        try {
            c.instanceFollowRedirects = true
            c.connectTimeout = 20000
            c.readTimeout = 60000
            c.setRequestProperty("User-Agent", DESKTOP_UA)
            c.setRequestProperty("Accept", "*/*")
            c.setRequestProperty("Accept-Encoding", "identity")
            val code = c.responseCode
            if (code !in 200..299) return "HTTP $code"
            val type = (c.contentType ?: "").lowercase()
            if (rejectText && (type.startsWith("text/") || type.contains("json") || type.contains("xml"))) {
                return "نوع پاسخ نامعتبر ($type)"
            }
            val total = c.contentLengthLong
            var done = 0L
            var last = 0f
            dest.outputStream().use { out ->
                c.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val p = done.toFloat() / total
                            if (p - last >= 0.01f) {
                                last = p
                                onProgress(p.coerceIn(0f, 1f))
                            }
                        }
                    }
                    out.flush()
                }
            }
            if (total > 0 && done != total) return "دانلود ناقص ماند"
            return null
        } catch (e: Exception) {
            return e.message ?: e.javaClass.simpleName
        } finally {
            c.disconnect()
        }
    }

    private fun sniffExtension(f: File): String? {
        val h = ByteArray(12)
        val n = try {
            f.inputStream().use { it.read(h) }
        } catch (_: Exception) {
            -1
        }
        if (n < 12) return null
        fun s(from: Int, len: Int) = String(h, from, len, Charsets.ISO_8859_1)
        val b0 = h[0].toInt() and 0xFF
        val b1 = h[1].toInt() and 0xFF
        return when {
            s(0, 3) == "ID3" -> "mp3"
            b0 == 0xFF && (b1 and 0xE0) == 0xE0 -> "mp3"
            s(4, 4) == "ftyp" -> "m4a"
            s(0, 4) == "RIFF" && s(8, 4) == "WAVE" -> "wav"
            s(0, 4) == "OggS" -> "ogg"
            s(0, 4) == "fLaC" -> "flac"
            else -> null
        }
    }
}
