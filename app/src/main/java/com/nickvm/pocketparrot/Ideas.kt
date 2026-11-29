package com.nickvm.pocketparrot

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The ideas inbox: the private repo nickvmprojects/ideas (see its README).
 * - projects.json: the project list Haiku picks from (cached, refreshed at most every 10 min).
 * - Classification: one small Haiku call per note.
 * - Filing: insert the entry under "## Pending" of <project>.md via the GitHub Contents API.
 * Everything here runs on a background thread.
 */
object Ideas {
    const val REPO = "nickvmprojects/ideas"
    private const val API = "https://api.github.com/repos/$REPO"
    private const val TIMEOUT_MS = 10_000
    private const val PROJECTS_TTL_MS = 10 * 60 * 1000L
    const val LOW_CONFIDENCE = 0.6
    const val BY = "Claude note taker (Pocket Parrot app)"
    private val ZONE: ZoneId = ZoneId.of("America/Vancouver")
    private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    // ------------------------------------------------------------------ projects.json

    data class Project(
        val id: String, val name: String, val aliases: List<String>, val repo: String?,
        val file: String, val about: String,
    )

    class ProjectList(val projects: List<Project>, val fallback: String) {
        fun get(id: String?): Project? = projects.firstOrNull { it.id == id }
        fun has(id: String?) = get(id) != null
        /** The unsorted entry; always available even if projects.json is missing. */
        val unsorted: Project
            get() = get(fallback) ?: Project(
                fallback, "Unsorted", emptyList(), null, "$fallback.md",
                "Ideas that match no project, or that the classifier wasn't sure about.",
            )
        fun name(id: String?): String = if (id == fallback || id.isNullOrBlank()) unsorted.name else get(id)?.name ?: id.orEmpty()
        /** Real projects, in file order, without the unsorted entry. */
        val pickable: List<Project> get() = projects.filter { it.id != fallback }
    }

    private fun parseProjects(text: String): ProjectList {
        val o = JSONObject(text)
        val arr = o.getJSONArray("projects")
        val list = (0 until arr.length()).map { i ->
            val p = arr.getJSONObject(i)
            val al = p.optJSONArray("aliases") ?: JSONArray()
            Project(
                id = p.getString("id"),
                name = p.optString("name", p.getString("id")),
                aliases = (0 until al.length()).map { al.getString(it) },
                repo = if (p.isNull("repo")) null else p.optString("repo").ifBlank { null },
                file = p.optString("file").ifBlank { p.getString("id") + ".md" },
                about = p.optString("about"),
            )
        }
        return ProjectList(list, o.optString("fallback", "unsorted").ifBlank { "unsorted" })
    }

    private fun cache(c: Context) = c.applicationContext.getSharedPreferences("pocket_parrot_ideas", Context.MODE_PRIVATE)

    /** Cached list (never touches the network). Empty list if never fetched. */
    fun cachedProjects(c: Context): ProjectList =
        cache(c).getString("projects_json", null)?.let { runCatching { parseProjects(it) }.getOrNull() }
            ?: ProjectList(emptyList(), "unsorted")

    /** Refreshes projects.json if the cache is older than 10 min and we're online. Never throws. */
    fun projects(c: Context): ProjectList {
        val age = System.currentTimeMillis() - cache(c).getLong("projects_at", 0)
        if (age > PROJECTS_TTL_MS && online(c) && token(c).isNotEmpty()) {
            runCatching {
                val r = http(c, "GET", "$API/contents/projects.json", null, raw = true)
                if (r.code == 200) {
                    parseProjects(r.body) // validate before caching
                    cache(c).edit().putString("projects_json", r.body)
                        .putLong("projects_at", System.currentTimeMillis()).apply()
                }
            }
        }
        return cachedProjects(c)
    }

    // ------------------------------------------------------------------ classifier (Haiku)

    class Classification(val project: String, val summary: String, val confidence: Double, val second: String?)

    fun fallbackSummary(text: String): String {
        val t = text.trim().replace(Regex("\\s+"), " ")
        return if (t.length <= 60) t else t.take(59).trimEnd() + "…"
    }

    /**
     * One Haiku call. Throws on API errors (caller falls back to unsorted). An unknown project id
     * goes to unsorted; unreadable JSON is treated as low confidence, unsorted.
     */
    fun classify(c: Context, text: String, list: ProjectList): Classification {
        val projectsJson = JSONArray()
        list.projects.forEach { p ->
            projectsJson.put(
                JSONObject().put("id", p.id).put("name", p.name)
                    .put("aliases", JSONArray(p.aliases)).put("about", p.about)
            )
        }
        val system = "You file a spoken idea into one of Nicholas's projects. The input is raw " +
            "speech-to-text, so allow for recognition errors in project names. Projects (JSON):\n" +
            projectsJson.toString() + "\n\nUse \"${list.fallback}\" if nothing fits. Reply with JSON only, no other text: " +
            "{\"project\": \"<id>\", \"summary\": \"<the idea in one line, max 70 characters, English>\", " +
            "\"confidence\": <0.0-1.0>, \"second\": \"<next most likely id, or null>\"}"
        val reply = Translator.call(c, system, text, maxTokens = 150)
        val json = Regex("""\{[\s\S]*\}""").find(reply)?.value
        val o = json?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return Classification(list.fallback, fallbackSummary(text), 0.0, null)
        var project = o.optString("project")
        var confidence = o.optDouble("confidence", 0.0).let { if (it.isNaN()) 0.0 else it.coerceIn(0.0, 1.0) }
        if (!list.has(project)) {
            project = list.fallback
            confidence = minOf(confidence, 0.5)
        }
        val summary = o.optString("summary").trim().replace(Regex("\\s+"), " ").take(90)
            .ifBlank { fallbackSummary(text) }
        val second = if (o.isNull("second")) null else o.optString("second").takeIf { list.has(it) && it != project }
        return Classification(project, summary, confidence, second)
    }

