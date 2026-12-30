package cz.offlineptt

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var talkButton: Button
    private var meshService: MeshService? = null
    private var bound = false
    private var startRequested = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as? MeshService.LocalBinder)?.service ?: return
            meshService = service
            service.setStatusListener { message, ready -> updateStatus(message, ready) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            meshService = null
            updateStatus("Relé se odpojilo.", false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        requestRequiredPermissions()
    }

    private fun buildScreen() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }
        status = TextView(this).apply {
            text = "Připravuji Wi-Fi Aware mesh…"
            textSize = 18f
            gravity = Gravity.CENTER
        }
        talkButton = Button(this).apply {
            text = "PODRŽ PRO MLUVENÍ"
            textSize = 20f
            isAllCaps = false
            isEnabled = false
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        meshService?.startTalking()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        meshService?.stopTalking()
                        true
                    }
                    else -> true
                }
            }
        }
        val stopButton = Button(this).apply {
            text = "Ukončit relé"
            isAllCaps = false
            setOnClickListener { stopRelay() }
        }
        layout.addView(status, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        layout.addView(talkButton, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        layout.addView(stopButton, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        setContentView(layout)
    }

    private fun requiredPermissions(): Array<String> {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            permissions += Manifest.permission.NEARBY_WIFI_DEVICES
            permissions += Manifest.permission.POST_NOTIFICATIONS
        } else {
            permissions += Manifest.permission.ACCESS_FINE_LOCATION
        }
        return permissions.toTypedArray()
    }

    private fun requestRequiredPermissions() {
        val missing = requiredPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1)
        } else {
            startRelayService()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && requiredPermissions().all {
                checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }) {
            startRelayService()
        } else if (requestCode == 1) {
            updateStatus("Povol mikrofon, zařízení v okolí a oznámení pro běh relé.", false)
        }
    }

    private fun startRelayService() {
        if (startRequested) return
        val intent = Intent(this, MeshService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        bound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        startRequested = true
        updateStatus("Spouštím relé…", false)
    }

    private fun stopRelay() {
        meshService?.stopSession()
        if (startRequested) stopService(Intent(this, MeshService::class.java))
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
        meshService = null
        startRequested = false
        updateStatus("Relé je vypnuté.", false)
    }

    private fun updateStatus(message: String, ready: Boolean) {
        if (isFinishing || isDestroyed || !::status.isInitialized) return
        status.text = message
        talkButton.isEnabled = ready
    }

    override fun onStart() {
        super.onStart()
        if (requiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            startRelayService()
        }
    }

    override fun onStop() {
        meshService?.setStatusListener(null)
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
        meshService = null
        super.onStop()
    }
}
