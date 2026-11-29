package com.nickvm.pocketparrot

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * v0.9: a small list of JSON objects in one file, written atomically (journal.json, qa.json).
 * Every read-modify-write holds the lock, so the bubble and the upload job never clash.
 */
class JsonStore(private val fileName: String) {
    private val lock = Any()

    private fun file(c: Context) = AtomicFile(File(c.applicationContext.filesDir, fileName))

    private fun read(c: Context): MutableList<JSONObject> {
        val text = runCatching { String(file(c).readFully(), Charsets.UTF_8) }.getOrNull() ?: return mutableListOf()
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return mutableListOf()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.toMutableList()
    }

    private fun write(c: Context, items: List<JSONObject>) {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        val f = file(c)
        val out = f.startWrite()
        try {
            out.write(arr.toString().toByteArray(Charsets.UTF_8))
            f.finishWrite(out)
        } catch (e: Exception) {
            f.failWrite(out)
            throw e
        }
    }

    fun all(c: Context): List<JSONObject> = synchronized(lock) { read(c) }

    /** Runs [change] on the whole list and saves it. */
    fun <T> edit(c: Context, change: (MutableList<JSONObject>) -> T): T = synchronized(lock) {
        val items = read(c)
        val r = change(items)
        write(c, items)
        r
    }

    fun update(c: Context, id: String, change: (JSONObject) -> Unit): JSONObject? = edit(c) { items ->
        items.firstOrNull { it.optString("id") == id }?.also(change)
    }
}
