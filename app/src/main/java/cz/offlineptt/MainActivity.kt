package cz.offlineptt

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

class MainActivity : Activity() {
    private val sampleRate = 16_000
    private val port = 45_872
    private val headerSize = 16
    private val magic = 0x50545431
    private val deviceId = SecureRandom().nextLong()

    @Volatile private var networkRunning = false
    @Volatile private var transmitting = false
    @Volatile private var recorder: AudioRecord? = null
    private var receiverSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private lateinit var status: TextView
    private lateinit var talkButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.keepScreenOn = true
        buildScreen()
        acquireMulticastLock()
        startReceiver()

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
    }

    private fun buildScreen() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }
        status = TextView(this).apply {
            text = "Připraveno. Obě zařízení připoj ke stejné Wi-Fi."
            textSize = 18f
            gravity = Gravity.CENTER
        }
        talkButton = Button(this).apply {
            text = "PODRŽ PRO MLUVENÍ"
            textSize = 20f
            isAllCaps = false
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            startTalking()
                        } else {
                            showStatus("Povol mikrofon v nastavení aplikace.")
                        }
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

    private fun acquireMulticastLock() {
        val wifi = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager ?: return
        multicastLock = wifi.createMulticastLock("offline-ptt").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun startReceiver() {
        networkRunning = true
        Thread({
            var socket: DatagramSocket? = null
            var track: AudioTrack? = null
            try {
                val receiver = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(port))
                }
                socket = receiver
                receiverSocket = receiver
                val minBuffer = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(2_048)
                val audioTrack = AudioTrack.Builder()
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
                track = audioTrack
                audioTrack.play()

                val packetBytes = ByteArray(1_500)
                while (networkRunning) {
                    val packet = DatagramPacket(packetBytes, packetBytes.size)
                    receiver.receive(packet)
                    if (packet.length <= headerSize) continue
                    val input = ByteBuffer.wrap(packet.data, packet.offset, packet.length).order(ByteOrder.BIG_ENDIAN)
                    if (input.int != magic) continue
                    if (input.long == deviceId) continue
                    input.int
                    val payloadSize = packet.length - headerSize
                    audioTrack.write(packet.data, packet.offset + headerSize, payloadSize, AudioTrack.WRITE_BLOCKING)
                }
            } catch (error: IOException) {
                if (networkRunning) showStatus("Síťová chyba: ${error.localizedMessage ?: "neznámá chyba"}")
            } finally {
                track?.let {
                    if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.stop()
                    it.release()
                }
                socket?.close()
                if (receiverSocket === socket) receiverSocket = null
            }
        }, "ptt-audio-receiver").start()
    }

    private fun startTalking() {
        if (transmitting) return
        transmitting = true
        talkButton.text = "MLUVÍŠ…"
        showStatus("Mluvíš. Pusť tlačítko pro ukončení.")
        Thread({
            var audioRecord: AudioRecord? = null
            var socket: DatagramSocket? = null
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
                val capture = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, 1_280)
                )
                audioRecord = capture
                if (capture.state != AudioRecord.STATE_INITIALIZED) {
                    showStatus("Mikrofon není dostupný.")
                    return@Thread
                }
                recorder = capture
                capture.startRecording()
                val sender = DatagramSocket().apply { broadcast = true }
                socket = sender
                val destination = InetAddress.getByName("255.255.255.255")
                val samples = ShortArray(320)
                var sequence = 0
                while (transmitting) {
                    val count = capture.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                    if (count <= 0) continue
                    val data = ByteArray(headerSize + count * 2)
                    val header = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
                    header.putInt(magic).putLong(deviceId).putInt(sequence++)
                    for (index in 0 until count) {
                        val sample = samples[index].toInt()
                        data[headerSize + index * 2] = sample.toByte()
                        data[headerSize + index * 2 + 1] = (sample shr 8).toByte()
                    }
                    sender.send(DatagramPacket(data, data.size, destination, port))
                }
            } catch (error: IOException) {
                if (transmitting) showStatus("Odesílání selhalo: ${error.localizedMessage ?: "zkontroluj Wi-Fi"}")
            } finally {
                transmitting = false
                recorder = null
                audioRecord?.let {
                    if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
                    it.release()
                }
                socket?.close()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) talkButton.text = "PODRŽ PRO MLUVENÍ"
                }
            }
        }, "ptt-audio-sender").start()
    }

    private fun stopTalking() {
        transmitting = false
        if (::talkButton.isInitialized && !isFinishing) {
            talkButton.text = "PODRŽ PRO MLUVENÍ"
            showStatus("Připraveno. Obě zařízení připoj ke stejné Wi-Fi.")
        }
    }

    private fun showStatus(message: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::status.isInitialized) status.text = message
        }
    }

    override fun onDestroy() {
        stopTalking()
        networkRunning = false
        receiverSocket?.close()
        multicastLock?.let {
            if (it.isHeld) it.release()
        }
        super.onDestroy()
    }
}
