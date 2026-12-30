package io.paila.tolino.core

import java.time.LocalDate
import java.time.format.DateTimeParseException

data class Article(
    val id: String,
    val title: String,
    val publishedAt: String?,
    val paragraphs: List<String>
)

data class Paper(
    val id: String,
    val label: String,
    val date: String,
    val articles: List<Article>
) {
    fun parsedDate(): LocalDate = LocalDate.parse(date)
}

data class Edition(
    val schemaVersion: Int,
    val editionId: String,
    val date: String,
    val generatedAt: String,
    val papers: List<Paper>
) {
    fun parsedDate(): LocalDate = LocalDate.parse(date)

    fun findPaper(paperId: String): Paper? = papers.firstOrNull { it.id == paperId }

    fun findArticle(articleId: String): Pair<Paper, Article>? {
        for (paper in papers) {
            val article = paper.articles.firstOrNull { it.id == articleId }
            if (article != null) return paper to article
        }
        return null
    }
}

data class Handoff(
    val id: String,
    val editionId: String,
    val articleId: String,
    val paragraph: Int,
    val createdAt: String,
    val expiresAt: String
)

class EditionValidationException(message: String) : IllegalArgumentException(message)

object EditionParser {
    const val SUPPORTED_SCHEMA_VERSION = 1
    const val MAX_EDITION_BYTES = 2 * 1024 * 1024

