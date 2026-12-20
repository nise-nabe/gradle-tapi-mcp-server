package com.example.gradle.mcp.cache

internal object BuildCacheUrlRedactor {
    private const val REMOTE_URL_KEY = "org.gradle.caching.remote.url"
    private const val REDACTED_VALUE = "***"
    private val SENSITIVE_KEY_PATTERN =
        Regex("""(?i)(password|credentials|token|secret|api[_-]?key)""")

    fun sanitizeCacheProperties(properties: Map<String, String>): Map<String, String> =
        properties.mapValues { (key, value) ->
            when {
                key == REMOTE_URL_KEY -> redactUserInfo(value)
                isSensitiveKey(key) -> REDACTED_VALUE
                else -> value
            }
        }

    internal fun isSensitiveKey(key: String): Boolean =
        SENSITIVE_KEY_PATTERN.containsMatchIn(key)

    private val SENSITIVE_QUERY_KEY_PATTERN =
        Regex("""(?i)(password|credentials?|token|secret|api[_-]?key|signature|sig|key)""")

    fun redactUserInfo(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            return trimmed
        }
        return try {
            val uri = java.net.URI(trimmed)
            val redactedQuery = redactQuery(uri.query)
            if (uri.userInfo.isNullOrEmpty() && redactedQuery == uri.query) {
                trimmed
            } else {
                java.net.URI(uri.scheme, null, uri.host, uri.port, uri.path, redactedQuery, uri.fragment).toString()
            }
        } catch (_: Exception) {
            // Best effort for malformed URIs: strip userInfo and drop the
            // query entirely rather than leaking presigned credentials.
            trimmed.replace(Regex("""^(https?://)[^/@]+@"""), "$1")
                .replace(Regex("""\?.*$"""), "")
        }
    }

    /**
     * Redact the values of credential-carrying query parameters. Remote
     * caches behind presigned URLs (S3-style `X-Amz-Signature`, shared token
     * parameters) otherwise leak valid credentials through
     * `gradle_get_build_cache_status` even when the URL has no userInfo.
     */
    internal fun redactQuery(query: String?): String? {
        if (query.isNullOrEmpty()) {
            return query
        }
        return query.split('&').joinToString("&") { pair ->
            val key = pair.substringBefore('=')
            if (SENSITIVE_QUERY_KEY_PATTERN.containsMatchIn(key)) {
                "$key=$REDACTED_VALUE"
            } else {
                pair
            }
        }
    }
}
