package ru.govorun.intercom

import android.content.Context
import android.net.nsd.*
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.net.*
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.json.JSONObject
import android.os.SystemClock
import ru.govorun.core.PresenceBook
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

// Bonjour only announces the public device key. Every envelope is bound to a fresh
// challenge chosen by the recipient. TCP connections carry one length-prefixed frame.
internal class Lan(
    context:Context, val identity:Identity, val presence:(String,Boolean)->Unit,
    val message:(String,String)->Unit,val issue:(String)->Unit,
    private val packet:(String,ByteArray,InetAddress)->Unit,
    private val ready: () -> Unit
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val nsd=context.getSystemService(NsdManager::class.java)
    private val wifi=context.applicationContext.getSystemService(WifiManager::class.java)
    private val main=Handler(Looper.getMainLooper())
    private val inbox=ThreadPoolExecutor(2,12,15,TimeUnit.SECONDS,ArrayBlockingQueue(96))
    private val outgoing=Array(8){Executors.newSingleThreadExecutor()}
    private val endpoints=ConcurrentHashMap<String,InetSocketAddress>()
    private val confirmed=mutableSetOf<String>()
    private val live=PresenceBook()
    private var known=emptySet<String>()
    private val radio=RadioSocket(identity,{endpoints[it]?.address},{peer,addr->main.post{
        if(!closed.get() && peer in known && wifiNetworkFor(addr.address)!=null) {
            if(confirmed.contains(peer) && endpoints[peer]==addr) live.seen(peer,SystemClock.elapsedRealtime())
            else candidate(peer,addr)
        }
    }},packet)
    val multicast get()=radio.joined
    fun transmit(frame:ByteArray,peers:Set<String>,fallback:Set<String>)=radio.transmit(frame,peers,fallback)
    fun matches(peer:String,ip:InetAddress)=endpoints[peer]?.address==ip
    private var localAddress:String?=null
    private val keys=mutableMapOf<String,String>()
    private val todo=ArrayDeque<NsdServiceInfo>()
    private var resolving=false
    private val closed=AtomicBoolean(false)
    @Volatile private var socket:ServerSocket?=null
    private var lock:WifiManager.MulticastLock?=null
    private val type="_govorun._tcp."
    private val reg=object:NsdManager.RegistrationListener {
        override fun onServiceRegistered(info:NsdServiceInfo){}
        override fun onServiceUnregistered(info:NsdServiceInfo){}
        override fun onRegistrationFailed(info:NsdServiceInfo,code:Int){main.post{ issue("Ошибка публикации в Wi-Fi · $code") }}
        override fun onUnregistrationFailed(info:NsdServiceInfo,code:Int){}
    }
    private val scan=object:NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(t:String){}
        override fun onDiscoveryStopped(t:String){}
        override fun onStartDiscoveryFailed(t:String,c:Int){main.post {issue("Поиск недоступен · $c. Проверьте доступ к локальной сети.")}}
        override fun onStopDiscoveryFailed(t:String,c:Int){}
        override fun onServiceFound(info:NsdServiceInfo){main.post {if(!closed.get()){todo.addLast(info);resolve()}}}
        override fun onServiceLost(info:NsdServiceInfo){main.post {
            val peer=keys.remove(info.serviceName)?:return@post
            if(peer !in keys.values && peer !in confirmed) forget(peer)
        }}
    }
    @Suppress("DEPRECATION")
    private fun resolve(){
        if(resolving||todo.isEmpty()||closed.get())return
        resolving=true
        val next=todo.removeFirst()
        runCatching { nsd.resolveService(next,object:NsdManager.ResolveListener{
            override fun onResolveFailed(n:NsdServiceInfo,c:Int){main.post{resolving=false;resolve()}}
            override fun onServiceResolved(n:NsdServiceInfo){main.post {
                if(closed.get())return@post
                val peer=n.attributes["k"]?.decodeToString().orEmpty()
                val host=if (android.os.Build.VERSION.SDK_INT >= 34) {
                    n.hostAddresses.firstOrNull { it is Inet4Address } ?: n.hostAddresses.firstOrNull()
                } else n.host
                if(peer.length==175&&peer!=identity.id&&host!=null&&n.port>0 && wifiNetworkFor(host)!=null){
                    keys[n.serviceName]=peer
                    candidate(peer,InetSocketAddress(host,n.port))
                }
                resolving=false;resolve()
            }}
        }) }.onFailure{resolving=false;main.post{resolve()}}
    }
    fun open(){
        if(socket!=null)return
        lock=runCatching{wifi?.createMulticastLock("govorun")?.apply{setReferenceCounted(false);acquire()}}.getOrNull()
        Thread({
            runCatching {
                val server=ServerSocket(0,96)
                socket=server
                if(closed.get()){server.close();return@Thread}
                val info=NsdServiceInfo().apply{
                    serviceName="Gov-"+randomId().take(12);serviceType=type;port=server.localPort
                    setAttribute("k",identity.id)
                }
                main.post {
                    if (closed.get()) return@post
                    runCatching { nsd.registerService(info,NsdManager.PROTOCOL_DNS_SD,reg) }
                    runCatching { nsd.discoverServices(type,NsdManager.PROTOCOL_DNS_SD,scan) }
                    ready()
                }
                while(!closed.get()){
                    val client=server.accept()
                    try {inbox.execute{read(client)}}catch(e:RejectedExecutionException){client.close()}
                }
            }.onFailure { if(!closed.get())main.post{issue("Не удалось запустить локальную связь. Проверьте Wi-Fi.")} }
        },"govorun-listener").start()
    }
    private fun read(client:Socket){
        runCatching {
            client.use { s ->
                require(wifiNetworkFor(s.inetAddress)!=null)
                s.soTimeout=8000
                val challenge=ByteArray(16).also(secure::nextBytes)
                s.getOutputStream().write(challenge)
                val input=DataInputStream(s.getInputStream())
                val len=input.readInt()
                require(len in 204..8_388_608)
                val sender=ByteArray(175).also(input::readFully).decodeToString()
                val payload=identity.decrypt(sender,ByteArray(len-175).also(input::readFully))
                require(payload.startsWith(challenge.url()+"|"))
                val raw = payload.substringAfter('|')
                val returnPort = runCatching { JSONObject(raw).optInt("returnPort") }.getOrDefault(0)
                val remote = s.inetAddress
                main.post {
                    if (closed.get()) return@post
                    if (returnPort in 1..65535) {
                        endpoints[sender] = InetSocketAddress(remote, returnPort)
                        live.seen(sender,SystemClock.elapsedRealtime())
                        if(confirmed.add(sender)) presence(sender, true)
                        if(runCatching{JSONObject(raw).optString("type")}.getOrNull()=="probe") {
                            send(sender,"""{"type":"pong","room":""}""") {}
                            return@post
                        }
                    }
                    message(sender, raw)
                }
                s.getOutputStream().write(1)
            }
        }
    }
    private fun forget(peer:String) {
        live.forget(peer)
        endpoints.remove(peer)
        if (confirmed.remove(peer)) presence(peer,false)
    }
    fun networkChanged(address:String,contacts:List<String>) {
        if(localAddress!=null && address!=localAddress) endpoints.keys.toList().forEach(::forget)
        localAddress=address
        known=contacts.toSet()
        val entry=wifiAddresses().firstOrNull{it.second.address is Inet4Address}
        radio.refresh(address,entry?.first,entry?.second?.address,known)
        val now=SystemClock.elapsedRealtime()
        live.expired(now).forEach(::forget)
        live.probes(now).forEach{send(it,"""{"type":"probe","room":""}"""){}}
        if(now>=rescanAt && known.any{it !in confirmed} && !closed.get()) {
            rescanAt=now+15000
            runCatching{nsd.stopServiceDiscovery(scan)}
            main.postDelayed({if(!closed.get())runCatching{nsd.discoverServices(type,NsdManager.PROTOCOL_DNS_SD,scan)}},500)
        }
    }
    private var rescanAt=SystemClock.elapsedRealtime()+15000L
    private fun candidate(peer:String,addr:InetSocketAddress) {
        if (peer in confirmed && endpoints[peer]==addr) return
        if (endpoints[peer]!=addr) forget(peer)
        endpoints[peer]=addr
        send(peer,"""{"type":"probe","room":""}""") {}
    }
    fun hasRoute(peer: String): Boolean = peer in confirmed

    private fun wifiAddresses() = connectivity.allNetworks
        .filter { connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        .flatMap { network ->
            connectivity.getLinkProperties(network)?.linkAddresses.orEmpty().map { network to it }
        }

    private fun wifiNetworkFor(address: InetAddress): Network? = wifiAddresses().firstOrNull { (_, link) ->
        val prefix = link.prefixLength
        if (link.address is Inet4Address && address is Inet4Address) {
            prefix > 0 && (addressInt(link.address.address) ushr (32 - prefix)) ==
                (addressInt(address.address) ushr (32 - prefix))
        } else link.address is Inet6Address && address is Inet6Address && address.isLinkLocalAddress
    }?.first

    fun inviteAddress(): String {
        val port = socket?.localPort ?: return ""
        val endpoint = wifiAddresses().firstOrNull { it.second.address is Inet4Address } ?: return ""
        val address = endpoint.second.address.hostAddress ?: return ""
        return "$address:$port"
    }

    fun rememberInvite(peer: String, address: String) {
        val endpoint = localInviteAddress(address) ?: return
        if (wifiNetworkFor(endpoint.address) != null) {
            candidate(peer,endpoint)
        }
    }

    private fun localInviteAddress(address: String): InetSocketAddress? {
        val port = address.substringAfter(':', "").toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val octets = address.substringBefore(':').split('.').map {
            it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return null
        }
        if (octets.size != 4) return null
        if (octets[0] != 10 && !(octets[0] == 192 && octets[1] == 168) &&
            !(octets[0] == 172 && octets[1] in 16..31) && !(octets[0] == 169 && octets[1] == 254)) return null
        return InetSocketAddress(InetAddress.getByAddress(octets.map(Int::toByte).toByteArray()), port)
    }

    private fun addressInt(bytes: ByteArray) = bytes.fold(0) { value, part -> (value shl 8) or (part.toInt() and 255) }

    fun send(peer: String, payload: String, fallback: () -> Unit): Boolean {
        if (closed.get()) return false
        val addr = endpoints[peer] ?: return false
        val announced = JSONObject(payload).put("returnPort", socket?.localPort ?: 0).toString()
        outgoing[peer.hashCode().and(7)].execute {
            runCatching {
                val wifiNetwork = wifiNetworkFor(addr.address)
                requireNotNull(wifiNetwork).socketFactory.createSocket().use { s ->
                    s.soTimeout=3500;s.connect(addr,1300)
                    val input=DataInputStream(s.getInputStream())
                    val nonce=ByteArray(16).also(input::readFully)
                    val bytes=identity.encrypt(peer,nonce.url()+"|"+announced)
                    val out=DataOutputStream(s.getOutputStream())
                    out.writeInt(175+bytes.size);out.write(identity.id.toByteArray());out.write(bytes);out.flush()
                    check(input.read()==1)
                }
            }.onFailure {
                main.post {
                    if (!closed.get()) {
                        if (peer !in confirmed) endpoints.remove(peer,addr)
                        fallback()
                    }
                }
            }
        }
        return true
    }
    fun close(){
        if(!closed.compareAndSet(false,true))return
        runCatching{nsd.stopServiceDiscovery(scan)};runCatching{nsd.unregisterService(reg)}
        runCatching{socket?.close()};runCatching{lock?.release()}
        radio.close()
        inbox.shutdownNow();outgoing.forEach{it.shutdownNow()}
    }
}
