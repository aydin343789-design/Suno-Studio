package com.aydin.sunostudio

import android.app.Activity
import android.content.Context
import android.net.Uri
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONObject

class SunoInfo(
    val id: String,
    val title: String,
    val artist: String,
    val image: String,
    val candidates: List<String>,
    val page: String,
    val web: SunoWeb?
)

/**
 * Suno downloader with several independent strategies (each is tried until one produces real audio):
 *  1. Hidden WebView reads the page (a real browser is not blocked) -> direct download with the
 *     browser's User-Agent and cookies.
 *  2. Same WebView downloads the bytes from inside the page.
 *  3. The bundled yt-dlp engine (it has its own maintained Suno extractor).
 */
object Suno {
    private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val CDN_IN_PAGE = Regex("https:(?:\\\\/|/){2}cdn\\d*\\.suno\\.ai(?:\\\\/|/)[^\"'\\\\\\s<>]+?\\.(?:mp3|m4a|wav)")

    private fun hostOk(host: String): Boolean {
        val h = host.lowercase()
        return h == "suno.com" || h.endsWith(".suno.com") || h == "suno.ai" || h.endsWith(".suno.ai")
    }

    private fun mediaHostOk(raw: String): Boolean = try {
        val u = URL(raw)
        val h = u.host.lowercase()
        u.protocol == "https" && (hostOk(h) || h.endsWith(".cloudfront.net"))
    } catch (_: Exception) {
        false
    }

    fun normalizeUrl(raw: String): String? {
        val text = Net.extractUrl(raw)
        if (text.isBlank()) return null
        val url = try {
            URL(Net.withScheme(text))
        } catch (_: Exception) {
            return null
        }
        if (!hostOk(url.host)) return null
        val q = if (url.query != null) "?" + url.query else ""
        return "https://" + url.host + url.path + q
    }

    private fun meta(doc: Document, key: String): String =
        doc.select("meta[property=$key], meta[name=$key]").firstOrNull()?.attr("content")?.trim() ?: ""

    private fun splitTitle(ogTitle: String): Pair<String, String> {
        var t = ogTitle.replace(Regex("\\s*[|\\-–—]\\s*Suno.*$", RegexOption.IGNORE_CASE), "").trim()
        var artist = ""
        if (t.contains(" by @")) {
            artist = t.substringAfter(" by @").trim()
            t = t.substringBefore(" by @").trim()
        }
        return Pair(t, artist)
    }

