package io.paila.tolino.core

import java.io.File
import java.io.IOException
import java.security.MessageDigest

object AudioKey {
    val REGEX = Regex("^(derbund|20min|linkedin)-[0-9a-f]{12}-[0-9a-f]{12}$")

    /** Article id plus a hash of the exact text, so audio never belongs to an older version of the article. */
    fun of(article: Article): String {
        val text = (listOf(article.title) + article.paragraphs).joinToString("\n\n")
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return article.id + "-" + digest.take(6).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

/** Article audio saved on the reader: `<key>.aac` plus `<key>.idx` with paragraph start times in ms. */
class AudioStore(private val dir: File) {

    fun audioFile(key: String): File = File(dir, "$key.aac")

    fun has(key: String): Boolean = audioFile(key).length() > 0L

    fun savedCount(): Int = dir.listFiles { f -> f.name.endsWith(".aac") }?.size ?: 0

    fun startMs(key: String, paragraph: Int): Int {
        // Paragraph 0 also covers the headline, which is spoken first.
        if (paragraph <= 0) return 0
        return try {
            parseOffsets(File(dir, "$key.idx").readText())?.getOrNull(paragraph) ?: 0
        } catch (_: IOException) {
            0
        }
    }

    fun tempFile(): File {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create audio directory")
        return File(dir, "download.tmp")
    }

    fun commit(key: String, tmp: File, offsets: String) {
        File(dir, "$key.idx").writeText(offsets)
        if (!tmp.renameTo(audioFile(key))) throw IOException("Could not store audio")
    }

    /** Deletes audio of articles that are no longer in any edition on the device. */
    fun prune(validKeys: Set<String>) {
        dir.listFiles()?.forEach { f ->
            if (f.name != "download.tmp" && f.name.substringBeforeLast('.') !in validKeys) f.delete()
        }
    }

    companion object {
        fun parseOffsets(raw: String): List<Int>? {
            val out = raw.trim().split(',').map { it.toIntOrNull() ?: return null }
            if (out.any { it < 0 } || out.zipWithNext().any { (a, b) -> b < a }) return null
            return out
        }
    }
}

enum class AudioFetch { STORED, PENDING, MISSING, UNREACHABLE }

class AudioSync(private val transport: FileTransport, private val store: AudioStore) {

    /** Downloads one article's audio. [urgent] asks PAILA to prepare it before the others. */
    fun fetch(baseUrl: String, token: String, key: String, urgent: Boolean): AudioFetch {
        if (store.has(key)) return AudioFetch.STORED
        val base = (ServerUrl.validate(baseUrl) as? ServerUrl.ValidationResult.Ok)?.normalized
        if (base == null || token.isBlank()) return AudioFetch.UNREACHABLE
        return try {
            val tmp = store.tempFile()
            val resp = transport.download(
                "$base/audio/$key" + if (urgent) "?now=1" else "",
                mapOf("Authorization" to "Bearer $token"),
                tmp,
                MAX_AUDIO_BYTES
            )
            when (resp.status) {
                200 -> {
                    val offsets = resp.headers["x-paila-offsets"].orEmpty()
                    if (AudioStore.parseOffsets(offsets) == null) throw IOException("Invalid audio offsets")
                    store.commit(key, tmp, offsets)
                    AudioFetch.STORED
                }
                202 -> AudioFetch.PENDING
                404 -> AudioFetch.MISSING
                else -> AudioFetch.UNREACHABLE
            }
        } catch (_: IOException) {
            AudioFetch.UNREACHABLE
        }
    }

    /** Stores the first articles of each paper in order, stopping at the first one PAILA has not prepared yet. */
    fun prefetch(baseUrl: String, token: String, edition: Edition) {
        for (key in prefetchKeys(edition)) {
            when (fetch(baseUrl, token, key, urgent = false)) {
                AudioFetch.PENDING, AudioFetch.UNREACHABLE -> return
                AudioFetch.STORED, AudioFetch.MISSING -> Unit
            }
        }
    }

    companion object {
        const val MAX_AUDIO_BYTES = 24L * 1024L * 1024L
        const val PREFETCH_PER_PAPER = 10

        fun prefetchKeys(edition: Edition): List<String> =
            edition.papers.flatMap { p -> p.articles.take(PREFETCH_PER_PAPER).map(AudioKey::of) }
    }
}
