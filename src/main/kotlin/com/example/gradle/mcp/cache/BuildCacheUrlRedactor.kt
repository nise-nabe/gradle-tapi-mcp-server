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

    private val userInfoPrefix = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@\s]+@""")

    fun redactUserInfo(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            return trimmed
        }
        // Textual surgery instead of URI parsing: rebuilding from decoded
        // components re-encodes escaped separators, and java.net.URI cannot
        // expose internationalized hostnames at all, dropping them from the
        // result. Everything outside userInfo and credential query values
        // stays byte-for-byte identical.
        var result = userInfoPrefix.replace(trimmed, "$1")
        val queryStart = result.indexOf('?')
        if (queryStart >= 0) {
            val fragmentStart = result.indexOf('#', queryStart).takeIf { it >= 0 } ?: result.length
            val query = result.substring(queryStart + 1, fragmentStart)
            val redacted = redactQuery(query)
            if (redacted != query) {
                result = result.substring(0, queryStart + 1) + redacted + result.substring(fragmentStart)
            }
        }
        return result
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
