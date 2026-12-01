package com.simplecast.network.ssdp

import android.content.Context
import com.simplecast.network.utils.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory

data class DlnaDevice(
    val usn: String,
    val friendlyName: String,
    val manufacturer: String = "Unknown",
    val modelName: String = "Smart TV",
    val locationUrl: String,
    val controlUrl: String = "",
    val ipAddress: String,
    val iconUrl: String? = null,
    val hasWebOsSsap: Boolean = false
) {
    val hasDlna: Boolean
        get() = controlUrl.isNotBlank()

    val isLgWebOs: Boolean
        get() {
            if (hasWebOsSsap) return true
            val m = "$manufacturer $modelName $friendlyName".lowercase()
            return m.contains("lg") || m.contains("webos") || m.contains("netcast")
        }

    val isAndroidTv: Boolean
        get() {
            val m = "$manufacturer $modelName $friendlyName".lowercase()
            return m.contains("android") || m.contains("google") ||
                m.contains("chromecast")
        }

    /** True for any non-LG TV (Samsung Tizen, Hisense Vidaa, Android TV, etc.) */
    val isNonLgTv: Boolean
        get() = !isLgWebOs
}

class SsdpDiscoveryManager(private val context: Context) {

    private val _discoveredDevices = MutableStateFlow<List<DlnaDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<DlnaDevice>> = _discoveredDevices.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    suspend fun discoverDevices(timeoutMs: Int = 5000) = withContext(Dispatchers.IO) {
        if (_isScanning.value) return@withContext
        _isScanning.value = true

        val multicastLock = NetworkUtils.createMulticastLock(context)
        multicastLock?.acquire()

        val devicesByIp = mutableMapOf<String, DlnaDevice>()
        val seenLocations = mutableSetOf<String>()

        try {
            val socket = DatagramSocket().apply {
                reuseAddress = true
                soTimeout = 1000
            }

            val group = InetAddress.getByName("239.255.255.250")
            val searchTargets = listOf(
                "urn:schemas-upnp-org:service:AVTransport:1",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:lge-com:service:webos-second-screen:1"
            )

            for (st in searchTargets) {
                val query = "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 3\r\n" +
                        "ST: $st\r\n\r\n"
                val data = query.toByteArray(Charsets.UTF_8)
                socket.send(DatagramPacket(data, data.size, group, 1900))
            }

            val startTime = System.currentTimeMillis()
            val receiveData = ByteArray(4096)

            while (System.currentTimeMillis() - startTime < timeoutMs) {
                try {
                    val receivePacket = DatagramPacket(receiveData, receiveData.size)
                    socket.receive(receivePacket)

                    val response = String(receivePacket.data, 0, receivePacket.length, Charsets.UTF_8)
                    val headers = parseHeaders(response)
                    val location = headers["LOCATION"]
                    val stHeader = (headers["ST"] ?: headers["NT"] ?: "").lowercase()
                    val serverHeader = (headers["SERVER"] ?: "").lowercase()
                    val isWebOsHint = stHeader.contains("webos-second-screen") ||
                        stHeader.contains("lge-com") ||
                        serverHeader.contains("webos")

                    if (!location.isNullOrEmpty() && seenLocations.add(location)) {
                        val device = parseDeviceXml(location, isWebOsHint)
                        if (device != null) {
                            val existing = devicesByIp[device.ipAddress]
                            val merged = if (existing == null) {
                                device
                            } else {
                                mergeDevices(existing, device)
                            }
                            devicesByIp[device.ipAddress] = merged
                            _discoveredDevices.value = devicesByIp.values.toList()
                        }
                    }
                } catch (e: Exception) {
                    // Socket timeout - continue listening until deadline
                }
            }

            socket.close()

        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            multicastLock?.let {
                if (it.isHeld) it.release()
            }
            _isScanning.value = false
        }
    }

    private fun parseHeaders(response: String): Map<String, String> {
        val headers = mutableMapOf<String, String>()
        val lines = response.split("\r\n", "\n")
        for (line in lines) {
            val colonIndex = line.indexOf(':')
            if (colonIndex > 0) {
                val key = line.substring(0, colonIndex).trim().uppercase()
                val value = line.substring(colonIndex + 1).trim()
                headers[key] = value
            }
        }
        return headers
    }

