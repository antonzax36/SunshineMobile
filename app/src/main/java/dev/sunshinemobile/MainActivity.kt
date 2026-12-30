package dev.sunshinemobile

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var button: Button
    private lateinit var pinRow: LinearLayout
    private lateinit var pinInput: EditText
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private val ui = Handler(Looper.getMainLooper())
    private var shownLogVersion = -1
    private var pinFocused = false

    private val tick = object : Runnable {
        override fun run() {
            val s = HostService.stats
            val ip = localIp()
            status.text = when {
                HostService.streaming ->
                    "Streaming ${s.width}x${s.height}  frames: ${s.frames}  keyframes: ${s.keyFrames}  ${s.bytes / 1024} KB  ($ip)"
                HostService.running ->
                    "Standby — ready for Moonlight ($ip)"
                else -> "Stopped ($ip)"
            }
            button.text = if (HostService.running) "Stop TV Host" else "Start TV Standby"
            val pairing = PairingState.waiting != null
            pinRow.visibility = if (pairing) View.VISIBLE else View.GONE
            if (pairing && !pinFocused) {
                pinFocused = true
                pinInput.requestFocus()
            } else if (!pairing) {
                pinFocused = false
            }
            if (SessionLog.version != shownLogVersion) {
                shownLogVersion = SessionLog.version
                logView.text = SessionLog.text()
                logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
            }
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        status = TextView(this).apply { textSize = 16f; gravity = Gravity.CENTER }
        button = Button(this)

        pinRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        pinRow.addView(TextView(this).apply {
            text = "Pairing request! Enter the PIN shown in Moonlight:"
            textSize = 18f; gravity = Gravity.CENTER
        })
        pinInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "PIN"; gravity = Gravity.CENTER
        }
        pinRow.addView(pinInput)
        pinRow.addView(Button(this).apply {
            text = "Submit PIN"
            setOnClickListener {
                val pin = pinInput.text.toString().trim()
                if (pin.isNotEmpty()) { PairingState.submit(pin); pinInput.setText("") }
            }
        })

        val testCapture = Button(this).apply {
            text = "Grant / Test Screen Capture"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, CaptureActivity::class.java))
            }
        }

        val copy = Button(this).apply {
            text = "Copy log"
            setOnClickListener {
                val cm = getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(ClipData.newPlainText("log", SessionLog.text()))
                Toast.makeText(this@MainActivity, "Log copied", Toast.LENGTH_SHORT).show()
            }
        }

        val settingsBtn = Button(this).apply {
            text = "Settings"
            setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
        }

        val a11y = Button(this).apply {
            text = "Remote input (Accessibility)"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        logView = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        logScroll = ScrollView(this).apply { addView(logView) }

        root.addView(status)
        root.addView(button)
        root.addView(pinRow)
        root.addView(testCapture)
        root.addView(copy)
        root.addView(a11y)
        root.addView(settingsBtn)
        root.addView(logScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        requestPermissions(
            if (Build.VERSION.SDK_INT >= 33)
                arrayOf(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO)
            else arrayOf(Manifest.permission.RECORD_AUDIO), 0
        )

        button.setOnClickListener {
            if (HostService.running) {
                startService(Intent(this, HostService::class.java).setAction(HostService.ACTION_STOP))
            } else {
                startForegroundService(Intent(this, HostService::class.java).setAction(HostService.ACTION_STANDBY))
            }
        }

        // Automatically start standby mode whenever the app is opened on Google TV.
        if (!HostService.running) {
            startForegroundService(Intent(this, HostService::class.java).setAction(HostService.ACTION_STANDBY))
        }
        button.requestFocus()
    }

    private fun localIp(): String = try {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress ?: "no IP"
    } catch (_: Exception) { "no IP" }

    override fun onResume() { super.onResume(); shownLogVersion = -1; ui.post(tick) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(tick) }
}
