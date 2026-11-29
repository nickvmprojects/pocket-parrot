package com.nickvm.pocketparrot

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Local queue for the Claude note taker: "never lose a note". Every note is written to
 * notes.json (atomic write) the moment speech recognition returns text, before any network call.
 *
 * Status: NEW (saved, not classified) -> CLASSIFIED (card showing) -> CONFIRMED (waiting to push)
 * -> PUSHED. UNDONE when the user taps Undo. UNDONE and PUSHED notes are kept 7 days, then deleted.
 */
object Notes {
    enum class Status { NEW, CLASSIFIED, CONFIRMED, PUSHED, UNDONE }

    data class Note(
        val id: String,
        val createdAt: Long,          // epoch ms, when it was spoken
        val text: String,
        var project: String = "",     // ideas-repo project id
        var summary: String = "",
        var confidence: Double = 0.0,
        var second: String? = null,   // Haiku's second guess
        var unclassified: Boolean = false, // filed without Haiku (offline/budget/error)
        var status: Status = Status.NEW,
        var live: Boolean = false,    // the bubble is handling it right now (job leaves it alone)
        var updatedAt: Long = createdAt,
        var fixedText: String = "",   // v0.8: Nicholas's corrected/completed words (original kept)
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("createdAt", createdAt).put("text", text)
            .put("project", project).put("summary", summary).put("confidence", confidence)
            .put("second", second ?: JSONObject.NULL).put("unclassified", unclassified)
            .put("status", status.name).put("live", live).put("updatedAt", updatedAt)
            .put("fixedText", fixedText)

        companion object {
            fun fromJson(o: JSONObject) = Note(
                id = o.getString("id"),
                createdAt = o.getLong("createdAt"),
                text = o.getString("text"),
                project = o.optString("project"),
                summary = o.optString("summary"),
                confidence = o.optDouble("confidence", 0.0),
                second = if (o.isNull("second")) null else o.optString("second").ifBlank { null },
                unclassified = o.optBoolean("unclassified"),
                status = runCatching { Status.valueOf(o.getString("status")) }.getOrDefault(Status.NEW),
                live = o.optBoolean("live"),
                updatedAt = o.optLong("updatedAt", o.getLong("createdAt")),
                fixedText = o.optString("fixedText"),
            )
        }
    }

    private const val KEEP_MS = 7L * 24 * 3600 * 1000
    private val lock = Any()

    private fun file(c: Context) = AtomicFile(File(c.applicationContext.filesDir, "notes.json"))

    private fun readAll(c: Context): MutableList<Note> {
        val f = file(c)
        val text = runCatching { String(f.readFully(), Charsets.UTF_8) }.getOrNull() ?: return mutableListOf()
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return mutableListOf()
        val out = mutableListOf<Note>()
        for (i in 0 until arr.length()) runCatching { out += Note.fromJson(arr.getJSONObject(i)) }
        return out
    }

    private fun writeAll(c: Context, notes: List<Note>) {
        val now = System.currentTimeMillis()
        val kept = notes.filterNot {
            (it.status == Status.UNDONE || it.status == Status.PUSHED) && now - it.updatedAt > KEEP_MS
        }
        val arr = JSONArray()
        kept.forEach { arr.put(it.toJson()) }
        needsChoiceCount = kept.count { it.status == Status.CLASSIFIED }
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

    /** Saves a brand-new note (status NEW). Returns it. */
    fun add(c: Context, text: String, live: Boolean): Note = synchronized(lock) {
        val n = Note(UUID.randomUUID().toString(), System.currentTimeMillis(), text, live = live)
        val all = readAll(c)
        all += n
        writeAll(c, all)
        n
    }

    fun get(c: Context, id: String): Note? = synchronized(lock) { readAll(c).firstOrNull { it.id == id } }

    fun all(c: Context): List<Note> = synchronized(lock) { readAll(c) }

    /** Read-modify-write one note. Returns the updated note, or null if it's gone. */
    fun update(c: Context, id: String, change: (Note) -> Unit): Note? = synchronized(lock) {
        val all = readAll(c)
        val n = all.firstOrNull { it.id == id } ?: return null
        change(n)
        n.updatedAt = System.currentTimeMillis()
        writeAll(c, all)
        n
    }

    /** Notes the uploader still has work on: not classified yet, or confirmed and not pushed. */
    fun waiting(c: Context): Int = synchronized(lock) {
        readAll(c).count { it.status == Status.NEW || it.status == Status.CONFIRMED }
    }

    /** Cached count of ideas waiting for review (for the reviewer's badge; -1 = not read yet). */
    @Volatile
    private var needsChoiceCount = -1

    fun needsChoiceFast(c: Context): Int {
        if (needsChoiceCount < 0) needsChoiceCount = needsChoice(c)
        return needsChoiceCount
    }

    /** Ideas waiting for review, oldest first (the idea reviewer's local list). */
    fun waitingForReview(c: Context): List<Note> = synchronized(lock) {
        readAll(c).filter { it.status == Status.CLASSIFIED }.sortedBy { it.createdAt }
    }

    /** Classified notes waiting for the user's Confirm/Change/Undo (v0.7: nothing auto-files). */
    fun needsChoice(c: Context): Int = synchronized(lock) { readAll(c).count { it.status == Status.CLASSIFIED } }

    /** Oldest note waiting for a choice, or null. */
    fun nextNeedingChoice(c: Context): Note? = synchronized(lock) {
        readAll(c).filter { it.status == Status.CLASSIFIED }.minByOrNull { it.createdAt }
    }
}