    private fun mergeDevices(existing: DlnaDevice, incoming: DlnaDevice): DlnaDevice {
        val controlUrl = existing.controlUrl.ifBlank { incoming.controlUrl }
        val friendlyName = if (existing.friendlyName != "Smart TV" && existing.friendlyName != "LG TV") {
            existing.friendlyName
        } else {
            incoming.friendlyName
        }
        val manufacturer = if (existing.manufacturer != "Unknown") {
            existing.manufacturer
        } else {
            incoming.manufacturer
        }
        val modelName = if (existing.modelName != "Smart TV" && existing.modelName != "webOS TV") {
            existing.modelName
        } else {
            incoming.modelName
        }
        return existing.copy(
            friendlyName = friendlyName,
            manufacturer = manufacturer,
            modelName = modelName,
            controlUrl = controlUrl,
            hasWebOsSsap = existing.hasWebOsSsap || incoming.hasWebOsSsap
        )
    }

    private fun parseDeviceXml(xmlLocation: String, isWebOsHint: Boolean = false): DlnaDevice? {
        return try {
            val url = URL(xmlLocation)
            val connection = url.openConnection()
            connection.connectTimeout = 3000
            connection.readTimeout = 3000

            val factory = DocumentBuilderFactory.newInstance()
            val builder = factory.newDocumentBuilder()
            val doc = builder.parse(connection.getInputStream())

            doc.documentElement.normalize()

            val friendlyName = doc.getElementsByTagName("friendlyName").item(0)?.textContent?.trim()
                ?.takeIf { it.isNotEmpty() } ?: "Smart TV"
            val manufacturer = doc.getElementsByTagName("manufacturer").item(0)?.textContent?.trim()
                ?.takeIf { it.isNotEmpty() } ?: "Unknown"
            val modelName = doc.getElementsByTagName("modelName").item(0)?.textContent?.trim()
                ?.takeIf { it.isNotEmpty() } ?: "Smart TV"
            val udn = doc.getElementsByTagName("UDN").item(0)?.textContent ?: xmlLocation

            var controlUrl: String? = null
            var hasWebOsService = isWebOsHint

            // Inspect all UPnP services for AVTransport and LG webOS Second Screen
            val serviceList = doc.getElementsByTagName("service")
            for (i in 0 until serviceList.length) {
                val serviceNode = serviceList.item(i) as? org.w3c.dom.Element ?: continue
                val serviceType = serviceNode.getElementsByTagName("serviceType").item(0)?.textContent ?: continue
                if (serviceType.contains("webos-second-screen", ignoreCase = true) ||
                    serviceType.contains("lge-com", ignoreCase = true)
                ) {
                    hasWebOsService = true
                }
                if (controlUrl == null && serviceType.contains("AVTransport")) {
                    val relativeControlUrl = serviceNode.getElementsByTagName("controlURL").item(0)?.textContent
                    if (!relativeControlUrl.isNullOrEmpty()) {
                        controlUrl = if (relativeControlUrl.startsWith("http")) {
                            relativeControlUrl
                        } else {
                            val baseUrl = "${url.protocol}://${url.host}:${if (url.port != -1) url.port else url.defaultPort}"
                            if (relativeControlUrl.startsWith("/")) baseUrl + relativeControlUrl else "$baseUrl/$relativeControlUrl"
                        }
                    }
                }
            }

            val metaLower = "$friendlyName $manufacturer $modelName".lowercase()
            if (metaLower.contains("lg") || metaLower.contains("webos")) {
                hasWebOsService = true
            }

            if (controlUrl != null || hasWebOsService) {
                DlnaDevice(
                    usn = udn,
                    friendlyName = friendlyName,
                    manufacturer = manufacturer,
                    modelName = modelName,
                    locationUrl = xmlLocation,
                    controlUrl = controlUrl ?: "",
                    ipAddress = url.host,
                    hasWebOsSsap = hasWebOsService
                )
            } else null

        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}
