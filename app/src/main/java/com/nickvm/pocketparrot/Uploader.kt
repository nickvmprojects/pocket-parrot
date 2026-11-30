package com.nickvm.pocketparrot

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Pushes queued notes to the ideas repo. One background thread for everything, so the bubble and
 * the background job never push the same note twice.
 *
 * Background retries use JobScheduler (the platform engine WorkManager runs on): a job with a
 * network-connected constraint and exponential backoff, persisted across reboots. Queued notes go
 * out by themselves when the connection returns, even if the app was killed.
 */
object Uploader {
    private const val JOB_ID = 6001
    /** v0.9: daily job (network) that refreshes the weekly usage file and retries anything queued. */
    const val DAILY_JOB_ID = 6002
    private fun bubbleHandling(n: Notes.Note) = n.live && NoteTakerCompanion.handlingId == n.id

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ideas-uploader") }
    private val main = Handler(Looper.getMainLooper())

    class Result(
        val pushed: Int, val remaining: Int, val error: Ideas.GitHubException?,
        /** Some notes are still being handled by the bubble: look again in a minute. */
        val waitingForBubble: Boolean,
    )

    /** Runs [block] on the uploader thread; [done] on the main thread. */
    fun <T> run(c: Context, block: (Context) -> T, done: (kotlin.Result<T>) -> Unit) {
        val app = c.applicationContext
        worker.execute {
            val r = runCatching { block(app) }
            main.post { done(r) }
        }
    }

