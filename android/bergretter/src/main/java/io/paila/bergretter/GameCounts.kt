package io.paila.bergretter

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import java.time.LocalDate

/** Counters per day, stored as "2026-12-31 game.won"; only the last week is kept. */
class GameCounts(context: Context) {
    private val prefs = context.getSharedPreferences("counts", Context.MODE_PRIVATE)

    fun add(changes: Map<String, Int>) {
        if (changes.isEmpty()) return
        val today = LocalDate.now()
        val oldest = today.minusDays(6).toString()
        val edit = prefs.edit()
        prefs.all.keys.filter { it < oldest }.forEach(edit::remove)
        for ((name, amount) in changes) {
            val key = "$today $name"
            edit.putInt(key, prefs.getInt(key, 0) + amount)
        }
        // Not apply(): a crash must be on disk before the process ends.
        edit.commit()
    }

    fun all(): Bundle = Bundle().apply { prefs.all.forEach { (key, value) -> if (value is Int) putInt(key, value) } }
}

/** Hands the counts to PAILA Zeitung, which has the network access this app does without. */
class CountsProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val context = context ?: return null
        val sameSigner = context.packageManager.checkSignatures(Process.myUid(), Binder.getCallingUid()) >= 0
        return if (method == "counts" && sameSigner) GameCounts(context).all() else null
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0
}
