package com.nickvm.pocketparrot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * v0.10: the Screenshots companion's data on the phone. Nothing here is lost when the bubble
 * closes or the app is killed: the review page picks up exactly where Nicholas left it.
 * - shots_review.json: every captured shot (PREVIEW → QUEUED → FILED, or DISCARDED).
 * - shots_batches.json: filed batches (QUEUED to upload → PUSHED; REMOVING → REMOVED).
 * - prefs: the description draft and the last plan.
 * Images: files/shots/<id>.jpg (JPEG 90), deleted 7 days after their batch is pushed.
 */
object ShotsStore {
    const val PREVIEW = "PREVIEW"     // v0.10 only (Ok / Discard step); promoted to QUEUED since v0.10.1
    const val QUEUED = "QUEUED"       // kept, waiting on the review page
    const val FILED = "FILED"         // in a batch
    const val DISCARDED = "DISCARDED"

    // batch statuses
    const val B_QUEUED = "QUEUED"     // confirmed, waiting to upload
    const val B_PUSHED = "PUSHED"
    const val B_REMOVING = "REMOVING" // Remove tapped, waiting to delete on GitHub
    const val B_REMOVED = "REMOVED"

    private const val KEEP_MS = 7L * 24 * 3600 * 1000
    const val OLD_MS = 30L * 24 * 3600 * 1000
    const val DEFAULT_REPO = "nickvmprojects/refs"

    private val shots = JsonStore("shots_review.json")
    private val batches = JsonStore("shots_batches.json")

    @Volatile private var queuedCount = -1

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("pocket_parrot_shots", Context.MODE_PRIVATE)

    fun dir(c: Context) = File(c.applicationContext.filesDir, "shots").apply { mkdirs() }
    fun file(c: Context, shot: JSONObject) = File(dir(c), shot.getString("id") + ".jpg")

    // ------------------------------------------------------------------ settings + draft

    fun repo(c: Context): String = sp(c).getString("repo", DEFAULT_REPO).orEmpty().trim().ifBlank { DEFAULT_REPO }
    fun setRepo(c: Context, v: String) = sp(c).edit().putString("repo", v.trim()).apply()

    fun draft(c: Context): String = sp(c).getString("draft", "").orEmpty()
    fun setDraft(c: Context, v: String) = sp(c).edit().putString("draft", v).apply()

