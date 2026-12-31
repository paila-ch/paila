package io.paila.usage

import java.io.File
import java.io.IOException
import java.time.LocalDate

/**
 * Counters per day, never content, IDs or times of day. Names must be in the lists of
 * `brain/src/tolino-usage.mjs` (Tolino) or `brain/src/app-usage.mjs` (PAILA app), or the Brain rejects the upload.
 */
class UsageLog(private val file: File, private val today: () -> LocalDate = LocalDate::now) {
    private val days = sortedMapOf<String, MutableMap<String, Int>>()
    private var changes = 0
    private var savedChanges = 0
    private var uploadedChanges = -1

    init {
        try {
            file.forEachLine { line ->
                val parts = line.split(' ')
                val value = parts.getOrNull(2)?.toIntOrNull()
                if (parts.size == 3 && value != null) day(parts[0])[parts[1]] = value
            }
        } catch (_: IOException) {
            // Nothing counted yet.
        }
    }

    private fun day(date: String) = days.getOrPut(date) { sortedMapOf() }

    @Synchronized
    fun add(name: String, amount: Int = 1) {
        if (amount <= 0) return
        val counts = day(today().toString())
        counts[name] = (counts[name] ?: 0).plus(amount).coerceAtMost(MAX_VALUE)
        changes++
    }

    /** For values that are a state, such as the battery level. */
    @Synchronized
    fun set(name: String, value: Int) = put(today().toString(), name, value)

    @Synchronized
    fun put(date: String, name: String, value: Int) {
        val counts = day(date)
        if (value !in 0..MAX_VALUE || counts[name] == value) return
        counts[name] = value
        changes++
    }

    /** A hardware button; only the first few different ones, so that the upload stays small. */
    @Synchronized
    fun addButton(keyCode: Int, scanCode: Int) {
        val name = "button.${keyCode}_$scanCode"
        val known = day(today().toString()).keys.filter { it.startsWith("button.") }
        if (keyCode in 0..9999 && scanCode in 0..9999 && (name in known || known.size < MAX_BUTTONS)) add(name)
    }

    @Synchronized
    fun save() {
        if (changes == savedChanges) return
        while (days.size > KEEP_DAYS) days.remove(days.firstKey())
        val tmp = File(file.path + ".tmp")
        try {
            tmp.writeText(days.entries.joinToString("") { (date, counts) ->
                counts.entries.joinToString("") { "$date ${it.key} ${it.value}\n" }
            })
            if (tmp.renameTo(file)) savedChanges = changes
        } catch (_: IOException) {
            // Counting must never disturb the app.
        }
    }

    /**
     * Sends the last days unless nothing changed. PAILA replaces whole days, so sending twice counts once.
     * [send] returns true once PAILA has stored them.
     */
    fun upload(send: (json: String) -> Boolean): Boolean {
        val (version, json) = synchronized(this) {
            if (changes == uploadedChanges || days.isEmpty()) return true
            changes to days.entries.toList().takeLast(KEEP_DAYS).joinToString(",", "{\"days\":{", "}}") { (date, counts) ->
                counts.entries.joinToString(",", "\"$date\":{", "}") { "\"${it.key}\":${it.value}" }
            }
        }
        save()
        if (!send(json)) return false
        synchronized(this) { uploadedChanges = version }
        return true
    }

    private companion object {
        const val KEEP_DAYS = 7
        const val MAX_VALUE = 1_000_000
        const val MAX_BUTTONS = 12
    }
}
