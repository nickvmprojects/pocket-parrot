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
    private lateinit var languageButton: Button
    private lateinit var speaker: Speaker
    private val permissionRows = mutableListOf<PermissionRow>()

    private class PermissionRow(val status: TextView, val button: Button, val granted: () -> Boolean)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        speaker = Speaker(this, this)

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
        col.addView(text("v${BuildConfig.VERSION_NAME} · say it in English, hear it in Canadian French", 13f))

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
                "Tap the bubble and speak English. Tap again to hear it in French. " +
                    "Tap while it speaks to stop. Tap the card to replay, or tap a word (or drag across several) to see what it matches. Tap the bubble 7 times fast to close it. " +
                    "Hold the bubble 2 seconds to switch between English and Portuguese. " +
                    "To close: drag the bubble onto the ✕ at the bottom, or use Stop in the notification.",
                13f
            )
        )

        // Settings
        col.addView(header("Settings"))
        languageButton = button("") {
            Prefs.toggleInputLanguage(this)
            refresh()
        }
        col.addView(languageButton)
        col.addView(text("You can also hold the bubble for 2 seconds to switch.", 12f))
        col.addView(toggle("Text only (no audio)", Prefs.textOnly(this)) { Prefs.setTextOnly(this, it) })
        col.addView(toggle("Show timings", Prefs.showTimings(this)) { Prefs.setShowTimings(this, it) })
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
        languageButton.text = "I speak: " +
            (if (Prefs.inputLanguage(this) == "pt") "Português (Brasil)" else "English") + "  ·  tap to switch"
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
            result.onSuccess { french ->
                testResult.text = "✓ $french  ($ms ms)"
                speaker.speak(french)?.let { testResult.append("\n⚠ $it") }
            }.onFailure {
                testResult.text = "✗ ${it.message}"
            }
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
