package ru.govorun.desktop

import java.io.DataInputStream
import com.sun.jna.Platform
import com.sun.jna.platform.win32.IPHlpAPI
import java.net.DatagramSocket
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import ru.govorun.core.PresenceBook
import ru.govorun.intercom.Identity
import ru.govorun.intercom.RadioCipher
import ru.govorun.intercom.randomBytes
import ru.govorun.intercom.randomId

private const val DISCOVERY_TYPE = "_govorun._tcp.local."
private const val VOICE_PORT = 45733
private val VOICE_GROUP = InetAddress.getByName("239.255.71.83")
private const val PROBE = """{"type":"probe","room":""}"""
private const val PONG = """{"type":"pong","room":""}"""

internal data class LanInterface(val nic: NetworkInterface, val ip: Inet4Address, val prefix: Int, val broadcast: Inet4Address?) {
    fun contains(remote: InetAddress): Boolean {
        if (remote !is Inet4Address || prefix !in 1..32) return false
        val shift = 32 - prefix
        return (ByteBuffer.wrap(ip.address).int ushr shift) == (ByteBuffer.wrap(remote.address).int ushr shift)
    }
}

private data class LocalAdapters(val lan: List<LanInterface>, val tunnel: Boolean)

private fun tunnelAdapter(nic: NetworkInterface): Boolean {
    if (nic.isPointToPoint) return true
    if (Platform.isWindows()) {
        val row = IPHlpAPI.MIB_IF_ROW2().apply { InterfaceIndex = nic.index }
        if (runCatching { IPHlpAPI.INSTANCE.GetIfEntry2(row) == 0 && row.Type in setOf(23, 131) }.getOrDefault(false)) return true
    }
    val description = (nic.name + " " + nic.displayName).lowercase()
    return listOf("wireguard", "wintun", "openvpn", "tap-windows", "tailscale", "zerotier", "vpn")
        .any(description::contains)
}

private fun interfaces(): LocalAdapters {
    val links = mutableListOf<LanInterface>()
    var tunnel = false
    for (nic in java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!nic.isUp || nic.isLoopback) continue
        val ipv4=nic.interfaceAddresses.filter { it.address is Inet4Address }
        if (ipv4.isEmpty()) continue
        if (tunnelAdapter(nic)) { tunnel = true; continue }
        for (link in ipv4) links.add(LanInterface(nic, link.address as Inet4Address,
            link.networkPrefixLength.toInt(), link.broadcast as? Inet4Address))
    }
    return LocalAdapters(links.sortedWith(compareBy({ !it.nic.supportsMulticast() }, { it.nic.index }, { it.ip.hostAddress })), tunnel)
}

