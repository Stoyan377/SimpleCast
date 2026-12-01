package com.simplecast.ui

import android.app.Application
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.simplecast.network.dlna.DlnaController
import com.simplecast.network.dlna.MediaType
import com.simplecast.network.server.LocalHttpServer
import com.simplecast.network.ssdp.DlnaDevice
import com.simplecast.network.ssdp.SsdpDiscoveryManager
import com.simplecast.network.utils.NetworkUtils
import com.simplecast.network.webos.WebOsSsapClient
import com.simplecast.media.VideoRotationTranscoder
import com.simplecast.service.MediaPlaybackService
import com.simplecast.web.SniffedMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class CastTransport {
    DLNA,
    WEBOS_SSAP
}

data class PlaybackState(
    val isPlaying: Boolean = false,
    val mediaTitle: String = "",
    val mediaUrl: String = "",
    val mediaType: MediaType = MediaType.VIDEO,
    val transport: CastTransport = CastTransport.DLNA
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val ssdpManager = SsdpDiscoveryManager(application)
    private val dlnaController = DlnaController()
    private val webOsSsapClient = WebOsSsapClient(application)
    private val httpServer = LocalHttpServer(application, port = 8080)

    val discoveredDevices: StateFlow<List<DlnaDevice>> = ssdpManager.discoveredDevices
    val isScanning: StateFlow<Boolean> = ssdpManager.isScanning

    private val _selectedDevice = MutableStateFlow<DlnaDevice?>(null)
    val selectedDevice: StateFlow<DlnaDevice?> = _selectedDevice.asStateFlow()

    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private val _sniffedMediaList = MutableStateFlow<List<SniffedMedia>>(emptyList())
    val sniffedMediaList: StateFlow<List<SniffedMedia>> = _sniffedMediaList.asStateFlow()

    private val _showDevicePicker = MutableStateFlow(false)
    val showDevicePicker: StateFlow<Boolean> = _showDevicePicker.asStateFlow()

    val localIpAddress: String?
        get() = NetworkUtils.getLocalIpAddress(getApplication())

    init {
        try {
            httpServer.start()
        } catch (e: Exception) {
            e.printStackTrace()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Toast.makeText(getApplication(), "HTTP server failed to start: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        startDeviceScan()
    }

    fun startDeviceScan() {
        viewModelScope.launch {
            ssdpManager.discoverDevices()
        }
    }

    fun selectDevice(device: DlnaDevice) {
        _selectedDevice.value = device
        _showDevicePicker.value = false
    }

    fun disconnectDevice() {
        val device = _selectedDevice.value
        viewModelScope.launch {
            if (device != null && device.hasDlna) {
                dlnaController.stop(device.controlUrl)
            }
            httpServer.setTvPlayerCommand("stop")
            webOsSsapClient.disconnect()
            _selectedDevice.value = null
            _playbackState.value = PlaybackState()
            httpServer.clearMedia()
            _showDevicePicker.value = false
            MediaPlaybackService.stopService(getApplication())
        }
    }

    fun toggleDevicePicker(show: Boolean) {
        _showDevicePicker.value = show
    }

    fun castLocalMedia(uri: Uri, title: String, isVideo: Boolean) {
        val device = selectedDevice.value
        if (device == null) {
            _showDevicePicker.value = true
            return
        }

        val ip = localIpAddress
        if (ip == null) {
            showToast("Wi-Fi not connected")
            return
        }
        val mediaId = System.currentTimeMillis().toString()
        val mediaType = if (isVideo) MediaType.VIDEO else MediaType.IMAGE
        val contentResolver = getApplication<Application>().contentResolver
        var inferredMime = contentResolver.getType(uri) ?: if (isVideo) "video/mp4" else "image/jpeg"

        viewModelScope.launch {
            var finalUri = uri
            val videoInfo = if (isVideo) withContext(Dispatchers.IO) { getVideoInfo(uri) } else null

            // For resolution in DIDL-Lite:
            // - LG webOS: send raw (un-swapped) dimensions — LG natively reads rotation metadata
            //   and handles orientation itself. Sending swapped 1080x1920 causes LG to allocate
            //   a tiny viewport instead of full-height pillarbox.
            // - Android TV: after transcoding, resolution comes from the transcoder output
            //   (already baked with correct orientation).
            var resolution: String? = null
            if (videoInfo != null && videoInfo.rawWidth > 0 && videoInfo.rawHeight > 0) {
                resolution = "${videoInfo.rawWidth}x${videoInfo.rawHeight}"
            }

            // For Android TV / Philips / Sony / TCL:
            // 1) Rotated videos (90°/270°): Transcode to bake rotation into pixels since
            //    Android TV DLNA renderers ignore MP4 tkhd rotation matrix.
            // 2) HEVC/H.265 videos: Transcode to H.264 since many Android TV DLNA renderers
            //    don't support HEVC and show "format not supported / contains only audio".
            val needsTranscode = isVideo && device.isAndroidTv && videoInfo != null &&
                (videoInfo.rotation != 0 || videoInfo.isHevc)

            if (needsTranscode && videoInfo != null) {
                val reason = if (videoInfo.isHevc && videoInfo.rotation == 0) {
                    "Converting HEVC to H.264 for ${device.friendlyName}..."
                } else {
                    "Adjusting video for ${device.friendlyName}..."
                }
                showToast(reason)
                val transcodeResult = withContext(Dispatchers.IO) {
                    VideoRotationTranscoder().transcode(
                        context = getApplication(),
                        contentUri = uri,
                        rotationDegrees = videoInfo.rotation
                    )
                }
                if (transcodeResult != null) {
                    finalUri = Uri.fromFile(transcodeResult.file)
                    inferredMime = "video/mp4"
                    resolution = "${transcodeResult.width}x${transcodeResult.height}"
                    // Clean up old transcoded files to save storage
                    withContext(Dispatchers.IO) {
                        val rotatedDir = java.io.File(getApplication<Application>().cacheDir, "rotated")
                        rotatedDir.listFiles()?.filter { it != transcodeResult.file }?.forEach { it.delete() }
                    }
                }
            }

            httpServer.registerMedia(mediaId, finalUri)
            val localStreamUrl = "http://$ip:8080/media/$mediaId"

            val dlnaSuccess = if (device.hasDlna) {
                castUrl(
                    device, localStreamUrl, title, mediaType, inferredMime,
                    resolution = resolution
                )
            } else false

            if (dlnaSuccess) {
                dlnaController.play(device.controlUrl)
                _playbackState.value = PlaybackState(
                    isPlaying = true,
                    mediaTitle = title,
                    mediaUrl = localStreamUrl,
                    mediaType = mediaType,
                    transport = CastTransport.DLNA
                )
                MediaPlaybackService.startService(getApplication(), title)
                return@launch
            }

            // Fallback to LG webOS SSAP when DLNA is unavailable or rejected (newer webOS TVs)
            if (device.isLgWebOs) {
                val ssapSuccess = if (!isVideo) {
                    val viewerOk = webOsSsapClient.openMediaViewer(
                        ipAddress = device.ipAddress,
                        mediaUrl = localStreamUrl,
                        title = title,
                        mimeType = inferredMime,
                        onPairingPrompt = { showToast("Accept the connection prompt on your LG TV") }
                    )
                    if (viewerOk) {
                        true
                    } else {
                        val sid = httpServer.setTvPlayerStream(localStreamUrl, title, "image")
                        webOsSsapClient.launchBrowser(
                            ipAddress = device.ipAddress,
                            targetUrl = "http://$ip:8080/tvplayer?sid=$sid",
                            onPairingPrompt = { showToast("Accept the connection prompt on your LG TV") }
                        )
                    }
                } else {
                    val sid = httpServer.setTvPlayerStream(localStreamUrl, title, "video")
                    webOsSsapClient.launchBrowser(
                        ipAddress = device.ipAddress,
                        targetUrl = "http://$ip:8080/tvplayer?sid=$sid",
                        onPairingPrompt = { showToast("Accept the connection prompt on your LG TV") }
                    )
                }

                if (ssapSuccess) {
                    _playbackState.value = PlaybackState(
                        isPlaying = true,
                        mediaTitle = title,
                        mediaUrl = localStreamUrl,
                        mediaType = mediaType,
                        transport = CastTransport.WEBOS_SSAP
                    )
                    MediaPlaybackService.startService(getApplication(), title)
                    return@launch
                }
            }

            showToast("Failed to send media to TV")
        }
    }

    fun castWebMedia(sniffedMedia: SniffedMedia) {
        val device = selectedDevice.value
        if (device == null) {
            _showDevicePicker.value = true
            return
        }

        val ip = localIpAddress
        if (ip == null) {
            showToast("Cannot determine local IP address")
            return
        }

        viewModelScope.launch {
            showToast("Casting to ${device.friendlyName}...")

            // First stop any existing DLNA playback if supported
            if (device.hasDlna) {
                dlnaController.stop(device.controlUrl)
            }

            val lowerUrl = sniffedMedia.url.lowercase()
            val isHls = lowerUrl.contains(".m3u8") ||
                        sniffedMedia.mimeType.contains("mpegURL", ignoreCase = true) ||
                        sniffedMedia.mimeType.contains("m3u8", ignoreCase = true)
            val isTs = lowerUrl.contains(".ts") ||
                       sniffedMedia.mimeType.contains("mp2t", ignoreCase = true) ||
                       sniffedMedia.mimeType.contains("mpeg-ts", ignoreCase = true)
            val isDirectMp4 = !isHls && (lowerUrl.contains(".mp4") || lowerUrl.contains(".webm"))

            // Proxy the web stream through our local HTTP server with explicit extension
            // (stream.m3u8 / video.mp4 / stream.ts) so Android TV media framework detects format accurately
            val encodedUrl = java.net.URLEncoder.encode(sniffedMedia.url, "UTF-8")
            val proxyFileName = when {
                isDirectMp4 -> "video.mp4"
                isTs -> "stream.ts"
                isHls -> "stream.m3u8"
                else -> "stream.m3u8"
            }
            var proxyUrl = "http://$ip:8080/proxy/$proxyFileName?url=$encodedUrl"

            // Attach cookies, User-Agent, and Referer if captured
            if (!sniffedMedia.cookies.isNullOrEmpty()) {
                val encodedCookies = java.net.URLEncoder.encode(sniffedMedia.cookies, "UTF-8")
                proxyUrl += "&cookie=$encodedCookies"
            }
            if (!sniffedMedia.userAgent.isNullOrEmpty()) {
                val encodedUa = java.net.URLEncoder.encode(sniffedMedia.userAgent, "UTF-8")
                proxyUrl += "&ua=$encodedUa"
            }
            if (!sniffedMedia.referrer.isNullOrEmpty()) {
                val encodedRef = java.net.URLEncoder.encode(sniffedMedia.referrer, "UTF-8")
                proxyUrl += "&ref=$encodedRef"
            }

            // For LG webOS TVs (especially newer webOS 6 / 22 / 23 / 24 / 25+):
            // DLNA AVTransport frequently rejects live .m3u8 IPTV streams or isn't exposed.
            // Launch our local HLS.js TV Player in LG's webOS Browser via SSAP (wss://:3001 / ws://:3000).
            if (device.isLgWebOs) {
                val tvType = if (isDirectMp4) "video" else "hls"
                val sid = httpServer.setTvPlayerStream(proxyUrl, sniffedMedia.title, tvType)
                val tvPlayerUrl = "http://$ip:8080/tvplayer?sid=$sid"

                val ssapSuccess = webOsSsapClient.launchBrowser(
                    ipAddress = device.ipAddress,
                    targetUrl = tvPlayerUrl,
                    onPairingPrompt = {
                        showToast("Accept the connection prompt on your LG TV screen")
                    }
                )
                if (ssapSuccess) {
                    _playbackState.value = PlaybackState(
                        isPlaying = true,
                        mediaTitle = sniffedMedia.title,
                        mediaUrl = proxyUrl,
                        mediaType = MediaType.VIDEO,
                        transport = CastTransport.WEBOS_SSAP
                    )
                    showToast("Playing on ${device.friendlyName}")
                    MediaPlaybackService.startService(getApplication(), sniffedMedia.title)
                    return@launch
                }
            }

            if (!device.hasDlna) {
                showToast("Could not connect to ${device.friendlyName}")
                return@launch
            }

            // Normalize the mime the proxy actually serves for DLNA renderers
            val dlnaMime = when {
                isDirectMp4 -> "video/mp4"
                isTs -> "video/vnd.dlna.mpeg-tts"
                sniffedMedia.mimeType.contains("dash", ignoreCase = true) ||
                sniffedMedia.mimeType.contains("mpd", ignoreCase = true) ->
                    "application/dash+xml"
                isHls -> "application/x-mpegURL"
                else -> sniffedMedia.mimeType
            }

            var success = castUrl(device, proxyUrl, sniffedMedia.title, MediaType.VIDEO, dlnaMime)

            // Last resort – try the original URL directly (supported directly by Android TV / Philips / Sony)
            if (!success) {
                success = castUrl(device, sniffedMedia.url, sniffedMedia.title, MediaType.VIDEO, dlnaMime)
            }

            if (success) {
                val playSuccess = dlnaController.play(device.controlUrl)
                if (playSuccess) {
                    _playbackState.value = PlaybackState(
                        isPlaying = true,
                        mediaTitle = sniffedMedia.title,
                        mediaUrl = proxyUrl,
                        mediaType = MediaType.VIDEO,
                        transport = CastTransport.DLNA
                    )
                    showToast("Playing on ${device.friendlyName}")
                    MediaPlaybackService.startService(getApplication(), sniffedMedia.title)
                } else {
                    showToast("URL accepted but playback failed – stream may be DRM-protected")
                }
            } else {
                showToast("TV rejected this stream – try another channel or direct link")
            }
        }
    }

    /**
     * Picks the DLNA SetAVTransportURI strategy.
     * With multi-res DIDL-Lite metadata, both LG webOS and Android TV / Google TV / Philips / Sony
     * receive compatible protocolInfo options matching what the local server actually streams.
     */
    private suspend fun castUrl(
        device: DlnaDevice,
        mediaUrl: String,
        title: String,
        mediaType: MediaType,
        mimeType: String,
        resolution: String? = null
    ): Boolean {
        val lowerMime = mimeType.lowercase()

        val upnpClass = when {
            mediaType == MediaType.IMAGE || lowerMime.contains("image") ->
                "object.item.imageItem.photo"
            mediaType == MediaType.AUDIO || lowerMime.contains("audio") ->
                "object.item.audioItem.musicTrack"
            else -> "object.item.videoItem"
        }

        val fullMeta: suspend () -> Boolean = {
            dlnaController.setAvTransportUri(
                controlUrl = device.controlUrl,
                mediaUrl = mediaUrl,
                title = title,
                mediaType = mediaType,
                mimeType = mimeType,
                resolution = resolution
            )
        }
        val universal: suspend () -> Boolean = {
            dlnaController.setAvTransportUriUniversal(
                controlUrl = device.controlUrl,
                mediaUrl = mediaUrl,
                title = title,
                mimeType = mimeType,
                resolution = resolution
            )
        }
        val custom: suspend () -> Boolean = {
            dlnaController.setAvTransportUriCustom(
                controlUrl = device.controlUrl,
                mediaUrl = mediaUrl,
                title = title,
                upnpClass = upnpClass,
                protocolInfo = "http-get:*:video/mp4:*",
                resolution = resolution
            )
        }
        val raw: suspend () -> Boolean = {
            dlnaController.setAvTransportUriRaw(device.controlUrl, mediaUrl)
        }

        val strategies = listOf(fullMeta, universal, custom, raw)

        for (strategy in strategies) {
            if (strategy()) return true
        }
        return false
    }

    private data class VideoInfo(
        val rawWidth: Int,
        val rawHeight: Int,
        val rotation: Int,
        val isHevc: Boolean
    )

    private fun getVideoInfo(uri: Uri): VideoInfo? {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(getApplication(), uri)
            val rotation = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            val rawWidth = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 0
            val rawHeight = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 0
            val mime = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_MIMETYPE
            )?.lowercase() ?: ""

            val isHevc = mime.contains("hevc") || mime.contains("h265")

            // Return raw (un-swapped) dimensions. The caller decides
            // how to use them based on the target device.
            VideoInfo(rawWidth, rawHeight, rotation, isHevc)
        } catch (e: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    fun togglePlayPause() {
        val device = selectedDevice.value ?: return
        val currentState = playbackState.value

        viewModelScope.launch {
            if (currentState.transport == CastTransport.WEBOS_SSAP) {
                if (currentState.isPlaying) {
                    httpServer.setTvPlayerCommand("pause")
                    webOsSsapClient.mediaPause(device.ipAddress)
                    _playbackState.value = currentState.copy(isPlaying = false)
                } else {
                    httpServer.setTvPlayerCommand("play")
                    webOsSsapClient.mediaPlay(device.ipAddress)
                    _playbackState.value = currentState.copy(isPlaying = true)
                    MediaPlaybackService.startService(getApplication(), currentState.mediaTitle)
                }
            } else if (device.hasDlna) {
                if (currentState.isPlaying) {
                    if (dlnaController.pause(device.controlUrl)) {
                        _playbackState.value = currentState.copy(isPlaying = false)
                    }
                } else {
                    if (dlnaController.play(device.controlUrl)) {
                        _playbackState.value = currentState.copy(isPlaying = true)
                        MediaPlaybackService.startService(getApplication(), currentState.mediaTitle)
                    }
                }
            }
        }
    }

    fun stopPlayback() {
        val device = selectedDevice.value ?: return
        val currentState = playbackState.value
        viewModelScope.launch {
            if (currentState.transport == CastTransport.WEBOS_SSAP) {
                httpServer.setTvPlayerCommand("stop")
                webOsSsapClient.mediaStop(device.ipAddress)
                _playbackState.value = PlaybackState()
                MediaPlaybackService.stopService(getApplication())
            } else if (device.hasDlna) {
                if (dlnaController.stop(device.controlUrl)) {
                    _playbackState.value = PlaybackState()
                    MediaPlaybackService.stopService(getApplication())
                }
            }
        }
    }

    fun onMediaSniffed(media: SniffedMedia) {
        val currentList = _sniffedMediaList.value.toMutableList()
        currentList.removeAll { it.url == media.url }
        currentList.add(0, media)
        _sniffedMediaList.value = currentList
    }

    fun clearSniffedMedia() {
        _sniffedMediaList.value = emptyList()
    }

    private fun showToast(message: String) {
        val app = getApplication<Application>()
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCleared() {
        super.onCleared()
        webOsSsapClient.disconnect()
        httpServer.stop()
    }
}