    fun resolve(act: Activity, page: String): SunoInfo {
        var id = UUID.find(page.substringBefore('?'))?.value?.lowercase() ?: ""
        var title = ""
        var artist = ""
        var image = ""
        val found = LinkedHashSet<String>()
        var pageError = ""

        // 1) real browser
        val web = SunoWeb(act)
        val wd = try {
            web.load(page)
        } catch (_: Throwable) {
            null
        }
        if (wd != null) {
            if (id.isEmpty()) id = UUID.find(wd.href.substringBefore('?'))?.value?.lowercase() ?: ""
            val sp = splitTitle(wd.title)
            title = sp.first
            artist = sp.second
            image = wd.image
            found.addAll(wd.urls)
        }

        // 2) plain HTTP page read (works when the WebView could not read it)
        if (title.isBlank() || found.isEmpty()) {
            try {
                val res = Jsoup.connect(page)
                    .userAgent(web.userAgent)
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .referrer("https://www.google.com/")
                    .timeout(20000)
                    .followRedirects(true)
                    .ignoreHttpErrors(true)
                    .maxBodySize(0)
                    .execute()
                if (id.isEmpty()) {
                    id = UUID.find(res.url().toString().substringBefore('?'))?.value?.lowercase() ?: ""
                }
                if (res.statusCode() in 200..299) {
                    val doc = res.parse()
                    for (key in listOf("og:audio", "og:audio:secure_url", "twitter:player:stream")) {
                        val v = meta(doc, key)
                        if (v.startsWith("http")) found.add(v)
                    }
                    for (m in CDN_IN_PAGE.findAll(res.body())) found.add(m.value.replace("\\/", "/"))
                    if (title.isBlank()) {
                        val sp = splitTitle(meta(doc, "og:title").ifBlank { doc.title() })
                        title = sp.first
                        artist = sp.second.ifBlank { meta(doc, "author").trimStart('@') }
                    }
                    if (image.isBlank()) image = meta(doc, "og:image")
                } else {
                    pageError = "HTTP " + res.statusCode()
                }
            } catch (e: Exception) {
                pageError = e.message ?: e.javaClass.simpleName
            }
        }

        // Prefer URLs explicitly containing this track UUID. Some current Suno CDN URLs
        // are opaque/signed and no longer repeat the UUID; only accept those as a fallback
        // when the public page exposed exactly one media URL, avoiding recommendation audio.
        val validMedia = found.filter { mediaHostOk(it) }.distinct()
        val trackMatches = validMedia.filter { it.lowercase().contains(id) }
        val selected = if (trackMatches.isNotEmpty()) trackMatches else if (validMedia.size == 1) validMedia else emptyList()
        val candidates = ArrayList<String>()
        candidates.addAll(selected)
        // Do not invent a CDN URL from the song UUID. Suno media URLs are signed/managed
        // and a guessed cdn1.suno.ai/{id}.mp3 commonly returns HTTP 403.
        if (id.isBlank()) {
            web.close()
            val why = if (pageError.isNotBlank()) " ($pageError)" else ""
            throw IllegalStateException(
                "شناسهٔ آهنگ از لینک پیدا نشد$why. لینک صفحهٔ آهنگ را به شکل suno.com/song/… وارد کنید."
            )
        }
        val canonical = if (id.isNotEmpty()) "https://suno.com/song/$id" else page
        return SunoInfo(id, title.ifBlank { "Suno-" + id.take(8) }, artist, image, candidates, canonical, web)
    }

