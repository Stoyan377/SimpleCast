package com.simplecast.network.server

import android.content.Context
import android.net.Uri
import fi.iki.elonen.NanoHTTPD
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class LocalHttpServer(
    private val context: Context,
    port: Int = 8080
) : NanoHTTPD(port) {

    private val mediaMap = java.util.concurrent.ConcurrentHashMap<String, Uri>()

    @Volatile
    private var tvPlayerSid: Long = 0L

    @Volatile
    private var tvPlayerSrc: String = ""

    @Volatile
    private var tvPlayerTitle: String = ""

    @Volatile
    private var tvPlayerMediaType: String = "hls" // "hls", "video", "image"

    @Volatile
    private var tvPlayerCommand: String = "play" // "play", "pause", "stop"

    fun setTvPlayerStream(src: String, title: String, mediaType: String = "hls"): Long {
        val nextSid = tvPlayerSid + 1L
        tvPlayerSrc = src
        tvPlayerTitle = title
        tvPlayerMediaType = mediaType
        tvPlayerCommand = "play"
        tvPlayerSid = nextSid
        return nextSid
    }

    fun setTvPlayerCommand(command: String) {
        tvPlayerCommand = command
    }

    fun registerMedia(id: String, uri: Uri) {
        mediaMap[id] = uri
    }

    fun clearMedia() {
        mediaMap.clear()
    }

    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) {
            return newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, "").apply {
                addHeader("Access-Control-Allow-Origin", "*")
                addHeader("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
                addHeader("Access-Control-Allow-Headers", "*")
            }
        }

        val uri = session.uri

        // IPTV Web Portal endpoint
        if (uri.startsWith("/iptv")) {
            val forceRefresh = (session.queryParameterString ?: "").contains("refresh=1")
            return serveIptvPortal(forceRefresh)
        }

        // Bundled HLS.js asset for LG webOS TV player
        if (uri == "/assets/hls.min.js") {
            return serveAssetJs("hls.min.js")
        }

        // TV Player live state endpoint (for channel switch & play/pause/stop sync)
        if (uri == "/tvplayer/state") {
            return serveTvPlayerState()
        }

        // TV Player page (used on newer LG webOS TVs via com.webos.app.browser)
        if (uri.startsWith("/tvplayer")) {
            return serveTvPlayer(session)
        }

        // Reverse proxy endpoint for web streams
        if (uri.startsWith("/proxy/")) {
            return serveProxy(session)
        }

        if (!uri.startsWith("/media/")) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "404 Not Found")
        }

        val mediaId = uri.substringAfter("/media/")
        val contentUri = mediaMap[mediaId]
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Media Not Found")

        return try {
            val contentResolver = context.contentResolver
            var mimeType = contentResolver.getType(contentUri)

            // Infer mimeType if ContentResolver returns null
            if (mimeType.isNullOrEmpty()) {
                val strUri = contentUri.toString().lowercase()
                mimeType = when {
                    strUri.contains("jpg") || strUri.contains("jpeg") -> "image/jpeg"
                    strUri.contains("png") -> "image/png"
                    strUri.contains("mp4") -> "video/mp4"
                    strUri.contains("mkv") -> "video/x-matroska"
                    strUri.contains("webm") -> "video/webm"
                    strUri.contains("mp3") -> "audio/mpeg"
                    strUri.contains("aac") -> "audio/aac"
                    else -> "video/mp4"
                }
            }

            // Normalize mime type: HEVC content is served in an MP4 container
            if (mimeType.contains("hevc", ignoreCase = true) || mimeType.contains("h265", ignoreCase = true)) {
                mimeType = "video/mp4"
            }

            val isImage = mimeType.startsWith("image/")
            val isVideo = mimeType.startsWith("video/")

            // Determine DLNA features header
            val dlnaFeatures = if (isImage) {
                val pn = if (mimeType.contains("png")) "PNG_LRG" else "JPEG_LRG"
                "DLNA.ORG_PN=$pn;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00D00000000000000000000000000000"
            } else if (isVideo && mimeType.contains("mp4")) {
                // AVC_MP4_MP_HD profile tells Android TV / Philips DLNA renderer that this is
                // an H.264 Main Profile MP4 file, preventing "format not supported" errors
                "DLNA.ORG_PN=AVC_MP4_MP_HD;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            } else {
                "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            }
            val transferMode = if (isImage) "Interactive" else "Streaming"

            // Check if URI is a direct file or ContentResolver URI
            val isFileScheme = contentUri.scheme == "file" || contentUri.path?.startsWith("/") == true
            val fileObj = if (isFileScheme && !contentUri.path.isNullOrEmpty()) java.io.File(contentUri.path!!) else null

            val fileLength: Long = if (fileObj != null && fileObj.exists()) {
                fileObj.length()
            } else {
                val afd = try {
                    contentResolver.openAssetFileDescriptor(contentUri, "r")
                } catch (e: Exception) {
                    null
                }
                val len = afd?.length ?: -1L
                try { afd?.close() } catch (e: Exception) {}
                len
            }

            fun openFreshStream(): InputStream? {
                return if (fileObj != null && fileObj.exists()) {
                    java.io.FileInputStream(fileObj)
                } else {
                    contentResolver.openInputStream(contentUri)
                }
            }

            val rangeHeader = session.headers["range"] ?: session.headers["Range"]

            val response = if (rangeHeader != null && rangeHeader.startsWith("bytes=") && fileLength > 0) {
                var start: Long = 0
                var end: Long = fileLength - 1

                val rangeValue = rangeHeader.substring(6)
                val minusIndex = rangeValue.indexOf('-')
                if (minusIndex > 0) {
                    try {
                        start = rangeValue.substring(0, minusIndex).toLong()
                        if (minusIndex < rangeValue.length - 1) {
                            end = rangeValue.substring(minusIndex + 1).toLong()
                        }
                    } catch (e: NumberFormatException) {
                        e.printStackTrace()
                    }
                }

                if (start >= fileLength) {
                    val res = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "")
                    res.addHeader("Content-Range", "bytes */$fileLength")
                    res
                } else {
                    val contentLength = end - start + 1
                    val inputStream = openFreshStream()
                    if (inputStream != null) {
                        var remaining = start
                        while (remaining > 0) {
                            val skipped = inputStream.skip(remaining)
                            if (skipped <= 0) break
                            remaining -= skipped
                        }
                    }

                    val res = newFixedLengthResponse(
                        Response.Status.PARTIAL_CONTENT,
                        mimeType,
                        inputStream,
                        contentLength
                    )
                    res.addHeader("Content-Range", "bytes $start-$end/$fileLength")
                    res.addHeader("Content-Length", contentLength.toString())
                    res
                }
            } else {
                val inputStream: InputStream? = openFreshStream()
                val res = newFixedLengthResponse(
                    Response.Status.OK,
                    mimeType,
                    inputStream,
                    if (fileLength > 0) fileLength else inputStream?.available()?.toLong() ?: -1L
                )
                if (fileLength > 0) {
                    res.addHeader("Content-Length", fileLength.toString())
                }
                res
            }

            // Universal DLNA HTTP headers for LG webOS, Philips, Android TV & Google TV
            response.addHeader("Accept-Ranges", "bytes")
            response.addHeader("transferMode.dlna.org", transferMode)
            response.addHeader("contentFeatures.dlna.org", dlnaFeatures)
            response.addHeader("Server", "Linux/2.6.0 UPnP/1.0 DLNADOC/1.50 SimpleCast/1.0")
            response.addHeader("Connection", "keep-alive")
            response.addHeader("Access-Control-Allow-Origin", "*")

            response
        } catch (e: Exception) {
            e.printStackTrace()
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Server error: ${e.message}")
        }
    }

    /**
     * Reverse proxy: fetches a remote URL (HTTPS or HTTP) and streams it to the DLNA TV
     * over plain HTTP. This solves the LG webOS HTTPS incompatibility and provides
     * compatible HLS manifests with explicit .m3u8 and .ts endpoints for Android TV.
     *
     * URL formats supported:
     * - /proxy/stream.m3u8?url=<encoded_url>
     * - /proxy/video.mp4?url=<encoded_url>
     * - /proxy/<encoded_url>
     */
    private fun parseQueryParams(queryString: String?): Map<String, String> {
        val map = mutableMapOf<String, String>()
        if (queryString.isNullOrBlank()) return map
        for (pair in queryString.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val key = pair.substring(0, idx)
                val rawVal = pair.substring(idx + 1)
                val decoded = try {
                    java.net.URLDecoder.decode(rawVal, "UTF-8")
                } catch (_: Exception) {
                    rawVal
                }
                map[key] = decoded
            }
        }
        return map
    }

    private fun serveProxy(session: IHTTPSession): Response {
        return try {
            val fullUri = session.uri.substringAfter("/proxy/")
            val params = parseQueryParams(session.queryParameterString)

            val queryCookie = params["cookie"]?.takeIf { it.isNotBlank() }
            val queryUa = params["ua"]?.takeIf { it.isNotBlank() }
            val queryRef = params["ref"]?.takeIf { it.isNotBlank() }

            val remoteUrl = params["url"]?.takeIf { it.isNotBlank() }
                ?: java.net.URLDecoder.decode(fullUri.substringBefore("?"), "UTF-8")

            if (remoteUrl.isBlank()) {
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "No URL provided")
            }

            val conn = URL(remoteUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.instanceFollowRedirects = true

            // Set browser User-Agent (respect channel-specific #EXTVLCOPT UA if supplied)
            conn.setRequestProperty(
                "User-Agent",
                queryUa ?: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Accept-Encoding", "identity") // No compression - stream as-is

            // Forward session/captured cookies if present
            val sessionCookies = queryCookie ?: session.headers["x-proxy-cookie"] ?: session.headers["cookie"]
            if (!sessionCookies.isNullOrEmpty()) {
                conn.setRequestProperty("Cookie", sessionCookies)
            }

            // Forward Referer if present
            val referer = queryRef ?: session.headers["x-proxy-referer"] ?: session.headers["referer"]
            if (!referer.isNullOrEmpty()) {
                conn.setRequestProperty("Referer", referer)
            } else {
                try {
                    val uriObj = URL(remoteUrl)
                    conn.setRequestProperty("Referer", "${uriObj.protocol}://${uriObj.host}/")
                } catch (_: Exception) {}
            }

            // Forward Range header if the TV requests it
            val rangeHeader = session.headers["range"]
            if (!rangeHeader.isNullOrEmpty()) {
                conn.setRequestProperty("Range", rangeHeader)
            }

            val responseCode = conn.responseCode
            if (responseCode >= 400) {
                conn.disconnect()
                val errStatus = Response.Status.lookup(responseCode) ?: Response.Status.INTERNAL_ERROR
                return newFixedLengthResponse(errStatus, MIME_PLAINTEXT, "Upstream HTTP $responseCode")
            }

            val finalUrl = conn.url?.toString() ?: remoteUrl
            val contentType = conn.contentType ?: guessContentType(finalUrl)
            val contentLength = conn.contentLengthLong

            val headerSaysM3u8 = finalUrl.lowercase().contains(".m3u8") ||
                remoteUrl.lowercase().contains(".m3u8") ||
                session.uri.lowercase().contains(".m3u8") ||
                contentType.contains("mpegURL", ignoreCase = true) ||
                contentType.contains("x-mpegurl", ignoreCase = true)

            val rawStream = conn.inputStream
            var isM3u8 = headerSaysM3u8
            var streamToRead: InputStream = rawStream

            // Sniff #EXTM3U header even when stream URL has no .m3u8 extension
            if (!isM3u8 && !contentType.startsWith("video/mp4", ignoreCase = true) && !contentType.startsWith("video/mp2t", ignoreCase = true)) {
                val pushback = java.io.PushbackInputStream(rawStream, 32)
                val probe = ByteArray(32)
                val readCount = pushback.read(probe, 0, probe.size)
                if (readCount > 0) {
                    val prefix = String(probe, 0, readCount, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                    if (prefix.startsWith("#EXTM3U")) {
                        isM3u8 = true
                    }
                    pushback.unread(probe, 0, readCount)
                }
                streamToRead = pushback
            }

            if (isM3u8) {
                // For HLS manifests: rewrite segment URLs to also proxy through us with proper extensions
                val manifestText = streamToRead.bufferedReader(Charsets.UTF_8).readText()
                conn.disconnect()

                val baseUrl = finalUrl.substringBeforeLast("/") + "/"
                val localIp = getLocalIpForProxy()
                val rewrittenManifest = rewriteM3u8(manifestText, baseUrl, localIp, queryCookie, queryUa, queryRef)
                val manifestBytes = rewrittenManifest.toByteArray(Charsets.UTF_8)

                val response = newFixedLengthResponse(
                    Response.Status.OK,
                    "application/x-mpegURL",
                    rewrittenManifest.byteInputStream(),
                    manifestBytes.size.toLong()
                )
                addDlnaStreamingHeaders(response, isHls = true)
                response
            } else {
                // For video segments / direct files: stream through
                val status = if (responseCode == 206) Response.Status.PARTIAL_CONTENT else Response.Status.OK

                val response = newFixedLengthResponse(
                    status,
                    contentType,
                    streamToRead,
                    if (contentLength > 0) contentLength else -1L
                )

                if (responseCode == 206) {
                    val contentRange = conn.getHeaderField("Content-Range")
                    if (!contentRange.isNullOrEmpty()) {
                        response.addHeader("Content-Range", contentRange)
                    }
                }

                if (contentLength > 0) {
                    response.addHeader("Content-Length", contentLength.toString())
                }

                addDlnaStreamingHeaders(response, isHls = false)
                response
            }
        } catch (e: Exception) {
            e.printStackTrace()
            newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                MIME_PLAINTEXT,
                "Proxy error: ${e.message}"
            )
        }
    }

    /**
     * Rewrite HLS manifest URLs so that relative & absolute URLs all go through our proxy.
     */
    private fun rewriteM3u8(
        manifest: String,
        baseUrl: String,
        localIp: String,
        cookie: String? = null,
        ua: String? = null,
        ref: String? = null
    ): String {
        val lines = manifest.lines()
        val sb = StringBuilder()

        val extraQuery = buildString {
            if (!cookie.isNullOrEmpty()) append("&cookie=").append(java.net.URLEncoder.encode(cookie, "UTF-8"))
            if (!ua.isNullOrEmpty()) append("&ua=").append(java.net.URLEncoder.encode(ua, "UTF-8"))
            if (!ref.isNullOrEmpty()) append("&ref=").append(java.net.URLEncoder.encode(ref, "UTF-8"))
        }

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                if (trimmed.contains("URI=\"")) {
                    val rewritten = trimmed.replace(Regex("URI=\"([^\"]+)\"")) { match ->
                        val innerUrl = match.groupValues[1]
                        val fullUrl = resolveUrl(innerUrl, baseUrl)
                        val encoded = java.net.URLEncoder.encode(fullUrl, "UTF-8")
                        val ext = if (fullUrl.lowercase().contains(".m3u8")) "playlist.m3u8" else "segment.ts"
                        "URI=\"http://$localIp:8080/proxy/$ext?url=$encoded$extraQuery\""
                    }
                    sb.appendLine(rewritten)
                } else {
                    sb.appendLine(trimmed)
                }
            } else {
                val fullUrl = resolveUrl(trimmed, baseUrl)
                val encoded = java.net.URLEncoder.encode(fullUrl, "UTF-8")
                val ext = if (fullUrl.lowercase().contains(".m3u8")) "playlist.m3u8" else "segment.ts"
                sb.appendLine("http://$localIp:8080/proxy/$ext?url=$encoded$extraQuery")
            }
        }

        return sb.toString()
    }

    private fun resolveUrl(url: String, baseUrl: String): String {
        return when {
            url.startsWith("http://") || url.startsWith("https://") -> url
            url.startsWith("/") -> {
                val origin = try {
                    val u = URL(baseUrl)
                    "${u.protocol}://${u.host}" + (if (u.port > 0 && u.port != u.defaultPort) ":${u.port}" else "")
                } catch (e: Exception) { baseUrl }
                "$origin$url"
            }
            else -> "$baseUrl$url"
        }
    }

    private fun guessContentType(url: String): String {
        val lower = url.lowercase()
        return when {
            lower.contains(".m3u8") -> "application/x-mpegURL"
            lower.contains(".mpd") -> "application/dash+xml"
            lower.contains(".ts") -> "video/mp2t"
            lower.contains(".mp4") -> "video/mp4"
            lower.contains(".webm") -> "video/webm"
            lower.contains(".mkv") -> "video/x-matroska"
            lower.contains(".aac") -> "audio/aac"
            lower.contains(".mp3") -> "audio/mpeg"
            else -> "video/mp4"
        }
    }

    private fun addDlnaStreamingHeaders(response: Response, isHls: Boolean = false) {
        response.addHeader("Accept-Ranges", "bytes")
        response.addHeader("transferMode.dlna.org", "Streaming")
        val flags = if (isHls) {
            "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=21700000000000000000000000000000"
        } else {
            "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        }
        response.addHeader("contentFeatures.dlna.org", flags)
        response.addHeader("Server", "Linux/2.6.0 UPnP/1.0 DLNADOC/1.50 SimpleCast/1.0")
        response.addHeader("Connection", "keep-alive")
        response.addHeader("Access-Control-Allow-Origin", "*")
        response.addHeader("Access-Control-Allow-Headers", "*")
    }

    private fun getLocalIpForProxy(): String {
        return com.simplecast.network.utils.NetworkUtils.getLocalIpAddress(context) ?: "127.0.0.1"
    }

    private data class IptvItem(
        val title: String,
        val url: String,
        val group: String,
        val ua: String = "",
        val ref: String = ""
    )

    private var cachedIptvHtml: String? = null
    private var lastIptvFetchTime: Long = 0

    private fun extractExtInfTitle(line: String): String {
        // Skip #EXTINF:<duration> and quoted key="value" attributes before the channel title comma
        val match = Regex("""^#EXTINF:[^,"]*(?:"[^"]*"[^,"]*)*,\s*(.*)$""").find(line)
        return match?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    private fun serveIptvPortal(forceRefresh: Boolean = false): Response {
        val currentTime = System.currentTimeMillis()
        if (forceRefresh || cachedIptvHtml == null || (currentTime - lastIptvFetchTime) > 15 * 60 * 1000L) {
            try {
                val url = URL("https://iptv.org.ua/iptv/avto-full.m3u")
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 25000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                )
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")

                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    throw java.io.IOException("HTTP $code from iptv.org.ua")
                }

                val lines = conn.inputStream.bufferedReader(Charsets.UTF_8).readLines()
                conn.disconnect()

                val itemsList = ArrayList<IptvItem>()
                var currentTitle = ""
                var currentGroup = "General"
                var currentUa = ""
                var currentRef = ""

                for (line in lines) {
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    if (trimmed.startsWith("#EXTINF:")) {
                        currentGroup = if (trimmed.contains("group-title=\"")) {
                            trimmed.substringAfter("group-title=\"").substringBefore("\"").ifBlank { "General" }
                        } else {
                            "General"
                        }
                        currentTitle = extractExtInfTitle(trimmed)
                        if (currentTitle.isEmpty()) currentTitle = "Stream ${itemsList.size + 1}"
                        currentUa = ""
                        currentRef = ""
                    } else if (trimmed.startsWith("#EXTGRP:", ignoreCase = true)) {
                        val grp = trimmed.substringAfter(":").trim()
                        if (grp.isNotEmpty()) currentGroup = grp
                    } else if (trimmed.startsWith("#EXTVLCOPT:", ignoreCase = true)) {
                        val opt = trimmed.substringAfter(":").trim()
                        when {
                            opt.startsWith("http-user-agent=", ignoreCase = true) ->
                                currentUa = opt.substringAfter("=").trim()
                            opt.startsWith("http-referrer=", ignoreCase = true) ||
                                opt.startsWith("http-referer=", ignoreCase = true) ->
                                currentRef = opt.substringAfter("=").trim()
                        }
                    } else if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                        val titleToUse = if (currentTitle.isNotEmpty()) currentTitle else "Stream ${itemsList.size + 1}"
                        itemsList.add(IptvItem(titleToUse, trimmed, currentGroup, currentUa, currentRef))
                        currentTitle = ""
                        currentUa = ""
                        currentRef = ""
                    }
                }

                if (itemsList.isNotEmpty()) {
                    cachedIptvHtml = generateIptvHtml(itemsList)
                    lastIptvFetchTime = currentTime
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        val htmlContent = cachedIptvHtml ?: """
            <html><body style='background:#12121c;color:white;font-family:sans-serif;padding:24px;text-align:center;'>
            <h2 style='color:#ff3b47;margin-bottom:10px;'>IPTV Playlist Loading Failed</h2>
            <p style='color:#aaa;margin-bottom:20px;'>Could not load iptv.org.ua playlist. Please check your internet connection and try again.</p>
            <a href='/iptv?refresh=1' style='display:inline-block;background:#ff3b47;color:white;padding:12px 24px;border-radius:10px;text-decoration:none;font-weight:bold;'>🔄 Retry Loading</a>
            </body></html>
        """.trimIndent()
        val htmlBytes = htmlContent.toByteArray(Charsets.UTF_8)
        val res = newFixedLengthResponse(
            Response.Status.OK,
            "text/html; charset=utf-8",
            htmlContent.byteInputStream(),
            htmlBytes.size.toLong()
        )
        res.addHeader("Cache-Control", "no-cache")
        return res
    }

    private fun generateIptvHtml(items: List<IptvItem>): String {
        val jsonArray = org.json.JSONArray()
        for ((index, item) in items.withIndex()) {
            val obj = org.json.JSONObject()
            obj.put("id", index)
            obj.put("title", item.title)
            obj.put("url", item.url)
            obj.put("group", item.group)
            if (item.ua.isNotEmpty()) obj.put("ua", item.ua)
            if (item.ref.isNotEmpty()) obj.put("ref", item.ref)
            jsonArray.put(obj)
        }
        val jsonString = jsonArray.toString()

        return """<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>Free IPTV Stream List</title>
    <style>
        * { box-sizing: border-box; margin: 0; padding: 0; }
        body { background-color: #0e0e17; color: #ffffff; font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; padding: 12px; }
        .header { text-align: center; padding: 10px 0 14px; border-bottom: 1px solid #1a1a2e; margin-bottom: 12px; }
        .title { font-size: 20px; font-weight: 800; color: #ff3b47; margin-bottom: 4px; display: flex; align-items: center; justify-content: center; gap: 8px; }
        .subtitle { font-size: 12px; color: #8a8aa3; }
        .controls { display: flex; flex-direction: column; gap: 8px; margin-bottom: 12px; }
        .search-box, .group-select { width: 100%; padding: 11px 14px; border-radius: 12px; border: 1px solid #2a2a40; background: #1a1a2e; color: #fff; font-size: 14px; outline: none; }
        .search-box:focus, .group-select:focus { border-color: #ff3b47; }
        .top-row { display: flex; align-items: center; justify-content: space-between; margin-bottom: 10px; }
        .count-badge { font-size: 12px; color: #00f2fe; font-weight: 600; }
        .refresh-link { font-size: 12px; color: #ff3b47; text-decoration: none; font-weight: 700; padding: 4px 10px; border-radius: 8px; background: #1a1a2e; }
        .grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(280px, 1fr)); gap: 10px; }
        .card { background: #181828; border-radius: 12px; padding: 12px 14px; border: 1px solid #252538; display: flex; flex-direction: column; justify-content: space-between; }
        .card-header { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; margin-bottom: 8px; }
        .card-title { font-size: 14px; font-weight: 600; color: #e2e2ee; word-break: break-word; line-height: 1.3; }
        .card-group { font-size: 10px; background: #2b2b45; color: #00f2fe; padding: 3px 6px; border-radius: 6px; text-transform: uppercase; font-weight: 700; white-space: nowrap; max-width: 120px; overflow: hidden; text-overflow: ellipsis; }
        .btn-row { display: flex; gap: 8px; margin-top: 6px; }
        .cast-btn { flex: 1; display: inline-flex; align-items: center; justify-content: center; gap: 6px; background: #ff3b47; color: #ffffff; padding: 9px 10px; border-radius: 8px; font-size: 13px; font-weight: 700; border: none; cursor: pointer; }
        .cast-btn:active { background: #c92530; }
        .play-btn { display: inline-flex; align-items: center; justify-content: center; gap: 5px; background: #26263f; color: #00f2fe; padding: 9px 12px; border-radius: 8px; font-size: 13px; font-weight: 700; border: 1px solid #35355a; cursor: pointer; }
        .play-btn:active { background: #323254; }
    </style>
</head>
<body>
    <div class="header">
        <div class="title">📺 IPTV Channels & Movies</div>
        <div class="subtitle">Tap "Cast to TV" to stream directly to LG webOS or Android TV</div>
    </div>
    <div class="controls">
        <input type="text" id="searchInput" class="search-box" placeholder="🔍 Search channels, countries, movies..." oninput="filterChannels()">
        <select id="groupFilter" class="group-select" onchange="filterChannels()">
            <option value="">All Categories</option>
        </select>
    </div>
    <div class="top-row">
        <div class="count-badge" id="countBadge">Loading channels...</div>
        <a href="/iptv?refresh=1" class="refresh-link">↻ Reload List</a>
    </div>
    <div class="grid" id="channelGrid"></div>

    <script>
        let channels = [];
        try {
            channels = $jsonString;
        } catch(e) {
            console.error("Parse error", e);
        }

        const grid = document.getElementById('channelGrid');
        const countBadge = document.getElementById('countBadge');
        const searchInput = document.getElementById('searchInput');
        const groupFilter = document.getElementById('groupFilter');

        function populateGroups() {
            const counts = {};
            for (let i = 0; i < channels.length; i++) {
                const g = channels[i].group || 'General';
                counts[g] = (counts[g] || 0) + 1;
            }
            const optAll = document.createElement('option');
            optAll.value = '';
            optAll.textContent = 'All Categories (' + channels.length + ')';
            groupFilter.innerHTML = '';
            groupFilter.appendChild(optAll);

            Object.keys(counts).forEach(function(g) {
                const opt = document.createElement('option');
                opt.value = g;
                opt.textContent = g + ' (' + counts[g] + ')';
                groupFilter.appendChild(opt);
            });
        }

        function escapeHtml(str) {
            if (!str) return '';
            return String(str).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
        }

        function renderList(items) {
            if (!items || items.length === 0) {
                countBadge.innerText = 'No channels found';
                grid.innerHTML = '<div style="color:#8a8aa3; padding:20px; text-align:center;">No matching streams found</div>';
                return;
            }
            const totalMatched = items.length;
            const visible = items.slice(0, 300);
            countBadge.innerText = totalMatched > 300
                ? 'Showing 300 of ' + totalMatched + ' channels (refine search or category)'
                : 'Showing ' + totalMatched + ' channels & streams';

            grid.innerHTML = visible.map(function(ch) {
                return '<div class="card" id="card-' + ch.id + '">' +
                    '<div class="card-header">' +
                        '<div class="card-title">' + escapeHtml(ch.title) + '</div>' +
                        '<div class="card-group">' + escapeHtml(ch.group) + '</div>' +
                    '</div>' +
                    '<div id="player-box-' + ch.id + '"></div>' +
                    '<div class="btn-row">' +
                        '<button class="cast-btn" onclick="castDirectById(' + ch.id + ')">📺 Cast to TV</button>' +
                        '<button class="play-btn" onclick="previewById(' + ch.id + ')">▶ Preview</button>' +
                    '</div>' +
                '</div>';
            }).join('');
        }

        function castDirectById(id) {
            const ch = channels[id];
            if (!ch) return;
            if (window.AndroidMediaSniffer && window.AndroidMediaSniffer.castDirectly) {
                window.AndroidMediaSniffer.castDirectly(ch.url, ch.title, ch.ua || '', ch.ref || '');
            } else if (window.AndroidMediaSniffer) {
                window.AndroidMediaSniffer.onVideoFound(ch.url, ch.title);
            }
        }

        function previewById(id) {
            const ch = channels[id];
            if (!ch) return;
            if (window.AndroidMediaSniffer) {
                if (window.AndroidMediaSniffer.onIptvStreamFound) {
                    window.AndroidMediaSniffer.onIptvStreamFound(ch.url, ch.title, ch.ua || '', ch.ref || '');
                } else {
                    window.AndroidMediaSniffer.onVideoFound(ch.url, ch.title);
                }
            }
            const playerBox = document.getElementById('player-box-' + ch.id);
            if (playerBox) {
                playerBox.innerHTML = '<video controls autoplay style="width:100%; border-radius:8px; margin:8px 0; background:#000;" src="' + escapeHtml(ch.url) + '"></video>';
            }
        }

        function filterChannels() {
            const query = searchInput.value.toLowerCase().trim();
            const selectedGroup = groupFilter.value;
            const filtered = channels.filter(function(ch) {
                const matchGroup = !selectedGroup || ch.group === selectedGroup;
                if (!matchGroup) return false;
                if (!query) return true;
                return (ch.title && ch.title.toLowerCase().indexOf(query) !== -1) ||
                       (ch.group && ch.group.toLowerCase().indexOf(query) !== -1);
            });
            renderList(filtered);
        }

        populateGroups();
        renderList(channels);
    </script>
</body>
</html>"""
    }

    private fun serveAssetJs(assetName: String): Response {
        return try {
            val stream = context.assets.open(assetName)
            val bytes = stream.readBytes()
            stream.close()
            newFixedLengthResponse(
                Response.Status.OK,
                "application/javascript; charset=utf-8",
                bytes.inputStream(),
                bytes.size.toLong()
            ).apply {
                addHeader("Access-Control-Allow-Origin", "*")
                addHeader("Cache-Control", "max-age=3600")
            }
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Asset not found")
        }
    }

    private fun serveTvPlayerState(): Response {
        val obj = org.json.JSONObject().apply {
            put("sid", tvPlayerSid)
            put("src", tvPlayerSrc)
            put("title", tvPlayerTitle)
            put("type", tvPlayerMediaType)
            put("command", tvPlayerCommand)
        }
        val body = obj.toString()
        val bytes = body.toByteArray(Charsets.UTF_8)
        return newFixedLengthResponse(
            Response.Status.OK,
            "application/json; charset=utf-8",
            bytes.inputStream(),
            bytes.size.toLong()
        ).apply {
            addHeader("Access-Control-Allow-Origin", "*")
            addHeader("Cache-Control", "no-store, no-cache")
        }
    }

    private fun serveTvPlayer(session: IHTTPSession): Response {
        val params = parseQueryParams(session.queryParameterString)
        val initialSid = params["sid"]?.toLongOrNull() ?: tvPlayerSid
        val initialSrc = params["src"]?.takeIf { it.isNotBlank() } ?: tvPlayerSrc
        val initialTitle = params["title"]?.takeIf { it.isNotBlank() } ?: tvPlayerTitle.ifBlank { "Simple Cast" }
        val initialType = params["type"]?.takeIf { it.isNotBlank() } ?: tvPlayerMediaType

        val initialStateJson = org.json.JSONObject().apply {
            put("sid", initialSid)
            put("src", initialSrc)
            put("title", initialTitle)
            put("type", initialType)
            put("command", tvPlayerCommand)
        }.toString()

        val html = """<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>Simple Cast TV Player</title>
    <script src="/assets/hls.min.js"></script>
    <style>
        * { box-sizing: border-box; margin: 0; padding: 0; }
        html, body { width: 100%; height: 100%; background: #000; color: #fff; font-family: sans-serif; overflow: hidden; }
        #video { width: 100vw; height: 100vh; object-fit: contain; background: #000; display: block; }
        #photo { width: 100vw; height: 100vh; object-fit: contain; background: #000; display: none; }
        #hud {
            position: fixed; top: 0; left: 0; right: 0; padding: 24px 36px;
            background: linear-gradient(180deg, rgba(0,0,0,0.85) 0%, rgba(0,0,0,0) 100%);
            display: flex; align-items: center; justify-content: space-between;
            transition: opacity 0.4s ease; pointer-events: none; z-index: 20;
        }
        #hud.hidden { opacity: 0; }
        .badge { background: #ff3b47; color: #fff; font-size: 14px; font-weight: 700; padding: 6px 14px; border-radius: 20px; }
        #titleText { font-size: 26px; font-weight: 700; text-shadow: 0 2px 8px rgba(0,0,0,0.8); max-width: 75vw; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
        #statusBox {
            position: fixed; bottom: 48px; left: 50%; transform: translateX(-50%);
            background: rgba(20, 20, 34, 0.9); border: 1px solid #353555; color: #fff;
            padding: 14px 24px; border-radius: 14px; font-size: 18px; display: none; z-index: 30; text-align: center;
        }
        #unmuteBtn {
            position: fixed; bottom: 48px; right: 48px; background: #ff3b47; color: #fff;
            border: none; border-radius: 12px; padding: 14px 22px; font-size: 18px; font-weight: 700;
            cursor: pointer; display: none; z-index: 40;
        }
    </style>
</head>
<body>
    <div id="hud">
        <div id="titleText">Simple Cast</div>
        <div class="badge" id="statusBadge">LIVE</div>
    </div>
    <video id="video" autoplay playsinline controls></video>
    <img id="photo" alt="Cast Photo" />
    <div id="statusBox"></div>
    <button id="unmuteBtn" onclick="unmuteVideo()">🔇 Press OK / Click to Unmute</button>

    <script>
        const video = document.getElementById('video');
        const photo = document.getElementById('photo');
        const hud = document.getElementById('hud');
        const titleText = document.getElementById('titleText');
        const statusBadge = document.getElementById('statusBadge');
        const statusBox = document.getElementById('statusBox');
        const unmuteBtn = document.getElementById('unmuteBtn');

        let hls = null;
        let currentSid = -1;
        let currentCommand = 'play';
        let hudTimer = null;

        function showHud(text, badge) {
            if (text) titleText.textContent = text;
            if (badge) statusBadge.textContent = badge;
            hud.classList.remove('hidden');
            clearTimeout(hudTimer);
            hudTimer = setTimeout(() => hud.classList.add('hidden'), 4500);
        }

        function showStatus(msg) {
            if (!msg) {
                statusBox.style.display = 'none';
                return;
            }
            statusBox.textContent = msg;
            statusBox.style.display = 'block';
        }

        function unmuteVideo() {
            video.muted = false;
            video.play().catch(() => {});
            unmuteBtn.style.display = 'none';
        }

        function tryPlay() {
            const p = video.play();
            if (p && p.catch) {
                p.catch(function() {
                    video.muted = true;
                    video.play().catch(() => {});
                    unmuteBtn.style.display = 'block';
                });
            }
        }

        function destroyHls() {
            if (hls) {
                try { hls.destroy(); } catch(e) {}
                hls = null;
            }
        }

        function loadMedia(state) {
            currentSid = state.sid;
            currentCommand = state.command || 'play';
            showHud(state.title || 'Simple Cast', state.type === 'image' ? 'PHOTO' : 'CAST');
            showStatus('');
            unmuteBtn.style.display = 'none';

            if (!state.src) {
                showStatus('Waiting for stream from phone...');
                return;
            }

            if (state.type === 'image') {
                destroyHls();
                video.pause();
                video.removeAttribute('src');
                video.style.display = 'none';
                photo.style.display = 'block';
                photo.src = state.src;
                return;
            }

            photo.style.display = 'none';
            video.style.display = 'block';

            const useHls = state.type === 'hls' && typeof Hls !== 'undefined' && Hls.isSupported();
            destroyHls();

            if (useHls) {
                hls = new Hls({
                    enableWorker: true,
                    lowLatencyMode: false,
                    manifestLoadingTimeOut: 15000,
                    levelLoadingTimeOut: 15000,
                    fragLoadingTimeOut: 20000
                });
                let retriedNetwork = false;
                hls.loadSource(state.src);
                hls.attachMedia(video);
                hls.on(Hls.Events.MANIFEST_PARSED, function() {
                    showStatus('');
                    tryPlay();
                });
                hls.on(Hls.Events.ERROR, function(event, data) {
                    if (!data.fatal) return;
                    if (data.type === Hls.ErrorTypes.NETWORK_ERROR && !retriedNetwork) {
                        retriedNetwork = true;
                        hls.startLoad();
                    } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR) {
                        hls.recoverMediaError();
                    } else {
                        // Fallback to native HTML5 video (handles non-HLS streams cleanly)
                        destroyHls();
                        video.src = state.src;
                        tryPlay();
                    }
                });
            } else {
                video.src = state.src;
                tryPlay();
            }
        }

        video.addEventListener('playing', () => showStatus(''));
        video.addEventListener('waiting', () => showStatus('Buffering stream...'));
        video.addEventListener('error', () => showStatus('Stream unavailable or unsupported format'));

        document.addEventListener('keydown', function(e) {
            showHud();
            if (video.muted) unmuteVideo();
            if (e.key === 'Enter' || e.key === ' ' || e.keyCode === 13 || e.keyCode === 415 || e.keyCode === 19) {
                if (video.paused) video.play().catch(() => {}); else video.pause();
            }
        });
        document.addEventListener('mousemove', () => showHud());
        document.addEventListener('click', () => {
            showHud();
            if (video.muted) unmuteVideo();
        });

        function applyCommand(cmd) {
            if (cmd === currentCommand) return;
            currentCommand = cmd;
            if (cmd === 'pause') {
                video.pause();
                showHud(null, 'PAUSED');
            } else if (cmd === 'play') {
                tryPlay();
                showHud(null, 'PLAYING');
            } else if (cmd === 'stop') {
                destroyHls();
                video.pause();
                video.removeAttribute('src');
                video.load();
                showHud(null, 'STOPPED');
                showStatus('Playback stopped');
            }
        }

        // Start initial stream immediately
        const initialState = $initialStateJson;
        loadMedia(initialState);

        // Poll for channel switches & play/pause/stop commands from phone
        setInterval(function() {
            fetch('/tvplayer/state', { cache: 'no-store' })
                .then(r => r.json())
                .then(state => {
                    if (state.sid !== currentSid && state.sid > 0) {
                        loadMedia(state);
                    } else if (state.command) {
                        applyCommand(state.command);
                    }
                })
                .catch(() => {});
        }, 1500);
    </script>
</body>
</html>"""

        val bytes = html.toByteArray(Charsets.UTF_8)
        return newFixedLengthResponse(
            Response.Status.OK,
            "text/html; charset=utf-8",
            bytes.inputStream(),
            bytes.size.toLong()
        ).apply {
            addHeader("Cache-Control", "no-store, no-cache")
            addHeader("Access-Control-Allow-Origin", "*")
        }
    }
}
