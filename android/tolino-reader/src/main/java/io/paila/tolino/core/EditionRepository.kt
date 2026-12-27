package io.paila.tolino.core

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

enum class ScreenKind {
    COLD_START,
    HOME,
    OVERVIEW,
    READER,
    CAREGIVER,
    DEVICE
}

class EditionRepository(private val dir: File) {

    private val currentFile = File(dir, "current.json")
    private val stagedFile = File(dir, "staged.json")
    private val tmpFile = File(dir, "staged.json.tmp")

    @Synchronized
    fun loadCurrent(): Edition? = readValidated(currentFile)

    @Synchronized
    fun loadStaged(): Edition? = readValidated(stagedFile)

    @Synchronized
    fun hasStaged(): Boolean = stagedFile.isFile && stagedFile.length() > 0L

    @Synchronized
    fun activeEtag(): String? = loadStaged()?.editionId ?: loadCurrent()?.editionId

    /**
     * Validates and atomically writes raw edition JSON to staged.json.
     * Leaves existing staged.json and current.json untouched on failure.
     */
    @Synchronized
    fun stageEdition(rawBytes: ByteArray): Result<Edition> {
        if (rawBytes.isEmpty()) {
            return Result.failure(EditionValidationException("Empty edition payload"))
        }
        if (rawBytes.size > EditionParser.MAX_EDITION_BYTES) {
            return Result.failure(EditionValidationException("Edition exceeds 2 MB limit"))
        }
        val edition = try {
            val text = String(rawBytes, StandardCharsets.UTF_8)
            EditionParser.parseEdition(text)
        } catch (e: Exception) {
            return Result.failure(e)
        }

        return try {
            if (!dir.exists() && !dir.mkdirs()) {
                return Result.failure(IllegalStateException("Could not create edition directory"))
            }
            FileOutputStream(tmpFile).use { fos ->
                fos.write(rawBytes)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmpFile.renameTo(stagedFile)) {
                tmpFile.delete()
                return Result.failure(IllegalStateException("Failed to rename staged edition"))
            }
            Result.success(edition)
        } catch (e: Exception) {
            tmpFile.delete()
            Result.failure(e)
        }
    }

    /**
     * Atomically promotes staged.json to current.json if valid.
     * Returns the promoted Edition, or null if no valid staged file exists.
     */
    @Synchronized
    fun promoteStaged(): Edition? {
        val staged = readValidated(stagedFile) ?: run {
            if (stagedFile.exists()) stagedFile.delete()
            return null
        }
        if (!stagedFile.renameTo(currentFile)) {
            return null
        }
        return staged
    }

    @Synchronized
    fun findArticleInAny(articleId: String): Pair<Edition, Boolean>? {
        val current = loadCurrent()
        if (current != null && current.findArticle(articleId) != null) {
            return current to false
        }
        val staged = loadStaged()
        if (staged != null && staged.findArticle(articleId) != null) {
            return staged to true
        }
        return null
    }

    private fun readValidated(file: File): Edition? {
        if (!file.isFile) return null
        val len = file.length()
        if (len <= 0L || len > EditionParser.MAX_EDITION_BYTES) return null
        return try {
            val text = file.readText(StandardCharsets.UTF_8)
            EditionParser.parseEdition(text)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val FOUR_HOURS_MS = 4L * 60L * 60L * 1000L

        fun canAutoSwap(screen: ScreenKind, idleMs: Long): Boolean {
            if (idleMs >= FOUR_HOURS_MS) return true
            return when (screen) {
                ScreenKind.COLD_START, ScreenKind.HOME, ScreenKind.OVERVIEW, ScreenKind.CAREGIVER -> true
                // The connection menu can lead back to an open article.
                ScreenKind.READER, ScreenKind.DEVICE -> false
            }
        }
    }
}