    /** v0.9: the daily job, scheduled once (kept if already there). */
    fun scheduleDaily(c: Context) {
        val app = c.applicationContext
        val js = app.getSystemService(JobScheduler::class.java) ?: return
        if (js.getPendingJob(DAILY_JOB_ID) != null) return
        val info = JobInfo.Builder(DAILY_JOB_ID, ComponentName(app, NoteUploadJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(24 * 3600 * 1000L)
            .setPersisted(true)
            .build()
        runCatching { js.schedule(info) }
    }

    /** Schedules the background job (replaces any pending one). */
    fun schedule(c: Context, delayMs: Long = 0) {
        val app = c.applicationContext
        val info = JobInfo.Builder(JOB_ID, ComponentName(app, NoteUploadJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .setPersisted(true)
            .apply { if (delayMs > 0) setMinimumLatency(delayMs) }
            .build()
        runCatching { app.getSystemService(JobScheduler::class.java).schedule(info) }
    }

    /**
     * Pushes one confirmed note right away (from the bubble). Uploader thread only.
     * On failure the note stays CONFIRMED and the job is scheduled.
     */
    fun pushNow(c: Context, noteId: String) {
        val n = Notes.get(c, noteId) ?: return
        if (n.status != Notes.Status.CONFIRMED) return
        val list = Ideas.projects(c)
        val project = list.get(n.project) ?: list.unsorted
        try {
            Ideas.push(c, project, listOf(n))
            Notes.update(c, noteId) { it.status = Notes.Status.PUSHED; it.live = false }
        } catch (e: Ideas.GitHubException) {
            Notes.update(c, noteId) { it.live = false }
            schedule(c)
            throw e
        } catch (e: Exception) {
            Notes.update(c, noteId) { it.live = false }
            schedule(c)
            throw Ideas.GitHubException("Couldn't file it (${e.javaClass.simpleName}). Will retry.")
        }
    }

    /**
     * Background pass (uploader thread): classify abandoned/offline notes (they then wait for the
     * user's choice on the bubble: nothing is filed without it), then push everything the user
     * confirmed, one commit per project file.
     */
    fun processQueue(c: Context): Result {
        val list = Ideas.projects(c)
        var waitingForBubble = false
        var classified = 0

        for (n in Notes.all(c)) {
            val abandoned = !bubbleHandling(n)
            when (n.status) {
                Notes.Status.NEW -> {
                    if (!abandoned) { waitingForBubble = true; continue }
                    if (!Ideas.online(c)) continue
                    val cls = classifyOrFallback(c, n.text, list)
                    Notes.update(c, n.id) {
                        it.project = cls.first.project
                        it.summary = cls.first.summary
                        it.confidence = if (cls.second) cls.first.confidence else 1.0
                        it.second = cls.first.second
                        it.unclassified = !cls.second
                        it.status = Notes.Status.CLASSIFIED // the bubble shows its card when idle
                        it.live = false
                    }
                    classified++
                }
                Notes.Status.CONFIRMED -> if (n.live && !abandoned) waitingForBubble = true
                else -> Unit
            }
        }

        var pushed = 0
        var error: Ideas.GitHubException? = null
        val confirmed = Notes.all(c).filter { it.status == Notes.Status.CONFIRMED && !bubbleHandling(it) }
        for ((projectId, notes) in confirmed.groupBy { it.project }) {
            val project = list.get(projectId) ?: list.unsorted
            try {
                Ideas.push(c, project, notes)
                notes.forEach { n -> Notes.update(c, n.id) { it.status = Notes.Status.PUSHED; it.live = false } }
                pushed += notes.size
            } catch (e: Ideas.GitHubException) {
                error = e
                if (e.authProblem) break // same token for every file
            } catch (e: Exception) {
                error = Ideas.GitHubException("Couldn't file ideas (${e.javaClass.simpleName}).")
            }
        }
        // v0.9: journal entries, the questions log and the weekly usage file. Each is separate,
        // so one failing doesn't stop the others; a token problem is reported once.
        if (error?.authProblem != true) {
            runCatching { JournalStore.push(c) }.onFailure { e -> if (error == null) error = asGitHub(e, "journal") }
            runCatching { QaLog.push(c) }.onFailure { e -> if (error == null) error = asGitHub(e, "questions log") }
            runCatching { Usage.pushWeeks(c) }.onFailure { e -> if (error == null) error = asGitHub(e, "usage") }
            // v0.10: screenshot batches (refs repo), their pointers and removals.
            runCatching { Refs.processQueue(c) }.onSuccess { e -> if (error == null) error = e }
                .onFailure { e -> if (error == null) error = asGitHub(e, "screenshots") }
        }
        val remaining = Notes.waiting(c) + JournalStore.toUpload(c) + QaLog.toUpload(c) + ShotsStore.toUpload(c)
        return Result(pushed, remaining, error, waitingForBubble)
    }

    private fun asGitHub(e: Throwable, what: String) =
        e as? Ideas.GitHubException ?: Ideas.GitHubException("Couldn't upload the $what (${e.javaClass.simpleName}).")


    /** Haiku if possible; else the free fallback. Second = true if Haiku classified it. */
    fun classifyOrFallback(c: Context, text: String, list: Ideas.ProjectList): Pair<Ideas.Classification, Boolean> {
        val canCall = list.projects.isNotEmpty() && Prefs.apiKey(c).isNotBlank() && !Spend.overBudget(c)
        if (canCall) {
            runCatching { return Ideas.classify(c, text, list) to true }
        }
        return Ideas.Classification(list.fallback, Ideas.fallbackSummary(text), 0.0, null) to false
    }
}

/** The background job: runs when there's a network connection. */
class NoteUploadJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Uploader.run(this, { Uploader.processQueue(it) }) { r ->
            val result = r.getOrNull()
            // Reschedule with backoff if something couldn't go out (offline, GitHub errors, a
            // wrong token: notes stay queued until it works, or until Retry now in Settings).
            val onlyBubble = result != null && result.waitingForBubble && result.error == null
            val retry = !onlyBubble && (result == null || result.remaining > 0)
            if (params.jobId == Uploader.DAILY_JOB_ID) {
                jobFinished(params, false) // periodic: runs again tomorrow
                if (retry) Uploader.schedule(this)
                return@run
            }
            jobFinished(params, retry)
            if (onlyBubble) Uploader.schedule(this, 65_000) // after this job has finished
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true
}
