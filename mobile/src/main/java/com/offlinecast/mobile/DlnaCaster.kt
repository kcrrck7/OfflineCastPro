package com.offlinecast.mobile

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pure-Kotlin UPnP/DLNA AVTransport SOAP controller.
 * Enables 1-tap offline casting to Samsung Tizen, LG WebOS, Sony, Roku, and DLNA Smart TVs.
 */
object DlnaCaster {

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private suspend fun sendSoap(controlUrl: String, action: String, bodyXml: String): Boolean = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3500
                readTimeout = 3500
                doOutput = true
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPACTION", "\"urn:schemas-upnp-org:service:AVTransport:1#$action\"")
            }
            val envelope = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body>$bodyXml</s:Body></s:Envelope>"
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(envelope) }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun playMedia(controlUrl: String, mediaUrl: String, title: String, mimeType: String): Boolean {
        val didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
            "<dc:title>${escapeXml(title)}</dc:title>" +
            "<res protocolInfo=\"http-get:*:$mimeType:*\">${escapeXml(mediaUrl)}</res>" +
            "</item></DIDL-Lite>"
        val setBody = "<u:SetAVTransportURI xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
            "<InstanceID>0</InstanceID>" +
            "<CurrentURI>${escapeXml(mediaUrl)}</CurrentURI>" +
            "<CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData>" +
            "</u:SetAVTransportURI>"
        if (!sendSoap(controlUrl, "SetAVTransportURI", setBody)) return false
        return resume(controlUrl)
    }

    suspend fun resume(controlUrl: String): Boolean = sendSoap(
        controlUrl,
        "Play",
        "<u:Play xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play>"
    )

    suspend fun pause(controlUrl: String): Boolean = sendSoap(
        controlUrl,
        "Pause",
        "<u:Pause xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID></u:Pause>"
    )

    suspend fun stop(controlUrl: String): Boolean = sendSoap(
        controlUrl,
        "Stop",
        "<u:Stop xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID></u:Stop>"
    )

    suspend fun seekTo(controlUrl: String, positionMs: Long): Boolean {
        val total = (positionMs / 1000L).coerceAtLeast(0L)
        val hh = total / 3600
        val mm = (total % 3600) / 60
        val ss = total % 60
        val target = String.format("%02d:%02d:%02d", hh, mm, ss)
        return sendSoap(
            controlUrl,
            "Seek",
            "<u:Seek xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>$target</Target></u:Seek>"
        )
    }
}
