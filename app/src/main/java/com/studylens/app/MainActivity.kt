package com.studylens.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        private const val REQ_PROJECTION = 1001
        private const val REQ_NOTIFICATIONS = 1002
    }

    private lateinit var keyInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var ecoCheck: CheckBox
    private lateinit var statusText: TextView

    /** Waiting for the user to come back from the overlay-permission screen. */
    private var pendingOverlay = false
    private var askedNotifications = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        keyInput = findViewById(R.id.keyInput)
        modelInput = findViewById(R.id.modelInput)
        statusText = findViewById(R.id.statusText)
        ecoCheck = findViewById(R.id.ecoCheck)

        keyInput.setText(Prefs.apiKey(this))
        modelInput.setText(Prefs.model(this))
        ecoCheck.isChecked = Prefs.eco(this)
        ecoCheck.setOnCheckedChangeListener { _, _ -> saveInputs() }

        findViewById<Button>(R.id.startBtn).setOnClickListener {
            saveInputs()
            if (Prefs.apiKey(this).isEmpty()) {
                toast("הכנס Claude API key")
                return@setOnClickListener
            }
            startFlow()
        }

        findViewById<Button>(R.id.stopBtn).setOnClickListener {
            stopService(Intent(this, CaptureService::class.java))
            toast("StudyLens נעצר")
            statusText.postDelayed({ updateStatus() }, 300)
        }

        findViewById<Button>(R.id.a11yBtn).setOnClickListener {
            toast("בחר StudyLens – מצב אוטומטי והפעל")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    override fun onResume() {
        super.onResume()
        if (pendingOverlay && Settings.canDrawOverlays(this)) {
            pendingOverlay = false
            startFlow()
        }
        updateStatus()
    }

    override fun onPause() {
        super.onPause()
        saveInputs()
    }

    private fun saveInputs() {
        Prefs.save(this, keyInput.text.toString(), modelInput.text.toString(), ecoCheck.isChecked)
    }

    /** Notifications -> overlay -> screen capture -> foreground service. */
    private fun startFlow() {
        if (Build.VERSION.SDK_INT >= 33 && !askedNotifications &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askedNotifications = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            pendingOverlay = true
            toast("אשר ל-StudyLens הצגה מעל אפליקציות אחרות")
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
            // Full screen only: coordinates for auto mode must match the real display.
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(captureIntent, REQ_PROJECTION)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS) startFlow()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PROJECTION) return
        if (resultCode != RESULT_OK || data == null) {
            toast("לא אושר צילום מסך")
            return
        }
        val svc = Intent(this, CaptureService::class.java)
            .putExtra(CaptureService.EXTRA_CODE, resultCode)
            .putExtra(CaptureService.EXTRA_DATA, data)
        startForegroundService(svc)
        toast("StudyLens פעיל – השתמש בכפתור הצף")
        moveTaskToBack(true)
    }

    private fun updateStatus() {
        val running = if (CaptureService.running) "פועל ✅" else "כבוי"
        val a11y = if (isAccessibilityEnabled()) "מופעל ✅" else "כבוי (נדרש רק למצב אוטומטי)"
        statusText.text = "סטטוס: $running\nשירות נגישות: $a11y"
    }

    private fun isAccessibilityEnabled(): Boolean {
        if (TapService.instance != null) return true
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains("$packageName/") && enabled.contains("TapService")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
