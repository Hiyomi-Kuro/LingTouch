package com.kaori.lingtouch.assist

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import android.view.MotionEvent
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.kaori.lingtouch.accessibility.AccessibilityBridge
import com.kaori.lingtouch.databinding.ActivityAssistBinding
import com.kaori.lingtouch.ui.PermissionGuideActivity

/**
 * Gemini-style assistant surface: a translucent window whose only visible content is a bottom
 * input panel, so the app underneath stays on screen instead of switching to the LingTouch task.
 */
class AssistActivity : AppCompatActivity() {
    private var interactiveAt = 0L

    private lateinit var binding: ActivityAssistBinding
    private lateinit var panel: AssistPanelController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val launchPackage = runCatching {
            AccessibilityBridge.foregroundPackage()
        }.getOrDefault("")
        binding = ActivityAssistBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyInsets()

        panel = AssistPanelController(this, binding, launchPackage)
        binding.assistRoot.setOnClickListener { dismissPanel() }
        binding.assistPanel.setOnClickListener { /* consume taps inside the panel */ }
        binding.assistClose.setOnClickListener { dismissPanel() }
        binding.assistExpand.setOnClickListener { panel.toggleExpanded() }

        interactiveAt = SystemClock.uptimeMillis() + TOUCH_GUARD_MS

        binding.assistInput.requestFocus()
        showKeyboardLater()
    }

    override fun onNewIntent(intent: Intent) {
        interactiveAt = SystemClock.uptimeMillis() + TOUCH_GUARD_MS
        super.onNewIntent(intent)
        setIntent(intent)
        panel.onAssistInvoked()
        binding.assistInput.requestFocus()
        showKeyboardLater()
    }

    override fun onResume() {
        super.onResume()
        panel.onShown()
    }

    /**
     * The assistant is summoned by a system gesture that can deliver its final ACTION_UP to the
     * freshly shown panel. Consuming touches during the first moments keeps that residual gesture
     * from dismissing the panel or triggering a button (for example the folder picker).
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (SystemClock.uptimeMillis() < interactiveAt) return true
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        panel.destroy()
        super.onDestroy()
    }

    fun dismissPanel() {
        // Remove this translucent task completely so no SAF picker or dialog can be restored
        // above the panel on the next assistant invocation.
        finishAndRemoveTask()
    }

    fun openPermissionGuide() {
        runCatching { startActivity(Intent(this, PermissionGuideActivity::class.java)) }
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.assistRoot) { view, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val navigation = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.setPadding(0, 0, 0, maxOf(ime, navigation))
            insets
        }
    }

    private fun showKeyboardLater() {
        binding.assistInput.postDelayed({
            runCatching {
                val manager = getSystemService(InputMethodManager::class.java)
                manager?.showSoftInput(binding.assistInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }, 220)
    }

    private companion object {
        const val TOUCH_GUARD_MS = 450L
    }
}
