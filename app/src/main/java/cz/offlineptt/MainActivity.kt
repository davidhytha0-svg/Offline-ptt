package cz.offlineptt

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity() {
    private val sampleRate = 16_000
    private val port = 45_872
    private val headerSize = 16
    private val maxFrameSize = 2_048
    private val magic = 0x50545431
    private val deviceId = SecureRandom().nextLong()
    private val handler = Handler(Looper.getMainLooper())
    private val transportLock = Any()
    private val playbackLock = Any()
    private val peers = ConcurrentHashMap<Socket, PeerConnection>()
    private val attemptedPeers = mutableSetOf<String>()

    @Volatile private var p2pEnabled = false
    @Volatile private var groupConnected = false
    @Volatile private var groupOwner = false
    @Volatile private var transmitting = false
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var clientConnection: PeerConnection? = null
    private var localAddress: String? = null
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var serverSocket: ServerSocket? = null
    private var transportStarting = false
    private var playbackTrack: AudioTrack? = null
    private var receiverRegistered = false
    private var p2pStarted = false
    private lateinit var status: TextView
    private lateinit var talkButton: Button

    private data class PeerConnection(
        val socket: Socket,
        val input: DataInputStream,
        val output: DataOutputStream,
        val writeLock: Any = Any()
    )

    private val discoveryLoop = object : Runnable {
        override fun run() {
            if (p2pStarted && p2pEnabled && !groupConnected) {
                discoverPeers()
                handler.postDelayed(this, 15_000)
            }
        }
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    p2pEnabled = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    ) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    if (p2pEnabled) {
                        showStatus("Hledám telefony poblíž. Nech aplikaci otevřenou.")
                        discoverPeers()
                    } else {
                        showStatus("Zapni Wi-Fi v nastavení telefonu; router ani internet nejsou potřeba.")
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> refreshPeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> handleConnectionChange(intent)
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    val device = getP2pDevice(intent)
                    if (!device?.deviceAddress.isNullOrBlank()) {
                        localAddress = device?.deviceAddress
                        refreshPeers()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.keepScreenOn = true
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
            text = "Připravuji Wi-Fi Direct…"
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
                        if (isTransportReady()) startTalking()
                        else showStatus("Čekám na připojení dalšího telefonu.")
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        stopTalking()
                        true
                    }
                    else -> true
                }
            }
        }
        layout.addView(status, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        layout.addView(talkButton, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        setContentView(layout)
    }

    private fun requiredPermissions(): Array<String> {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            permissions += Manifest.permission.NEARBY_WIFI_DEVICES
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
            startP2p()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && requiredPermissions().all {
                checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }) {
            startP2p()
        } else if (requestCode == 1) {
            showStatus("Povol mikrofon a zařízení v okolí, aby aplikace mohla fungovat.")
        }
    }

    private fun startP2p() {
        if (p2pStarted) return
        val p2pManager = getSystemService(WIFI_P2P_SERVICE) as? WifiP2pManager
        if (p2pManager == null) {
            showStatus("Tento telefon nepodporuje Wi-Fi Direct.")
            return
        }
        manager = p2pManager
        val p2pChannel = p2pManager.initialize(this, mainLooper, null)
        if (p2pChannel == null) {
            showStatus("Wi-Fi Direct se nepodařilo spustit.")
            return
        }
        channel = p2pChannel
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(p2pReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(p2pReceiver, filter)
        }
        receiverRegistered = true
        p2pStarted = true
        handler.post(discoveryLoop)
    }

    private fun discoverPeers() {
        val p2pManager = manager ?: return
        val p2pChannel = channel ?: return
        if (!p2pEnabled || groupConnected) return
        p2pManager.discoverPeers(p2pChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = Unit
            override fun onFailure(reason: Int) {
                if (!groupConnected) showStatus("Hledám telefony poblíž. Zkontroluj, že mají zapnutou Wi-Fi.")
            }
        })
    }

    private fun refreshPeers() {
        val p2pManager = manager ?: return
        val p2pChannel = channel ?: return
        p2pManager.requestPeers(p2pChannel) { peerList ->
            if (groupConnected) return@requestPeers
            val ownAddress = localAddress ?: return@requestPeers
            val candidate = peerList.deviceList
                .filter { it.status != WifiP2pDevice.CONNECTED && ownAddress > it.deviceAddress }
                .minByOrNull { it.deviceAddress }
            if (candidate != null && attemptedPeers.add(candidate.deviceAddress)) {
                connectToPeer(candidate)
            }
        }
    }

    private fun connectToPeer(peer: WifiP2pDevice) {
        val p2pManager = manager ?: return
        val p2pChannel = channel ?: return
        showStatus("Připojuji se k telefonu poblíž…")
        val config = WifiP2pConfig().apply {
            deviceAddress = peer.deviceAddress
            groupOwnerIntent = 15
        }
        p2pManager.connect(p2pChannel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = Unit
            override fun onFailure(reason: Int) {
                attemptedPeers.remove(peer.deviceAddress)
                showStatus("Připojení se nezdařilo. Zkouším znovu…")
            }
        })
    }

    @Suppress("DEPRECATION")
    private fun getP2pDevice(intent: Intent): WifiP2pDevice? = if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE, WifiP2pDevice::class.java)
    } else {
        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
    }

    @Suppress("DEPRECATION")
    private fun handleConnectionChange(intent: Intent) {
        val networkInfo = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO, NetworkInfo::class.java)
        } else {
            intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO)
        }
        groupConnected = networkInfo?.isConnected == true
        if (groupConnected) {
            val p2pManager = manager ?: return
            val p2pChannel = channel ?: return
            p2pManager.requestConnectionInfo(p2pChannel) { info -> configureTransport(info) }
        } else {
            closeTransport()
            attemptedPeers.clear()
            updateConnectionStatus()
            handler.removeCallbacks(discoveryLoop)
            handler.post(discoveryLoop)
        }
    }

    private fun configureTransport(info: WifiP2pInfo) {
        if (!info.groupFormed) return
        groupConnected = true
        groupOwner = info.isGroupOwner
        synchronized(transportLock) {
            if (transportStarting || serverSocket != null || clientConnection != null) return
            transportStarting = true
        }
        if (info.isGroupOwner) {
            Thread({ runGroupOwnerServer() }, "ptt-p2p-server").start()
        } else {
            val ownerAddress = info.groupOwnerAddress?.hostAddress
            if (ownerAddress == null) {
                synchronized(transportLock) { transportStarting = false }
                showStatus("Nepodařilo se zjistit adresu skupiny.")
                return
            }
            Thread({ connectToGroupOwner(ownerAddress) }, "ptt-p2p-client").start()
        }
        updateConnectionStatus()
    }

    private fun runGroupOwnerServer() {
        var server: ServerSocket? = null
        try {
            server = ServerSocket(port).apply { reuseAddress = true }
            synchronized(transportLock) {
                if (!groupConnected) {
                    server.close()
                    return
                }
                serverSocket = server
                transportStarting = false
            }
            updateConnectionStatus()
            while (groupConnected) {
                val socket = server.accept().apply { tcpNoDelay = true }
                val connection = createConnection(socket)
                peers[socket] = connection
                updateConnectionStatus()
                Thread({ readFrames(connection, relayToPeers = true) }, "ptt-peer-reader").start()
            }
        } catch (error: IOException) {
            if (groupConnected) showStatus("Chyba Wi-Fi Direct: ${error.localizedMessage ?: "spojení přerušeno"}")
        } finally {
            synchronized(transportLock) {
                if (serverSocket === server) serverSocket = null
                transportStarting = false
            }
            server?.let { try { it.close() } catch (_: IOException) { } }
        }
    }

    private fun connectToGroupOwner(address: String) {
        try {
            while (groupConnected && clientConnection == null) {
                val socket = Socket()
                try {
                    socket.tcpNoDelay = true
                    socket.connect(InetSocketAddress(address, port), 3_000)
                    if (!groupConnected) {
                        socket.close()
                        return
                    }
                    val connection = createConnection(socket)
                    clientConnection = connection
                    synchronized(transportLock) { transportStarting = false }
                    updateConnectionStatus()
                    readFrames(connection, relayToPeers = false)
                    break
                } catch (error: IOException) {
                    try { socket.close() } catch (_: IOException) { }
                    if (groupConnected) Thread.sleep(1_000)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            synchronized(transportLock) { transportStarting = false }
            if (groupConnected && clientConnection == null) updateConnectionStatus()
        }
    }

    private fun createConnection(socket: Socket) = PeerConnection(
        socket = socket,
        input = DataInputStream(socket.getInputStream()),
        output = DataOutputStream(socket.getOutputStream())
    )

    private fun readFrames(connection: PeerConnection, relayToPeers: Boolean) {
        try {
            while (groupConnected && !connection.socket.isClosed) {
                val size = connection.input.readInt()
                if (size < headerSize || size > maxFrameSize) throw IOException("Neplatná velikost audio paketu")
                val frame = ByteArray(size)
                connection.input.readFully(frame)
                playFrame(frame)
                if (relayToPeers) broadcastFrame(frame, connection)
            }
        } catch (_: IOException) {
            // A peer leaving closes its socket and ends this reader.
        } finally {
            peers.remove(connection.socket)
            if (clientConnection === connection) clientConnection = null
            closeConnection(connection)
            updateConnectionStatus()
        }
    }

    private fun broadcastFrame(frame: ByteArray, source: PeerConnection?) {
        peers.values.forEach { connection ->
            if (connection !== source) writeFrame(connection, frame)
        }
    }

    private fun writeFrame(connection: PeerConnection, frame: ByteArray) {
        try {
            synchronized(connection.writeLock) {
                connection.output.writeInt(frame.size)
                connection.output.write(frame)
                connection.output.flush()
            }
        } catch (_: IOException) {
            closeConnection(connection)
        }
    }

    private fun sendFrame(frame: ByteArray) {
        if (!groupConnected) return
        if (groupOwner) {
            broadcastFrame(frame, null)
        } else {
            val connection = clientConnection ?: return
            writeFrame(connection, frame)
        }
    }

    private fun playFrame(frame: ByteArray) {
        if (frame.size <= headerSize) return
        val header = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
        if (header.int != magic) return
        if (header.long == deviceId) return
        header.int
        val pcm = frame.copyOfRange(headerSize, frame.size)
        synchronized(playbackLock) {
            var track = playbackTrack
            if (track == null) {
                val minBuffer = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(2_048)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuffer)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                playbackTrack = track
                track.play()
            }
            track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
        }
    }

    private fun isTransportReady(): Boolean = groupConnected &&
        if (groupOwner) peers.isNotEmpty() else clientConnection != null

    private fun updateConnectionStatus() {
        val connectedPeers = if (groupOwner) peers.size else if (clientConnection != null) 1 else 0
        runOnUiThread {
            if (isFinishing || isDestroyed || !::talkButton.isInitialized) return@runOnUiThread
            talkButton.isEnabled = connectedPeers > 0
            status.text = when {
                !groupConnected -> "Hledám telefony poblíž. Wi-Fi zapni, router ani internet nejsou potřeba."
                connectedPeers == 0 -> "Skupina připravena; čekám na další telefon…"
                else -> "Připojeno zařízení: $connectedPeers. Podrž tlačítko a mluv."
            }
        }
    }

    private fun startTalking() {
        if (transmitting || !isTransportReady()) return
        transmitting = true
        talkButton.text = "MLUVÍŠ…"
        showStatus("Mluvíš. Pusť tlačítko pro ukončení.")
        Thread({
            var capture: AudioRecord? = null
            try {
                val minBuffer = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuffer <= 0) {
                    showStatus("Mikrofon se nepodařilo inicializovat.")
                    return@Thread
                }
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, 1_280)
                )
                capture = recorder
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    showStatus("Mikrofon není dostupný.")
                    return@Thread
                }
                audioRecord = recorder
                recorder.startRecording()
                val samples = ShortArray(320)
                var sequence = 0
                while (transmitting && isTransportReady()) {
                    val count = recorder.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                    if (count < 0) {
                        showStatus("Čtení z mikrofonu selhalo.")
                        break
                    }
                    if (count == 0) continue
                    val frame = ByteArray(headerSize + count * 2)
                    ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
                        .putInt(magic).putLong(deviceId).putInt(sequence++)
                    for (index in 0 until count) {
                        val sample = samples[index].toInt()
                        frame[headerSize + index * 2] = sample.toByte()
                        frame[headerSize + index * 2 + 1] = (sample shr 8).toByte()
                    }
                    sendFrame(frame)
                }
            } finally {
                transmitting = false
                audioRecord = null
                capture?.let {
                    if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
                    it.release()
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) talkButton.text = "PODRŽ PRO MLUVENÍ"
                }
            }
        }, "ptt-audio-sender").start()
    }

    private fun stopTalking() {
        transmitting = false
        if (::talkButton.isInitialized && !isFinishing) talkButton.text = "PODRŽ PRO MLUVENÍ"
    }

    private fun closeConnection(connection: PeerConnection) {
        try { connection.socket.close() } catch (_: IOException) { }
    }

    private fun closeTransport() {
        synchronized(transportLock) {
            groupConnected = false
            transportStarting = false
            serverSocket?.let { try { it.close() } catch (_: IOException) { } }
            serverSocket = null
        }
        peers.values.toList().forEach(::closeConnection)
        peers.clear()
        clientConnection?.let(::closeConnection)
        clientConnection = null
        synchronized(playbackLock) {
            playbackTrack?.let {
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.stop()
                it.release()
            }
            playbackTrack = null
        }
    }

    private fun showStatus(message: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::status.isInitialized) status.text = message
        }
    }

    override fun onDestroy() {
        stopTalking()
        handler.removeCallbacks(discoveryLoop)
        closeTransport()
        if (receiverRegistered) unregisterReceiver(p2pReceiver)
        super.onDestroy()
    }
}
