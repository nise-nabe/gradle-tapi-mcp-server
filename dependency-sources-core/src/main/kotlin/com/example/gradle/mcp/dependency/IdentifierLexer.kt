package com.example.gradle.mcp.dependency

data class IdentifierOccurrence(
    val name: String,
    val line: Int,
    val column: Int,
)

object IdentifierLexer {
    fun tokenize(
        source: String,
        mode: TokenMode,
        recognizeStringTemplates: Boolean = true,
    ): List<IdentifierOccurrence> {
        val out = ArrayList<IdentifierOccurrence>()
        tokenize(source, mode, recognizeStringTemplates) { name, line, column ->
            out.add(IdentifierOccurrence(name, line, column))
        }
        return out
    }

    /** Emits each occurrence to [sink] without materializing the list. */
    fun tokenize(
        source: String,
        mode: TokenMode,
        recognizeStringTemplates: Boolean = true,
        sink: (name: String, line: Int, column: Int) -> Unit,
    ) {
        tokenizeSpans(source, mode, recognizeStringTemplates) { start, end, line, column ->
            sink(source.substring(start, end), line, column)
        }
    }

    /**
     * Emits source spans without allocating a String per occurrence. `start`/`end` delimit
     * the identifier in [source].
     */
    internal fun tokenizeSpans(
        source: String,
        mode: TokenMode,
        recognizeStringTemplates: Boolean = true,
        sink: (start: Int, end: Int, line: Int, column: Int) -> Unit,
    ) {
        when (mode) {
            TokenMode.ALL -> tokenizeAll(source, sink)
            TokenMode.IDENTS -> tokenizeIdents(source, recognizeStringTemplates, sink)
        }
    }

    internal fun usesKotlinStringTemplates(path: String): Boolean =
        when (path.substringAfterLast('.', missingDelimiterValue = "").lowercase()) {
            "kt", "kts" -> true
            else -> false
        }

    private fun tokenizeAll(
        source: String,
        sink: (start: Int, end: Int, line: Int, column: Int) -> Unit,
    ) {
        var line = 1
        var lineStart = 0
        var i = 0

        fun consumeLineTerminator() {
            if (source[i] == '\r' && i + 1 < source.length && source[i + 1] == '\n') i += 1
            i += 1
            line += 1
            lineStart = i
        }

        while (i < source.length) {
            val c = source[i]
            if (isLineTerminator(c)) {
                consumeLineTerminator()
                continue
            }
            if (isIdentStart(c)) {
                val start = i
                i += 1
                while (i < source.length && isIdentContinue(source[i])) {
                    i += 1
                }
                sink(start, i, line, start - lineStart + 1)
                continue
            }
            i += 1
        }
    }

    private fun tokenizeIdents(
        source: String,
        recognizeStringTemplates: Boolean,
        sink: (start: Int, end: Int, line: Int, column: Int) -> Unit,
    ) {
        IdentsScanner(source, recognizeStringTemplates, sink).scan()
    }

