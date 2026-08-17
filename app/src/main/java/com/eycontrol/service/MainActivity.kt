package com.eycontrol.service

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * The ONE screen the end user ever needs to touch. It shows whether the
 * accessibility service is currently enabled, and gives a single button
 * that jumps straight to Android's Accessibility settings screen so the
 * user can flip the toggle on. Nothing else to configure.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        val enableButton = findViewById<Button>(R.id.enableButton)

        enableButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val enabled = isAccessibilityServiceEnabled()
        val serverRunning = EyAccessibilityService.isServerRunning()
        statusText.text = when {
            enabled && serverRunning ->
                "Status: RUNNING\nLocal control server listening on 127.0.0.1:${EyAccessibilityService.PORT}\n\nYou're done. Termux/EY will now find this automatically."
            enabled && !serverRunning ->
                "Status: Permission ON, but the service hasn't fully started yet.\nOpen the app switcher and make sure this app isn't force-closed, or toggle the permission off/on once."
            else ->
                "Status: NOT enabled yet.\nTap the button below, find \"EY Control Service\" in the list, and turn it ON."
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expectedComponent = "$packageName/${EyAccessibilityService::class.java.name}"
        val enabledServicesSetting = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val colonSplitter = TextUtils.SimpleStringSplitter(':')
        colonSplitter.setString(enabledServicesSetting)
        while (colonSplitter.hasNext()) {
            if (colonSplitter.next().equals(expectedComponent, ignoreCase = true)) {
                return true
            }
        }
        return false
    }
}
