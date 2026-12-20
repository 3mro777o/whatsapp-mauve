package com.waarchive.app

import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import javax.net.ssl.SSLException

sealed class ProbeResult {
    data class Ok(val resolvedUrl: String) : ProbeResult()
    enum class ErrorKind { INVALID_URL, UNREACHABLE, NOT_WA_SERVER, TLS, TIMEOUT }
    data class Error(val kind: ErrorKind) : ProbeResult()
}

object ServerUrl {
    private val ALLOWED_SCHEMES = setOf("http", "https")

    fun normalize(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme !in ALLOWED_SCHEMES) return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port
        val defaultPort = (scheme == "https" && port == 443) || (scheme == "http" && port == 80)
        val portPart = if (port > 0 && !defaultPort) ":$port" else ""
        var path = (uri.rawPath ?: "").trimEnd('/')
        if (path == "/login" || path == "/index.html") path = ""
        return "$scheme://$host$portPart$path"
    }

    fun hostLabel(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val host = uri.host ?: return url
        return if (uri.port > 0) "$host:${uri.port}" else host
    }

    fun sameOrigin(urlA: String?, urlB: String?): Boolean {
        if (urlA.isNullOrBlank() || urlB.isNullOrBlank()) return false
        val a = runCatching { URI(urlA) }.getOrNull() ?: return false
        val b = runCatching { URI(urlB) }.getOrNull() ?: return false
        return a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            effectivePort(a) == effectivePort(b)
    }

    private fun effectivePort(uri: URI): Int = when {
        uri.port > 0 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> -1
    }

    fun probe(baseUrl: String): ProbeResult {
        val normalized = normalize(baseUrl) ?: return ProbeResult.Error(ProbeResult.ErrorKind.INVALID_URL)
        return try {
            val (code, body, finalBase) = fetch(normalized, "/api/lock")
            if (code == 200 && body.contains("\"pin\"")) {
                return ProbeResult.Ok(finalBase)
            }
            val (mCode, mBody, mBase) = fetch(finalBase, "/manifest.webmanifest")
            if (mCode == 200 && (mBody.contains("WA Archive") || mBody.contains("WhatsApp Archive") || mBody.contains("start_url"))) {
                return ProbeResult.Ok(mBase)
            }
            ProbeResult.Error(ProbeResult.ErrorKind.NOT_WA_SERVER)
        } catch (_: SocketTimeoutException) {
            ProbeResult.Error(ProbeResult.ErrorKind.TIMEOUT)
        } catch (_: SSLException) {
            ProbeResult.Error(ProbeResult.ErrorKind.TLS)
        } catch (_: Exception) {
            ProbeResult.Error(ProbeResult.ErrorKind.UNREACHABLE)
        }
    }

    private fun fetch(baseUrl: String, endpoint: String): Triple<Int, String, String> {
        var currentBase = baseUrl
        var target = "$baseUrl$endpoint"
        for (hop in 0..2) {
            val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json, */*")
            }
            try {
                val code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location") ?: return Triple(code, "", currentBase)
                    val nextUrl = URL(URL(target), loc).toString()
                    if (nextUrl.endsWith(endpoint)) {
                        currentBase = nextUrl.removeSuffix(endpoint).trimEnd('/')
                    }
                    target = nextUrl
                    continue
                }
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader()?.use { it.readText().take(4096) } ?: ""
                return Triple(code, body, currentBase)
            } finally {
                conn.disconnect()
            }
        }
        return Triple(0, "", currentBase)
    }
}
