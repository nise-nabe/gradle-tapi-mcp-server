package com.example.gradle.mcp.dependency

enum class NameMatchMode {
    EXACT,
    PREFIX,
    CONTAINS,
    ;

    fun wireName(): String =
        when (this) {
            EXACT -> "exact"
            PREFIX -> "prefix"
            CONTAINS -> "contains"
        }

    companion object {
        fun parse(raw: String?): NameMatchMode {
            if (raw.isNullOrBlank()) {
                return EXACT
            }
            return when (raw.trim().lowercase()) {
                "exact" -> EXACT
                "prefix" -> PREFIX
                "contains", "substring" -> CONTAINS
                else -> throw IllegalArgumentException("Unknown matchMode `$raw` (expected exact|prefix|contains)")
            }
        }
    }
}
