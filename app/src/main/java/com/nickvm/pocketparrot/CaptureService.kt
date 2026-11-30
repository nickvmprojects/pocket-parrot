package com.nickvm.pocketparrot

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent

/**
 * v0.10: the accessibility service the Screenshots companion uses to take a screenshot when
 * Nicholas taps Capture (`takeScreenshot`, Android 11+). One tap per capture, no per-session
 * "start recording" prompt. It listens to no events and reads nothing on screen.
 * Turned on in Settings → Accessibility → Pocket Parrot screenshot capture (a sideloaded app first
 * needs App info → ⋮ → Allow restricted settings). Spec: HANDOFF_v0.10-screenshot-companion.md.
 */
class CaptureService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    /** Takes a screenshot of the main display; [done] runs on the main thread. */
    fun capture(done: (Result<Bitmap>) -> Unit) = capture(done, retried = false)

    private fun capture(done: (Result<Bitmap>) -> Unit, retried: Boolean) {
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val hb = result.hardwareBuffer
                    val bmp = try {
                        Bitmap.wrapHardwareBuffer(hb, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                    } catch (e: Exception) {
                        null
                    } finally {
                        hb.close()
                    }
                    if (bmp != null) done(Result.success(bmp))
                    else done(Result.failure(IllegalStateException("Couldn't read the screenshot.")))
                }

                override fun onFailure(errorCode: Int) {
                    if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && !retried) {
                        main.postDelayed({ capture(done, retried = true) }, RETRY_MS)
                        return
                    }
                    done(Result.failure(IllegalStateException(message(errorCode))))
                }
            })
        } catch (e: Exception) {
            done(Result.failure(IllegalStateException("Couldn't take the screenshot (${e.javaClass.simpleName}).")))
        }
    }

    private fun message(code: Int) = when (code) {
        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "Too fast: wait a moment and tap Capture again."
        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "Screenshot permission is off for Pocket Parrot."
        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "This app blocks screenshots."
        else -> "Couldn't take the screenshot (error $code)."
    }

    companion object {
        private const val RETRY_MS = 350L
        private val main = Handler(Looper.getMainLooper())

        @Volatile var instance: CaptureService? = null
            private set

        /** True if Nicholas turned the service on (even if Android hasn't connected it yet). */
        fun enabled(c: Context): Boolean {
            val me = ComponentName(c, CaptureService::class.java).flattenToString()
            val list = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return list.split(':').any { it.equals(me, ignoreCase = true) } || instance != null
        }
    }
}
