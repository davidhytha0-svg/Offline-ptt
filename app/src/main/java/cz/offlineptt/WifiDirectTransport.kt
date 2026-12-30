package cz.offlineptt

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

internal class WifiDirectTransport(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onFrame(frame: ByteArray, source: String, shouldRelay: Boolean)
        fun onStatus(message: String, connectedPeers: Int)
    }

    private data class Connection(
        val id: String,
        val socket: Socket,
        val input: DataInputStream,
        val output: DataOutputStream,
        val lock: Any = Any()
    )

    private val port = 45_872
    private val handler = Handler(Looper.getMainLooper())
    private val peers = ConcurrentHashMap<String, Connection>()
    @Volatile private var enabled = false
    @Volatile private var connected = false
    @Volatile private var owner = false
    @Volatile private var running = false
    private var localAddress: String? = null
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var server: ServerSocket? = null
    private var client: Connection? = null
    private var transportStarting = false
    private var registered = false

    private val discoveryLoop = object : Runnable {
        override fun run() {
            if (running && enabled && !connected) {
                discoverPeers()
                handler.postDelayed(this, 15_000)
            }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    enabled = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    ) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    if (enabled) discoverPeers()
                    else listener.onStatus("Wi-Fi Direct není zapnuté; zapni Wi-Fi.", 0)
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> refreshPeers()
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    val device = getDevice(intent)
                    localAddress = device?.deviceAddress
                    refreshPeers()
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> handleConnectionChange(intent)
            }
        }
    }

    @Suppress("MissingPermission")
    fun start() {
        if (running) return
        running = true
        val p2pManager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (p2pManager == null) {
            listener.onStatus("Wi-Fi Direct není podporované.", 0)
            return
        }
        manager = p2pManager
        val p2pChannel = p2pManager.initialize(context, Looper.getMainLooper(), null)
        if (p2pChannel == null) {
            listener.onStatus("Wi-Fi Direct se nepodařilo spustit.", 0)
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
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }
        registered = true
        listener.onStatus("Wi-Fi Aware není dostupné; hledám zařízení přes Wi-Fi Direct.", 0)
        handler.post(discoveryLoop)
    }

    @Suppress("MissingPermission")
    private fun discoverPeers() {
        val p2pManager = manager ?: return
        val p2pChannel = channel ?: return
        if (!enabled || connected) return
        p2pManager.discoverPeers(p2pChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = Unit
            override fun onFailure(reason: Int) {
                if (running && !connected) listener.onStatus("Hledám přes Wi-Fi Direct; zkontroluj, že je zapnutá Wi-Fi.", 0)
            }
        })
    }

    @Suppress("MissingPermission")
    private fun refreshPeers() {
        val p2pManager = manager ?: return
        val p2pChannel = channel ?: return
        if (connected) return
        val ownAddress = localAddress ?: return
        p2pManager.requestPeers(p2pChannel) { peerList ->
            val candidate = peerList.deviceList
                .filter { it.status != WifiP2pDevice.CONNECTED && ownAddress > it.deviceAddress }
                .minByOrNull { it.deviceAddress }
            if (candidate != null) connect(candidate)
        }
    }

    @Suppress("MissingPermission")
    private fun connect(peer: WifiP2pDevice) {
        val p2pManager = manager ?: return
        val p2pChannel = channel ?: return
        if (connected) return
        val config = WifiP2pConfig().apply {
            deviceAddress = peer.deviceAddress
            groupOwnerIntent = 15
        }
        listener.onStatus("Navazuji Wi-Fi Direct; potvrď systémovou žádost, pokud se zobrazí.", 0)
        p2pManager.connect(p2pChannel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = Unit
            override fun onFailure(reason: Int) {
                listener.onStatus("Wi-Fi Direct se nepřipojilo; zkouším znovu.", 0)
            }
        })
    }

    @Suppress("DEPRECATION")
    private fun getDevice(intent: Intent): WifiP2pDevice? = if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE, WifiP2pDevice::class.java)
    } else {
        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
    }

    @Suppress("MissingPermission", "DEPRECATION")
    private fun handleConnectionChange(intent: Intent) {
        val networkInfo = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO, NetworkInfo::class.java)
        } else {
            intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO)
        }
        connected = networkInfo?.isConnected == true
        if (!connected) {
            closeConnections()
            listener.onStatus("Hledám přes Wi-Fi Direct.", 0)
            handler.removeCallbacks(discoveryLoop)
            handler.post(discoveryLoop)
            return
        }
        val p2pManager = manager ?: return
        val p2pChannel = channel ?: return
        p2pManager.requestConnectionInfo(p2pChannel) { info -> configure(info) }
    }

    private fun configure(info: WifiP2pInfo) {
        if (!info.groupFormed) return
        owner = info.isGroupOwner
        synchronized(this) {
            if (transportStarting || server != null || client != null) return
            transportStarting = true
        }
        if (owner) Thread({ runServer() }, "ptt-direct-server").start()
        else {
            val address = info.groupOwnerAddress?.hostAddress
            if (address == null) {
                synchronized(this) { transportStarting = false }
                listener.onStatus("Nepodařilo se zjistit adresu Wi-Fi Direct skupiny.", 0)
                return
            }
            Thread({ connectToOwner(address) }, "ptt-direct-client").start()
        }
    }

    private fun runServer() {
        var serverSocket: ServerSocket? = null
        try {
            serverSocket = ServerSocket(port).apply { reuseAddress = true }
            synchronized(this) {
                if (!connected || !running) {
                    serverSocket.close()
                    return
                }
                server = serverSocket
                transportStarting = false
            }
            while (connected && running) {
                val socket = serverSocket.accept().apply { tcpNoDelay = true }
                val connection = createConnection(socket)
                peers[connection.id] = connection
                notifyPeerCount()
                Thread({ readFrames(connection, relay = true) }, "ptt-direct-peer").start()
            }
        } catch (_: IOException) {
            if (connected) listener.onStatus("Wi-Fi Direct spojení bylo přerušeno.", 0)
        } finally {
            synchronized(this) {
                if (server === serverSocket) server = null
                transportStarting = false
            }
            try { serverSocket?.close() } catch (_: IOException) { }
        }
    }

    private fun connectToOwner(address: String) {
        try {
            while (connected && running && client == null) {
                val socket = Socket()
                try {
                    socket.tcpNoDelay = true
                    socket.connect(InetSocketAddress(address, port), 3_000)
                    if (!connected || !running) {
                        socket.close()
                        return
                    }
                    val connection = createConnection(socket)
                    client = connection
                    synchronized(this) { transportStarting = false }
                    notifyPeerCount()
                    readFrames(connection, relay = false)
                    break
                } catch (_: IOException) {
                    try { socket.close() } catch (_: IOException) { }
                    if (connected && running) Thread.sleep(1_000)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            synchronized(this) { transportStarting = false }
            notifyPeerCount()
        }
    }

    private fun createConnection(socket: Socket): Connection = Connection(
        id = "direct-${socket.hashCode()}",
        socket = socket,
        input = DataInputStream(socket.getInputStream()),
        output = DataOutputStream(socket.getOutputStream())
    )

    private fun readFrames(connection: Connection, relay: Boolean) {
        try {
            while (running && connected && !connection.socket.isClosed) {
                val size = connection.input.readInt()
                if (size !in 17..2_048) throw IOException("Invalid frame size")
                val frame = ByteArray(size)
                connection.input.readFully(frame)
                listener.onFrame(frame, connection.id, relay)
            }
        } catch (_: IOException) {
            // Socket closure is the signal that a peer left the group.
        } finally {
            peers.remove(connection.id)
            if (client === connection) client = null
            close(connection)
            notifyPeerCount()
        }
    }

    fun send(frame: ByteArray, excludedPeer: String?) {
        if (!connected) return
        if (owner) {
            peers.values.forEach { if (it.id != excludedPeer) write(it, frame) }
        } else {
            client?.let { write(it, frame) }
        }
    }

    private fun write(connection: Connection, frame: ByteArray) {
        try {
            synchronized(connection.lock) {
                connection.output.writeInt(frame.size)
                connection.output.write(frame)
                connection.output.flush()
            }
        } catch (_: IOException) {
            close(connection)
        }
    }

    private fun close(connection: Connection) {
        try { connection.socket.close() } catch (_: IOException) { }
    }

    private fun closeConnections() {
        connected = false
        server?.let { try { it.close() } catch (_: IOException) { } }
        server = null
        peers.values.toList().forEach(::close)
        peers.clear()
        client?.let(::close)
        client = null
        synchronized(this) { transportStarting = false }
    }

    private fun notifyPeerCount() {
        val count = if (owner) peers.size else if (client != null) 1 else 0
        val text = when {
            !connected -> "Wi-Fi Direct hledá další telefony."
            count == 0 -> "Wi-Fi Direct skupina čeká na další telefony."
            else -> "Wi-Fi Direct: připojená zařízení $count. Tento režim funguje v dosahu jedné skupiny."
        }
        handler.post { listener.onStatus(text, count) }
    }

    fun stop() {
        running = false
        handler.removeCallbacks(discoveryLoop)
        closeConnections()
        if (registered) {
            try { context.unregisterReceiver(receiver) } catch (_: IllegalArgumentException) { }
            registered = false
        }
    }
}
