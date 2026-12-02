package com.omnisign.android

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.RadioGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.textfield.TextInputEditText
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject

/**
 * Écran de configuration compatible Tablette (tactile + QR Code) et Android TV (D-Pad).
 */
class ConfigActivity : AppCompatActivity() {

    private lateinit var config: ConfigManager
    private lateinit var inputServerUrl: TextInputEditText
    private lateinit var inputDeviceId: TextInputEditText
    private lateinit var inputApiKey: TextInputEditText
    private lateinit var orientationGroup: RadioGroup

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        try {
            val json = JSONObject(contents)
            json.optString("serverUrl").takeIf { it.isNotBlank() }?.let { inputServerUrl.setText(it) }
            json.optString("deviceId").takeIf { it.isNotBlank() }?.let { inputDeviceId.setText(it) }
            json.optString("apiKey").takeIf { it.isNotBlank() }?.let { inputApiKey.setText(it) }
            Toast.makeText(this, "Configuration importée depuis le QR Code", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            // Si le QR Code contient simplement une URL
            if (contents.startsWith("http://") || contents.startsWith("https://")) {
                inputServerUrl.setText(contents)
            } else {
                Toast.makeText(this, "QR Code non reconnu", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_config)

        config = ConfigManager(this)
        inputServerUrl = findViewById(R.id.inputServerUrl)
        inputDeviceId = findViewById(R.id.inputDeviceId)
        inputApiKey = findViewById(R.id.inputApiKey)
        orientationGroup = findViewById(R.id.orientationGroup)

        inputServerUrl.setText(config.serverUrl)
        inputDeviceId.setText(config.deviceId)
        inputApiKey.setText(config.apiKey)

        when (config.orientation) {
            "landscape" -> orientationGroup.check(R.id.radioLandscape)
            "portrait" -> orientationGroup.check(R.id.radioPortrait)
            else -> orientationGroup.check(R.id.radioAuto)
        }

        val btnScanQr = findViewById<Button>(R.id.btnScanQr)
        val hasCamera = packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        btnScanQr.visibility = if (hasCamera) View.VISIBLE else View.GONE
        btnScanQr.setOnClickListener {
            val opts = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Scannez le QR Code OmniSign")
                setBeepEnabled(false)
            }
            qrLauncher.launch(opts)
        }

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            val url = inputServerUrl.text?.toString()?.trim().orEmpty()
            val devId = inputDeviceId.text?.toString()?.trim().orEmpty()
            val key = inputApiKey.text?.toString()?.trim().orEmpty()

            if (url.isBlank() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
                inputServerUrl.error = "URL invalide (ex: http://192.168.1.50:3000)"
                return@setOnClickListener
            }

            config.serverUrl = url
            if (devId.isNotBlank()) config.deviceId = devId
            if (key.isNotBlank()) config.apiKey = key
            config.orientation = when (orientationGroup.checkedRadioButtonId) {
                R.id.radioLandscape -> "landscape"
                R.id.radioPortrait -> "portrait"
                else -> "auto"
            }

            ContextCompat.startForegroundService(
                this,
                Intent(this, SyncService::class.java).apply {
                    action = SyncService.ACTION_RECONNECT
                }
            )

            startActivity(Intent(this, PlayerActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            })
            finish()
        }

        findViewById<Button>(R.id.btnClearCache).setOnClickListener {
            ContextCompat.startForegroundService(
                this,
                Intent(this, SyncService::class.java).apply {
                    action = SyncService.ACTION_CLEAR_CACHE
                }
            )
            Toast.makeText(this, "Cache local vidé", Toast.LENGTH_SHORT).show()
        }

        val btnCancel = findViewById<Button>(R.id.btnCancel)
        btnCancel.visibility = if (config.isConfigured()) View.VISIBLE else View.GONE
        btnCancel.setOnClickListener { finish() }
    }
}