    // ------------------------------------------------------------------ GitHub

    fun token(c: Context) = SecureStore.githubToken(c)

    fun online(c: Context): Boolean {
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    class GitHubException(message: String, val code: Int = 0) : Exception(message) {
        /** Wrong/expired token or no access: retrying won't help until the user fixes Settings. */
        val authProblem get() = code == 401 || code == 403
    }

    private class Resp(val code: Int, val body: String)

    private fun http(c: Context, method: String, url: String, body: JSONObject?, raw: Boolean = false): Resp {
        val token = token(c)
        if (token.isEmpty()) throw GitHubException("No GitHub token. Add it in Pocket Parrot settings.", 401)
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("Accept", if (raw) "application/vnd.github.raw+json" else "application/vnd.github+json")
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
            throw GitHubException("GitHub timed out. Will retry.")
        } catch (e: IOException) {
            throw GitHubException("No connection to GitHub. Will retry.")
        } finally {
            conn.disconnect()
        }
    }

    private fun httpError(r: Resp): GitHubException = GitHubException(
        when (r.code) {
            401 -> "GitHub token wrong or expired (401). Fix it in Pocket Parrot settings."
            403 -> "GitHub token can't write to the ideas repo (403). Check its permissions."
            404 -> "GitHub token can't see $REPO (404). Check the token's repository access."
            else -> "GitHub error ${r.code}."
        },
        r.code,
    )

    /** Settings → Test. Returns a plain-words result. */
    fun testConnection(c: Context): String = try {
        val r = http(c, "GET", API, null)
        if (r.code == 200) "Connected ✓" else "✗ " + httpError(r).message
    } catch (e: GitHubException) {
        "✗ " + e.message
    }

    /** The entry, exactly as in the ideas README. */
    fun entry(n: Notes.Note): String {
        val time = TIME_FMT.format(Instant.ofEpochMilli(n.createdAt).atZone(ZONE))
        val quote = n.text.trim().lines().joinToString("\n") { "> $it" }
        val tail = if (n.unclassified) " · unclassified" else ""
        val title = n.summary.ifBlank { fallbackSummary(n.text) }.replace("\n", " ")
        return "### $title\n- **Added:** $time · by $BY$tail\n$quote"
    }

    /**
     * Inserts entries directly under "## Pending" (newest first), leaving everything else as is.
     * [entries] are newest first.
     */
    fun insertPending(content: String, entries: List<String>): String {
        val lines = content.replace("\r\n", "\n").split("\n").toMutableList()
        val block = mutableListOf<String>()
        entries.forEach { e -> block += e.split("\n"); block += "" }
        var idx = lines.indexOfFirst { it.trim().equals("## Pending", ignoreCase = true) }
        if (idx < 0) {
            // No Pending section: add one before "## Done", or at the end.
            val done = lines.indexOfFirst { it.trim().equals("## Done", ignoreCase = true) }
            val at = if (done >= 0) done else lines.size
            lines.addAll(at, listOf("## Pending", ""))
            idx = at
        }
        var j = idx + 1
        while (j < lines.size && lines[j].isBlank()) j++
        val out = lines.subList(0, idx + 1) + listOf("") + block + lines.subList(j, lines.size)
        return out.joinToString("\n")
    }

    private fun newFile(p: Project): String =
        "# ${p.name} — ideas\n\n${p.about}\n" +
            (if (p.repo != null) "Repo: `${p.repo}`" else "No repo.") +
            "\n\n## Pending\n\n## Done\n"

    private fun b64(s: String) = Base64.encodeToString(s.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    /**
     * Adds [notes] (all for [project]) to its file in one commit. Retries a changed-sha conflict
     * (a chat edited the file) up to 3 times. Throws [GitHubException] if it couldn't.
     */
    fun push(c: Context, project: Project, notes: List<Notes.Note>) {
        val path = "$API/contents/" + project.file.split("/").joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val newestFirst = notes.sortedByDescending { it.createdAt }
        val message = if (notes.size == 1) "idea(${project.id}): ${newestFirst[0].summary.ifBlank { fallbackSummary(newestFirst[0].text) }}"
        else "idea(${project.id}): ${notes.size} ideas"
        var lastError: GitHubException? = null
        repeat(4) { attempt ->
            val get = http(c, "GET", path, null)
            val (content, sha) = when (get.code) {
                200 -> {
                    val o = JSONObject(get.body)
                    String(Base64.decode(o.getString("content"), Base64.DEFAULT), Charsets.UTF_8) to o.getString("sha")
                }
                404 -> {
                    // Either the file doesn't exist yet, or the token can't see the repo. Check which.
                    val repo = http(c, "GET", API, null)
                    if (repo.code != 200) throw httpError(repo)
                    newFile(project) to null
                }
                else -> throw httpError(get)
            }
            val updated = insertPending(content, newestFirst.map { entry(it) })
            val body = JSONObject().put("message", message).put("content", b64(updated))
            if (sha != null) body.put("sha", sha)
            val put = http(c, "PUT", path, body)
            when {
                put.code in 200..299 -> return
                put.code == 409 || put.code == 422 -> lastError = GitHubException("The file changed on GitHub; retrying.", put.code)
                else -> throw httpError(put)
            }
        }
        throw lastError ?: GitHubException("Couldn't file the idea.")
    }
}
