package dev.zyphernc.module

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.Principal
import java.security.cert.Certificate
import java.util.Collections
import java.util.LinkedHashMap
import javax.net.ssl.HttpsURLConnection

class MockHttpsURLConnection(
    url: URL,
    private val rule: MockRuleStore.Rule,
    private val onMockUsed: ((method: String, url: String, reqSize: Int) -> Unit)? = null
) : HttpsURLConnection(url) {

    private val bodyBytes: ByteArray = rule.responseBody.toByteArray(Charsets.UTF_8)
    private val requestBuffer = ByteArrayOutputStream()
    private var loggedUse = false

    private val headerMap: Map<String?, List<String>> by lazy {
        val map = LinkedHashMap<String?, List<String>>()
        map[null] = listOf("HTTP/1.1 ${rule.statusCode} ${statusReason(rule.statusCode)}")
        map["Content-Type"] = listOf(rule.contentType)
        map["Content-Length"] = listOf(bodyBytes.size.toString())
        map["X-ZypherNC-Mock"] = listOf("true")
        Collections.unmodifiableMap(map)
    }

    override fun connect() {
        connected = true
    }

    override fun disconnect() {
        connected = false
    }

    override fun usingProxy(): Boolean = false

    override fun getOutputStream(): OutputStream {
        connected = true
        return requestBuffer
    }

    override fun getResponseCode(): Int {
        notifyOnce()
        responseCode = rule.statusCode
        responseMessage = statusReason(rule.statusCode)
        return rule.statusCode
    }

    override fun getResponseMessage(): String {
        notifyOnce()
        return statusReason(rule.statusCode)
    }

    override fun getInputStream(): InputStream {
        notifyOnce()
        if (rule.statusCode >= 400) {
            throw FileNotFoundException(url.toString())
        }
        return ByteArrayInputStream(bodyBytes)
    }

    override fun getErrorStream(): InputStream? {
        notifyOnce()
        return if (rule.statusCode >= 400) ByteArrayInputStream(bodyBytes) else null
    }

    override fun getContentLength(): Int = bodyBytes.size

    override fun getContentLengthLong(): Long = bodyBytes.size.toLong()

    override fun getContentType(): String = rule.contentType

    override fun getContentEncoding(): String = "utf-8"

    override fun getHeaderField(name: String?): String? {
        if (name == null) return headerMap[null]?.firstOrNull()
        return headerMap.entries.firstOrNull { (k, _) -> k != null && k.equals(name, ignoreCase = true) }
            ?.value
            ?.firstOrNull()
    }

    override fun getHeaderField(n: Int): String? = headerMap.values.elementAtOrNull(n)?.firstOrNull()

    override fun getHeaderFieldKey(n: Int): String? = headerMap.keys.elementAtOrNull(n)

    override fun getHeaderFields(): Map<String?, List<String>> = headerMap

    override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"

    override fun getLocalCertificates(): Array<Certificate>? = null

    override fun getServerCertificates(): Array<Certificate> = emptyArray()

    override fun getPeerPrincipal(): Principal? = null

    override fun getLocalPrincipal(): Principal? = null

    private fun notifyOnce() {
        if (loggedUse) return
        loggedUse = true
        onMockUsed?.invoke(requestMethod ?: "GET", url.toString(), requestBuffer.size())
    }

    private fun statusReason(code: Int): String = when (code) {
        200 -> "OK"
        201 -> "Created"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Mock"
    }
}
