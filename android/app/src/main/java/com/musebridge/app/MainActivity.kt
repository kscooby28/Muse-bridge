package com.musebridge.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Settings screen. Plain and boring on purpose:
 * Firebase database URL, database secret, target package, on/off,
 * connection test, shortcut to Accessibility settings, and a live debug log.
 *
 * NOTE: intentionally NOT using AppCompat — plain android.app.Activity
 * keeps the build dependency-free (no AndroidX jars to resolve by hand).
 */
class MainActivity : Activity() {

    private lateinit var editFirebaseUrl: EditText
    private lateinit var editDbSecret: EditText
    private lateinit var editPackage: EditText
    private lateinit var editChannel: EditText
    private lateinit var switchEnabled: Switch
    private lateinit var switchNotificationMode: Switch
    private lateinit var textStatus: TextView
    private lateinit var textLog: TextView

    private val ui = Handler(Looper.getMainLooper())
    private val logRefresh = object : Runnable {
        override fun run() {
            refreshLog()
            refreshStatus()
            ui.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BridgeLog.init(this)
        setContentView(R.layout.activity_main)

        editFirebaseUrl = findViewById(R.id.editFirebaseUrl)
        editDbSecret = findViewById(R.id.editDbSecret)
        editPackage = findViewById(R.id.editPackage)
        editChannel = findViewById(R.id.editChannel)
        switchEnabled = findViewById(R.id.switchEnabled)
        switchNotificationMode = findViewById(R.id.switchNotificationMode)
        textStatus = findViewById(R.id.textStatus)
        textLog = findViewById(R.id.textLog)

        editFirebaseUrl.setText(Prefs.getFirebaseUrl(this))
        editDbSecret.setText(Prefs.getDbSecret(this))
        editPackage.setText(Prefs.getTargetPkg(this))
        editChannel.setText(Prefs.getChannel(this))
        switchEnabled.isChecked = Prefs.isEnabled(this)
        // v1.3-notify: default ON for partner channel, OFF for home (Prefs).
        switchNotificationMode.isChecked = Prefs.getNotificationMode(this)

        findViewById<Button>(R.id.btnSave).setOnClickListener { saveSettings() }
        findViewById<Button>(R.id.btnTest).setOnClickListener { testConnection() }
        findViewById<Button>(R.id.btnDetect).setOnClickListener { detectTargetApp() }
        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        switchEnabled.setOnCheckedChangeListener { _, checked ->
            Prefs.setEnabled(this, checked)
            BridgeLog.d("ui", "bridge ${if (checked) "ENABLED" else "DISABLED"}")
            if (checked && !isAccessibilityOn()) {
                Toast.makeText(
                    this,
                    "Now turn on \"Muse Bridge\" in Accessibility settings",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            refreshStatus()
        }
        switchNotificationMode.setOnCheckedChangeListener { _, checked ->
            Prefs.setNotificationMode(this, checked)
            BridgeLog.d("ui", "notification mode ${if (checked) "ON (tap to open, no screen wake)" else "OFF (wake and launch)"}")
            refreshStatus()
        }

        // Notification permission (Android 13+) for the foreground status notice.
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        // F-7: battery-optimisation exemption — Doze kills the bridge otherwise.
        requestBatteryExemption()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // F-7 fail-loud: without the notification permission the service
        // cannot promote to foreground and the OS will kill it.
        if (requestCode == 1 && grantResults.isNotEmpty() &&
            grantResults[0] != PackageManager.PERMISSION_GRANTED
        ) {
            BridgeLog.d("ui", "WARNING: notification permission DENIED — " +
                    "foreground promotion will fail and the bridge may be killed")
            Toast.makeText(
                this,
                "Notification permission denied — Muse Bridge may be killed by the OS. " +
                        "Grant it in Settings > Apps > Muse Bridge > Notifications.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun requestBatteryExemption() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$packageName")
                )
                startActivity(intent)
                BridgeLog.d("ui", "battery: requested ignore-optimisations exemption")
            }
        } catch (e: Exception) {
            BridgeLog.d("ui", "battery exemption request failed: ${e.message}")
        }
    }

    override fun onResume() {
        super.onResume()
        ui.post(logRefresh)
        refreshStatus()
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(logRefresh)
    }

    private fun saveSettings() {
        val channel = Prefs.save(
            this,
            editFirebaseUrl.text.toString(),
            editDbSecret.text.toString(),
            editPackage.text.toString(),
            editChannel.text.toString(),
            switchNotificationMode.isChecked
        )
        editChannel.setText(channel)
        BridgeLog.d("ui", "settings saved (pkg=${Prefs.getTargetPkg(this)}, channel=$channel, " +
                "notificationMode=${Prefs.getNotificationMode(this)})")
        Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        refreshStatus()
    }

    private fun testConnection() {
        saveSettings()
        BridgeLog.d("ui", "testing firebase connection…")
        Thread {
            val client = FirebaseClient(Prefs.getFirebaseUrl(this), Prefs.getDbSecret(this), Prefs.getChannel(this))
            val res = FirebaseClient.withBackoff(maxAttempts = 2) { client.health() }
            ui.post {
                when (res) {
                    is FirebaseClient.Result.Ok ->
                        if (res.value) {
                            BridgeLog.d("ui", "firebase OK")
                            Toast.makeText(this, "Firebase reachable ✓", Toast.LENGTH_SHORT).show()
                        } else {
                            BridgeLog.d("ui", "health returned not-ok")
                        }
                    is FirebaseClient.Result.Err -> {
                        BridgeLog.d("ui", "firebase FAILED: ${res.reason}")
                        Toast.makeText(this, "Failed: ${res.reason}", Toast.LENGTH_LONG).show()
                    }
                }
                refreshStatus()
            }
        }.start()
    }

    /** Offer installed packages whose name hints at the Muse/Meta AI app. */
    private fun detectTargetApp() {
        Thread {
            val pm: PackageManager = packageManager
            val candidates = try {
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
                    .mapNotNull { app ->
                        val pkg = app.packageName ?: return@mapNotNull null
                        val label = pm.getApplicationLabel(app)?.toString() ?: ""
                        val hay = "$pkg $label".lowercase()
                        if ("muse" in hay || "meta ai" in hay || "meta_ai" in hay ||
                            ("meta" in hay && "ai" in hay)
                        ) "$label\n$pkg" to pkg else null
                    }
            } catch (e: Exception) {
                BridgeLog.d("ui", "package scan failed: ${e.message}")
                emptyList()
            }
            ui.post {
                if (candidates.isEmpty()) {
                    Toast.makeText(
                        this,
                        "No likely Muse app found — type the package name manually",
                        Toast.LENGTH_LONG
                    ).show()
                    return@post
                }
                val labels = candidates.map { it.first }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Pick the Muse app")
                    .setItems(labels) { _, which ->
                        editPackage.setText(candidates[which].second)
                    }
                    .show()
            }
        }.start()
    }

    private fun isAccessibilityOn(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any {
            it.equals("$packageName/.BridgeAccessibilityService", ignoreCase = true) ||
                it.equals("$packageName/com.musebridge.app.BridgeAccessibilityService", ignoreCase = true)
        }
    }

    private fun refreshStatus() {
        val a11y = isAccessibilityOn()
        val on = Prefs.isEnabled(this)
        val url = Prefs.getFirebaseUrl(this)
        textStatus.text = buildString {
            append("Bridge: ${if (on) "ON" else "OFF"}   ")
            append("Accessibility: ${if (a11y) "ON ✓" else "OFF ✗"}   ")
            append("Firebase: ${if (url.isBlank()) "not set" else url}   ")
            val ch = Prefs.getChannel(this@MainActivity)
            append("Channel: $ch (${Prefs.channelBasePath(ch)}/inbox|outbox)   ")
            append("Notification mode: ${if (Prefs.getNotificationMode(this@MainActivity)) "ON" else "OFF"}")
        }
    }

    private fun refreshLog() {
        textLog.text = TextUtils.join("\n", BridgeLog.tail().take(60))
    }
}
