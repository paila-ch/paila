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

enum class Slot(val id: String, val label: String) {
    MORGEN("morgen", "Morgen"),
    MITTAG("mittag", "Mittag"),
    ABEND("abend", "Abend");

    companion object {
        fun fromId(id: String?): Slot? = values().firstOrNull { it.id == id }
    }
}

enum class StoreResult {
    /** Fills an empty slot of the day on display; nothing already shown changes. */
    ADDED,
    /** Waits until [EditionRepository.promoteStaged]. */
    STAGED
}

/**
 * Holds one day's editions, one file per slot. Anything that would change what the
 * reader already sees (a new day, or a replaced edition) waits in `next/`.
 */
class EditionRepository(private val dir: File) {

    private val currentDir = File(dir, "current")
    private val nextDir = File(dir, "next")

    private val current: MutableMap<Slot, Edition>
    private val next: MutableMap<Slot, Edition>

    init {
        // Versions before the three daily editions kept a single one.
        val legacy = File(dir, "current.json")
        if (legacy.isFile && !currentDir.exists() && currentDir.mkdirs()) {
            legacy.renameTo(File(currentDir, "${Slot.MORGEN.id}.json"))
        }
        legacy.delete()
        File(dir, "staged.json").delete()
        current = readAll(currentDir)
        next = readAll(nextDir)
    }

    /** The day on display, Morgen first. */
    @Synchronized
    fun currentEditions(): Map<Slot, Edition> = current.toSortedMap()

    @Synchronized
    fun stagedEditions(): Map<Slot, Edition> = next.toSortedMap()

    @Synchronized
    fun hasStaged(): Boolean = next.isNotEmpty()

    /** The edition this device holds for [slot], staged ones first. */
    @Synchronized
    fun has(slot: Slot, editionId: String): Boolean = (next[slot] ?: current[slot])?.editionId == editionId

    /**
     * Validates and atomically stores raw edition JSON.
     * Leaves everything already stored untouched on failure.
     */
    @Synchronized
    fun store(slot: Slot, rawBytes: ByteArray): Result<StoreResult> = runCatching {
        if (rawBytes.isEmpty()) throw EditionValidationException("Empty edition payload")
        if (rawBytes.size > EditionParser.MAX_EDITION_BYTES) {
            throw EditionValidationException("Edition exceeds 2 MB limit")
        }
        val edition = EditionParser.parseEdition(String(rawBytes, StandardCharsets.UTF_8))
        val day = current.values.firstOrNull()?.date
        if (slot !in current && (day == null || day == edition.date)) {
            write(currentDir, slot, rawBytes)
            current[slot] = edition
            StoreResult.ADDED
        } else {
            if (next.values.any { it.date != edition.date }) clear(nextDir, next)
            write(nextDir, slot, rawBytes)
            next[slot] = edition
            StoreResult.STAGED
        }
    }

    /**
     * Moves the staged editions into the day on display, replacing it if they are from another day.
     * Returns true if the day changed.
     */
    @Synchronized
    fun promoteStaged(): Boolean {
        val date = next.values.firstOrNull()?.date ?: return false
        val newDay = current.values.any { it.date != date }
        if (newDay) clear(currentDir, current)
        currentDir.mkdirs()
        for ((slot, edition) in next.toMap()) {
            if (file(nextDir, slot).renameTo(file(currentDir, slot))) {
                current[slot] = edition
                next.remove(slot)
            }
        }
        return newDay
    }

    /** Looks in [preferred], then the rest of the day, then the staged editions. */
    @Synchronized
    fun findArticle(articleId: String, preferred: Slot? = null): FoundArticle? {
        val slots = listOfNotNull(preferred) + Slot.values()
        slots.firstOrNull { current[it]?.findArticle(articleId) != null }?.let { return FoundArticle(it, false) }
        slots.firstOrNull { next[it]?.findArticle(articleId) != null }?.let { return FoundArticle(it, true) }
        return null
    }

    private fun file(parent: File, slot: Slot) = File(parent, "${slot.id}.json")

    private fun write(parent: File, slot: Slot, rawBytes: ByteArray) {
        check(parent.isDirectory || parent.mkdirs()) { "Could not create edition directory" }
        val tmp = File(parent, "${slot.id}.json.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(rawBytes)
                fos.flush()
                fos.fd.sync()
            }
            check(tmp.renameTo(file(parent, slot))) { "Failed to rename edition" }
        } finally {
            tmp.delete()
        }
    }

    private fun clear(parent: File, editions: MutableMap<Slot, Edition>) {
        Slot.values().forEach { file(parent, it).delete() }
        editions.clear()
    }

    private fun readAll(parent: File): MutableMap<Slot, Edition> {
        val out = HashMap<Slot, Edition>()
        for (slot in Slot.values()) readValidated(file(parent, slot))?.let { out[slot] = it }
        return out
    }

    private fun readValidated(file: File): Edition? {
        if (!file.isFile) return null
        val len = file.length()
        if (len <= 0L || len > EditionParser.MAX_EDITION_BYTES) return null
        return try {
            EditionParser.parseEdition(file.readText(StandardCharsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val FOUR_HOURS_MS = 4L * 60L * 60L * 1000L

        /**
         * Staged editions appear only as the reader wakes up: on Home before the first touch,
         * elsewhere after a long pause. Going back to Home also shows them.
         */
        fun canAutoSwap(screen: ScreenKind, idleMs: Long, touchedSinceWake: Boolean): Boolean {
            if (touchedSinceWake) return false
            return when (screen) {
                ScreenKind.COLD_START, ScreenKind.HOME, ScreenKind.CAREGIVER -> true
                ScreenKind.OVERVIEW, ScreenKind.READER, ScreenKind.DEVICE -> idleMs >= FOUR_HOURS_MS
            }
        }
    }
}

data class FoundArticle(val slot: Slot, val isStaged: Boolean)