    private val ALLOWED_PAPER_IDS = setOf("derbund", "20min", "linkedin")
    private val ARTICLE_ID_REGEX = Regex("^(derbund|20min|linkedin)-[0-9a-f]{12}$")
    private val EDITION_ID_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}-[0-9a-f]{12}$")
    private val DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val HANDOFF_ID_REGEX = Regex("^h_[0-9a-f]{8,32}$")

    fun parseEdition(json: String): Edition {
        val root = StrictJson.parse(json)
        val obj = root as? Map<*, *> ?: throw EditionValidationException("Edition must be a JSON object")

        val schemaVersion = requireInt(obj, "schemaVersion")
        if (schemaVersion != SUPPORTED_SCHEMA_VERSION) {
            throw EditionValidationException("Unsupported schemaVersion: $schemaVersion")
        }

        val editionId = requireNonBlankString(obj, "editionId")
        if (!EDITION_ID_REGEX.matches(editionId)) {
            throw EditionValidationException("Invalid editionId format")
        }

        val date = requireDateString(obj, "date")
        val generatedAt = requireNonBlankString(obj, "generatedAt")

        val rawPapers = obj["papers"] as? List<*>
            ?: throw EditionValidationException("papers must be an array")

        val seenPaperIds = HashSet<String>()
        val seenArticleIds = HashSet<String>()
        val papers = ArrayList<Paper>(rawPapers.size)

        for (rawPaper in rawPapers) {
            val paperObj = rawPaper as? Map<*, *>
                ?: throw EditionValidationException("Each paper must be an object")
            val paperId = requireNonBlankString(paperObj, "id")
            // A paper this version does not know must not cost the reader the others.
            if (paperId !in ALLOWED_PAPER_IDS) continue
            if (!seenPaperIds.add(paperId)) {
                throw EditionValidationException("Duplicate paper id: $paperId")
            }
            val label = requireNonBlankString(paperObj, "label")
            val paperDate = requireDateString(paperObj, "date")

            val rawArticles = paperObj["articles"] as? List<*>
                ?: throw EditionValidationException("articles must be an array")
            val articles = ArrayList<Article>(rawArticles.size)
            for (rawArticle in rawArticles) {
                val articleObj = rawArticle as? Map<*, *>
                    ?: throw EditionValidationException("Each article must be an object")
                val articleId = requireNonBlankString(articleObj, "id")
                if (!ARTICLE_ID_REGEX.matches(articleId)) {
                    throw EditionValidationException("Invalid articleId format")
                }
                if (!articleId.startsWith("$paperId-")) {
                    throw EditionValidationException("Article id prefix does not match paper id")
                }
                if (!seenArticleIds.add(articleId)) {
                    throw EditionValidationException("Duplicate article id: $articleId")
                }
                val title = requireNonBlankString(articleObj, "title")
                val publishedAtRaw = articleObj["publishedAt"]
                val publishedAt = when (publishedAtRaw) {
                    null -> null
                    is String -> publishedAtRaw
                    else -> throw EditionValidationException("publishedAt must be string or null")
                }
                val rawParagraphs = articleObj["paragraphs"] as? List<*>
                    ?: throw EditionValidationException("paragraphs must be an array")
                if (rawParagraphs.isEmpty()) {
                    throw EditionValidationException("Article must have at least one paragraph")
                }
                val paragraphs = ArrayList<String>(rawParagraphs.size)
                for (rawP in rawParagraphs) {
                    val p = rawP as? String
                        ?: throw EditionValidationException("Each paragraph must be a string")
                    if (p.isBlank()) {
                        throw EditionValidationException("Paragraph must not be blank")
                    }
                    paragraphs.add(p)
                }
                articles.add(Article(articleId, title, publishedAt, paragraphs))
            }
            papers.add(Paper(paperId, label, paperDate, articles))
        }

        return Edition(schemaVersion, editionId, date, generatedAt, papers)
    }

    /** The day's editions on PAILA: slot to edition ID. Unknown slots are skipped. */
    fun parseIndex(json: String): List<Pair<Slot, String>> {
        val obj = StrictJson.parse(json) as? Map<*, *>
            ?: throw EditionValidationException("Edition index must be an object")
        val raw = obj["editions"] as? List<*>
            ?: throw EditionValidationException("editions must be an array")
        return raw.mapNotNull { item ->
            val entry = item as? Map<*, *> ?: throw EditionValidationException("Each edition must be an object")
            val editionId = requireNonBlankString(entry, "editionId")
            if (!EDITION_ID_REGEX.matches(editionId)) throw EditionValidationException("Invalid editionId format")
            Slot.fromId(requireNonBlankString(entry, "slot"))?.to(editionId)
        }
    }

    fun parseHandoffResponse(json: String): Handoff? {
        val root = StrictJson.parse(json)
        val obj = root as? Map<*, *> ?: throw EditionValidationException("Handoff response must be an object")
        val ok = obj["ok"] as? Boolean ?: throw EditionValidationException("Missing boolean ok field")
        if (!ok) {
            throw EditionValidationException("Handoff response ok=false")
        }
        val rawHandoff = obj["handoff"] ?: return null
        val hObj = rawHandoff as? Map<*, *>
            ?: throw EditionValidationException("handoff must be an object or null")

        val id = requireNonBlankString(hObj, "id")
        if (!HANDOFF_ID_REGEX.matches(id)) {
            throw EditionValidationException("Invalid handoff id format")
        }
        val editionId = requireNonBlankString(hObj, "editionId")
        if (!EDITION_ID_REGEX.matches(editionId)) {
            throw EditionValidationException("Invalid handoff editionId")
        }
        val articleId = requireNonBlankString(hObj, "articleId")
        if (!ARTICLE_ID_REGEX.matches(articleId)) {
            throw EditionValidationException("Invalid handoff articleId")
        }
        val paragraph = requireInt(hObj, "paragraph")
        if (paragraph < 0) {
            throw EditionValidationException("Handoff paragraph must be >= 0")
        }
        val createdAt = requireNonBlankString(hObj, "createdAt")
        val expiresAt = requireNonBlankString(hObj, "expiresAt")

        return Handoff(id, editionId, articleId, paragraph, createdAt, expiresAt)
    }

    private fun requireNonBlankString(obj: Map<*, *>, key: String): String {
        val value = obj[key] as? String
            ?: throw EditionValidationException("Field '$key' must be a string")
        if (value.isBlank()) {
            throw EditionValidationException("Field '$key' must not be blank")
        }
        return value
    }

    private fun requireDateString(obj: Map<*, *>, key: String): String {
        val value = requireNonBlankString(obj, key)
        if (!DATE_REGEX.matches(value)) {
            throw EditionValidationException("Field '$key' must match YYYY-MM-DD")
        }
        try {
            LocalDate.parse(value)
        } catch (_: DateTimeParseException) {
            throw EditionValidationException("Field '$key' is not a valid calendar date")
        }
        return value
    }

    private fun requireInt(obj: Map<*, *>, key: String): Int {
        val value = obj[key]
        if (value is Long) {
            if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) {
                throw EditionValidationException("Field '$key' out of integer range")
            }
            return value.toInt()
        }
        throw EditionValidationException("Field '$key' must be an integer")
    }
}

