package com.booxclaw.companion

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var etGatewayUrl: EditText
    private lateinit var etGatewayToken: EditText
    private lateinit var etAgentName: EditText
    private lateinit var btnTestConnection: Button
    private lateinit var btnEnableService: Button
    private lateinit var btnClipboardTest: Button
    private lateinit var tvClipboardStatus: TextView
    private lateinit var cbScreenshotClipboard: CheckBox

    private val requestPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            cbScreenshotClipboard.isChecked = false
        }
    }

    private val pickImage = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) {
            tvClipboardStatus.text = "No image selected"
            return@registerForActivityResult
        }
        copyImageToClipboard(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etGatewayUrl = findViewById(R.id.etRemoteGatewayUrl)
        etGatewayToken = findViewById(R.id.etRemoteGatewayToken)
        etAgentName = findViewById(R.id.etAgentName)
        btnTestConnection = findViewById(R.id.btnTestConnection)
        btnEnableService = findViewById(R.id.btnEnableService)
        btnClipboardTest = findViewById(R.id.btnClipboardTest)
        tvClipboardStatus = findViewById(R.id.tvClipboardStatus)

        val prefs = getSharedPreferences("booxclaw", MODE_PRIVATE)
        val settings = GatewaySettings.load(prefs)

        etGatewayUrl.setText(settings.gatewayUrl)
        etGatewayToken.setText(settings.gatewayToken)
        etAgentName.setText(settings.agentName)

        btnTestConnection.setOnClickListener {
            testConnection()
        }

        btnEnableService.setOnClickListener {
            saveSettings()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnClipboardTest.setOnClickListener {
            pickImage.launch("image/*")
        }

        cbScreenshotClipboard = findViewById(R.id.cbScreenshotClipboard)
        cbScreenshotClipboard.isChecked = prefs.getBoolean("screenshot_clipboard_enabled", false)
        cbScreenshotClipboard.setOnCheckedChangeListener { _, isChecked ->
            getSharedPreferences("booxclaw", MODE_PRIVATE)
                .edit()
                .putBoolean("screenshot_clipboard_enabled", isChecked)
                .apply()
            if (isChecked) {
                ensureReadMediaPermission()
            }
            CompanionAccessibilityService.instance?.setScreenshotClipboardEnabled(isChecked)
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
        if (cbScreenshotClipboard.isChecked) {
            ensureReadMediaPermission()
        }
    }

    private fun saveSettings() {
        GatewaySettings.save(
            prefs = getSharedPreferences("booxclaw", MODE_PRIVATE),
            snapshot = GatewaySettingsSnapshot(
                gatewayUrl = etGatewayUrl.text.toString().trim(),
                gatewayToken = etGatewayToken.text.toString().trim(),
                agentName = etAgentName.text.toString().trim().ifBlank { "main" }
            )
        )
    }

    private fun testConnection() {
        saveSettings()
        val url = etGatewayUrl.text.toString().trim()
        if (url.isBlank()) {
            tvStatus.text = "No gateway configured"
            return
        }

        tvStatus.text = getString(R.string.status_connecting)
        btnTestConnection.isEnabled = false

        val prefs = getSharedPreferences("booxclaw", MODE_PRIVATE)
        val token = etGatewayToken.text.toString().trim()
        GatewayClient(url, token, prefs).testConnection { success, message ->
            tvStatus.text = if (success) message else "Error: $message"
            btnTestConnection.isEnabled = true
        }
    }

    private fun copyImageToClipboard(sourceUri: Uri) {
        try {
            // Decode the picked image
            val inputStream = contentResolver.openInputStream(sourceUri)
            val bitmap = BitmapFactory.decodeStream(inputStream)
            inputStream?.close()

            if (bitmap == null) {
                tvClipboardStatus.text = "Error: Could not decode image"
                return
            }

            // Save to cache dir for FileProvider
            val clipDir = File(cacheDir, "clipboard")
            clipDir.mkdirs()
            val clipFile = File(clipDir, "clipboard_test.jpg")
            clipFile.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            bitmap.recycle()

            // Get FileProvider URI and copy to clipboard
            val clipUri = FileProvider.getUriForFile(
                this, "$packageName.fileprovider", clipFile
            )
            val clip = ClipData.newUri(contentResolver, "Image", clipUri)
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(clip)

            tvClipboardStatus.text = "Image copied to clipboard. Now open Claude and try to paste."
        } catch (e: Exception) {
            tvClipboardStatus.text = "Error: ${e.message}"
        }
    }

    private fun ensureReadMediaPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermission.launch(Manifest.permission.READ_MEDIA_IMAGES)
        }
    }

    private fun updateStatus() {
        val serviceRunning = CompanionAccessibilityService.instance != null
        tvStatus.text = if (serviceRunning) "Service running" else "Service not enabled"
    }
}
