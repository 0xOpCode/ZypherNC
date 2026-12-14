package dev.zyphernc.module

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.security.Principal
import java.security.cert.Certificate
import java.util.Collections
import java.util.LinkedHashMap
import javax.net.ssl.HttpsURLConnection

class MockHttpsURLConnection(
    url: URL,
    private val candidateRules: List<MockRuleStore.Rule>,
    private val proxy: Proxy? = null,
    private val bypassProvider: () -> Unit = {},
    private val clearBypassProvider: () -> Unit = {},
    private val onMockUsed: ((method: String, url: String, reqSize: Int, rule: MockRuleStore.Rule) -> Unit)? = null
) : HttpsURLConnection(url) {

    private val requestBuffer = ByteArrayOutputStream()
    private val pendingReqHeaders = LinkedHashMap<String, MutableList<String>>()
    private var resolvedRule: MockRuleStore.Rule? = null
    private var fallbackConn: HttpURLConnection? = null
    private var resolved = false

    override fun setRequestProperty(key: String?, value: String?) {
        super.setRequestProperty(key, value)
        if (key != null && value != null) {
            pendingReqHeaders[key] = mutableListOf(value)
        }
    }

    override fun addRequestProperty(key: String?, value: String?) {
        super.addRequestProperty(key, value)
        if (key != null && value != null) {
            pendingReqHeaders.getOrPut(key) { mutableListOf() }.add(value)
        }
    }

    private fun resolveTarget(): MockRuleStore.Rule? {
        if (resolved) return resolvedRule
        resolved = true
        val reqMethod = requestMethod ?: "GET"
        val match = candidateRules.firstOrNull {
            it.methodFilter == "ANY" || it.methodFilter.equals(reqMethod, ignoreCase = true)
        }
        if (match != null) {
            resolvedRule = match
            if (match.delayMs > 0L) {
                runCatching { Thread.sleep(match.delayMs) }
            }
            onMockUsed?.invoke(reqMethod, url.toString(), requestBuffer.size(), match)
            return match
        }

        bypassProvider()
        val real = try {
            val conn = if (proxy != null) {
                url.openConnection(proxy) as HttpURLConnection
            } else {
                url.openConnection() as HttpURLConnection
            }
            conn.requestMethod = reqMethod
            conn.connectTimeout = connectTimeout
            conn.readTimeout = readTimeout
            conn.instanceFollowRedirects = instanceFollowRedirects
            conn.useCaches = useCaches
            conn.doInput = doInput
            conn.doOutput = doOutput
            for ((k, vals) in pendingReqHeaders) {
                for (v in vals) conn.addRequestProperty(k, v)
            }
            if (doOutput && requestBuffer.size() > 0) {
                conn.outputStream.use { it.write(requestBuffer.toByteArray()) }
            }
            conn
        } finally {
            clearBypassProvider()
        }
        fallbackConn = real
        return null
    }

    private fun buildHeaders(rule: MockRuleStore.Rule, bodyLen: Int): Map<String?, List<String>> {
        val map = LinkedHashMap<String?, List<String>>()
        map[null] = listOf("HTTP/1.1 ${rule.statusCode} ${statusReason(rule.statusCode)}")
        map["Content-Type"] = listOf(rule.contentType)
        map["Content-Length"] = listOf(bodyLen.toString())
        map["X-ZypherNC-Mock"] = listOf("true")
        for ((k, v) in rule.headers) {
            map[k] = listOf(v)
        }
        return Collections.unmodifiableMap(map)
    }

    override fun connect() {
        val rule = resolveTarget()
        if (rule == null) {
            fallbackConn?.connect()
            return
        }
        connected = true
    }

    override fun disconnect() {
        fallbackConn?.disconnect()
        connected = false
    }

    override fun usingProxy(): Boolean = fallbackConn?.usingProxy() ?: (proxy != null)

    override fun getOutputStream(): OutputStream {
        connected = true
        return requestBuffer
    }

    override fun getResponseCode(): Int {
        val rule = resolveTarget() ?: return fallbackConn!!.responseCode
        responseCode = rule.statusCode
        responseMessage = statusReason(rule.statusCode)
        return rule.statusCode
    }

    override fun getResponseMessage(): String {
        val rule = resolveTarget() ?: return fallbackConn!!.responseMessage
        return statusReason(rule.statusCode)
    }

    override fun getInputStream(): InputStream {
        val rule = resolveTarget() ?: return fallbackConn!!.inputStream
        if (rule.statusCode >= 400) {
            throw FileNotFoundException(url.toString())
        }
        return ByteArrayInputStream(rule.responseBody.toByteArray(Charsets.UTF_8))
    }

    override fun getErrorStream(): InputStream? {
        val rule = resolveTarget() ?: return fallbackConn?.errorStream
        return if (rule.statusCode >= 400) {
            ByteArrayInputStream(rule.responseBody.toByteArray(Charsets.UTF_8))
        } else {
            null
        }
    }

    override fun getContentLength(): Int {
        val rule = resolveTarget() ?: return fallbackConn!!.contentLength
        return rule.responseBody.toByteArray(Charsets.UTF_8).size
    }

    override fun getContentLengthLong(): Long {
        val rule = resolveTarget() ?: return fallbackConn!!.contentLengthLong
        return rule.responseBody.toByteArray(Charsets.UTF_8).size.toLong()
    }

    override fun getContentType(): String {
        val rule = resolveTarget() ?: return fallbackConn!!.contentType
        return rule.contentType
    }

    override fun getContentEncoding(): String? {
        val rule = resolveTarget() ?: return fallbackConn?.contentEncoding
        return rule.headers.entries.firstOrNull { it.key.equals("Content-Encoding", ignoreCase = true) }?.value ?: "utf-8"
    }

    override fun getHeaderField(name: String?): String? {
        val rule = resolveTarget() ?: return fallbackConn?.getHeaderField(name)
        val bodyLen = rule.responseBody.toByteArray(Charsets.UTF_8).size
        val map = buildHeaders(rule, bodyLen)
        if (name == null) return map[null]?.firstOrNull()
        return map.entries.firstOrNull { (k, _) -> k != null && k.equals(name, ignoreCase = true) }
            ?.value?.firstOrNull()
    }

    override fun getHeaderField(n: Int): String? {
        val rule = resolveTarget() ?: return fallbackConn?.getHeaderField(n)
        val map = buildHeaders(rule, rule.responseBody.toByteArray(Charsets.UTF_8).size)
        return map.values.elementAtOrNull(n)?.firstOrNull()
    }

    override fun getHeaderFieldKey(n: Int): String? {
        val rule = resolveTarget() ?: return fallbackConn?.getHeaderFieldKey(n)
        val map = buildHeaders(rule, rule.responseBody.toByteArray(Charsets.UTF_8).size)
        return map.keys.elementAtOrNull(n)
    }

    override fun getHeaderFields(): Map<String?, List<String>> {
        val rule = resolveTarget() ?: return fallbackConn!!.headerFields
        return buildHeaders(rule, rule.responseBody.toByteArray(Charsets.UTF_8).size)
    }

    override fun getCipherSuite(): String =
        (fallbackConn as? HttpsURLConnection)?.cipherSuite ?: "TLS_AES_128_GCM_SHA256"

    override fun getLocalCertificates(): Array<Certificate>? =
        (fallbackConn as? HttpsURLConnection)?.localCertificates

    override fun getServerCertificates(): Array<Certificate> =
        (fallbackConn as? HttpsURLConnection)?.serverCertificates ?: emptyArray()

    override fun getPeerPrincipal(): Principal? =
        (fallbackConn as? HttpsURLConnection)?.peerPrincipal

    override fun getLocalPrincipal(): Principal? =
        (fallbackConn as? HttpsURLConnection)?.localPrincipal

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
