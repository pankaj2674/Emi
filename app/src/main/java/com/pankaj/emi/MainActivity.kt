package com.pankaj.emi

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var store: SettingsStore

    private lateinit var statusOverlay: TextView
    private lateinit var statusAccessibility: TextView
    private lateinit var statusMic: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = SettingsStore(this)

        statusOverlay = findViewById(R.id.statusOverlay)
        statusAccessibility = findViewById(R.id.statusAccessibility)
        statusMic = findViewById(R.id.statusMic)

        val edtBaseUrl = findViewById<EditText>(R.id.edtBaseUrl)
        val edtModel = findViewById<EditText>(R.id.edtModel)
        val edtApiKey = findViewById<EditText>(R.id.edtApiKey)

        edtBaseUrl.setText(store.baseUrl)
        edtModel.setText(store.model)
        edtApiKey.setText(store.apiKey)

        // --- Permission checklist ---

        findViewById<Button>(R.id.btnOverlay).setOnClickListener {
            if (Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Overlay pehle se ON hai", Toast.LENGTH_SHORT).show()
            } else {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }

        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            if (isEmiAccessibilityEnabled()) {
                Toast.makeText(this, "Accessibility pehle se ON hai", Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        findViewById<Button>(R.id.btnMic).setOnClickListener {
            if (hasMicPermission()) {
                Toast.makeText(this, "Microphone permission pehle se hai", Toast.LENGTH_SHORT).show()
            } else {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.RECORD_AUDIO),
                    REQ_MIC
                )
            }
        }

        // --- AI Settings (EncryptedSharedPreferences) ---

        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener {
            val baseUrl = edtBaseUrl.text.toString().trim()
            val model = edtModel.text.toString().trim()
            val apiKey = edtApiKey.text.toString().trim()

            if (baseUrl.isBlank()) {
                Toast.makeText(this, "Base URL khaali hai", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (model.isBlank()) {
                Toast.makeText(this, "Model name khaali hai", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            store.save(baseUrl, model, apiKey)
            // Key field ko band rakho — dobara dikhane ki zarurat nahi
            edtApiKey.setText("")
            Toast.makeText(this, "Save ho gaya (encrypted)", Toast.LENGTH_SHORT).show()
        }

        // --- Start / Stop bubble ---

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(
                    this,
                    "Pehle Overlay permission ON karo",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            val intent = Intent(this, EmiOverlayService::class.java)
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "Emi bubble chal gaya — screen par 'E' dikhega", Toast.LENGTH_LONG).show()
            moveTaskToBack(true)
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, EmiOverlayService::class.java))
            Toast.makeText(this, "Emi band ho gaya", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatuses()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) refreshPermissionStatuses()
    }

    private fun refreshPermissionStatuses() {
        statusOverlay.text = if (Settings.canDrawOverlays(this)) {
            "✅ Overlay ON hai"
        } else {
            "❌ Overlay OFF hai — button dabao"
        }

        statusAccessibility.text = when {
            isEmiAccessibilityEnabled() -> "✅ Accessibility ON hai (Emi Assistant)"
            else -> "❌ Accessibility OFF hai — button dabao, phir 'Emi Assistant' ON karo"
        }

        statusMic.text = if (hasMicPermission()) {
            "✅ Microphone permission hai"
        } else {
            "❌ Microphone permission nahi hai — button dabao"
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    private fun isEmiAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val expected = "$packageName/com.pankaj.emi.EmiAccessibilityService"
        return enabled.split(':').any { it.trim().equals(expected, ignoreCase = true) }
    }

    companion object {
        private const val REQ_MIC = 1001
    }
}