    /** The last plan (JSON) and the shot ids it was made for, in order. */
    fun plan(c: Context): JSONObject? = sp(c).getString("plan", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
    fun setPlan(c: Context, plan: JSONObject?) = sp(c).edit().apply {
        if (plan == null) remove("plan") else putString("plan", plan.toString())
    }.apply()

    /** Cached refs folders ("project/folder"), refreshed on each plan when online. */
    fun cachedFolders(c: Context): List<String> {
        val a = runCatching { JSONArray(sp(c).getString("folders", "[]")) }.getOrNull() ?: return emptyList()
        return (0 until a.length()).map { a.getString(it) }
    }
    fun setCachedFolders(c: Context, v: List<String>) = sp(c).edit().putString("folders", JSONArray(v).toString()).apply()

    // ------------------------------------------------------------------ shots

    private fun count(items: List<JSONObject>) {
        queuedCount = items.count { it.optString("status") == QUEUED }
    }

    /** Saves a captured screenshot, straight to the queue since v0.10.1 (call off the main thread: JPEG encoding). */
    fun addCapture(c: Context, bmp: Bitmap, status: String = QUEUED): JSONObject {
        val id = UUID.randomUUID().toString()
        val f = File(dir(c), "$id.jpg")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        val now = System.currentTimeMillis()
        val o = JSONObject().put("id", id).put("createdAt", now).put("status", status)
            .put("selected", false).put("w", bmp.width).put("h", bmp.height).put("updatedAt", now)
        shots.edit(c) { it += o; count(it) }
        return o
    }

    fun setStatus(c: Context, id: String, status: String) = shots.edit(c) { items ->
        items.firstOrNull { it.optString("id") == id }?.let {
            it.put("status", status).put("updatedAt", System.currentTimeMillis()).put("selected", false)
            if (status == DISCARDED) runCatching { file(c, it).delete() }
        }
        count(items)
    }

    /** v0.10.1: the preview step is gone; shots left in PREVIEW by v0.10 join the queue. */
    fun promotePreviews(c: Context) {
        if (shots.all(c).none { it.optString("status") == PREVIEW }) return
        shots.edit(c) { items ->
            items.filter { it.optString("status") == PREVIEW }.forEach { it.put("status", QUEUED).put("updatedAt", System.currentTimeMillis()) }
            count(items)
        }
    }

    /** Scrap (N): discards every waiting shot and clears the plan and the description. Past batches untouched. */
    fun scrapQueue(c: Context): Int {
        val n = shots.edit(c) { items ->
            val waiting = items.filter { it.optString("status") == QUEUED }
            waiting.forEach {
                it.put("status", DISCARDED).put("selected", false).put("updatedAt", System.currentTimeMillis())
                runCatching { file(c, it).delete() }
            }
            count(items)
            waiting.size
        }
        setPlan(c, null)
        setDraft(c, "")
        return n
    }

    /** The review queue, numbered 1…N in capture order. */
    fun queue(c: Context): List<JSONObject> =
        shots.all(c).filter { it.optString("status") == QUEUED }.sortedBy { it.optLong("createdAt") }

    fun queuedFast(c: Context): Int {
        if (queuedCount < 0) count(shots.all(c))
        return queuedCount
    }

    fun toggleSelected(c: Context, id: String) = shots.edit(c) { items ->
        items.firstOrNull { it.optString("id") == id }?.let { it.put("selected", !it.optBoolean("selected")) }
    }

    fun discardSelected(c: Context): Int = shots.edit(c) { items ->
        val sel = items.filter { it.optString("status") == QUEUED && it.optBoolean("selected") }
        sel.forEach {
            it.put("status", DISCARDED).put("selected", false).put("updatedAt", System.currentTimeMillis())
            runCatching { file(c, it).delete() }
        }
        count(items)
        sel.size
    }

    /** Small bitmap for a thumbnail or preview (never the full image in memory twice). */
    fun thumbnail(c: Context, shot: JSONObject, maxPx: Int): Bitmap? {
        val f = file(c, shot)
        if (!f.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxPx || bounds.outHeight / (sample * 2) >= maxPx) sample *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    // ------------------------------------------------------------------ batches

    fun allBatches(c: Context): List<JSONObject> = batches.all(c)

    fun visibleBatches(c: Context): List<JSONObject> =
        batches.all(c).filter { it.optString("status") != B_REMOVED }.sortedByDescending { it.optLong("createdAt") }

    fun batch(c: Context, id: String): JSONObject? = batches.all(c).firstOrNull { it.optString("id") == id }

    fun updateBatch(c: Context, id: String, change: (JSONObject) -> Unit) = batches.update(c, id) {
        change(it); it.put("updatedAt", System.currentTimeMillis())
    }

    /**
     * Turns a confirmed plan into batches (one per destination), marks their shots FILED, clears
     * the draft and the plan. [queue] = the shots the plan numbered 1…N.
     */
    fun fileFromPlan(c: Context, plan: JSONObject, queue: List<JSONObject>, description: String): List<String> {
        val now = System.currentTimeMillis()
        val made = mutableListOf<JSONObject>()
        val dests = plan.getJSONArray("destinations")
        for (i in 0 until dests.length()) {
            val d = dests.getJSONObject(i)
            val files = JSONArray()
            val fa = d.getJSONArray("files")
            for (k in 0 until fa.length()) {
                val f = fa.getJSONObject(k)
                val shot = queue[f.getInt("shot") - 1]
                files.put(
                    JSONObject().put("shot", f.getInt("shot")).put("shotId", shot.getString("id"))
                        .put("name", f.getString("name")).put("note", if (f.isNull("note")) JSONObject.NULL else f.optString("note"))
                )
            }
            made += JSONObject().put("id", UUID.randomUUID().toString()).put("createdAt", now).put("updatedAt", now)
                .put("project", d.getString("project")).put("folder", d.getString("folder"))
                .put("new", d.optBoolean("new", true)).put("pointerFile", d.getString("pointer_file"))
                .put("summary", d.optString("summary")).put("description", description)
                .put("files", files).put("status", B_QUEUED).put("pointerDone", false)
        }
        batches.edit(c) { it.addAll(made) }
        val ids = made.flatMap { b -> (0 until b.getJSONArray("files").length()).map { b.getJSONArray("files").getJSONObject(it).getString("shotId") } }.toSet()
        shots.edit(c) { items ->
            items.filter { it.optString("id") in ids }.forEach { it.put("status", FILED).put("selected", false).put("updatedAt", now) }
            count(items)
        }
        setDraft(c, "")
        setPlan(c, null)
        return made.map { it.getString("id") }
    }

    fun shotFile(c: Context, shotId: String) = File(dir(c), "$shotId.jpg")

    /** Waiting uploads (for the Settings "waiting" line and the job's retry). */
    fun toUpload(c: Context): Int = batches.all(c).count {
        val s = it.optString("status")
        s == B_QUEUED || s == B_REMOVING || (s == B_PUSHED && !it.optBoolean("pointerDone"))
    }

    /** Deletes images 7 days after their batch went up, and forgets old discarded shots. */
    fun prune(c: Context) {
        val now = System.currentTimeMillis()
        val pushedLongAgo = batches.all(c).filter {
            val s = it.optString("status")
            (s == B_PUSHED || s == B_REMOVING || s == B_REMOVED) && now - it.optLong("pushedAt", now) > KEEP_MS
        }.flatMap { b -> (0 until b.getJSONArray("files").length()).map { b.getJSONArray("files").getJSONObject(it).getString("shotId") } }.toSet()
        shots.edit(c) { items ->
            items.removeAll { s ->
                val st = s.optString("status")
                val drop = (st == DISCARDED && now - s.optLong("updatedAt") > KEEP_MS) ||
                    (st == FILED && s.optString("id") in pushedLongAgo)
                if (drop) runCatching { file(c, s).delete() }
                drop
            }
            count(items)
        }
        batches.edit(c) { items ->
            items.removeAll { it.optString("status") == B_REMOVED && now - it.optLong("updatedAt") > KEEP_MS }
        }
    }
}
