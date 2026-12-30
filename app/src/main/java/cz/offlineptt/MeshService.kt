package cz.offlineptt

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class MeshService : Service() {
    companion object {
        private const val CHANNEL_ID = "offline_ptt_mesh"
        private const val NOTIFICATION_ID = 101
        private const val SERVICE_NAME = "offline_ptt_mesh_v1"
        private const val MAGIC = 0x50545431
        private const val SAMPLE_RATE = 8_000
        private const val FRAME_SAMPLES = 160
        private const val HEADER_SIZE = 17
        private const val TTL_OFFSET = 16
        private const val MAX_HOPS = 8
        private const val ACTION_STOP = "cz.offlineptt.STOP_RELAY"
        private const val TYPE_CONNECTED = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        private const val TYPE_MICROPHONE = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    }

    private enum class TransportMode { NONE, AWARE, DIRECT }
    private data class FrameKey(val sender: Long, val sequence: Int)

    inner class LocalBinder : Binder() {
        val service: MeshService get() = this@MeshService
    }

    private val binder = LocalBinder()
    private val deviceId = SecureRandom().nextLong()
    private val serviceInfo = java.lang.Long.toHexString(deviceId).toByteArray(Charsets.UTF_8)
    private val peerHandles = ConcurrentHashMap<Int, PeerHandle>()
    private val messageIds = AtomicInteger()
    private val seenFrames = object : LinkedHashMap<FrameKey, Unit>(2_048, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FrameKey, Unit>?): Boolean = size > 2_048
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbackThread = HandlerThread("ptt-aware-callbacks")
    private lateinit var callbackHandler: Handler
    private val fallbackToDirect = Runnable {
        if (running && mode == TransportMode.AWARE && peerHandles.isEmpty()) startDirectMode()
    }
    private var awareManager: WifiAwareManager? = null
    private var awareSession: WifiAwareSession? = null
    private var publishSession: PublishDiscoverySession? = null
    @Volatile private var subscribeSession: SubscribeDiscoverySession? = null
    @Volatile private var directTransport: WifiDirectTransport? = null
    @Volatile private var mode = TransportMode.NONE
    @Volatile private var running = false
    @Volatile private var transmitting = false
    @Volatile private var ready = false
    private var sequence = 0
    private var audioRecord: AudioRecord? = null
    private var playbackTrack: AudioTrack? = null
    private var statusText = "Relé se spouští…"
    private var statusListener: ((String, Boolean) -> Unit)? = null
    private val playbackLock = Any()

    override fun onCreate() {
        super.onCreate()
        callbackThread.start()
        callbackHandler = Handler(callbackThread.looper)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSession()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            promoteForeground(TYPE_CONNECTED)
            startAware()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun setStatusListener(listener: ((String, Boolean) -> Unit)?) {
        statusListener = listener
        if (listener != null) mainHandler.post { listener(statusText, ready) }
    }

    @SuppressLint("MissingPermission")
    private fun startAware() {
        val manager = getSystemService(WifiAwareManager::class.java)
        if (manager == null || !manager.isAvailable) {
            startDirectMode()
            return
        }
        mode = TransportMode.AWARE
        awareManager = manager
        mainHandler.postDelayed(fallbackToDirect, 20_000)
        try {
            manager.attach(object : AttachCallback() {
                override fun onAttached(session: WifiAwareSession) {
                    if (!running || mode != TransportMode.AWARE) {
                        session.close()
                        return
                    }
                    awareSession = session
                    startDiscovery(session)
                }

                override fun onAttachFailed() {
                    startDirectMode()
                }
            }, callbackHandler)
        } catch (_: SecurityException) {
            startDirectMode()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startDiscovery(session: WifiAwareSession) {
        if (mode != TransportMode.AWARE) return
        try {
            session.publish(
                PublishConfig.Builder()
                    .setServiceName(SERVICE_NAME)
                    .setServiceSpecificInfo(serviceInfo)
                    .build(),
                object : DiscoverySessionCallback() {
                    override fun onPublishStarted(session: PublishDiscoverySession) {
                        if (mode == TransportMode.AWARE) publishSession = session else session.close()
                    }
                    override fun onSessionConfigFailed() { startDirectMode() }
                },
                callbackHandler
            )
            session.subscribe(
                SubscribeConfig.Builder().setServiceName(SERVICE_NAME).build(),
                object : DiscoverySessionCallback() {
                    override fun onSubscribeStarted(session: SubscribeDiscoverySession) {
                        if (mode == TransportMode.AWARE) {
                            subscribeSession = session
                            updateAwareStatus()
                        } else session.close()
                    }
                    override fun onSessionConfigFailed() { startDirectMode() }
                    override fun onServiceDiscovered(
                        peerHandle: PeerHandle,
                        serviceSpecificInfo: ByteArray,
                        matchFilter: List<ByteArray>
                    ) {
                        if (mode != TransportMode.AWARE) return
                        val peerId = String(serviceSpecificInfo, Charsets.UTF_8)
                        if (peerId != String(this@MeshService.serviceInfo, Charsets.UTF_8)) {
                            peerHandles[peerHandle.peerId] = peerHandle
                            mainHandler.removeCallbacks(fallbackToDirect)
                            updateAwareStatus()
                        }
                    }
                    override fun onServiceLost(peerHandle: PeerHandle, reason: Int) {
                        peerHandles.remove(peerHandle.peerId)
                        updateAwareStatus()
                        if (peerHandles.isEmpty()) mainHandler.postDelayed(fallbackToDirect, 20_000)
                    }
                    override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                        receiveFrame(message, "aware:${peerHandle.peerId}", relay = true)
                    }
                },
                callbackHandler
            )
            setStatus("Wi-Fi Aware mesh: hledám blízké telefony…", false)
        } catch (_: SecurityException) {
            startDirectMode()
        }
    }

    private fun updateAwareStatus() {
        val count = peerHandles.size
        setStatus(
            if (count > 0) "Wi-Fi Aware mesh: $count sousedních telefonů; hlas se předává až ${MAX_HOPS} skoků."
            else "Wi-Fi Aware mesh: hledám sousední telefony…",
            count > 0
        )
    }

    private fun startDirectMode() {
        if (!running || mode == TransportMode.DIRECT) return
        mainHandler.removeCallbacks(fallbackToDirect)
        mode = TransportMode.DIRECT
        publishSession?.close()
        subscribeSession?.close()
        awareSession?.close()
        publishSession = null
        subscribeSession = null
        awareSession = null
        peerHandles.clear()
        directTransport?.stop()
        directTransport = WifiDirectTransport(this, object : WifiDirectTransport.Listener {
            override fun onFrame(frame: ByteArray, source: String, shouldRelay: Boolean) {
                receiveFrame(frame, source, shouldRelay)
            }
            override fun onStatus(message: String, connectedPeers: Int) {
                setStatus(message, connectedPeers > 0)
            }
        }).also { it.start() }
    }

    private fun sendToPeers(frame: ByteArray, excludedPeer: String?) {
        when (mode) {
            TransportMode.AWARE -> {
                val session = subscribeSession ?: return
                peerHandles.entries.forEach { (peerId, handle) ->
                    if ("aware:$peerId" != excludedPeer) {
                        try {
                            session.sendMessage(handle, messageIds.incrementAndGet(), frame, 0)
                        } catch (_: IllegalStateException) {
                            updateAwareStatus()
                        }
                    }
                }
            }
            TransportMode.DIRECT -> directTransport?.send(frame, excludedPeer)
            TransportMode.NONE -> Unit
        }
    }

    private fun receiveFrame(frame: ByteArray, source: String, relay: Boolean) {
        if (frame.size != HEADER_SIZE + FRAME_SAMPLES) return
        val header = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
        if (header.int != MAGIC) return
        val origin = header.long
        val frameSequence = header.int
        val ttl = header.get().toInt() and 0xff
        if (origin == deviceId) return
        val key = FrameKey(origin, frameSequence)
        synchronized(seenFrames) {
            if (seenFrames.containsKey(key)) return
            seenFrames[key] = Unit
        }
        playFrame(frame, HEADER_SIZE)
        if (relay && ttl > 0) {
            val forwarded = frame.copyOf()
            forwarded[TTL_OFFSET] = (ttl - 1).toByte()
            sendToPeers(forwarded, source)
        }
    }

    private fun playFrame(frame: ByteArray, offset: Int) {
        val pcm = ShortArray(FRAME_SAMPLES) { index -> muLawToLinear(frame[offset + index]) }
        synchronized(playbackLock) {
            var track = playbackTrack
            if (track == null) {
                val minBuffer = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(FRAME_SAMPLES * 2 * 4)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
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

    fun startTalking() {
        if (!ready || transmitting) return
        transmitting = true
        promoteForeground(TYPE_CONNECTED or TYPE_MICROPHONE)
        setStatus("Mluvíš. Pusť tlačítko pro ukončení.", true)
        Thread({
            var capture: AudioRecord? = null
            try {
                val minimum = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minimum <= 0) {
                    setStatus("Mikrofon se nepodařilo inicializovat.", ready)
                    return@Thread
                }
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minimum, FRAME_SAMPLES * 2 * 4)
                )
                capture = recorder
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    setStatus("Mikrofon není dostupný.", ready)
                    return@Thread
                }
                audioRecord = recorder
                recorder.startRecording()
                val samples = ShortArray(FRAME_SAMPLES)
                while (transmitting) {
                    val count = recorder.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                    if (count < 0) {
                        setStatus("Čtení z mikrofonu selhalo.", ready)
                        break
                    }
                    if (count == 0) continue
                    val buffer = ByteBuffer.allocate(HEADER_SIZE + count).order(ByteOrder.BIG_ENDIAN)
                        .putInt(MAGIC)
                        .putLong(deviceId)
                        .putInt(sequence++)
                        .put(MAX_HOPS.toByte())
                    for (index in 0 until count) buffer.put(linearToMuLaw(samples[index]))
                    sendToPeers(buffer.array(), null)
                }
            } catch (_: SecurityException) {
                setStatus("Aplikace nemá oprávnění k mikrofonu.", ready)
            } finally {
                transmitting = false
                audioRecord = null
                capture?.let {
                    if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
                    it.release()
                }
                promoteForeground(TYPE_CONNECTED)
                if (mode == TransportMode.AWARE) updateAwareStatus()
            }
        }, "ptt-microphone").start()
    }

    fun stopTalking() {
        transmitting = false
    }

    fun stopSession() {
        if (!running) {
            stopSelf()
            return
        }
        running = false
        transmitting = false
        mainHandler.removeCallbacks(fallbackToDirect)
        audioRecord?.let { if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop() }
        directTransport?.stop()
        directTransport = null
        publishSession?.close()
        subscribeSession?.close()
        awareSession?.close()
        publishSession = null
        subscribeSession = null
        awareSession = null
        peerHandles.clear()
        synchronized(playbackLock) {
            playbackTrack?.let {
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.stop()
                it.release()
            }
            playbackTrack = null
        }
        setStatus("Relé je vypnuté.", false)
        stopForeground(true)
        stopSelf()
    }

    private fun setStatus(message: String, isReady: Boolean) {
        statusText = message
        ready = isReady
        if (running) updateNotification(message)
        mainHandler.post { statusListener?.invoke(message, isReady) }
    }

    private fun linearToMuLaw(sample: Short): Byte {
        val bias = 0x84
        var pcm = sample.toInt()
        val mask = if (pcm < 0) 0x7f else 0xff
        if (pcm < 0) pcm = -pcm
        pcm = (pcm + bias).coerceAtMost(32_635)
        var exponent = 7
        var exponentMask = 0x4000
        while (exponent > 0 && (pcm and exponentMask) == 0) {
            exponent--
            exponentMask = exponentMask shr 1
        }
        val mantissa = (pcm shr (exponent + 3)) and 0x0f
        return (((exponent shl 4) or mantissa) xor mask).toByte()
    }

    private fun muLawToLinear(encoded: Byte): Short {
        val value = encoded.toInt().inv() and 0xff
        val sign = value and 0x80
        val exponent = (value shr 4) and 0x07
        val mantissa = value and 0x0f
        var sample = ((mantissa shl 3) + 0x84) shl exponent
        sample -= 0x84
        return (if (sign != 0) -sample else sample).toShort()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "Offline PTT relé", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun promoteForeground(type: Int) {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MeshService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Offline PTT — relé aktivní")
            .setContentText(statusText)
            .setContentIntent(openApp)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Ukončit", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification, type)
        else startForeground(NOTIFICATION_ID, notification)
    }

    private fun updateNotification(message: String) {
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Offline PTT — relé aktivní")
            .setContentText(message)
            .setOngoing(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }

    override fun onDestroy() {
        if (running) {
            running = false
            transmitting = false
            directTransport?.stop()
            publishSession?.close()
            subscribeSession?.close()
            awareSession?.close()
            synchronized(playbackLock) {
                playbackTrack?.release()
                playbackTrack = null
            }
        }
        callbackThread.quitSafely()
        super.onDestroy()
    }
}