/**
 * Minimal strict RFC 8259 JSON parser with zero external dependencies.
 * Rejects duplicate keys, trailing content, unquoted keys, and unescaped control characters.
 */
internal object StrictJson {
    private const val MAX_DEPTH = 32

    fun parse(input: String): Any? {
        val parser = Parser(input)
        parser.skipWhitespace()
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.isAtEnd()) {
            throw EditionValidationException("Trailing characters after JSON value")
        }
        return value
    }

    private class Parser(private val s: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= s.length

        fun skipWhitespace() {
            while (pos < s.length) {
                when (s[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) {
                throw EditionValidationException("JSON nesting too deep")
            }
            skipWhitespace()
            if (pos >= s.length) {
                throw EditionValidationException("Unexpected end of JSON")
            }
            return when (s[pos]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw EditionValidationException("Unexpected character at index $pos")
            }
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            pos++ // consume '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (pos >= s.length || s[pos] != '"') {
                    throw EditionValidationException("Expected string key in object at index $pos")
                }
                val key = parseString()
                if (map.containsKey(key)) {
                    throw EditionValidationException("Duplicate JSON key: $key")
                }
                skipWhitespace()
                if (pos >= s.length || s[pos] != ':') {
                    throw EditionValidationException("Expected ':' after key at index $pos")
                }
                pos++
                val value = parseValue(depth)
                map[key] = value
                skipWhitespace()
                if (pos >= s.length) {
                    throw EditionValidationException("Unterminated JSON object")
                }
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw EditionValidationException("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun parseArray(depth: Int): List<Any?> {
            pos++ // consume '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue(depth))
                skipWhitespace()
                if (pos >= s.length) {
                    throw EditionValidationException("Unterminated JSON array")
                }
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw EditionValidationException("Expected ',' or ']' at index $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // consume '"'
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (pos >= s.length) {
                            throw EditionValidationException("Unterminated escape sequence")
                        }
                        val esc = s[pos++]
                        when (esc) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) {
                                    throw EditionValidationException("Incomplete unicode escape")
                                }
                                val hex = s.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw EditionValidationException("Invalid unicode escape")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw EditionValidationException("Invalid escape character")
                        }
                    }
                    c.code < 0x20 -> throw EditionValidationException("Unescaped control character in string")
                    else -> sb.append(c)
                }
            }
            throw EditionValidationException("Unterminated JSON string")
        }

        private fun parseLiteral(expected: String, result: Any?): Any? {
            if (s.startsWith(expected, pos)) {
                pos += expected.length
                return result
            }
            throw EditionValidationException("Expected '$expected' at index $pos")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (pos < s.length && s[pos] == '-') pos++
            if (pos >= s.length || s[pos] !in '0'..'9') {
                throw EditionValidationException("Invalid number at index $start")
            }
            if (s[pos] == '0') {
                pos++
            } else {
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            var isFloat = false
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= s.length || s[pos] !in '0'..'9') {
                    throw EditionValidationException("Invalid fractional number at index $start")
                }
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                if (pos >= s.length || s[pos] !in '0'..'9') {
                    throw EditionValidationException("Invalid exponent at index $start")
                }
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            val token = s.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: throw EditionValidationException("Invalid floating point number")
            } else {
                token.toLongOrNull() ?: throw EditionValidationException("Integer overflow")
            }
        }
    }
}
