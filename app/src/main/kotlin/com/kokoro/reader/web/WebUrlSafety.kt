package com.kokoro.reader.web

import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class ArxivInfo(
    val paperId: String, // preserves explicit version suffix e.g. "2610.27045v1"
    val absUrl: String,
    val htmlUrl: String,
    val pdfUrl: String
)

data class SharedContentAnalysis(
    val rawText: String,
    val extractedUrl: String?,
    val titleHint: String?,
    val nonUrlProse: String,
    val isAmbiguous: Boolean
)

object WebUrlSafety {

    private val URL_REGEX = Regex("""https?://[^\s<>"'\)\]]+""", RegexOption.IGNORE_CASE)
    private val ARXIV_PATH_REGEX = Regex(
        """^/(?:abs|html|pdf)/([0-9]{4}\.[0-9]{4,5}(?:v\d+)?|[a-z\-]+(?:\.[A-Z]{2})?/[0-9]{7}(?:v\d+)?)(?:\.pdf)?/?$""",
        RegexOption.IGNORE_CASE
    )
    private val TRACKING_PARAMS = setOf(
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content",
        "fbclid", "gclid", "dclid", "msclkid", "mc_cid", "mc_eid",
        "ref", "ref_src", "ref_url", "source", "igshid", "spm", "s", "t"
    )

    /**
     * Validates URL syntax, scheme (http/https only), absence of embedded credentials,
     * and blocks obvious local/private hostnames and IP literals.
     * Note: DNS resolution checks happen in [validateResolvedHost] during network fetches.
     */
    fun normalizeAndValidateUrl(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("Please enter a webpage URL."))

        val candidate = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else if (trimmed.contains("://")) {
            return Result.failure(IllegalArgumentException("Only http and https links are supported."))
        } else if (trimmed.contains('.') && !trimmed.contains(' ')) {
            "https://$trimmed"
        } else {
            return Result.failure(IllegalArgumentException("Please enter a valid http or https URL."))
        }