internal class DesktopLan(
    private val identity: Identity,
    preferredPort: Int,
    private val simple: Boolean = false,
    private val onRoute: (String, Boolean) -> Unit,
    private val onMessage: (String, String) -> Unit,
    private val onAudio: (String, ByteArray, InetAddress) -> Unit,
    private val onStatus: () -> Unit,
) : AutoCloseable {
    private val server = listener(preferredPort)
    private val workers = Executors.newSingleThreadScheduledExecutor { daemon(it, "govorun-network") }
    private val inbox = pool("govorun-receive", 6, 96)
    private val stripes = List(8) { pool("govorun-control", 1, 384) }
    private val routes = ConcurrentHashMap<String, InetSocketAddress>()
    private val verified = ConcurrentHashMap.newKeySet<String>()
    private val probes = HashMap<String, Long>()
    private val beacons = HashMap<String, Pair<String, Long>>()
    private val presence = PresenceBook()
    @Volatile private var links = emptyList<LanInterface>()
    private val voiceOutputs = mutableMapOf<Inet4Address, DatagramSocket>()
    @Volatile var tunnelDetected = false
        private set
    @Volatile private var contacts = emptySet<String>()
    @Volatile private var socket: MulticastSocket? = null
    @Volatile private var closed = false
    @Volatile var multicast = false
        private set
    private var dns: JmDNS? = null
    private var nextScan = 0L
    private var nextBeacon = 0L
    private var nextCachedProbe = 0L
    private val lastRoutes = ConcurrentHashMap<String, InetSocketAddress>()
    val port get() = server.localPort
    val localAddress get() = links.firstOrNull()?.ip?.hostAddress.orEmpty()
    val size get() = verified.size

    init {
        daemon(::accept, "govorun-listener").start()
        workers.scheduleWithFixedDelay({ if (!closed) runCatching(::pulse) }, 0, 500, TimeUnit.MILLISECONDS)
    }

    fun contacts(value: List<String>) { contacts = value.toSet() }
    fun address(): String = localAddress.takeIf(String::isNotEmpty)?.let { "$it:$port" }.orEmpty()
    fun hasRoute(peer: String): Boolean = peer in verified
    fun matches(peer: String, address: InetAddress): Boolean = peer in verified && routes[peer]?.address == address

    fun remember(peer: String, hint: String) {
        if (peer.length != DEVICE_ID_LENGTH || peer == identity.id) return
        val remotePort = hint.substringAfter(':', "").toIntOrNull()?.takeIf { it in 1..65535 } ?: return
        val octets = hint.substringBefore(':').split('.').map {
            it.toIntOrNull()?.takeIf { number -> number in 0..255 }?.toByte() ?: return
        }
        if (octets.size != 4) return
        val remote = InetAddress.getByAddress(octets.toByteArray())
        submit { candidate(peer, InetSocketAddress(remote, remotePort)) }
    }

    private fun submit(action: () -> Unit) {
        if (!closed) try { workers.execute(action) } catch (_: RejectedExecutionException) { }
    }

    private fun accept() {
        while (!closed) {
            val client = try { server.accept() } catch (_: SocketException) { return }
            try { inbox.execute { receive(client) } } catch (_: RejectedExecutionException) { client.close() }
        }
    }

    private fun receive(client: Socket) {
        runCatching {
            client.use { connection ->
                val remote = connection.inetAddress
                if (links.none { it.contains(remote) }) return
                connection.soTimeout = 5_000
                val challenge = randomBytes(16)
                val output = connection.getOutputStream()
                output.write(challenge)
                val frame = readControl(connection.getInputStream(), identity, challenge)
                if (frame.returnPort !in 1..65535) return
                submit {
                    if (links.none { it.contains(remote) }) return@submit
                    val route = InetSocketAddress(remote, frame.returnPort)
                    val previous = routes.put(frame.sender, route)
                    if (previous != null && previous.address != remote && verified.remove(frame.sender)) onRoute(frame.sender, false)
                    presence.seen(frame.sender, elapsed())
                    if (frame.sender in contacts) lastRoutes[frame.sender] = route
                    if (verified.add(frame.sender)) onRoute(frame.sender, true)
                    when (frame.type) {
                        "probe" -> send(frame.sender, PONG)
                        "pong" -> Unit
                        else -> onMessage(frame.sender, frame.payload)
                    }
                }
                output.write(1)
            }
        }
    }

    fun send(peer: String, payload: String, failed: () -> Unit = {}): Boolean {
        val route = routes[peer] ?: return false
        if (closed) return false
        return try {
            stripes[peer.hashCode().and(7)].execute {
                if (routes[peer] != route) { failed(); return@execute }
                val link = links.filter { it.contains(route.address) }.maxByOrNull { it.prefix }
                runCatching {
                    checkNotNull(link)
                    Socket().use { connection ->
                        connection.soTimeout = 3_500
                        connection.bind(InetSocketAddress(link.ip, 0))
                        connection.connect(route, 1_300)
                        val input = DataInputStream(connection.getInputStream())
                        val challenge = ByteArray(16).also(input::readFully)
                        writeControl(connection.getOutputStream(), identity, peer, challenge, payload, port)
                        check(input.read() == 1)
                    }
                }.onFailure {
                    if (peer !in verified) routes.remove(peer, route)
                    failed()
                }
            }
            true
        } catch (_: RejectedExecutionException) { false }
    }

    private fun pulse() {
        val now = elapsed()
        if (now >= nextScan) {
            nextScan = now + 3_000
            val current = interfaces()
            tunnelDetected = current.tunnel
            if (links != current.lan || socket == null && current.lan.isNotEmpty()) refresh(current.lan)
        }
        if (now >= nextBeacon) {
            nextBeacon = now + 9_000 + (0..1_500).random()
            announce()
            probes.entries.removeAll { now - it.value > 30_000 }
            beacons.entries.removeAll { now - it.value.second > 60_000 }
            lastRoutes.keys.retainAll(contacts)
        }
        if (now >= nextCachedProbe) {
            nextCachedProbe = now + 30_000
            for (peer in contacts) if (peer !in verified) lastRoutes[peer]?.let { candidate(peer, it) }
        }
        presence.probes(now).forEach { send(it, PROBE) }
        presence.expired(now).forEach { forget(it) }
    }

    private fun candidate(peer: String, route: InetSocketAddress) {
        if (peer == identity.id || peer.length != DEVICE_ID_LENGTH || links.none { it.contains(route.address) }) return
        if (route.address in links.map { it.ip } && route.port == port) return
        if (routes[peer] == route && peer in verified) return
        val now = elapsed()
        if (now - (probes[peer] ?: -5_000L) < 2_000) return
        if (peer !in contacts && routes.size >= 512) return
        probes[peer] = now
        if (routes[peer] != route) forget(peer)
        routes[peer] = route
        if (!send(peer, PROBE)) routes.remove(peer, route)
    }

    private fun forget(peer: String) {
        presence.forget(peer)
        routes.remove(peer)
        if (verified.remove(peer)) onRoute(peer, false)
    }

    private fun refresh(current: List<LanInterface>) {
        val changed = current != links
        links = current
        synchronized(voiceOutputs) {
            val addresses = current.map { it.ip }.toSet()
            for (ip in voiceOutputs.keys - addresses) voiceOutputs.remove(ip)?.close()
        }
        if (changed) {
            routes.keys.toList().forEach(::forget)
            dns?.let { old -> daemon({ runCatching { old.close() } }, "govorun-dns-close").start() }
            dns = null
        }
        socket?.close()
        socket = null
        multicast = false
        if (current.isNotEmpty() && !closed) {
            openRadio(current)
            if (dns == null) startDns(current.first())
        }
        nextBeacon = 0
        nextCachedProbe = 0
        onStatus()
    }

    private fun openRadio(current: List<LanInterface>) {
        val udp = MulticastSocket(null)
        try {
            udp.reuseAddress = true
            udp.broadcast = true
            udp.bind(InetSocketAddress(if (simple) 0 else VOICE_PORT))
            udp.timeToLive = 1
            for (link in current.distinctBy { it.nic }) {
                if (!simple && runCatching { udp.joinGroup(InetSocketAddress(VOICE_GROUP, VOICE_PORT), link.nic) }.isSuccess) multicast = true
            }
            if (closed) { udp.close(); return }
            socket = udp
            if (!simple) daemon({ listen(udp) }, "govorun-radio").start()
        } catch (_: SocketException) { udp.close() }
    }

    private fun startDns(link: LanInterface) {
        daemon({
            var service: JmDNS? = null
            try {
                service = JmDNS.create(link.ip)
                service.addServiceListener(DISCOVERY_TYPE, object : ServiceListener {
                    override fun serviceAdded(event: ServiceEvent) {
                        event.dns.requestServiceInfo(event.type, event.name, true)
                    }
                    override fun serviceRemoved(event: ServiceEvent) = Unit
                    override fun serviceResolved(event: ServiceEvent) {
                        val peer = event.info.getPropertyString("k") ?: return
                        val endpoint = event.info.inet4Addresses.firstOrNull() ?: return
                        submit { candidate(peer, InetSocketAddress(endpoint, event.info.port)) }
                    }
                })
                service.registerService(ServiceInfo.create(DISCOVERY_TYPE, "Gov-${randomId().take(12)}", port, 0, 0, mapOf("k" to identity.id)))
                val running = service
                if (closed) running.close() else {
                    submit { if (!closed && links.firstOrNull() == link) dns = running else running.close() }
                }
            } catch (_: Exception) { runCatching { service?.close() } }
        }, "govorun-dns").start()
    }

    private fun announce() {
        val udp = socket ?: return
        val body = "GV3|${identity.id}|$port|${randomId()}"
        val bytes = "$body|${identity.signature(body)}".encodeToByteArray()
        synchronized(udp) {
            for (link in links.distinctBy { it.nic }) runCatching {
                udp.networkInterface = link.nic
                udp.send(DatagramPacket(bytes, bytes.size, VOICE_GROUP, VOICE_PORT))
                if (contacts.any { it !in verified }) link.broadcast?.let {
                    udp.send(DatagramPacket(bytes, bytes.size, it, VOICE_PORT))
                }
            }
        }
    }

    private fun listen(udp: MulticastSocket) {
        val buffer = ByteArray(1_500)
        while (!udp.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try { udp.receive(packet) } catch (_: SocketException) { return }
            if (socket !== udp || links.none { it.contains(packet.address) }) continue
            val remote = packet.address
            val bytes = buffer.copyOf(packet.length)
            if (bytes.size in 200..550 && bytes[0] == 'G'.code.toByte()) {
                val fields = bytes.decodeToString().split('|', limit = 6)
                if (fields.size != 5 || fields[0] != "GV3" || fields[1] !in contacts) continue
                val remotePort = fields[2].toIntOrNull()?.takeIf { it in 1..65535 } ?: continue
                submit {
                    val now = elapsed()
                    val history = beacons[fields[1]]
                    if (history?.first != fields[3] && now - (history?.second ?: -2_000L) >= 1_000 &&
                        identity.check(fields[1], fields.take(4).joinToString("|"), fields[4])) {
                        beacons[fields[1]] = fields[3] to now
                        candidate(fields[1], InetSocketAddress(remote, remotePort))
                    }
                }
            } else RadioCipher.id(bytes)?.let { onAudio(it, bytes, remote) }
        }
    }

    fun transmit(frame: ByteArray, peers: Set<String>) {
        if (socket == null || closed) throw SocketException("Локальная сеть недоступна")
        val targets = peers.mapNotNull { peer -> routes[peer]?.address?.takeIf { peer in verified } }.distinct()
        synchronized(voiceOutputs) {
            var sent = false
            for (address in targets) {
                val link = links.filter { it.contains(address) }.maxByOrNull { it.prefix } ?: continue
                if (runCatching {
                    check(!closed)
                    val udp = voiceOutputs.getOrPut(link.ip) { DatagramSocket(InetSocketAddress(link.ip, 0)) }
                    udp.send(DatagramPacket(frame, frame.size, address, VOICE_PORT))
                }.isSuccess) sent = true
            }
            if (!sent) throw SocketException("Нет доступных адресатов")
        }
    }

    override fun close() {
        closed = true
        server.close()
        socket?.close()
        synchronized(voiceOutputs) { voiceOutputs.values.forEach { it.close() }; voiceOutputs.clear() }
        inbox.shutdownNow()
        stripes.forEach { it.shutdownNow() }
        workers.shutdownNow()
        dns?.let { daemon({ runCatching { it.close() } }, "govorun-dns-close").start() }
    }
}

private fun listener(preferred: Int): ServerSocket = if (preferred in 1024..65535) {
    runCatching { ServerSocket(preferred, 96) }.getOrElse { ServerSocket(0, 96) }
} else ServerSocket(0, 96)

internal fun daemon(run: Runnable, name: String) = Thread(run, name).apply { isDaemon = true }
private fun pool(name: String, size: Int, backlog: Int) = ThreadPoolExecutor(size, size, 0L, TimeUnit.SECONDS,
    ArrayBlockingQueue(backlog), { daemon(it, name) })
private fun elapsed() = System.nanoTime() / 1_000_000