    /**
     * Kotlin-aware enough for indexing: comments and literal string content are not
     * identifiers, but string-template expressions are code and are scanned with
     * nested strings/comments/braces accounted for.
     */
    private class IdentsScanner(
        private val source: String,
        private val recognizeStringTemplates: Boolean,
        private val sink: (start: Int, end: Int, line: Int, column: Int) -> Unit,
    ) {
        private var line = 1
        private var lineStart = 0
        private var i = 0

        fun scan() {
            // Kotlin scripts may open with a #! shebang line; it is not source text.
            if (source.startsWith("#!")) {
                while (i < source.length && !isLineTerminator(source[i])) i += 1
            }
            scanCode(stopAtTemplateEnd = false)
        }

        private fun scanCode(stopAtTemplateEnd: Boolean, initialBraceDepth: Int = 0) {
            var braceDepth = initialBraceDepth
            while (i < source.length) {
                val c = source[i]
                if (isLineTerminator(c)) {
                    consumeLineTerminator()
                    continue
                }
                when {
                    c == '/' && i + 1 < source.length && source[i + 1] == '/' -> skipLineComment()
                    c == '/' && i + 1 < source.length && source[i + 1] == '*' -> skipBlockComment()
                    c == '"' && i + 2 < source.length &&
                        source[i + 1] == '"' && source[i + 2] == '"' -> scanString(raw = true)
                    c == '"' -> scanString(raw = false)
                    c == '\'' -> skipCharLiteral()
                    c == '`' -> scanBacktickIdentifier()
                    c == '{' && stopAtTemplateEnd -> {
                        braceDepth += 1
                        i += 1
                    }
                    c == '}' && stopAtTemplateEnd -> {
                        braceDepth -= 1
                        i += 1
                        if (braceDepth == 0) return
                    }
                    isIdentStart(c) -> scanIdentifier()
                    else -> i += 1
                }
            }
        }

        private fun scanString(raw: Boolean) {
            i += if (raw) 3 else 1
            while (i < source.length) {
                val ch = source[i]
                when {
                    isLineTerminator(ch) -> consumeLineTerminator()
                    raw && i + 2 < source.length &&
                        ch == '"' && source[i + 1] == '"' && source[i + 2] == '"' -> {
                        i += 3
                        return
                    }
                    !raw && ch == '\\' && i + 1 < source.length -> i += 2
                    !raw && ch == '"' -> {
                        i += 1
                        return
                    }
                    ch == '$' && recognizeStringTemplates -> scanTemplate()
                    else -> i += 1
                }
            }
        }

        private fun scanTemplate() {
            val dollar = i
            if (i + 1 < source.length && source[i + 1] == '{') {
                i += 2
                scanCode(stopAtTemplateEnd = true, initialBraceDepth = 1)
                return
            }
            if (i + 1 < source.length && source[i + 1] == '`') {
                val start = dollar + 2
                var end = start
                while (end < source.length && source[end] != '`' && !isLineTerminator(source[end])) end += 1
                if (end < source.length && source[end] == '`') {
                    if (end > start) {
                        sink(start, end, line, start - lineStart + 1)
                    }
                    i = end + 1
                } else {
                    // The template is malformed. Treat the dollar as string content so the
                    // surrounding string can still terminate at its closing quote and later
                    // top-level declarations remain visible to best-effort indexing.
                    i = dollar + 1
                }
                return
            }
            if (i + 1 < source.length && isTemplateIdentifierStart(source[i + 1])) {
                i += 1
                val start = i
                i += 1
                while (i < source.length && isTemplateIdentifierContinue(source[i])) {
                    i += 1
                }
                sink(start, i, line, start - lineStart + 1)
                return
            }
            i += 1
        }

        private fun scanIdentifier() {
            val start = i
            i += 1
            while (i < source.length && isIdentContinue(source[i])) i += 1
            sink(start, i, line, start - lineStart + 1)
        }

        private fun scanBacktickIdentifier() {
            i += 1
            val start = i
            while (i < source.length && source[i] != '`' && !isLineTerminator(source[i])) i += 1
            if (i > start) {
                sink(start, i, line, start - lineStart + 1)
            }
            if (i < source.length && source[i] == '`') i += 1
        }

        private fun skipLineComment() {
            i += 2
            while (i < source.length && !isLineTerminator(source[i])) i += 1
        }

        private fun skipBlockComment() {
            // Kotlin block comments nest; stay in comment until depth balances.
            i += 2
            var depth = 1
            while (i < source.length && depth > 0) {
                when {
                    isLineTerminator(source[i]) -> consumeLineTerminator()
                    source[i] == '/' && i + 1 < source.length && source[i + 1] == '*' -> {
                        depth += 1
                        i += 2
                    }
                    source[i] == '*' && i + 1 < source.length && source[i + 1] == '/' -> {
                        depth -= 1
                        i += 2
                    }
                    else -> i += 1
                }
            }
        }

        private fun skipCharLiteral() {
            i += 1
            while (i < source.length) {
                val ch = source[i]
                when {
                    ch == '\\' && i + 1 < source.length -> i += 2
                    isLineTerminator(ch) -> consumeLineTerminator()
                    ch == '\'' -> {
                        i += 1
                        return
                    }
                    else -> i += 1
                }
            }
        }

        private fun consumeLineTerminator() {
            if (source[i] == '\r' && i + 1 < source.length && source[i + 1] == '\n') i += 1
            i += 1
            line += 1
            lineStart = i
        }
    }

    private fun isLineTerminator(c: Char): Boolean = c == '\n' || c == '\r'

    private fun isIdentStart(c: Char): Boolean = c.isLetter() || c == '_' || c == '$'

    private fun isIdentContinue(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '$'

    private fun isTemplateIdentifierStart(c: Char): Boolean = c.isLetter() || c == '_'

    private fun isTemplateIdentifierContinue(c: Char): Boolean = c.isLetterOrDigit() || c == '_'
}