    /** Blocking. progress < 0 means "indeterminate". Returns (uri, file name). */
    fun download(ctx: Context, info: SunoInfo, onProgress: (Float, String) -> Unit): Pair<Uri, String> {
        val tmp = File(ctx.cacheDir, "suno_" + System.currentTimeMillis() + ".part")
        val errors = ArrayList<String>()
        val web = info.web
        try {
            for (cand in info.candidates) {
                // A) direct download with the browser's identity
                onProgress(0f, "در حال دریافت فایل صوتی…")
                val cookies = web?.cookieHeader(cand) ?: ""
                val ua = web?.userAgent ?: Net.UA
                val errA = fetch(cand, tmp, ua, cookies) { p -> onProgress(p, "در حال دریافت فایل صوتی…") }
                if (errA == null) {
                    val ok = publishIfAudio(ctx, info, tmp, errors)
                    if (ok != null) return ok
                } else {
                    errors.add("مستقیم: $errA")
                }

                // B) download from inside the page
                if (web != null) {
                    onProgress(0f, "تلاش با مرورگر داخلی…")
                    val errB = web.fetchViaPage(cand, tmp) { p -> onProgress(p, "تلاش با مرورگر داخلی…") }
                    if (errB == null) {
                        val ok = publishIfAudio(ctx, info, tmp, errors)
                        if (ok != null) return ok
                    } else {
                        errors.add("مرورگر: " + errB.take(60))
                    }
                }
            }

            // C0) sunodownload.io public-track download API.
            onProgress(-1f, "دریافت از سرویس Suno…")
            try {
                val ioError = downloadViaSunoDownloadIo(info, tmp) { p ->
                    onProgress(p, "دریافت از سرویس Suno…")
                }
                if (ioError == null) {
                    val ok = publishIfAudio(ctx, info, tmp, errors)
                    if (ok != null) return ok
                } else {
                    errors.add("sunodownload.io: $ioError")
                }
            } catch (e: Throwable) {
                errors.add("sunodownload.io: " + (e.message ?: e.javaClass.simpleName).take(120))
            }

            // C) Third-party downloader fallback, only after the direct and io paths.
            onProgress(-1f, "تلاش از مسیر جایگزین Suno…")
            try {
                val proxyError = downloadViaService(info, tmp) { p ->
                    onProgress(p, "دریافت از سرویس جایگزین Suno…")
                }
                if (proxyError == null) {
                    val ok = publishIfAudio(ctx, info, tmp, errors)
                    if (ok != null) return ok
                } else {
                    errors.add("سرویس جایگزین: $proxyError")
                }
            } catch (e: Throwable) {
                errors.add("سرویس جایگزین: " + (e.message ?: e.javaClass.simpleName).take(120))
            }

            // D) Bundled yt-dlp extractor.
            if (Engine.state == Engine.State.READY) {
                onProgress(-1f, "تلاش با موتور دانلود…")
                try {
                    val f = Media.download(ctx, info.page, 0, true, "suno-" + System.currentTimeMillis()) { fr, _ ->
                        if (fr >= 0f) onProgress(fr, "دریافت با موتور دانلود…")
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
            } else {
                errors.add("موتور دانلود آماده نبود")
            }

            throw IllegalStateException(
                "دانلود انجام نشد.\n" + errors.distinct().joinToString("\n") +
                    "\nاگر صفحهٔ آهنگ عمومی است، این خطا لزوماً به معنی خصوصی بودن آن نیست؛ اتصال و سرویس دانلود را بررسی کنید."
            )
        } finally {
            web?.close()
            tmp.delete()
        }
    }


    private const val IO_BASE = "https://sunodownload.io"

    private fun ioConn(pathOrUrl: String, method: String, jsonBody: String?, accept: String, readMs: Int, follow: Boolean = true): HttpURLConnection {
        val full = if (pathOrUrl.startsWith("http")) pathOrUrl else IO_BASE + pathOrUrl
        val c = URL(full).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = follow
        c.connectTimeout = 20000
        c.readTimeout = readMs
        c.requestMethod = method
        c.setRequestProperty("User-Agent", Net.UA)
        c.setRequestProperty("Accept", accept)
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        c.setRequestProperty("Connection", "close")
        c.setRequestProperty("Origin", IO_BASE)
        c.setRequestProperty("Referer", "$IO_BASE/")
        if (jsonBody != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
        }
        return c
    }

    private fun ioErrorText(c: HttpURLConnection, status: Int): String {
        val body = try { c.errorStream?.bufferedReader()?.use { it.readText().take(300) } } catch (_: Exception) { null }
        var msg = try { JSONObject(body ?: "").optString("error") } catch (_: Exception) { "" }
        if (msg.isBlank() && !body.isNullOrBlank()) msg = body.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim().take(70)
        if (status in 300..399) msg = "→ " + (c.getHeaderField("Location") ?: "").take(70)
        return if (status == 429) "تعداد درخواست زیاد است؛ کمی بعد دوباره تلاش کنید"
        else "HTTP $status" + if (msg.isNotBlank()) " ($msg)" else ""
    }
    private fun ioStream(c: HttpURLConnection, dest: File, onProgress: (Float) -> Unit): String? {
        val status = c.responseCode
        if (status !in 200..299) return ioErrorText(c, status)
        val type = (c.contentType ?: "").lowercase()
        if (type.startsWith("text/") || type.contains("json")) {
            val d = try { c.inputStream.bufferedReader().use { it.readText().take(160) } } catch (_: Exception) { "" }
            return "پاسخ متنی به‌جای فایل صوتی: $d"
        }
        val total = c.contentLengthLong
        var done = 0L
        c.inputStream.use { input ->
            dest.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                }
                out.flush()
            }
        }
        if (done < 50_000L) return "فایل دریافتی خیلی کوچک بود ($done bytes)"
        if (sniffExtension(dest) == null) return "خروجی فایل صوتی معتبر نبود ($type)"
        return null
    }

