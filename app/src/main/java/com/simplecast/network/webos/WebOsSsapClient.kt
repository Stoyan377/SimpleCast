package com.simplecast.network.webos

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * LG webOS SSAP (Second Screen Application Protocol) WebSocket client.
 *
 * Supports both newer LG webOS TVs (webOS 6 / 22 / 23 / 24 / 25+ via wss://:3001)
 * and older LG webOS TVs (webOS 3 / 4 / 5 via ws://:3000), with persistent
 * client-key pairing and modern signature-free registration manifest.
 */
class WebOsSsapClient(context: Context) {

    private val prefs = context.getSharedPreferences("webos_ssap_keys", Context.MODE_PRIVATE)
    private val connectMutex = Mutex()
    private val requestCounter = AtomicInteger(1)
    private val pendingRequests = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()

    @Volatile
    private var activeSocket: WebSocket? = null

    @Volatile
    private var activeIp: String? = null

    @Volatile
    private var isRegistered: Boolean = false

    @Volatile
    private var registrationDeferred: CompletableDeferred<Boolean>? = null

    private val plainClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    private val tlsClient: OkHttpClient by lazy {
        val trustAllCerts = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        )
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, trustAllCerts, SecureRandom())
        }
        OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustAllCerts[0] as X509TrustManager)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    suspend fun launchBrowser(
        ipAddress: String,
        targetUrl: String,
        onPairingPrompt: () -> Unit = {}
    ): Boolean {
        val launchPayload = JSONObject().apply {
            put("id", "com.webos.app.browser")
            put("params", JSONObject().apply {
                put("target", targetUrl)
            })
        }
        val launched = sendRequest(
            ipAddress = ipAddress,
            uri = "ssap://system.launcher/launch",
            payload = launchPayload,
            onPairingPrompt = onPairingPrompt
        )
        if (launched) return true

        val openPayload = JSONObject().apply {
            put("target", targetUrl)
        }
        return sendRequest(
            ipAddress = ipAddress,
            uri = "ssap://system.launcher/open",
            payload = openPayload,
            onPairingPrompt = onPairingPrompt
        )
    }

    suspend fun openMediaViewer(
        ipAddress: String,
        mediaUrl: String,
        title: String,
        mimeType: String,
        onPairingPrompt: () -> Unit = {}
    ): Boolean {
        val payload = JSONObject().apply {
            put("target", mediaUrl)
            put("title", title)
            put("mimeType", mimeType)
            put("loop", false)
        }
        return sendRequest(
            ipAddress = ipAddress,
            uri = "ssap://media.viewer/open",
            payload = payload,
            onPairingPrompt = onPairingPrompt
        )
    }

    suspend fun mediaPlay(ipAddress: String): Boolean =
        sendRequest(ipAddress, "ssap://media.controls/play", JSONObject())

    suspend fun mediaPause(ipAddress: String): Boolean =
        sendRequest(ipAddress, "ssap://media.controls/pause", JSONObject())

    suspend fun mediaStop(ipAddress: String): Boolean =
        sendRequest(ipAddress, "ssap://media.controls/stop", JSONObject())

    fun disconnect() {
        isRegistered = false
        activeIp = null
        try {
            activeSocket?.close(1000, "Disconnected")
        } catch (_: Exception) {
        }
        activeSocket = null
        registrationDeferred?.cancel()
        registrationDeferred = null
        pendingRequests.values.forEach { it.cancel() }
        pendingRequests.clear()
    }

    private suspend fun sendRequest(
        ipAddress: String,
        uri: String,
        payload: JSONObject,
        onPairingPrompt: () -> Unit = {}
    ): Boolean = withContext(Dispatchers.IO) {
        if (!ensureConnected(ipAddress, onPairingPrompt)) {
            return@withContext false
        }

        val socket = activeSocket ?: return@withContext false
        val reqId = "req_${requestCounter.getAndIncrement()}"
        val deferred = CompletableDeferred<JSONObject>()
        pendingRequests[reqId] = deferred

        val msg = JSONObject().apply {
            put("id", reqId)
            put("type", "request")
            put("uri", uri)
            put("payload", payload)
        }

        val sent = socket.send(msg.toString())
        if (!sent) {
            pendingRequests.remove(reqId)
            return@withContext false
        }

        val response = withTimeoutOrNull(10_000L) {
            deferred.await()
        }
        pendingRequests.remove(reqId)
        if (response == null) return@withContext false

        val type = response.optString("type")
        val resPayload = response.optJSONObject("payload")
        val returnValue = resPayload?.optBoolean("returnValue", true) ?: true
        type != "error" && returnValue
    }

    private suspend fun ensureConnected(
        ipAddress: String,
        onPairingPrompt: () -> Unit
    ): Boolean = connectMutex.withLock {
        if (activeIp == ipAddress && isRegistered && activeSocket != null) {
            return@withLock true
        }

        disconnect()

        val savedKey = prefs.getString("key_$ipAddress", null)

        // Newer webOS (webOS 22/23/24/25+) only accepts wss:// on port 3001;
        // older webOS (3/4/5) uses ws:// on port 3000.
        val endpoints = listOf(
            Pair("wss://$ipAddress:3001", tlsClient),
            Pair("ws://$ipAddress:3000", plainClient)
        )

        for ((wsUrl, client) in endpoints) {
            val connected = connectAndRegister(
                ipAddress = ipAddress,
                wsUrl = wsUrl,
                client = client,
                clientKey = savedKey,
                onPairingPrompt = onPairingPrompt
            )
            if (connected) {
                return@withLock true
            }

            // If we tried with a saved key and it was rejected, clear the stale key and retry once
            if (savedKey != null && activeIp == null && !isRegistered) {
                // Only retry on the same endpoint if socket actually opened and rejected pairing
                val staleCleared = prefs.getString("key_$ipAddress", null) == null
                if (staleCleared) {
                    val retried = connectAndRegister(
                        ipAddress = ipAddress,
                        wsUrl = wsUrl,
                        client = client,
                        clientKey = null,
                        onPairingPrompt = onPairingPrompt
                    )
                    if (retried) return@withLock true
                }
            }
        }
        false
    }

    private suspend fun connectAndRegister(
        ipAddress: String,
        wsUrl: String,
        client: OkHttpClient,
        clientKey: String?,
        onPairingPrompt: () -> Unit
    ): Boolean {
        val regDeferred = CompletableDeferred<Boolean>()
        registrationDeferred = regDeferred

        var promptNotified = false
        val notifyPromptOnce = {
            if (!promptNotified) {
                promptNotified = true
                onPairingPrompt()
            }
        }

        val request = Request.Builder().url(wsUrl).build()
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                activeIp = ipAddress
                activeSocket = webSocket
                if (clientKey.isNullOrBlank()) {
                    notifyPromptOnce()
                }
                val regPayload = buildRegisterPayload(clientKey)
                webSocket.send(regPayload.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val json = JSONObject(text)
                    val id = json.optString("id")
                    val type = json.optString("type")
                    val payload = json.optJSONObject("payload")

                    if (id.startsWith("register_")) {
                        when (type) {
                            "registered" -> {
                                val newKey = payload?.optString("client-key")
                                if (!newKey.isNullOrBlank()) {
                                    prefs.edit().putString("key_$ipAddress", newKey).apply()
                                }
                                isRegistered = true
                                regDeferred.complete(true)
                            }
                            "response" -> {
                                if (payload?.optString("pairingType") == "PROMPT") {
                                    notifyPromptOnce()
                                }
                            }
                            "error" -> {
                                if (!clientKey.isNullOrBlank()) {
                                    prefs.edit().remove("key_$ipAddress").apply()
                                }
                                isRegistered = false
                                activeIp = null
                                regDeferred.complete(false)
                            }
                        }
                        return
                    }

                    pendingRequests.remove(id)?.complete(json)
                } catch (_: Exception) {
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (activeSocket == webSocket) {
                    activeSocket = null
                    activeIp = null
                    isRegistered = false
                }
                regDeferred.complete(false)
                pendingRequests.values.forEach { it.cancel() }
                pendingRequests.clear()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (activeSocket == webSocket) {
                    activeSocket = null
                    activeIp = null
                    isRegistered = false
                }
                regDeferred.complete(false)
            }
        })

        val timeoutMs = if (clientKey.isNullOrBlank()) 30_000L else 6_000L
        val success = withTimeoutOrNull(timeoutMs) {
            regDeferred.await()
        } ?: false

        if (!success) {
            try {
                socket.close(1000, "Handshake failed")
            } catch (_: Exception) {
            }
            if (activeSocket == socket) {
                activeSocket = null
                activeIp = null
                isRegistered = false
            }
        }
        return success
    }

    private fun buildRegisterPayload(clientKey: String?): JSONObject {
        val permissions = JSONArray(
            listOf(
                "LAUNCH",
                "LAUNCH_WEBAPP",
                "APP_TO_APP",
                "CLOSE",
                "CONTROL_AUDIO",
                "CONTROL_DISPLAY",
                "CONTROL_INPUT_MEDIA_PLAYBACK",
                "CONTROL_INPUT_TEXT",
                "CONTROL_MOUSE_AND_KEYBOARD",
                "READ_INSTALLED_APPS",
                "READ_RUNNING_APPS",
                "WRITE_NOTIFICATION_TOAST"
            )
        )

        val manifest = JSONObject().apply {
            put("manifestVersion", 1)
            put("appVersion", "1.1")
            put("permissions", permissions)
        }

        val payload = JSONObject().apply {
            put("forcePairing", false)
            put("pairingType", "PROMPT")
            put("manifest", manifest)
            if (!clientKey.isNullOrBlank()) {
                put("client-key", clientKey)
            }
        }

        return JSONObject().apply {
            put("id", "register_${requestCounter.getAndIncrement()}")
            put("type", "register")
            put("payload", payload)
        }
    }
}
