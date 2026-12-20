package com.example.gradle.mcp.protocol

/**
 * Caps a response text field at [maxChars]; the second element reports whether
 * the text was cut so callers can mark the entry as truncated.
 */
fun truncateResponseText(text: String, maxChars: Int?): Pair<String, Boolean> =
    if (maxChars == null || text.length <= maxChars) {
        text to false
    } else {
        text.take(maxChars) to true
    }
