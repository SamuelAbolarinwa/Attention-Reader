package com.kokoro.reader.web

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.Charset
import java.util.zip.GZIPInputStream

sealed class FetchResult {
    data class Html(val finalUrl: String, val html: String, val contentType: String) : FetchResult()
    data class Pdf(val finalUrl: String, val tempFile: File, val suggestedName: String) : FetchResult()
    data class Failure(val message: String, val httpCode: Int? = null) : FetchResult()
}

/**
 * Lightweight, safe HTTPS fetcher using Android's HttpURLConnection with:
 * - TLS verification preserved (never disabled)
 * - Redirect validation against SSRF/local networks on EVERY hop
 * - Explicit connect/read timeouts and strict response byte caps
 * - gzip decompression and charset detection
 * - Automatic PDF detection via Content-Type or %PDF- magic header
 */
object WebFetcher {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_HTML_BYTES = 12 * 1024 * 1024  // 12 MB
    private const val MAX_PDF_BYTES = 40 * 1024 * 1024   // 40 MB
    private const val MAX_IMAGE_BYTES = 3 * 1024 * 1024  // 3 MB
    private const val USER_AGENT = "AttentionReader/1.3 (Android; Offline Reader)"

    fun fetchPage(
        rawUrl: String,
        tempPdfDir: File,
        isCancelled: () -> Boolean = { false }
    ): FetchResult {
        var currentUrl = WebUrlSafety.normalizeAndValidateUrl(rawUrl).getOrElse {
            return FetchResult.Failure(it.message ?: "Invalid URL.")
        }

        repeat(MAX_REDIRECTS + 1) { hop ->
            if (isCancelled()) return FetchResult.Failure("Import cancelled.")
            WebUrlSafety.validateResolvedHost(currentUrl).getOrElse {
                return FetchResult.Failure(it.message ?: "Blocked network destination.")
            }

            val conn = openConnection(currentUrl)
            try {
                conn.connect()
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                        ?: return FetchResult.Failure("Redirect response missing destination.", code)
                    if (hop == MAX_REDIRECTS) {
                        return FetchResult.Failure("Too many redirects while loading webpage.", code)
                    }
                    val nextUrl = try {
                        URI(currentUrl).resolve(loc).toASCIIString()
                    } catch (_: Exception) {
                        return FetchResult.Failure("Invalid redirect location.", code)
                    }
                    currentUrl = WebUrlSafety.normalizeAndValidateUrl(nextUrl).getOrElse {
                        return FetchResult.Failure(it.message ?: "Unsafe redirect blocked.", code)
                    }
                    return@repeat
                }

                if (code !in 200..299) {
                    val msg = when (code) {
                        401, 403 -> "This webpage requires permission or sign-in (HTTP $code)."
                        404 -> "Webpage not found (HTTP 404)."
                        429 -> "The website temporarily rate-limited requests (HTTP 429)."
                        in 500..599 -> "The website returned a server error (HTTP $code)."
                        else -> "Could not load webpage (HTTP $code)."
                    }
                    return FetchResult.Failure(msg, code)
                }

                val contentType = conn.contentType.orEmpty().lowercase()
                val encoding = conn.contentEncoding.orEmpty().lowercase()
                val rawStream = conn.inputStream
                val input: InputStream = if (encoding.contains("gzip")) GZIPInputStream(rawStream) else rawStream

                input.use { stream ->
                    // Detect PDF by content type or URL extension
                    val isDeclaredPdf = contentType.contains("application/pdf") ||
                        currentUrl.substringBefore('?').endsWith(".pdf", true)

                    if (isDeclaredPdf) {
                        val tempFile = savePdfToTemp(stream, tempPdfDir, isCancelled)
                            ?: return FetchResult.Failure("PDF response was too large or cancelled.")
                        val suggested = currentUrl.substringBefore('?').substringAfterLast('/').ifBlank { "paper.pdf" }
                        return FetchResult.Pdf(currentUrl, tempFile, suggested)
                    }

                    val bytes = readBoundedBytes(stream, MAX_HTML_BYTES, isCancelled)
                        ?: return FetchResult.Failure("Webpage response was too large or cancelled.")

                    // Sniff %PDF- magic header even when server omits proper content-type
                    if (bytes.size >= 5 &&
                        bytes[0] == '%'.code.toByte() &&
                        bytes[1] == 'P'.code.toByte() &&
                        bytes[2] == 'D'.code.toByte() &&
                        bytes[3] == 'F'.code.toByte() &&
                        bytes[4] == '-'.code.toByte()
                    ) {
                        tempPdfDir.mkdirs()
                        val tempFile = File.createTempFile("web_", ".pdf", tempPdfDir)
                        FileOutputStream(tempFile).use { it.write(bytes) }
                        val suggested = currentUrl.substringBefore('?').substringAfterLast('/').ifBlank { "paper.pdf" }
                        return FetchResult.Pdf(currentUrl, tempFile, suggested)
                    }

                    val charset = resolveCharset(contentType, bytes)
                    val html = String(bytes, charset)
                    return FetchResult.Html(currentUrl, html, contentType)
                }
            } catch (e: Exception) {
                if (isCancelled()) return FetchResult.Failure("Import cancelled.")
                val detail = e.localizedMessage?.take(120) ?: "Network error"
                return FetchResult.Failure("Failed to fetch webpage: $detail")
            } finally {
                conn.disconnect()
            }
        }
        return FetchResult.Failure("Too many redirects while loading webpage.")
    }

    fun fetchImageBytes(
        rawUrl: String,
        isCancelled: () -> Boolean = { false }
    ): ByteArray? {
        var currentUrl = WebUrlSafety.normalizeAndValidateUrl(rawUrl).getOrNull() ?: return null
        repeat(MAX_REDIRECTS + 1) { hop ->
            if (isCancelled()) return null
            if (WebUrlSafety.validateResolvedHost(currentUrl).isFailure) return null
            val conn = openConnection(currentUrl)
            try {
                conn.connect()
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    if (hop == MAX_REDIRECTS) return null
                    val nextUrl = try { URI(currentUrl).resolve(loc).toASCIIString() } catch (_: Exception) { return null }
                    currentUrl = WebUrlSafety.normalizeAndValidateUrl(nextUrl).getOrNull() ?: return null
                    return@repeat
                }
                if (code !in 200..299) return null
                val contentType = conn.contentType.orEmpty().lowercase()
                if (contentType.isNotEmpty() && !contentType.startsWith("image/")) return null
                if (contentType.contains("svg")) return null
                val len = conn.contentLengthLong
                if (len > MAX_IMAGE_BYTES) return null
                val stream: InputStream = if (conn.contentEncoding.orEmpty().lowercase().contains("gzip")) {
                    GZIPInputStream(conn.inputStream)
                } else conn.inputStream
                return stream.use { readBoundedBytes(it, MAX_IMAGE_BYTES, isCancelled) }
            } catch (_: Exception) {
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    private fun openConnection(url: String): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false // validated manually per hop
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "text/html,application/xhtml+xml,application/pdf;q=0.9,*/*;q=0.5")
            setRequestProperty("Accept-Encoding", "gzip")
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        }
    }

    private fun savePdfToTemp(stream: InputStream, dir: File, isCancelled: () -> Boolean): File? {
        dir.mkdirs()
        val tempFile = File.createTempFile("web_", ".pdf", dir)
        var total = 0L
        val buf = ByteArray(16 * 1024)
        return try {
            FileOutputStream(tempFile).use { out ->
                while (true) {
                    if (isCancelled()) {
                        tempFile.delete()
                        return null
                    }
                    val n = stream.read(buf)
                    if (n == -1) break
                    total += n
                    if (total > MAX_PDF_BYTES) {
                        tempFile.delete()
                        return null
                    }
                    out.write(buf, 0, n)
                }
            }
            tempFile
        } catch (_: Exception) {
            tempFile.delete()
            null
        }
    }

    private fun readBoundedBytes(stream: InputStream, maxBytes: Int, isCancelled: () -> Boolean): ByteArray? {
        val out = ByteArrayOutputStream(16 * 1024)
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            if (isCancelled()) return null
            val n = stream.read(buf)
            if (n == -1) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun resolveCharset(contentType: String, bytes: ByteArray): Charset {
        val headerMatch = Regex("""charset=([a-zA-Z0-9\-_]+)""").find(contentType)
        if (headerMatch != null) {
            runCatching { return Charset.forName(headerMatch.groupValues[1]) }
        }
        val sniff = String(bytes, 0, minOf(bytes.size, 2048), Charsets.ISO_8859_1)
        val metaMatch = Regex("""charset\s*=\s*["']?([a-zA-Z0-9\-_]+)""", RegexOption.IGNORE_CASE).find(sniff)
        if (metaMatch != null) {
            runCatching { return Charset.forName(metaMatch.groupValues[1]) }
        }
        return Charsets.UTF_8
    }
}
