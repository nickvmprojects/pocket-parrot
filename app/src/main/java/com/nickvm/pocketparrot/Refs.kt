package com.nickvm.pocketparrot

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * v0.10: the Screenshots companion's GitHub side.
 * - [plan]: Haiku (text only, it never sees the images) turns Nicholas's description into a
 *   filing plan: which shots go to which project folder, file names, notes only when asked.
 * - [pushBatch]: one commit per batch in the private refs repo (Git Data API: blobs → tree →
 *   commit → ref), with a README holding his description verbatim, then a pointer entry under
 *   Pending in the matching ideas-repo project file so new chats find the refs.
 * - [removeBatch]: one commit deleting the folder; the pointer moves to Done.
 * Spec: HANDOFF_v0.10-screenshot-companion.md.
 */
object Refs {
    private const val TIMEOUT_MS = 20_000
    private const val UPLOAD_TIMEOUT_MS = 60_000
    const val BY = "Screenshots companion (Pocket Parrot app)"
    private val HM = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    private fun api(c: Context) = "https://api.github.com/repos/" + ShotsStore.repo(c)

    private class Resp(val code: Int, val body: String)

    private fun http(c: Context, method: String, url: String, body: JSONObject?, timeout: Int = TIMEOUT_MS): Resp {
        val token = Ideas.token(c)
        if (token.isEmpty()) throw Ideas.GitHubException("No GitHub token. Add it in Pocket Parrot settings.", 401)
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            // Android's HttpURLConnection accepts PATCH (needed to move the branch); if a build
            // ever refuses it, fall back to POST + the override header GitHub understands.
            try {
                conn.requestMethod = method
            } catch (e: java.net.ProtocolException) {
                conn.requestMethod = "POST"
                conn.setRequestProperty("X-HTTP-Method-Override", method)
            }
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = timeout
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("User-Agent", "PocketParrot")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            return Resp(code, stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty())
        } catch (e: SocketTimeoutException) {
            throw Ideas.GitHubException("GitHub timed out. Will retry.")
        } catch (e: IOException) {
            throw Ideas.GitHubException("No connection to GitHub. Will retry.")
        } finally {
            conn.disconnect()
        }
    }

    private fun error(c: Context, r: Resp, what: String) = Ideas.GitHubException(
        when (r.code) {
            401 -> "GitHub token wrong or expired (401). Fix it in Pocket Parrot settings."
            403 -> "The GitHub token can't write to ${ShotsStore.repo(c)} (403). Give it Contents: read and write on that repo."
            404 -> "The GitHub token can't see ${ShotsStore.repo(c)} (404). Add that repo to the token's repository access."
            409 -> "${ShotsStore.repo(c)} looks empty or busy on GitHub (409). Tap Retry uploads now; if it keeps happening, add any file (like a README) to that repo on GitHub."
            else -> "GitHub error ${r.code} ($what)."
        },
        r.code,
    )

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun enc(path: String) =
        path.split("/").joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    // ------------------------------------------------------------------ repo state

    /** The default branch, creating the root README first if the repo is still empty. Returns (branch, head sha). */
    private fun head(c: Context): Pair<String, String?> {
        val repo = http(c, "GET", api(c), null)
        if (repo.code != 200) throw error(c, repo, "repo")
        val branch = JSONObject(repo.body).optString("default_branch").ifBlank { "main" }
        val ref = http(c, "GET", "${api(c)}/git/ref/heads/${enc(branch)}", null)
        return when (ref.code) {
            200 -> branch to JSONObject(ref.body).getJSONObject("object").getString("sha")
            404, 409 -> branch to null // empty repo (no commits yet)
            else -> throw error(c, ref, "branch")
        }
    }

    /** An empty repo can't take Git Data API writes: the first commit goes through the Contents API. */
    private fun initRepo(c: Context, branch: String): String {
        val body = JSONObject().put("message", "refs: add README").put("content", b64(rootReadme(c).toByteArray(Charsets.UTF_8)))
            .put("branch", branch)
        val r = http(c, "PUT", "${api(c)}/contents/README.md", body)
        if (r.code !in 200..299) {
            // Some empty repos reject an explicit branch; try once without it.
            val r2 = http(c, "PUT", "${api(c)}/contents/README.md", body.apply { remove("branch") })
            if (r2.code !in 200..299) throw error(c, r2, "first commit")
            return JSONObject(r2.body).getJSONObject("commit").getString("sha")
        }
        return JSONObject(r.body).getJSONObject("commit").getString("sha")
    }

    private fun rootReadme(c: Context) = """
        # Refs

        Screenshots Nicholas captured with the Pocket Parrot Screenshots companion, as references for his projects and art.

        ## Layout
        - `<project>/<YYYY-MM-DD>-<slug>/`: one folder per batch, the images (`NN-short-name.jpg`) and a `README.md` with Nicholas's description **verbatim**, the date, the file list and any notes he asked for.
        - Each new batch also gets a pointer entry under Pending in the matching project file of `nickvmprojects/ideas`.

        ## For Claude chats
        - Clone shallow and read only the folder you were pointed to: `git clone --depth 1 https://github.com/${ShotsStore.repo(c)}`
        - Removed batches live only in git history; you don't need them.
    """.trimIndent() + "\n"

    /** Every file path in the repo at [sha] (empty list if [sha] is null). */
    private fun paths(c: Context, sha: String?): List<String> {
        if (sha == null) return emptyList()
        val r = http(c, "GET", "${api(c)}/git/trees/$sha?recursive=1", null)
        if (r.code != 200) throw error(c, r, "tree")
        val tree = JSONObject(r.body).getJSONArray("tree")
        return (0 until tree.length()).map { tree.getJSONObject(it) }.filter { it.optString("type") == "blob" }.map { it.getString("path") }
    }

    /** "project/folder" for every batch folder in the repo (refreshes the cache). Never throws. */
    fun folders(c: Context): List<String> {
        if (Ideas.online(c)) {
            runCatching {
                val (_, sha) = head(c)
                val list = paths(c, sha).mapNotNull { p ->
                    val parts = p.split("/")
                    if (parts.size >= 3) parts[0] + "/" + parts[1] else null
                }.distinct().sorted()
                ShotsStore.setCachedFolders(c, list)
            }
        }
        return ShotsStore.cachedFolders(c)
    }

    // ------------------------------------------------------------------ plan (Haiku, text only)

    class PlanException(message: String) : Exception(message)

    /** Up to this many shots Haiku names each file; above it, it only gives shot ranges (v0.10.2). */
    const val SMALL_BATCH = 5

    private val RANGE = Regex("^(\\d+)\\s*[-–]\\s*(\\d+)$")
    private val DATE_PREFIX = Regex("^\\d{4}-\\d{2}-\\d{2}-")

    /** "1-30, 35, 40-42" (or a JSON array of numbers) → shot numbers. */
    private fun parseShots(v: Any?): List<Int> {
        if (v is JSONArray) return (0 until v.length()).mapNotNull { v.opt(it)?.toString()?.trim()?.toIntOrNull() }
        val out = mutableListOf<Int>()
        v?.toString().orEmpty().split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { part ->
            val m = RANGE.find(part)
            if (m != null) {
                val a = m.groupValues[1].toInt()
                val b = m.groupValues[2].toInt()
                if (b - a in 0..2000) out += (a..b)
            } else part.toIntOrNull()?.let { out += it }
        }
        return out
    }

    /** Turns a big-batch plan (ranges + notes) into the per-file shape [validate] checks (names left blank). */
    private fun expandRanges(o: JSONObject): JSONObject {
        val notes = HashMap<Int, String>()
        o.optJSONArray("notes")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { n ->
                val t = if (n.isNull("note")) "" else n.optString("note").trim()
                if (n.optInt("shot", -1) > 0 && t.isNotEmpty()) notes[n.optInt("shot")] = t
            }
        }
        val dests = o.optJSONArray("destinations") ?: return o
        for (i in 0 until dests.length()) {
            val d = dests.optJSONObject(i) ?: continue
            if (d.has("files")) continue
            val files = JSONArray()
            parseShots(d.opt("shots")).forEach { s ->
                files.put(JSONObject().put("shot", s).put("name", "").put("note", notes[s] ?: JSONObject.NULL))
            }
            d.put("files", files)
        }
        return o
    }

    private fun slug(s: String, max: Int = 40): String =
        s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(max).trim('-')

    /** Asks Haiku for a filing plan for [count] shots. Throws [PlanException] with a plain message. */
    fun plan(c: Context, description: String, count: Int, captureTimes: List<Long>): JSONObject {
        val projects = Ideas.projects(c)
        val folders = folders(c)
        val today = Usage.epochToLocal(System.currentTimeMillis()).toLocalDate().toString()
        val projJson = JSONArray()
        projects.projects.forEach { p ->
            projJson.put(JSONObject().put("id", p.id).put("name", p.name).put("file", p.file).put("about", p.about))
        }
        val shotsJson = JSONArray()
        for (i in 0 until count) {
            shotsJson.put(JSONObject().put("shot", i + 1).put("captured", Usage.epochToLocal(captureTimes[i]).format(HM)))
        }
        val system = "You file a batch of screenshots for Nicholas. You never see the images: only his description " +
            "(raw speech-to-text or typed, allow for recognition errors), the shot numbers and what already exists. " +
            "Rules:\n" +
            "- Split shots across destinations ONLY as the description says. If it doesn't say where some shots go, " +
            "put those in one destination with project \"unsorted\" and say so in warnings.\n" +
            "- project: reuse an existing refs project (first part of existing folders) or an ideas project id when it fits; " +
            "otherwise a short kebab-case name.\n" +
            "- folder: reuse an existing folder (second part) only if the description clearly adds to it (\"new\": false); " +
            "else \"$today-<short-kebab-slug>\" (\"new\": true).\n" +
            "- pointer_file: the ideas project file for that destination (from the projects list), or \"${projects.unsorted.file}\" if none matches.\n" +
            "- summary: what the batch is, max 60 characters, English.\n" +
            if (count <= SMALL_BATCH) {
                "- files: every shot exactly once across all destinations; name \"NN-short-name\" (NN = shot number, 2 digits, kebab-case, no extension).\n" +
                "- note: ONLY when the description explicitly asks for a note about that shot; otherwise null. Use his words.\n" +
                "Reply with JSON only: {\"destinations\":[{\"project\":\"…\",\"folder\":\"…\",\"new\":true,\"pointer_file\":\"…\"," +
                "\"summary\":\"…\",\"files\":[{\"shot\":1,\"name\":\"01-…\",\"note\":null}]}],\"warnings\":[]}"
            } else {
                // v0.10.2: big batches: shot ranges only (the app names the files), notes only where asked.
                "- shots: which shots go there, as ranges, e.g. \"1-30, 35, 40-42\". Every shot exactly once across all destinations. " +
                "Don't name files.\n" +
                "- notes: ONLY for shots the description explicitly asks a note about, in his words; usually an empty list.\n" +
                "Reply with compact JSON only: {\"destinations\":[{\"project\":\"…\",\"folder\":\"…\",\"new\":true,\"pointer_file\":\"…\"," +
                "\"summary\":\"…\",\"shots\":\"1-30\"}],\"notes\":[{\"shot\":3,\"note\":\"…\"}],\"warnings\":[]}"
            }
        val user = JSONObject().put("today", today).put("description", description).put("shots", shotsJson)
            .put("existing_refs_folders", JSONArray(folders)).put("ideas_projects", projJson).toString()

        var lastProblem = "Couldn't read that, try rewording."
        // v0.10.2: the cap grows with the batch (54 shots overflowed the old 600).
        val maxTokens = (800 + 80 * count).coerceAtMost(8000)
        repeat(2) {
            val reply = Usage.withAction("organize") {
                Translator.callReply(c, ScreenshotsCompanion.id, system, user, maxTokens = maxTokens)
            }
            if (reply.stopReason == "max_tokens") {
                lastProblem = "The plan was too long to finish. Try again."
                return@repeat
            }
            val json = Regex("""\{[\s\S]*\}""").find(reply.text)?.value
            val o = json?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?.let { if (count > SMALL_BATCH) expandRanges(it) else it }
            if (o != null) {
                val checked = runCatching { validate(o, count, projects, folders, today) }
                checked.onSuccess { return it }
                lastProblem = checked.exceptionOrNull()?.message ?: lastProblem
            }
        }
        throw PlanException(lastProblem)
    }

    /** Checks Haiku's plan and makes every name safe. Throws with a plain message if it can't be used. */
    private fun validate(o: JSONObject, count: Int, projects: Ideas.ProjectList, folders: List<String>, today: String): JSONObject {
        val dests = o.optJSONArray("destinations") ?: throw PlanException("Couldn't read that, try rewording.")
        val seen = mutableSetOf<Int>()
        val files = projects.projects.map { it.file }.toSet() + projects.unsorted.file
        val out = JSONArray()
        val usedFolders = mutableSetOf<String>()
        for (i in 0 until dests.length()) {
            val d = dests.getJSONObject(i)
            val project = slug(d.optString("project")).ifBlank { "unsorted" }
            var folder = slug(d.optString("folder"), 60)
            val existing = folders.contains("$project/$folder")
            if (!existing) {
                if (!Regex("""^\d{4}-\d{2}-\d{2}-.+""").matches(folder)) folder = slug("$today-${folder.ifBlank { "refs" }}", 60)
            }
            var key = "$project/$folder"
            var n = 2
            while (key in usedFolders) { key = "$project/$folder-$n"; n++ }
            usedFolders += key
            // Big batches: the app names files after the folder ("01-menu-layouts").
            val folderName = slug(key.substringAfter('/').replace(DATE_PREFIX, ""), 40).ifBlank { "shot" }
            val fa = d.optJSONArray("files") ?: JSONArray()
            val cleanFiles = JSONArray()
            for (k in 0 until fa.length()) {
                val f = fa.getJSONObject(k)
                val shot = f.optInt("shot", -1)
                if (shot !in 1..count) throw PlanException("The plan mentioned a shot that doesn't exist. Try again.")
                if (!seen.add(shot)) throw PlanException("The plan used a shot twice. Try again.")
                var name = slug(f.optString("name"), 50).removePrefix(String.format(Locale.US, "%02d-", shot))
                    .removePrefix("$shot-").ifBlank { folderName }
                name = String.format(Locale.US, "%02d-%s", shot, name)
                val note = if (f.isNull("note")) null else f.optString("note").trim().takeIf { it.isNotEmpty() && it != "null" }
                cleanFiles.put(JSONObject().put("shot", shot).put("name", name).put("note", note ?: JSONObject.NULL))
            }
            if (cleanFiles.length() == 0) continue
            val pointer = d.optString("pointer_file").trim().let { if (it in files) it else projects.unsorted.file }
            out.put(
                JSONObject().put("project", key.substringBefore('/')).put("folder", key.substringAfter('/'))
                    .put("new", !folders.contains(key)).put("pointer_file", pointer)
                    .put("summary", d.optString("summary").trim().replace(Regex("\\s+"), " ").take(70).ifBlank { "screenshots" })
                    .put("files", cleanFiles)
            )
        }
        val missing = (1..count).filter { it !in seen }
        val warnings = o.optJSONArray("warnings") ?: JSONArray()
        if (missing.isNotEmpty()) {
            // Never drop a shot: anything the plan forgot goes to unsorted.
            val f = JSONArray()
            missing.forEach { f.put(JSONObject().put("shot", it).put("name", String.format(Locale.US, "%02d-shot", it)).put("note", JSONObject.NULL)) }
            out.put(
                JSONObject().put("project", "unsorted").put("folder", slug("$today-unsorted", 60)).put("new", true)
                    .put("pointer_file", projects.unsorted.file).put("summary", "shots the description didn't place").put("files", f)
            )
            warnings.put("Shots ${missing.joinToString()} weren't placed by the description: they go to unsorted.")
        }
        if (out.length() == 0) throw PlanException("Couldn't read that, try rewording.")
        return JSONObject().put("destinations", out).put("warnings", warnings)
    }

    // ------------------------------------------------------------------ push / remove

    private fun batchReadme(b: JSONObject, at: String, heading: Boolean): String {
        val sb = StringBuilder()
        if (heading) sb.append("# ${b.optString("summary")} — $at\n")
        else sb.append("\n## Added $at: ${b.optString("summary")}\n")
        sb.append("Project: ${b.getString("project")} · Pointer: ideas/${b.getString("pointerFile")}\n")
        sb.append(if (heading) "## Description (as given)\n" else "### Description (as given)\n")
        sb.append(b.optString("description").trim().lines().joinToString("\n") { "> $it" }).append('\n')
        sb.append(if (heading) "## Files\n" else "### Files\n")
        val files = b.getJSONArray("files")
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            sb.append("- ${f.getString("name")}.jpg")
            if (!f.isNull("note")) sb.append(" — note: ").append(f.optString("note"))
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun blob(c: Context, bytes: ByteArray): String {
        val r = http(c, "POST", "${api(c)}/git/blobs", JSONObject().put("content", b64(bytes)).put("encoding", "base64"), UPLOAD_TIMEOUT_MS)
        if (r.code !in 200..299) throw error(c, r, "upload")
        return JSONObject(r.body).getString("sha")
    }

    private fun fileText(c: Context, path: String): String? {
        val r = http(c, "GET", "${api(c)}/contents/${enc(path)}", null)
        if (r.code == 404) return null
        if (r.code != 200) throw error(c, r, "read")
        return String(Base64.decode(JSONObject(r.body).getString("content"), Base64.DEFAULT), Charsets.UTF_8)
    }

    /** Commits [entries] (path → blob sha, or null to delete) on top of the branch head. Retries if the head moved. */
    private fun commit(c: Context, message: String, entries: Map<String, String?>) {
        var last: Ideas.GitHubException? = null
        repeat(3) {
            var (branch, headSha) = head(c)
            if (headSha == null) headSha = initRepo(c, branch)
            val commitR = http(c, "GET", "${api(c)}/git/commits/$headSha", null)
            if (commitR.code != 200) throw error(c, commitR, "commit")
            val baseTree = JSONObject(commitR.body).getJSONObject("tree").getString("sha")
            val tree = JSONArray()
            entries.forEach { (path, sha) ->
                tree.put(JSONObject().put("path", path).put("mode", "100644").put("type", "blob").put("sha", sha ?: JSONObject.NULL))
            }
            val t = http(c, "POST", "${api(c)}/git/trees", JSONObject().put("base_tree", baseTree).put("tree", tree))
            if (t.code !in 200..299) throw error(c, t, "tree")
            val newCommit = http(
                c, "POST", "${api(c)}/git/commits",
                JSONObject().put("message", message).put("tree", JSONObject(t.body).getString("sha"))
                    .put("parents", JSONArray().put(headSha)),
            )
            if (newCommit.code !in 200..299) throw error(c, newCommit, "commit")
            val sha = JSONObject(newCommit.body).getString("sha")
            val upd = http(c, "PATCH", "${api(c)}/git/refs/heads/${enc(branch)}", JSONObject().put("sha", sha).put("force", false))
            when {
                upd.code in 200..299 -> return
                upd.code == 409 || upd.code == 422 -> last = Ideas.GitHubException("The refs repo changed meanwhile; retrying.", upd.code)
                else -> throw error(c, upd, "update")
            }
        }
        throw last ?: Ideas.GitHubException("Couldn't commit to ${ShotsStore.repo(c)}.")
    }

    /** Uploader thread: uploads one QUEUED batch (images + README), then its pointer. Throws on failure. */
    fun pushBatch(c: Context, id: String) {
        val b = ShotsStore.batch(c, id) ?: return
        if (b.optString("status") == ShotsStore.B_QUEUED) {
            val base = "${b.getString("project")}/${b.getString("folder")}"
            val at = Usage.epochToLocal(b.optLong("createdAt")).format(HM)
            // v0.10.1: an empty repo (no commits) rejects blobs with 409, so make its first commit first.
            var (branch, headSha) = head(c)
            if (headSha == null) headSha = initRepo(c, branch)
            val existing = paths(c, headSha).toSet()
            val entries = LinkedHashMap<String, String?>()
            val files = b.getJSONArray("files")
            for (i in 0 until files.length()) {
                val f = files.getJSONObject(i)
                val img = ShotsStore.shotFile(c, f.getString("shotId"))
                if (!img.exists()) throw Ideas.GitHubException("A screenshot of this batch is missing on the phone.")
                var name = f.getString("name")
                var n = 2
                while ("$base/$name.jpg" in existing || "$base/$name.jpg" in entries) { name = f.getString("name") + "-$n"; n++ }
                if (name != f.getString("name")) f.put("name", name)
                entries["$base/$name.jpg"] = blob(c, img.readBytes())
            }
            val oldReadme = if ("$base/README.md" in existing) fileText(c, "$base/README.md") else null
            val readme = if (oldReadme == null) batchReadme(b, at, heading = true) else oldReadme.trimEnd() + "\n" + batchReadme(b, at, heading = false)
            entries["$base/README.md"] = blob(c, readme.toByteArray(Charsets.UTF_8))
            if ("README.md" !in existing) entries["README.md"] = blob(c, rootReadme(c).toByteArray(Charsets.UTF_8))
            val count = files.length()
            commit(c, "refs: $base ($count ${if (count == 1) "shot" else "shots"})", entries)
            ShotsStore.updateBatch(c, id) {
                it.put("files", files).put("status", ShotsStore.B_PUSHED).put("pushedAt", System.currentTimeMillis())
            }
        }
        pushPointer(c, id)
    }

    private fun pointerKey(b: JSONObject) = "New refs: ${b.getString("project")}/${b.getString("folder")}"

    private fun pushPointer(c: Context, id: String) {
        val b = ShotsStore.batch(c, id) ?: return
        if (b.optBoolean("pointerDone")) return
        val base = "${b.getString("project")}/${b.getString("folder")}"
        val count = b.getJSONArray("files").length()
        val title = "${pointerKey(b)} ($count ${if (count == 1) "shot" else "shots"}: ${b.optString("summary")})"
        val words = b.optString("description").trim().lines().joinToString("\n") { "> $it" }
        val entry = "### $title\n- **Added:** ${Ideas.nowStamp()} · by $BY\n" +
            "- **Refs:** `$base/` in ${ShotsStore.repo(c)} (attach that repo to read; the folder's README has the description and notes)\n" +
            words
        Ideas.addRefsPointer(c, b.getString("pointerFile"), "refs pointer: $base", entry, pointerKey(b))
        ShotsStore.updateBatch(c, id) { it.put("pointerDone", true) }
    }

    /** Uploader thread: deletes the batch folder in one commit and moves its pointer to Done. */
    fun removeBatch(c: Context, id: String) {
        val b = ShotsStore.batch(c, id) ?: return
        val base = "${b.getString("project")}/${b.getString("folder")}"
        val (_, headSha) = head(c)
        val inFolder = paths(c, headSha).filter { it.startsWith("$base/") }
        if (inFolder.isNotEmpty()) commit(c, "refs: remove $base", inFolder.associateWith { null })
        val stamp = Usage.epochToLocal(System.currentTimeMillis()).toLocalDate()
        if (b.optBoolean("pointerDone")) {
            runCatching {
                Ideas.refsPointerDone(c, b.getString("pointerFile"), pointerKey(b), "- **Done:** ${Ideas.nowStamp()} · by $BY · removed $stamp")
            }
        }
        ShotsStore.updateBatch(c, id) { it.put("status", ShotsStore.B_REMOVED).put("removedAt", System.currentTimeMillis()) }
    }

    /** Background pass: everything waiting goes up (each batch independent). Returns the first error. */
    fun processQueue(c: Context): Ideas.GitHubException? {
        var error: Ideas.GitHubException? = null
        for (b in ShotsStore.allBatches(c).sortedBy { it.optLong("createdAt") }) {
            val st = b.optString("status")
            val id = b.getString("id")
            try {
                when {
                    st == ShotsStore.B_QUEUED -> pushBatch(c, id)
                    st == ShotsStore.B_PUSHED && !b.optBoolean("pointerDone") -> pushPointer(c, id)
                    st == ShotsStore.B_REMOVING -> removeBatch(c, id)
                }
            } catch (e: Ideas.GitHubException) {
                if (error == null) error = e
                if (e.authProblem) break
            } catch (e: Exception) {
                if (error == null) error = Ideas.GitHubException("Couldn't upload screenshots (${e.javaClass.simpleName}).")
            }
        }
        runCatching { ShotsStore.prune(c) }
        return error
    }
}
