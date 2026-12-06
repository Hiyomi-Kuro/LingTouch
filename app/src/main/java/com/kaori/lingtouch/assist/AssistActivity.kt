package com.kaori.lingtouch.assist

import android.content.Intent
import android.os.Bundle
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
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

        binding.assistInput.requestFocus()
        showKeyboardLater()
    }

    override fun onNewIntent(intent: Intent) {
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

    override fun onDestroy() {
        panel.destroy()
        super.onDestroy()
    }

    fun dismissPanel() {
        finish()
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
}
