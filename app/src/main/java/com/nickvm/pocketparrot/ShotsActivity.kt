package com.nickvm.pocketparrot

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * v0.10: the Screenshots companion's review page (like the Idea reviewer's page).
 * - Waiting shots numbered 1…N in capture order: tap one to see it full size and select it;
 *   Discard selected (two taps).
 * - Description (type or 🎤) → Plan filing (two taps) → Haiku's plan (text only) → Confirm (two
 *   taps, uploads) or Edit.
 * - Scrap batch (N) (three taps; TalkBack: Scrap/Cancel dialog) discards every waiting shot and
 *   clears the plan and description (v0.10.1).
 * - The description box scrolls above the keyboard with its Speak / Plan filing row (v0.10.1).
 * - Capture more → back to the bubble's capture column.
 * - Past batches: Remove (two taps) deletes the folder from the refs repo; 30+ days old are flagged.
 * Everything (queue, selections, description, plan) is kept on the phone: leaving loses nothing.
 */
class ShotsActivity : Activity(), SpeechInput.Callback {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "shots-page") }
    private var busy = false

    private lateinit var status: TextView
    /** v0.10.2: planning, mic and upload messages show under the Speak / Plan filing row. */
    private lateinit var planStatus: TextView
    private lateinit var queueHeader: TextView
    private lateinit var grid: LinearLayout
    private lateinit var discardSelected: Button
    private lateinit var scrapButton: Button
    private lateinit var scroll: ScrollView
    private lateinit var descRow: LinearLayout
    private lateinit var description: EditText
    private lateinit var micButton: Button
    private lateinit var planButton: Button
    private lateinit var planBox: LinearLayout
    private lateinit var batchesBox: LinearLayout
    private lateinit var retryButton: Button

    private var speech: SpeechInput? = null
    private var listening = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(32))
        }
        scroll = ScrollView(this).apply { addView(col) }
        var lastIme = 0
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            // v0.10.1: when the keyboard opens or changes size, keep the description + its buttons in view.
            val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
            if (ime != lastIme) {
                lastIme = ime
                if (ime > 0 && this::description.isInitialized && description.hasFocus()) revealDescription()
            }
            insets
        }
        setContentView(scroll)

        col.addView(text("Screenshots", 26f, bold = true))
        col.addView(text("References for your projects and art. Nothing is uploaded until you confirm the plan.", 13f))
        status = text("", 14f)
        col.addView(status)

        queueHeader = text("", 18f, bold = true).apply { setPadding(0, dp(16), 0, dp(6)) }
        col.addView(queueHeader)
        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(grid)
        discardSelected = button("Discard selected") {}
        twoTap(discardSelected, "Tap again to discard") { discardSelectedNow() }
        col.addView(discardSelected)
        scrapButton = button("Scrap batch") {}
        threeTap(scrapButton) { scrapNow() }
        col.addView(scrapButton)

        col.addView(text("Where do they go?", 18f, bold = true).apply { setPadding(0, dp(16), 0, dp(6)) })
        col.addView(text("Say or type what they are and where they belong, e.g. \"1 and 2 are menu layouts for Pocketomon, 3 is a hair style for the art library, note on 3: the fringe\".", 12f))
        description = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            hint = "Description"
            contentDescription = "Description"
            setText(ShotsStore.draft(this@ShotsActivity))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { ShotsStore.setDraft(this@ShotsActivity, s?.toString().orEmpty()) }
            })
        }
        description.setOnFocusChangeListener { _, has -> if (has) revealDescription() }
        col.addView(description)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        descRow = row
        micButton = button("🎤 Speak") { toggleMic() }
        row.addView(micButton)
        planButton = button("Plan filing") {}
        twoTap(planButton, "Tap again to plan") { makePlan() }
        row.addView(planButton)
        col.addView(row)
        planStatus = text("", 14f).apply { visibility = View.GONE }
        col.addView(planStatus)

        planBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setStroke(dp(1), 0x66888888) }
        }
        col.addView(planBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        col.addView(button("📷 Capture more") {
            ScreenshotsCompanion.requestCaptureCard(this)
            finish()
        }.apply { (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(12) })

        col.addView(text("Past batches", 18f, bold = true).apply { setPadding(0, dp(20), 0, dp(6)) })
        batchesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(batchesBox)
        retryButton = button("Retry uploads now") { retry() }
        col.addView(retryButton)
        col.addView(text("Repo: ${ShotsStore.repo(this)} (change it in Pocket Parrot settings).", 12f))
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onPause() {
        super.onPause()
        if (listening) { speech?.cancel(); listening = false; micButton.text = "🎤 Speak" }
    }

    override fun onDestroy() {
        speech?.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ render

    private fun render() {
        ShotsStore.promotePreviews(this) // v0.10 leftovers (Ok/Discard step is gone) join the queue
        val queue = ShotsStore.queue(this)
        // A plan made for other shots (some discarded or added since) can't be used.
        ShotsStore.plan(this)?.let { p ->
            val ids = p.optJSONArray("shotIds")
            val same = ids != null && ids.length() == queue.size && queue.indices.all { ids.optString(it) == queue[it].getString("id") }
            if (!same) {
                ShotsStore.setPlan(this, null)
                setPlanStatus("The shots changed since the last plan: plan again.")
            }
        }
        queueHeader.text = if (queue.isEmpty()) "Waiting: none" else "Waiting (${queue.size})"
        renderGrid(queue)
        val sel = queue.count { it.optBoolean("selected") }
        discardSelected.text = "Discard selected ($sel)"
        discardSelected.visibility = if (sel > 0) View.VISIBLE else View.GONE
        if (scrapArmed == 0) scrapButton.text = "Scrap batch (${queue.size})"
        scrapButton.visibility = if (queue.isNotEmpty()) View.VISIBLE else View.GONE
        planButton.isEnabled = queue.isNotEmpty() && !busy
        renderPlan(queue)
        renderBatches()
    }

    private fun renderGrid(queue: List<JSONObject>) {
        grid.removeAllViews()
        val perRow = 3
        var row: LinearLayout? = null
        queue.forEachIndexed { i, shot ->
            if (i % perRow == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                grid.addView(row)
            }
            row?.addView(tile(i + 1, shot), LinearLayout.LayoutParams(0, dp(150), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
        }
        val rest = queue.size % perRow
        if (rest != 0) repeat(perRow - rest) {
            row?.addView(View(this), LinearLayout.LayoutParams(0, dp(150), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
        }
    }

    private fun tile(n: Int, shot: JSONObject): View {
        val selected = shot.optBoolean("selected")
        val f = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0x22888888)
                if (selected) setStroke(dp(3), CardKit.GREEN)
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            contentDescription = "Screenshot $n" + if (selected) ", selected" else ""
            isClickable = true
            setOnClickListener { showFull(n, shot) }
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        f.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        f.addView(TextView(this).apply {
            text = if (selected) "$n ✓" else "$n"
            setTextColor(0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(if (selected) 0xEE1E8E3E.toInt() else 0xCC202124.toInt()) }
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            setMargins(dp(4), dp(4), 0, 0)
        })
        io.execute {
            val bmp = ShotsStore.thumbnail(this, shot, 360)
            main.post { if (!isDestroyed) img.setImageBitmap(bmp) }
        }
        return f
    }

    private fun showFull(n: Int, shot: JSONObject) {
        val img = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Screenshot $n, full size"
        }
        val scroll = ScrollView(this).apply { addView(img) }
        io.execute {
            val bmp = ShotsStore.thumbnail(this, shot, 1600)
            main.post { if (!isDestroyed) img.setImageBitmap(bmp) }
        }
        val selected = shot.optBoolean("selected")
        AlertDialog.Builder(this)
            .setTitle("Screenshot $n")
            .setView(scroll)
            .setPositiveButton(if (selected) "Unselect" else "Select") { _, _ ->
                ShotsStore.toggleSelected(this, shot.getString("id"))
                render()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun renderPlan(queue: List<JSONObject>) {
        planBox.removeAllViews()
        val plan = ShotsStore.plan(this)
        if (plan == null) {
            planBox.visibility = View.GONE
            return
        }
        planBox.visibility = View.VISIBLE
        planBox.addView(text("Plan", 16f, bold = true))
        val dests = plan.getJSONArray("destinations")
        val pointers = linkedSetOf<String>()
        for (i in 0 until dests.length()) {
            val d = dests.getJSONObject(i)
            val files = d.getJSONArray("files")
            val nums = (0 until files.length()).map { files.getJSONObject(it).getInt("shot") }
            val shotWord = if (nums.size == 1) "Shot" else "Shots"
            planBox.addView(text("$shotWord ${ranges(nums)} → ${d.getString("project")} / ${d.getString("folder")}" +
                if (d.optBoolean("new")) " (new folder)" else " (adds to it)", 15f, bold = true).apply { setPadding(0, dp(8), 0, 0) })
            planBox.addView(text(d.optString("summary"), 13f))
            // Big batches (v0.10.2): only the naming pattern and the shots with notes.
            val compact = queue.size > Refs.SMALL_BATCH
            if (compact && files.length() > 0) {
                val first = files.getJSONObject(0).getString("name")
                planBox.addView(text("  Named like $first.jpg", 13f))
            }
            for (k in 0 until files.length()) {
                val f = files.getJSONObject(k)
                val note = if (f.isNull("note")) "" else " — note: " + f.optString("note")
                if (!compact || note.isNotEmpty()) planBox.addView(text("  ${f.getString("name")}.jpg$note", 13f))
            }
            pointers += d.getString("pointer_file")
        }
        planBox.addView(text("Pointer in the ideas repo: ${pointers.joinToString(", ")}", 13f).apply { setPadding(0, dp(8), 0, 0) })
        val warnings = plan.optJSONArray("warnings") ?: JSONArray()
        for (i in 0 until warnings.length()) {
            planBox.addView(text("⚠ " + warnings.optString(i), 13f).apply { setTextColor(0xFFE37400.toInt()) })
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        val confirm = button("Confirm") {}
        twoTap(confirm, "Tap again to upload") { confirmPlan(queue) }
        row.addView(confirm)
        row.addView(button("Edit") {
            ShotsStore.setPlan(this, null)
            setPlanStatus("Plan dropped. Change the description and plan again.")
            render()
            description.requestFocus()
        })
        planBox.addView(row)
    }

    /** [1,2,3,5,7,8] → "1–3, 5, 7–8". */
    private fun ranges(nums: List<Int>): String {
        val sorted = nums.sorted()
        val out = mutableListOf<String>()
        var i = 0
        while (i < sorted.size) {
            var j = i
            while (j + 1 < sorted.size && sorted[j + 1] == sorted[j] + 1) j++
            out += if (j > i) "${sorted[i]}–${sorted[j]}" else "${sorted[i]}"
            i = j + 1
        }
        return out.joinToString(", ")
    }

    private fun renderBatches() {
        batchesBox.removeAllViews()
        val list = ShotsStore.visibleBatches(this)
        if (list.isEmpty()) batchesBox.addView(text("None yet.", 13f))
        val now = System.currentTimeMillis()
        var waiting = 0
        for (b in list) {
            val st = b.optString("status")
            val count = b.getJSONArray("files").length()
            val date = Usage.epochToLocal(b.optLong("createdAt")).toLocalDate()
            val old = st == ShotsStore.B_PUSHED && now - b.optLong("pushedAt", now) > ShotsStore.OLD_MS
            val state = when {
                st == ShotsStore.B_QUEUED -> "waiting to upload"
                st == ShotsStore.B_REMOVING -> "removing…"
                !b.optBoolean("pointerDone") -> "uploaded; pointer waiting"
                else -> "uploaded ✓"
            }
            if (st == ShotsStore.B_QUEUED || st == ShotsStore.B_REMOVING || !b.optBoolean("pointerDone")) waiting++
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            row.addView(text("${b.getString("project")}/${b.getString("folder")}\n$count ${if (count == 1) "shot" else "shots"} · $date · $state" +
                if (old) " · older than 30 days" else "", 13f).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                if (old) setTextColor(0xFFE37400.toInt())
            })
            if (st == ShotsStore.B_PUSHED) {
                val rm = button("Remove") {}
                twoTap(rm, "Tap again") { remove(b.getString("id")) }
                row.addView(rm)
            }
            batchesBox.addView(row)
        }
        retryButton.visibility = if (waiting > 0) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ actions

    private fun discardSelectedNow() {
        val n = ShotsStore.discardSelected(this)
        setStatus(if (n == 1) "Discarded 1 shot." else "Discarded $n shots.")
        render()
    }

    /** Scrap batch: every waiting shot goes, with the plan and the description. Past batches stay. */
    private fun scrapNow() {
        val n = ShotsStore.scrapQueue(this)
        description.setText("")
        setStatus(if (n == 1) "Scrapped 1 shot." else "Scrapped $n shots.")
        render()
    }

    /** Scrolls so the description box and its Speak / Plan filing row sit above the keyboard. */
    private fun revealDescription() {
        // After the resize settles (insets padding is applied first).
        main.postDelayed({
            if (isDestroyed) return@postDelayed
            val visible = scroll.height - scroll.paddingTop - scroll.paddingBottom
            if (visible <= 0) return@postDelayed
            val top = description.top - dp(8)
            val bottom = descRow.bottom + dp(12)
            val target = if (bottom - top <= visible) bottom - visible else top
            val y = target.coerceAtLeast(0)
            if (scroll.scrollY < y || scroll.scrollY > top) scroll.smoothScrollTo(0, y)
        }, 120)
    }

    private fun toggleMic() {
        if (listening) {
            speech?.stop()
            micButton.text = "…"
            return
        }
        val s = speech ?: SpeechInput(this, this).also { speech = it }
        listening = true
        micButton.text = "■ Stop"
        setPlanStatus("Listening… tap Stop when you're done.")
        s.start("en")
    }

    override fun onListeningReady() = Unit

    override fun onFinalText(text: String, endedEarly: Boolean) {
        listening = false
        micButton.text = "🎤 Speak"
        val now = description.text.toString().trimEnd()
        val add = text.trim()
        if (add.isNotEmpty()) {
            description.setText(if (now.isEmpty()) add else "$now $add")
            description.setSelection(description.text.length)
        }
        setPlanStatus("")
    }

    override fun onSpeechError(code: Int, message: String) {
        listening = false
        micButton.text = "🎤 Speak"
        setPlanStatus("Couldn't hear that ($message). Try again or type it.")
    }

    override fun onNothingHeard() {
        listening = false
        micButton.text = "🎤 Speak"
        setPlanStatus("Didn't hear anything.")
    }

    private fun makePlan() {
        if (busy) return
        val queue = ShotsStore.queue(this)
        val desc = description.text.toString().trim()
        if (queue.isEmpty()) return setPlanStatus("No shots waiting.")
        if (desc.isEmpty()) return setPlanStatus("Say or type where they go first.")
        if (!Ideas.online(this)) return setPlanStatus("Needs internet to plan; your description is saved.")
        busy = true
        planButton.isEnabled = false
        setPlanStatus("Planning…")
        val times = queue.map { it.optLong("createdAt") }
        Uploader.run(this, { Refs.plan(it, desc, queue.size, times) }) { r ->
            busy = false
            if (isDestroyed) return@run
            r.onSuccess { plan ->
                plan.put("shotIds", JSONArray(queue.map { it.getString("id") }))
                ShotsStore.setPlan(this, plan)
                setPlanStatus("Check the plan, then Confirm.")
            }.onFailure { e -> setPlanStatus(e.message ?: "Couldn't plan that. Try again.") }
            render()
        }
    }

    private fun confirmPlan(queue: List<JSONObject>) {
        if (busy) return
        val plan = ShotsStore.plan(this) ?: return
        val ids = ShotsStore.fileFromPlan(this, plan, queue, description.text.toString().trim())
        description.setText("")
        ShotsStore.setDraft(this, "")
        if (!Ideas.online(this)) {
            Uploader.schedule(this)
            setPlanStatus("Saved on the phone. It uploads when you're back online.")
            render()
            return
        }
        busy = true
        setPlanStatus("Uploading…")
        render()
        Uploader.run(this, { c -> ids.forEach { Refs.pushBatch(c, it) } }) { r ->
            busy = false
            if (isDestroyed) return@run
            r.onSuccess { setPlanStatus("Filed ✓") }
                .onFailure { e ->
                    Uploader.schedule(this)
                    setPlanStatus((e.message ?: "Couldn't upload.") + " Saved on the phone; it'll upload automatically.")
                }
            render()
        }
    }

    private fun remove(id: String) {
        if (busy) return
        ShotsStore.updateBatch(this, id) { it.put("status", ShotsStore.B_REMOVING) }
        if (!Ideas.online(this)) {
            Uploader.schedule(this)
            setStatus("It'll be removed when you're back online.")
            render()
            return
        }
        busy = true
        setStatus("Removing…")
        render()
        Uploader.run(this, { Refs.removeBatch(it, id) }) { r ->
            busy = false
            if (isDestroyed) return@run
            r.onSuccess { setStatus("Removed ✓ (the pointer moved to Done)") }
                .onFailure { e -> Uploader.schedule(this); setStatus((e.message ?: "Couldn't remove it.") + " Will retry.") }
            render()
        }
    }

    private fun retry() {
        if (busy) return
        busy = true
        setStatus("Uploading…")
        Uploader.run(this, { Refs.processQueue(it) }) { r ->
            busy = false
            if (isDestroyed) return@run
            val e = r.getOrNull() ?: r.exceptionOrNull()?.let { Ideas.GitHubException(it.message ?: "Couldn't upload.") }
            setStatus(if (e == null) "All uploaded ✓" else (e.message ?: "Couldn't upload."))
            render()
        }
    }

    private fun setPlanStatus(s: String) {
        status.text = ""
        planStatus.text = s
        planStatus.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
        if (s.isNotEmpty()) window.decorView.announceForAccessibility(s)
    }

    private fun setStatus(s: String) {
        if (s.isNotEmpty() && this::planStatus.isInitialized) { planStatus.text = ""; planStatus.visibility = View.GONE }
        status.text = s
        if (s.isNotEmpty()) window.decorView.announceForAccessibility(s)
    }

    // ------------------------------------------------------------------ two taps + views

    private var armed: Button? = null
    private var armedLabel: CharSequence = ""
    private val disarm = Runnable { disarmNow() }

    private fun disarmNow() {
        val b = armed ?: return
        armed = null
        main.removeCallbacks(disarm)
        b.text = armedLabel
    }

    // Scrap batch: three taps ("2 more taps…", "once more…"), resets after 3 s. TalkBack: a dialog.
    private var scrapArmed = 0
    private val scrapReset = Runnable { resetScrap() }

    private fun resetScrap() {
        scrapArmed = 0
        main.removeCallbacks(scrapReset)
        scrapButton.text = "Scrap batch (${ShotsStore.queue(this).size})"
    }

    private fun threeTap(b: Button, action: () -> Unit) {
        b.setOnClickListener {
            if (talkBackOn()) {
                val n = ShotsStore.queue(this).size
                AlertDialog.Builder(this)
                    .setTitle("Scrap this batch?")
                    .setMessage("Discards all $n waiting ${if (n == 1) "shot" else "shots"}, the plan and the description. Past batches stay.")
                    .setPositiveButton("Scrap") { _, _ -> action() }
                    .setNegativeButton("Cancel", null)
                    .show()
                return@setOnClickListener
            }
            disarmNow()
            main.removeCallbacks(scrapReset)
            scrapArmed++
            b.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            when (scrapArmed) {
                1 -> b.text = "2 more taps…"
                2 -> b.text = "once more…"
                else -> { scrapArmed = 0; action(); return@setOnClickListener }
            }
            main.postDelayed(scrapReset, 3_000)
        }
    }

    private fun talkBackOn() = getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

    /** First tap highlights ("Tap again…"), second acts; clears after 3 s. One tap with TalkBack. */
    private fun twoTap(b: Button, armedText: String, action: () -> Unit) {
        b.setOnClickListener {
            if (talkBackOn() || armed === b) {
                disarmNow()
                action()
                return@setOnClickListener
            }
            disarmNow()
            armed = b
            armedLabel = b.text
            b.text = armedText
            b.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            main.postDelayed(disarm, 3_000)
        }
    }

    private fun text(s: String, sp: Float, bold: Boolean = false) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }
}
