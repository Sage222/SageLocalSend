package com.example.network

import android.content.Context
import android.net.wifi.WifiManager
import com.example.data.model.DeviceInfoDto
import com.example.data.model.PeerDevice
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.util.concurrent.ConcurrentHashMap

class DiscoveryManager(
    private val context: Context,
    private val moshi: Moshi,
    private val client: LocalSendClient,
    private val myInfoProvider: () -> DeviceInfoDto,
    private val isServerRunningProvider: () -> Boolean = { true }
) {
    private val deviceInfoAdapter = moshi.adapter(DeviceInfoDto::class.java)

    private val peerMap = ConcurrentHashMap<String, PeerDevice>()
    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val peers: StateFlow<List<PeerDevice>> = _peers.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private var scope: CoroutineScope? = null
    private var multicastSocket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var scanJob: Job? = null

    fun start(port: Int) {
        stop()
        val discoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = discoveryScope

        // Acquire MulticastLock so Android Wi-Fi chip forwards UDP multicast packets
        runCatching {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiManager?.createMulticastLock("LocalSendSyncMulticast")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        // Start UDP multicast listener
        discoveryScope.launch {
            listenMulticast(port)
        }

        // Periodic announcement burst
        discoveryScope.launch {
            delay(400)
            sendMulticastAnnouncement(port)
            delay(1500)
            sendMulticastAnnouncement(port)
            while (isActive) {
                delay(18_000)
                sendMulticastAnnouncement(port)
                pruneStalePeers()
            }
        }
    }

    fun stop() {
        scanJob?.cancel()
        scanJob = null
        runCatching { multicastSocket?.close() }
        multicastSocket = null
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
        scope?.cancel()
        scope = null
        _isScanning.value = false
    }

    fun registerDiscoveredPeer(peer: PeerDevice) {
        if (peer.fingerprint == myInfoProvider().fingerprint) return
        val existing = peerMap[peer.fingerprint]
        peerMap[peer.fingerprint] = peer.copy(isFavorite = existing?.isFavorite ?: peer.isFavorite)
        publishPeers()
    }

    /**
     * Seeds a saved favorite peer ONLY if that fingerprint has not been discovered live yet.
     * Prevents stale Room IP/port/protocol values from overwriting fresh live discovery data.
     */
    fun registerFavoriteSeed(peer: PeerDevice) {
        if (peer.fingerprint == myInfoProvider().fingerprint) return
        val existing = peerMap[peer.fingerprint]
        if (existing == null) {
            peerMap[peer.fingerprint] = peer.copy(isFavorite = true)
            publishPeers()
        } else if (!existing.isFavorite) {
            peerMap[peer.fingerprint] = existing.copy(isFavorite = true)
            publishPeers()
        }
    }

    fun getLatestPeer(fingerprint: String): PeerDevice? = peerMap[fingerprint]

    fun markFavorites(favoriteFingerprints: Set<String>) {
        var changed = false
        for ((fp, peer) in peerMap) {
            val shouldBeFav = fp in favoriteFingerprints
            if (peer.isFavorite != shouldBeFav) {
                peerMap[fp] = peer.copy(isFavorite = shouldBeFav)
                changed = true
            }
        }
        if (changed) publishPeers()
    }

    fun triggerFullScan(port: Int) {
        val currentScope = scope ?: return
        scanJob?.cancel()
        scanJob = currentScope.launch {
            _isScanning.value = true
            try {
                // 1. Send UDP multicast announcements
                repeat(2) {
                    sendMulticastAnnouncement(port)
                    delay(250)
                }

                // 2. Active /24 LAN subnet scan for networks where multicast is blocked
                val localIp = NetworkUtils.getPrimaryLocalIp()
                if (localIp != null) {
                    val myInfo = myInfoProvider()
                    val hosts = NetworkUtils.getSubnetHosts(localIp)
                    val semaphore = Semaphore(24)
                    hosts.map { hostIp ->
                        async {
                            semaphore.withPermit {
                                val peer = client.probePeerAnyProtocol(
                                    ip = hostIp,
                                    port = port,
                                    myInfo = myInfo,
                                    fastProbe = true
                                )
                                if (peer != null) {
                                    registerDiscoveredPeer(peer)
                                }
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                _isScanning.value = false
            }
        }
    }

    suspend fun connectByIp(ip: String, port: Int): Result<PeerDevice> = withContext(Dispatchers.IO) {
        val trimmedIp = ip.trim()
        if (trimmedIp.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Enter a valid IP address"))
        }
        val myInfo = myInfoProvider()
        val peer = client.probePeerAnyProtocol(
            ip = trimmedIp,
            port = port,
            myInfo = myInfo,
            fastProbe = false
        )
        if (peer != null) {
            registerDiscoveredPeer(peer)
            Result.success(peer)
        } else {
            Result.failure(Exception("No LocalSend peer responded at $trimmedIp:$port"))
        }
    }

    private suspend fun listenMulticast(port: Int) {
        try {
            val group = InetAddress.getByName(NetworkUtils.MULTICAST_GROUP)
            val socket = MulticastSocket(port).apply {
                reuseAddress = true
                joinGroup(group)
            }
            multicastSocket = socket

            val buffer = ByteArray(8192)
            while (scope?.isActive == true && !socket.isClosed) {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val senderIp = packet.address?.hostAddress ?: continue
                val payload = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                val dto = runCatching { deviceInfoAdapter.fromJson(payload) }.getOrNull() ?: continue
                val myInfo = myInfoProvider()
                if (dto.fingerprint == myInfo.fingerprint) continue

                val peer = PeerDevice(
                    fingerprint = dto.fingerprint,
                    alias = dto.alias,
                    deviceModel = dto.deviceModel,
                    deviceType = dto.deviceType,
                    ip = senderIp,
                    port = dto.port?.takeIf { it in 1..65535 } ?: NetworkUtils.DEFAULT_PORT,
                    protocol = dto.protocol?.takeIf { it.isNotBlank() } ?: "https",
                    lastSeenMs = System.currentTimeMillis()
                )
                registerDiscoveredPeer(peer)

                // Reply via LocalSend v2 HTTP register when announce=true so the other peer discovers us immediately
                if (dto.announce != false) {
                    scope?.launch {
                        client.registerPeer(
                            ip = peer.ip,
                            port = peer.port,
                            protocol = peer.protocol,
                            myInfo = myInfo.copy(announce = false),
                            fastProbe = false
                        )?.let { updated ->
                            registerDiscoveredPeer(updated)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Socket closed or network unavailable
        }
    }

    suspend fun sendMulticastAnnouncement(port: Int) = withContext(Dispatchers.IO) {
        if (!isServerRunningProvider()) return@withContext
        runCatching {
            val myInfo = myInfoProvider().copy(announce = true)
            val bytes = deviceInfoAdapter.toJson(myInfo).toByteArray(Charsets.UTF_8)
            val group = InetAddress.getByName(NetworkUtils.MULTICAST_GROUP)
            // Always announce on standard LocalSend multicast port (53317) AND custom port if different
            val targetPorts = setOf(NetworkUtils.DEFAULT_PORT, port)
            val socket = multicastSocket
            for (udpPort in targetPorts) {
                val packet = DatagramPacket(bytes, bytes.size, group, udpPort)
                if (socket != null && !socket.isClosed) {
                    socket.send(packet)
                } else {
                    MulticastSocket().use { tempSocket ->
                        tempSocket.send(packet)
                    }
                }
            }
        }
    }

    private fun pruneStalePeers() {
        val cutoff = System.currentTimeMillis() - 90_000L
        var removed = false
        for ((fp, peer) in peerMap) {
            if (!peer.isFavorite && peer.lastSeenMs < cutoff) {
                peerMap.remove(fp)
                removed = true
            }
        }
        if (removed) publishPeers()
    }

    private fun publishPeers() {
        _peers.update {
            peerMap.values.sortedWith(
                compareByDescending<PeerDevice> { it.isFavorite }
                    .thenBy { it.alias.lowercase() }
            )
        }
    }
}