    /**
     * Public-track API flow:
     * GET /api/suno/download?url=<song>&format=mp3
     * POST /api/suno/download {url, format, filename}
     * Then fetch the returned downloadUrl/audioUrl.
     */
    private fun downloadViaSunoDownloadIo(info: SunoInfo, dest: File, onProgress: (Float) -> Unit): String? {
        val encoded = URLEncoder.encode(info.page, "UTF-8")
        var fileName = Store.safeName(info.title, "suno-" + info.id.take(8)) + ".mp3"
        var audioUrl = ""

        // 1) info
        val c1 = ioConn("/api/suno/download?url=$encoded&format=mp3", "GET", null, "application/json", 30000)
        try {
            val st = c1.responseCode
            if (st !in 200..299) return "مرحلهٔ اطلاعات: " + ioErrorText(c1, st)
            val j = try {
                JSONObject(c1.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(256_000) })
            } catch (_: Exception) {
                return "پاسخ اطلاعات قابل‌خواندن نبود"
            }
            if (j.optString("error").isNotBlank()) return j.optString("error").take(140)
            j.optString("defaultFilename").takeIf { it.isNotBlank() }?.let { fileName = it }
            audioUrl = j.optString("audioUrl")
        } finally {
            c1.disconnect()
        }

        // 2) ask for the download link
        var downloadUrl = ""
        var direct = false
        val body2 = JSONObject().put("url", info.page).put("format", "mp3").put("filename", fileName).toString()
        val c2 = ioConn("/api/suno/download", "POST", body2, "application/json", 60000)
        try {
            val st = c2.responseCode
            if (st in 200..299) {
                val j = JSONObject(c2.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(256_000) })
                downloadUrl = j.optString("downloadUrl")
                direct = j.optBoolean("direct", false)
                j.optString("filename").takeIf { it.isNotBlank() }?.let { fileName = it }
            } else if (audioUrl.isBlank()) {
                return "مرحلهٔ لینک دانلود: " + ioErrorText(c2, st)
            }
        } catch (e: Exception) {
            if (audioUrl.isBlank()) return "مرحلهٔ لینک دانلود: " + (e.message ?: e.javaClass.simpleName).take(100)
        } finally {
            c2.disconnect()
        }
        if (downloadUrl.isBlank()) downloadUrl = audioUrl
        if (downloadUrl.isBlank()) return "سرویس لینک دانلود برنگرداند"

        // 3) fetch the audio. Several routes; every failure is reported with its host and reply.
        val problems = ArrayList<String>()
        fun hostTag(u: String) = try { URL(if (u.startsWith("http")) u else IO_BASE + u).host } catch (_: Exception) { "?" }

        fun attempt(label: String, mk: () -> HttpURLConnection): Boolean {
            val c = try { mk() } catch (e: Exception) {
                problems.add("$label: " + (e.message ?: e.javaClass.simpleName).take(60)); return false
            }
            return try {
                val err = ioStream(c, dest, onProgress)
                if (err == null) true else { problems.add("$label: $err"); false }
            } catch (e: Exception) {
                problems.add("$label: " + (e.message ?: e.javaClass.simpleName).take(60)); false
            } finally {
                c.disconnect()
            }
        }
        val acceptAudio = "audio/mpeg,audio/*;q=0.9,*/*;q=0.8"
        // POST that follows redirects by hand (HttpURLConnection does not resend a POST body).
        fun viaProxy(u: String): HttpURLConnection {
            val payload = JSONObject().put("url", u).put("filename", fileName).toString()
            var target = "/api/proxy/file"
            var c = ioConn(target, "POST", payload, acceptAudio, 180000, false)
            var hops = 0
            while (hops < 4) {
                val st = c.responseCode
                val loc = c.getHeaderField("Location")
                if (st !in listOf(301, 302, 303, 307, 308) || loc.isNullOrBlank()) break
                c.disconnect()
                target = try {
                    URL(URL(if (target.startsWith("http")) target else IO_BASE + target), loc).toString()
                } catch (_: Exception) {
                    break
                }
                c = ioConn(target, "POST", payload, acceptAudio, 180000, false)
                hops++
            }
            return c
        }

        // 3a) the route the service itself chose
        val first = attempt(if (direct) "proxy(direct)" else hostTag(downloadUrl)) {
            if (direct) viaProxy(downloadUrl) else ioConn(downloadUrl, "GET", null, acceptAudio, 180000)
        }
        if (first) return null

        // 3a2) the service's server downloads it for us (works when the CDN blocks the phone)
        if (!direct && attempt("proxy") { viaProxy(downloadUrl) }) return null
        if (audioUrl.startsWith("http") && audioUrl != downloadUrl &&
            attempt("proxy(audio)") { viaProxy(audioUrl) }) return null

        // 3a3) bare request with no Origin/Referer, in case the CDN rejects foreign referers
        if (downloadUrl.startsWith("http") && attempt("plain") {
                val c = URL(downloadUrl).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = true
                c.connectTimeout = 20000
                c.readTimeout = 180000
                c.setRequestProperty("User-Agent", Net.UA)
                c.setRequestProperty("Accept", "*/*")
                c
            }) return null

        // 3b) the audio link itself, fetched like Suno's own player would (browser identity)
        val urls = LinkedHashSet<String>()
        if (audioUrl.startsWith("http")) urls.add(audioUrl)
        if (downloadUrl.startsWith("http")) urls.add(downloadUrl)
        for (u in urls) {
            val web = info.web
            val cookies = web?.cookieHeader(u) ?: ""
            val ua = web?.userAgent ?: Net.UA
            val e1 = fetch(u, dest, ua, cookies, onProgress)
            if (e1 == null && sniffExtension(dest) != null) return null
            problems.add(hostTag(u) + " مستقیم: " + (e1 ?: "فایل صوتی نبود"))
            if (web != null) {
                val e2 = web.fetchViaPage(u, dest, onProgress)
                if (e2 == null && sniffExtension(dest) != null) return null
                problems.add(hostTag(u) + " مرورگر: " + (e2 ?: "فایل صوتی نبود").take(60))
            }
        }
        return "دریافت فایل (direct=$direct): " + problems.joinToString(" | ")
    }

    /**
     * Uses the same public API endpoints referenced by the supplied Suno downloader page:
     * GET /api/info?url=... then GET /api/download?url=...&format=mp3&title=...
     * The remote service performs the Suno-side fetch. Only public song-page URLs are sent.
     */
    private fun downloadViaService(info: SunoInfo, dest: File, onProgress: (Float) -> Unit): String? {
        val base = "https://sunodownloader.ai"
        val encodedPage = URLEncoder.encode(info.page, "UTF-8")
        val infoConn = (URL("$base/api/info?url=$encodedPage").openConnection() as HttpURLConnection)
        try {
            infoConn.instanceFollowRedirects = true
            infoConn.connectTimeout = 20000
            infoConn.readTimeout = 30000
            infoConn.setRequestProperty("User-Agent", Net.UA)
            infoConn.setRequestProperty("Accept", "application/json")
            infoConn.setRequestProperty("Referer", "$base/fa/")
            val status = infoConn.responseCode
            if (status !in 200..299) {
                // Preserve a short server diagnostic without exposing request headers/cookies.
                val detail = try {
                    infoConn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(240) }
                } catch (_: Exception) { null }
                return "مرحله اطلاعات سرویس: HTTP $status" +
                    if (detail.isNullOrBlank()) "" else " (${detail.replace(Regex("\\s+"), " ").take(180)})"
            }
            val body = infoConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(256_000) }
            val json = try { JSONObject(body) } catch (_: Exception) {
                return "پاسخ اطلاعات آهنگ قابل‌خواندن نبود"
            }
            if (!json.optBoolean("ok", false)) {
                val serviceMessage = json.optString("error").ifBlank { "سرویس آهنگ را تأیید نکرد" }
                return if (serviceMessage.contains("private or unlisted", ignoreCase = true))
                    "سرویس واسط آهنگ عمومی را تشخیص نداد؛ خصوصی بودن آن تأیید نشده است (پاسخ 403 سرویس)."
                else serviceMessage.take(140)
            }
        } finally {
            infoConn.disconnect()
        }

        val title = info.title.ifBlank { "suno-${info.id.take(8)}" }
        val encodedTitle = URLEncoder.encode(title, "UTF-8")
        val downloadUrl = "$base/api/download?url=$encodedPage&format=mp3&title=$encodedTitle"
        val conn = (URL(downloadUrl).openConnection() as HttpURLConnection)
        try {
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 20000
            conn.readTimeout = 180000
            conn.setRequestProperty("User-Agent", Net.UA)
            conn.setRequestProperty("Accept", "audio/mpeg,audio/*,application/octet-stream,*/*;q=0.8")
            conn.setRequestProperty("Referer", "$base/fa/")
            val status = conn.responseCode
            if (status !in 200..299) {
                val detail = try { conn.errorStream?.bufferedReader()?.use { it.readText().take(180) } } catch (_: Exception) { null }
                return "دانلود سرویس: HTTP $status" + if (detail.isNullOrBlank()) "" else " ($detail)"
            }
            val type = (conn.contentType ?: "").lowercase()
            if (type.contains("text/html") || type.contains("application/json")) {
                val detail = try { conn.inputStream.bufferedReader().use { it.readText().take(180) } } catch (_: Exception) { "" }
                return "سرویس به‌جای فایل صوتی پاسخ متنی داد" + if (detail.isBlank()) "" else ": $detail"
            }
            val total = conn.contentLengthLong
            var done = 0L
            conn.inputStream.use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        done += count
                        if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                    output.flush()
                }
            }
            if (done < 50_000L) return "فایل دریافتی از سرویس خیلی کوچک بود ($done bytes)"
            if (sniffExtension(dest) == null) return "خروجی سرویس فایل صوتی معتبر نبود (نوع: $type)"
            return null
        } finally {
            conn.disconnect()
        }
    }

    private fun publishIfAudio(ctx: Context, info: SunoInfo, tmp: File, errors: MutableList<String>): Pair<Uri, String>? {
        val ext = sniffExtension(tmp)
        if (ext == null) {
            errors.add("پاسخ سرور فایل صوتی نبود")
            return null
        }
        if (tmp.length() < 50_000L) {
            errors.add("فایل دریافتی بسیار کوچک بود")
            return null
        }
        val name = Store.safeName(info.title, "Suno-" + info.id.take(8)) + "." + ext
        val uri = Store.publish(ctx, tmp, name, Store.Kind.AUDIO)
        return Pair(uri, name)
    }

    private fun fetch(urlStr: String, dest: File, ua: String, cookies: String, onProgress: (Float) -> Unit): String? {
        val c: HttpURLConnection = try {
            URL(urlStr).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return e.message ?: "آدرس نامعتبر"
        }
        try {
            c.instanceFollowRedirects = true
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", ua)
            c.setRequestProperty("Accept", "audio/mpeg,audio/*;q=0.9,*/*;q=0.8")
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            c.setRequestProperty("Referer", "https://suno.com/")
            c.setRequestProperty("Origin", "https://suno.com")
            c.setRequestProperty("Accept-Encoding", "identity")
            if (cookies.isNotBlank()) c.setRequestProperty("Cookie", cookies)
            val code = c.responseCode
            if (code !in 200..299) return "HTTP $code"
            val type = (c.contentType ?: "").lowercase()
            if (type.startsWith("text/") || type.contains("json")) return "نوع پاسخ نامعتبر ($type)"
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
                                onProgress(p)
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