        val uri = try {
            URI(candidate)
        } catch (e: Exception) {
            return Result.failure(IllegalArgumentException("Invalid URL format."))
        }

        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return Result.failure(IllegalArgumentException("Only http and https links are supported."))
        }

        if (!uri.userInfo.isNullOrEmpty()) {
            return Result.failure(IllegalArgumentException("URLs containing embedded credentials are not allowed."))
        }

        val host = uri.host?.lowercase()?.trim()
            ?: return Result.failure(IllegalArgumentException("URL is missing a valid hostname."))

        if (isBlockedHostLiteral(host)) {
            return Result.failure(IllegalArgumentException("Local or private network addresses cannot be imported."))
        }

        return Result.success(stripTrackingParameters(uri.toASCIIString()))
    }

    fun isBlockedHostLiteral(rawHost: String): Boolean {
        val host = rawHost.lowercase().trim().removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) return true
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
            return true
        }
        // Check IPv4 literals
        val ipv4 = host.split('.')
        if (ipv4.size == 4 && ipv4.all { it.toIntOrNull() in 0..255 }) {
            val a = ipv4[0].toInt()
            val b = ipv4[1].toInt()
            return a == 0 || a == 10 || a == 127 ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127) ||
                a >= 224
        }
        // Check IPv6 loopback / unique local / link-local literals
        if (host == "::1" || host == "::" ||
            host.startsWith("fc") || host.startsWith("fd") ||
            host.startsWith("fe80:") || host.startsWith("::ffff:127.") ||
            host.startsWith("::ffff:10.") || host.startsWith("::ffff:192.168.") ||
            host.startsWith("::ffff:169.254.")
        ) {
            return true
        }
        return false
    }

    fun validateResolvedHost(url: String): Result<Unit> {
        val uri = try { URI(url) } catch (e: Exception) {
            return Result.failure(IllegalArgumentException("Invalid redirect URL."))
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return Result.failure(IllegalArgumentException("Unsafe redirect scheme rejected."))
        }
        if (!uri.userInfo.isNullOrEmpty()) {
            return Result.failure(IllegalArgumentException("Redirect with embedded credentials rejected."))
        }
        val host = uri.host ?: return Result.failure(IllegalArgumentException("Missing host in redirect URL."))
        if (isBlockedHostLiteral(host)) {
            return Result.failure(IllegalArgumentException("Access to local or private network destinations is blocked."))
        }
        return try {
            val addresses = InetAddress.getAllByName(host)
            for (addr in addresses) {
                if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                    addr.isSiteLocalAddress || addr.isMulticastAddress
                ) {
                    return Result.failure(IllegalArgumentException("Access to local or private network destinations is blocked."))
                }
            }
            Result.success(Unit)
        } catch (_: Exception) {
            // Leave unreachable host error to the HTTP fetcher
            Result.success(Unit)
        }
    }

    fun stripTrackingParameters(url: String): String {
        val uri = try { URI(url) } catch (_: Exception) { return url }
        val query = uri.rawQuery ?: return url.substringBefore('#')
        val kept = query.split('&')
            .filter { it.isNotBlank() }
            .filterNot { pair ->
                val key = URLDecoder.decode(pair.substringBefore('='), StandardCharsets.UTF_8.name()).lowercase()
                key in TRACKING_PARAMS || key.startsWith("utm_")
            }
        val cleanQuery = if (kept.isEmpty()) null else kept.joinToString("&")
        return try {
            URI(uri.scheme, uri.authority, uri.path, cleanQuery, null).toASCIIString()
        } catch (_: Exception) {
            url.substringBefore('#')
        }
    }

    fun resolveArxivInfo(url: String): ArxivInfo? {
        val uri = try { URI(url) } catch (_: Exception) { return null }
        val host = uri.host?.lowercase() ?: return null
        if (host != "arxiv.org" && host != "www.arxiv.org" && host != "export.arxiv.org") return null
        val path = uri.path ?: return null
        val match = ARXIV_PATH_REGEX.matchEntire(path) ?: return null
        val rawId = match.groupValues[1]
        return ArxivInfo(
            paperId = rawId,
            absUrl = "https://arxiv.org/abs/$rawId",
            htmlUrl = "https://arxiv.org/html/$rawId",
            pdfUrl = "https://arxiv.org/pdf/$rawId.pdf"
        )
    }

    fun resolveRelativeUrl(baseUrl: String, relative: String): String? {
        val rel = relative.trim()
        if (rel.isEmpty() || rel.startsWith("data:", true) || rel.startsWith("javascript:", true)) return null
        return try {
            val resolved = URI(baseUrl).resolve(rel).toASCIIString()
            val norm = normalizeAndValidateUrl(resolved).getOrNull()
            norm
        } catch (_: Exception) {
            null
        }
    }

    fun encodeQueryValue(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    /**
     * Analyses Android ACTION_SEND shared text to distinguish:
     * - URL only
     * - URL + short title (e.g. Chrome share sheet)
     * - URL + substantial original prose (ambiguous -> let user choose)
     * - Plain text with no URL
     */
    fun extractUrlFromSharedText(sharedText: String): SharedContentAnalysis {
        val trimmed = sharedText.trim()
        val match = URL_REGEX.find(trimmed)
        if (match == null) {
            return SharedContentAnalysis(trimmed, null, null, trimmed, false)
        }
        val rawUrl = match.value.trimEnd('.', ',', ';', ')', ']', '"', '\'')
        val validUrl = normalizeAndValidateUrl(rawUrl).getOrNull()
        val remainder = (trimmed.substring(0, match.range.first) + " " + trimmed.substring(match.range.last + 1))
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('-', '—', '|', ':')
            .trim()

        val wordCount = remainder.split(Regex("""\s+""")).count { it.isNotBlank() }
        val isAmbiguous = validUrl != null && (remainder.length > 140 || wordCount > 24)
        val titleHint = if (validUrl != null && !isAmbiguous && remainder.isNotBlank()) remainder else null

        return SharedContentAnalysis(
            rawText = trimmed,
            extractedUrl = validUrl,
            titleHint = titleHint,
            nonUrlProse = remainder,
            isAmbiguous = isAmbiguous
        )
    }
}
