package com.nickvm.pocketparrot

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/** Single settings screen: API key + test, permission checklist, start/stop bubble, toggles. */
class MainActivity : Activity(), Speaker.Listener {

    private lateinit var keyField: EditText
    private lateinit var testResult: TextView
    private lateinit var startButton: Button
    private lateinit var companionButton: Button
    private lateinit var spendSummary: TextView
    private lateinit var spendDetails: TextView
    private lateinit var usageByCompanion: TextView
    private lateinit var githubResult: TextView
    private lateinit var waitingLine: TextView
    private lateinit var retryButton: Button
    private lateinit var captureLine: TextView
    private lateinit var azureResult: TextView
    private lateinit var azureUsage: TextView
    private lateinit var speaker: Speaker
    private val permissionRows = mutableListOf<PermissionRow>()

    private class PermissionRow(val status: TextView, val button: Button, val granted: () -> Boolean)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        speaker = Speaker(this, this)
        Uploader.scheduleDaily(this)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(32))
        }
        val scroll = ScrollView(this).apply { addView(col) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        setContentView(scroll)

        col.addView(text("Pocket Parrot", 26f, bold = true))
        col.addView(text("v${BuildConfig.VERSION_NAME} · say it in English or Portuguese, hear it in Canadian French", 13f))

        // 1. API key
        col.addView(header("1. Claude API key"))
        keyField = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Paste your key (sk-ant-…)"
            isSingleLine = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setText(Prefs.apiKey(this@MainActivity))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    Prefs.setApiKey(this@MainActivity, s?.toString().orEmpty())
                }
            })
        }
        col.addView(keyField)
        col.addView(text("Saved on this phone only. Never shared except with the Claude API.", 12f))
        col.addView(button("Test: translate \"Hello, how are you?\"") { runTest() })
        testResult = text("", 15f)
        col.addView(testResult)

        // 2. Permissions
        col.addView(header("2. Permissions"))
        addPermission(col, "Microphone", { hasPerm(Manifest.permission.RECORD_AUDIO) }) {
            requestRuntime(Manifest.permission.RECORD_AUDIO)
        }
        addPermission(col, "Display over other apps", { Settings.canDrawOverlays(this) }) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        addPermission(col, "Notifications", { hasPerm(Manifest.permission.POST_NOTIFICATIONS) }) {
            requestRuntime(Manifest.permission.POST_NOTIFICATIONS)
        }
        addPermission(col, "Battery: Unrestricted", { ignoringBattery() }) {
            val ok = runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            }.isSuccess
            if (!ok) startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }

        // 3. Bubble
        col.addView(header("3. Bubble"))
        startButton = button("Start bubble") { toggleBubble() }
        col.addView(startButton)
        col.addView(
            text(
                "Tap the bubble and speak; it keeps listening through pauses until you tap again. " +
                    "If it hears nothing for 15 s it stops by itself. Tap again to hear it in French. " +
                    "Tap while it speaks to stop. Tap the card to replay, or tap a word (or drag across several) to see what it matches. " +
                    "Hold the bubble to fan out the crew, slide onto a companion and let go: it takes over; tap it to talk " +
                    "(the blond kid translates English, the dark-haired kid translates Portuguese, the ginger kid with spiral glasses files ideas, " +
                    "the kid with two pairs of glasses reviews waiting ideas, Sage in the green tuque and scarf keeps your journal, " +
                    "the kid with the big ? on his yellow tuque answers quick questions, the chestnut-haired kid with the camera takes screenshots, and the silver-haired kid with the crosshair cap taps a spot for you, again and again). Let go anywhere else to cancel. " +
                    "While a Journal or Quick questions card is up, the bubble waits for it (Save/Discard, or ✕); the card moves with the bubble. " +
                    "To close: tap the bubble 7 times fast, drag it onto the ✕ at the bottom, or use Stop in the notification.",
                13f
            )
        )

        // Settings
        col.addView(header("Settings"))
        companionButton = button("") {
            val crew = Crew.members
            val i = crew.indexOfFirst { it.id == Crew.active(this).id }
            Prefs.setActiveCompanion(this, crew[(i + 1) % crew.size].id)
            refresh()
        }
        col.addView(companionButton)
        col.addView(text("You can also hold the bubble and slide onto another companion.", 12f))
        col.addView(toggle("Text only (no audio)", Prefs.textOnly(this)) { Prefs.setTextOnly(this, it) })
        col.addView(toggle("Show timings", Prefs.showTimings(this)) { Prefs.setShowTimings(this, it) })

        // v0.12: pronunciation check on the translation cards
        col.addView(header("Pronunciation check (Azure)"))
        col.addView(
            text(
                "After a translation, tap 🎤 Try it on the card and say the French. Azure scores each word and the words turn " +
                    "green, amber or red. Your recording goes to Microsoft for scoring; on the phone it's kept in memory only " +
                    "while the card is open. Without a key, the phone's own speech recognition checks which words it understood.",
                13f
            )
        )
        col.addView(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Azure Speech key (KEY 1)"
            contentDescription = "Azure Speech key"
            isSingleLine = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setText(AzureSpeech.key(this@MainActivity))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { AzureSpeech.setKey(this@MainActivity, s?.toString().orEmpty()) }
            })
        })
        col.addView(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            hint = "Azure region (${AzureSpeech.DEFAULT_REGION})"
            contentDescription = "Azure region"
            isSingleLine = true
            setText(AzureSpeech.region(this@MainActivity))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { AzureSpeech.setRegion(this@MainActivity, s?.toString().orEmpty()) }
            })
        })
        col.addView(text("Both are on your Speech resource's Keys and Endpoint page. The key is stored encrypted on this phone.", 12f))
        col.addView(button("Test Azure scoring") { testAzure() })
        azureResult = text("", 15f)
        col.addView(azureResult)
        azureUsage = text("", 14f)
        col.addView(azureUsage)

        // Claude note taker (v0.6): files spoken ideas into the private repo nickvmprojects/ideas
        col.addView(header("Claude note taker"))
        col.addView(
            text(
                "Hold the bubble and slide to the kid with spiral glasses, then say an idea for one of your projects. " +
                    "Claude picks the project; tap Confirm twice and it's filed in GitHub (${Ideas.REPO}). Nothing is filed " +
                    "without your OK. Ideas are saved on the phone first and upload by themselves when you're back online.",
                13f
            )
        )
        col.addView(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "GitHub token (github_pat_…)"
            contentDescription = "GitHub token"
            isSingleLine = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setText(SecureStore.githubToken(this@MainActivity))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    SecureStore.setGithubToken(this@MainActivity, s?.toString().orEmpty())
                }
            })
        })
        col.addView(text("Fine-grained token for only ${Ideas.REPO}, Contents: read and write. Stored encrypted on this phone.", 12f))
        col.addView(button("Test GitHub connection") { testGithub() })
        githubResult = text("", 15f)
        col.addView(githubResult)
        waitingLine = text("", 15f, bold = true)
        col.addView(waitingLine)
        retryButton = button("Retry now") { retryUploads() }
        col.addView(retryButton)
        col.addView(button("Review ideas (Idea reviewer)") {
            startActivity(Intent(this, ReviewActivity::class.java))
        })

        // Spend meter (shared by every companion)
        col.addView(header("Claude spend"))
        spendSummary = text("", 16f, bold = true)
        col.addView(spendSummary)
        spendDetails = text("", 12f)
        col.addView(spendDetails)
        col.addView(
            text(
                "A card warns at 80%. At 100%, Claude features pause until the 1st of the month. " +
                    "Also set a monthly spend limit in the Anthropic Console as a backstop.",
                12f
            )
        )
        col.addView(numberField("Monthly budget ($)", Spend.budget(this)) { Spend.setBudget(this, it); refreshSpend() })
        col.addView(numberField("Price per million input tokens ($)", Spend.priceIn(this)) { Spend.setPriceIn(this, it); refreshSpend() })
        col.addView(numberField("Price per million output tokens ($)", Spend.priceOut(this)) { Spend.setPriceOut(this, it); refreshSpend() })
        col.addView(numberField("Price per web search ($)", Spend.priceSearch(this)) { Spend.setPriceSearch(this, it); refreshSpend() })

        // v0.9: usage per companion + the full log
        col.addView(header("Usage by companion (this month)"))
        usageByCompanion = text("", 14f)
        col.addView(usageByCompanion)
        col.addView(text("Every Claude call is logged on the phone. A weekly summary goes to the ideas repo as usage/<year>-W<week>.md.", 12f))
        col.addView(button("Share usage log (CSV)") { shareUsage() })

        // v0.10: Screenshots companion
        col.addView(header("Screenshots"))
        col.addView(
            text(
                "The kid with the camera captures screenshots as references (tap him → Capture). On his review page, say where they go; " +
                    "Claude Haiku plans the filing from your words (it never sees the images) and they upload to a private repo, " +
                    "with a pointer in the ideas repo so project chats find them.",
                13f
            )
        )
        captureLine = text("", 15f, bold = true)
        col.addView(captureLine)
        col.addView(button("Open Accessibility settings") {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        col.addView(text("Turn on \"Pocket Parrot screenshot capture\". If the switch is greyed out, open App info → ⋮ → Allow restricted settings first.", 12f))
        col.addView(button("Open App info") {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        })
        col.addView(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            hint = "Refs repo (${ShotsStore.DEFAULT_REPO})"
            contentDescription = "Refs repo"
            isSingleLine = true
            setText(ShotsStore.repo(this@MainActivity))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { ShotsStore.setRepo(this@MainActivity, s?.toString().orEmpty()) }
            })
        })
        col.addView(text("Private repo for the screenshots. Your GitHub token needs Contents: read and write on it too.", 12f))
        col.addView(button("Review screenshots") { startActivity(Intent(this, ShotsActivity::class.java)) })

        // v0.13: auto-clicker
        col.addView(header("Auto-clicker"))
        col.addView(
            text(
                "The kid with the crosshair cap: tap him, then tap a spot, and he keeps tapping it. Touch him to stop. " +
                    "⚙ sets the interval, click limit and time limit. He also stops when you switch apps, open the notification shade, " +
                    "turn the phone or lock the screen. He uses the same accessibility service as Screenshots (above). " +
                    "Scrolling or typing while he runs is choppy: each tap interrupts your touch.",
                13f
            )
        )

        // v0.9: questions log
        col.addView(header("Quick questions"))
        col.addView(button("Show recent questions") { showQuestions() })
        col.addView(text("Defaults: Claude Haiku 5.5, $0.10 in / $0.50 out (Nov 2026). Edit if Anthropic changes prices.", 12f))
    }

    private fun refreshSpend() {
        spendSummary.text = Spend.summary(this)
        spendSummary.setTextColor(
            when {
                Spend.overBudget(this) -> 0xFFD93025.toInt()
                Spend.fraction(this) >= 0.8 -> 0xFFF9A825.toInt()
                else -> spendDetails.currentTextColor
            }
        )
        spendDetails.text = Spend.details(this)
        if (::usageByCompanion.isInitialized) {
            usageByCompanion.text = Usage.monthLines(this).joinToString("\n").ifEmpty { "No Claude calls yet this month." }
        }
    }

    private fun shareUsage() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Pocket Parrot usage log (CSV)")
            putExtra(Intent.EXTRA_TEXT, Usage.csv(this@MainActivity))
        }
        startActivity(Intent.createChooser(send, "Share usage log"))
    }

    private fun showQuestions() {
        val items = QaLog.recent(this)
        val body = if (items.isEmpty()) "No questions yet." else items.joinToString("\n\n") { e ->
            val t = Usage.epochToLocal(e.optLong("createdAt")).toLocalDateTime().toString().replace('T', ' ').take(16)
            "$t" + (if (e.optBoolean("lookedUp")) " · looked up" else "") +
                "\nQ: " + e.optString("question") + "\nA: " + e.optString("answer")
        }
        val tv = text(body, 14f).apply { setTextIsSelectable(true); setPadding(dp(20), dp(12), dp(20), dp(12)) }
        android.app.AlertDialog.Builder(this)
            .setTitle("Recent questions (last 50)")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Close", null)
            .show()
    }

    private fun numberField(label: String, value: Double, onChange: (String) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(text(label, 14f).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(value.toBigDecimal().stripTrailingZeros().toPlainString())
            minWidth = dp(90)
            isSingleLine = true
            contentDescription = label
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val v = s?.toString().orEmpty()
                    if (v.toDoubleOrNull() != null) onChange(v)
                }
            })
        })
        return row
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        speaker.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    private fun refresh() {
        for (row in permissionRows) {
            val ok = row.granted()
            row.status.text = if (ok) "✓" else "✗"
            row.status.setTextColor(if (ok) 0xFF0F9D58.toInt() else 0xFFD93025.toInt())
            row.button.text = if (ok) "Granted" else "Grant"
            row.button.isEnabled = !ok
        }
        startButton.text = if (BubbleService.running) "Stop bubble" else "Start bubble"
        companionButton.text = "Companion: " + Crew.active(this).label + "  ·  tap to switch"
        refreshSpend()
        refreshWaiting()
        if (::azureUsage.isInitialized) azureUsage.text = AzureSpeech.usageLine(this)
        if (::captureLine.isInitialized) {
            val on = CaptureService.enabled(this)
            captureLine.text = if (on) "Screenshot capture: on ✓" else "Screenshot capture: off"
            captureLine.setTextColor(if (on) 0xFF0F9D58.toInt() else 0xFFD93025.toInt())
        }
    }

    // ---------------------------------------------------------------- actions

    private fun toggleBubble() {
        if (BubbleService.running) {
            stopService(Intent(this, BubbleService::class.java))
        } else {
            if (!hasPerm(Manifest.permission.RECORD_AUDIO) || !Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Grant Microphone and Display over other apps first", Toast.LENGTH_LONG).show()
                return
            }
            // Started while this screen is visible, so the service gets while-in-use mic rights.
            startForegroundService(Intent(this, BubbleService::class.java))
        }
        startButton.postDelayed({ refresh() }, 400)
    }

    private fun runTest() {
        Prefs.setApiKey(this, keyField.text.toString())
        testResult.text = "Translating…"
        val t0 = SystemClock.elapsedRealtime()
        Translator.translateAsync(this, "Hello, how are you?", "en") { result ->
            if (isDestroyed) return@translateAsync
            val ms = SystemClock.elapsedRealtime() - t0
            refreshSpend()
            result.onSuccess { french ->
                testResult.text = "✓ $french  ($ms ms)"
                speaker.speak(french)?.let { testResult.append("\n⚠ $it") }
            }.onFailure {
                testResult.text = "✗ ${it.message}"
            }
        }
    }

    /** v0.12: has the phone's French voice say a phrase and Azure score it, so the whole path is checked. */
    private fun testAzure() {
        if (!AzureSpeech.configured(this)) {
            azureResult.text = "✗ Paste your Azure key first."
            return
        }
        azureResult.text = "Checking…"
        val phrase = "Bonjour, comment ça va ?"
        speaker.render(phrase) { bytes ->
            val pcm = bytes?.let { b -> runCatching { Wav.to16k(b) }.getOrNull() }
            if (pcm == null) {
                azureResult.text = "✗ The phone's French voice isn't ready. Wait a moment and tap again."
                return@render
            }
            val app = applicationContext
            Thread {
                val r = runCatching { AzureSpeech.assess(app, Wav.encode(pcm), pcm.size.toDouble() / Wav.RATE, phrase) }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    azureResult.text = r.fold({ "✓ Azure scored ${it.size} words in Canadian French" }, { "✗ ${it.message}" })
                    azureUsage.text = AzureSpeech.usageLine(this)
                }
            }.start()
        }
    }

    private fun refreshWaiting() {
        val n = Notes.waiting(this)
        val ok = Notes.needsChoice(this)
        val j = JournalStore.toUpload(this)
        val q = QaLog.toUpload(this)
        val sh = ShotsStore.toUpload(this)
        waitingLine.text = listOfNotNull(
            if (n > 0) "Ideas waiting to upload: $n" else null,
            if (ok > 0) "Ideas waiting for your review: $ok (Idea reviewer)" else null,
            if (j > 0) "Journal entries waiting to upload: $j" else null,
            if (q > 0) "Questions waiting to upload: $q" else null,
            if (sh > 0) "Screenshot batches waiting to upload: $sh" else null,
        ).joinToString("\n")
        waitingLine.visibility = if (n > 0 || ok > 0 || j > 0 || q > 0 || sh > 0) View.VISIBLE else View.GONE
        retryButton.visibility = if (n > 0 || j > 0 || q > 0 || sh > 0) View.VISIBLE else View.GONE
    }

    private fun testGithub() {
        githubResult.text = "Checking…"
        Uploader.run(this, { Ideas.testConnection(it) }) { r ->
            if (isDestroyed) return@run
            githubResult.text = r.getOrElse { "✗ ${it.message}" }
        }
    }

    private fun retryUploads() {
        retryButton.isEnabled = false
        githubResult.text = "Uploading…"
        Uploader.run(this, { Uploader.processQueue(it) }) { r ->
            if (isDestroyed) return@run
            retryButton.isEnabled = true
            val res = r.getOrNull()
            githubResult.text = when {
                res == null -> "✗ ${r.exceptionOrNull()?.message}"
                res.error != null -> "✗ ${res.error.message}" + if (res.pushed > 0) " (${res.pushed} filed)" else ""
                res.pushed > 0 -> "Filed ${res.pushed} ✓"
                res.remaining > 0 -> "Still waiting (offline, or the bubble is still handling one)."
                else -> "Nothing waiting ✓"
            }
            if (res == null || res.remaining > 0) Uploader.schedule(this)
            refreshWaiting()
        }
    }

    override fun onSpeechStart() = Unit
    override fun onSpeechDone() = Unit
    override fun onSpeechFailed(message: String) {
        testResult.append("\n⚠ $message")
    }

    // ---------------------------------------------------------------- permissions

    private fun hasPerm(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun ignoringBattery() =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    private fun requestRuntime(p: String) {
        if (Prefs.asked(this, p) && !shouldShowRequestPermissionRationale(p)) {
            // Android won't show the dialog again ("don't ask again"); send the user to app settings.
            Toast.makeText(this, "Turn it on in Permissions", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            return
        }
        Prefs.setAsked(this, p)
        requestPermissions(arrayOf(p), 1)
    }

    private fun addPermission(parent: LinearLayout, label: String, granted: () -> Boolean, grant: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val status = text("✗", 20f, bold = true).apply { minWidth = dp(32) }
        val name = text(label, 16f).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btn = Button(this).apply {
            text = "Grant"
            setOnClickListener { grant() }
        }
        row.addView(status)
        row.addView(name)
        row.addView(btn)
        parent.addView(row)
        permissionRows += PermissionRow(status, btn, granted)
    }

    // ---------------------------------------------------------------- tiny view helpers

    private fun text(s: String, sp: Float, bold: Boolean = false) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun header(s: String) = text(s, 18f, bold = true).apply { setPadding(0, dp(20), 0, dp(6)) }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        isChecked = checked
        setPadding(0, dp(8), 0, dp(8))
        setOnCheckedChangeListener { _, isOn -> onChange(isOn) }
    }
}
