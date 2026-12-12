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
    private val hints=context.applicationContext.getSharedPreferences("wifi-routes",0)
    private var nextCachedProbe=0L
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val nsd=context.getSystemService(NsdManager::class.java)
    private val wifi=context.applicationContext.getSystemService(WifiManager::class.java)
    private val main=Handler(Looper.getMainLooper())
    private val mainExecutor=context.mainExecutor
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
    fun transmit(frame:ByteArray,peers:Set<String>)=radio.transmit(frame,peers)
    fun matches(peer:String,ip:InetAddress)=endpoints[peer]?.address==ip
    private var localAddress:String?=null
    private val keys=mutableMapOf<String,String>()
    private val todo=ArrayDeque<NsdServiceInfo>()
    private var resolving=false
    private val closed=AtomicBoolean(false)
    @Volatile private var socket:ServerSocket?=null
    private var lock:WifiManager.MulticastLock?=null
    private val type="_govorun._tcp."
    private var service:NsdServiceInfo?=null
    private val publication=DiscoveryAttempt()
    private val search=DiscoveryAttempt()
    private var reg:NsdManager.RegistrationListener?=null
    private var scan:NsdManager.DiscoveryListener?=null
    val discoveryCode:Int get()=when{
        search.error==7 || publication.error==7->7
        search.error!=0->search.error
        else->publication.error
    }
    private fun failed(attempt:DiscoveryAttempt,code:Int,stage:String) {
        attempt.failed(code,SystemClock.elapsedRealtime())
        DeviceReports.event(stage,code,error=if(code==7)"permission" else "state",sample=true)
        Diagnostics.event(stage+" code="+code)
        ready()
    }
    fun retry() {
        search.retry();publication.retry();startDiscovery()
    }
    fun requestStatus(){
        nextCachedProbe=0
        radio.requestAnnouncement()
        if(discoveryCode!=7)retry()
    }
    fun snapshot(){
        DeviceReports.event("network.state",if(wifiAddresses().isEmpty())0 else 1,if(multicast)1 else 0)
        DeviceReports.event("tcp.listen",if(socket?.isBound==true)1 else 0)
        for((operation,attempt) in listOf("discovery" to search,"publish" to publication)) {
            if(attempt.error!=0)DeviceReports.event("nsd."+operation+".failed",attempt.error,error=if(attempt.error==7)"permission" else "state")
            else if(attempt.running)DeviceReports.event("nsd."+operation+if(attempt.ready)".ok" else ".start")
        }
        DeviceReports.event("snapshot.known",known.size,confirmed.count{it in known})
    }
    private var discoveryNetwork:Network?=null
    private fun startDiscovery(){
        val info=service ?:return
        if(closed.get())return
        val physical=wifiAddresses().firstOrNull { it.second.address is Inet4Address }?.first
        if (physical!=discoveryNetwork) {
            val oldScan=scan; val oldReg=reg
            scan=null;reg=null;todo.clear();keys.clear()
            oldScan?.let { runCatching { nsd.stopServiceDiscovery(it) } }
            oldReg?.let { runCatching { nsd.unregisterService(it) } }
            search.stopped();publication.stopped();search.retry();publication.retry()
            discoveryNetwork=physical
        }
        if(physical==null || discoveryCode==7 || (publication.running && search.running))return
        val now=SystemClock.elapsedRealtime()
        val scopeToWifi = android.os.Build.VERSION.SDK_INT >= 33 &&
            android.os.ext.SdkExtensions.getExtensionVersion(android.os.Build.VERSION_CODES.TIRAMISU) >= 3
        if(publication.begin(now)) {
            DeviceReports.event("nsd.publish.start")
            val listener=registration();reg=listener
            runCatching{
                if(scopeToWifi) info.network=physical
                nsd.registerService(info,NsdManager.PROTOCOL_DNS_SD,listener)
            }.onFailure{
                reg=null;DeviceReports.event("nsd.publish.failed",-1,error=DeviceReports.category(it),sample=true,cause=it)
                failed(publication,if(it is SecurityException)7 else -1,"nsd.publish.failed")
            }
        }
        if(discoveryCode!=7 && search.begin(now)) {
            DeviceReports.event("nsd.discovery.start")
            val listener=discovery();scan=listener
            runCatching{
                if(scopeToWifi)
                    nsd.discoverServices(type,NsdManager.PROTOCOL_DNS_SD,physical,mainExecutor,listener)
                else nsd.discoverServices(type,NsdManager.PROTOCOL_DNS_SD,listener)
            }.onFailure{
                scan=null;DeviceReports.event("nsd.discovery.failed",-1,error=DeviceReports.category(it),sample=true,cause=it)
                failed(search,if(it is SecurityException)7 else -1,"nsd.discovery.failed")
            }
        }
    }
    private fun registration():NsdManager.RegistrationListener=object:NsdManager.RegistrationListener {
        override fun onServiceRegistered(info:NsdServiceInfo){main.post{if(!closed.get() && reg===this){publication.started();DeviceReports.event("nsd.publish.ok");ready()}}}
        override fun onServiceUnregistered(info:NsdServiceInfo){main.post{if(reg===this){reg=null;publication.stopped()}}}
        override fun onRegistrationFailed(info:NsdServiceInfo,code:Int){main.post{ if(!closed.get() && reg===this){reg=null;runCatching{nsd.unregisterService(this)};failed(publication,code,"nsd.publish.failed")} }}
        override fun onUnregistrationFailed(info:NsdServiceInfo,code:Int){}
    }
    private fun discovery():NsdManager.DiscoveryListener=object:NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(t:String){main.post{if(!closed.get() && scan===this){search.started();DeviceReports.event("nsd.discovery.ok");ready()}}}
        override fun onDiscoveryStopped(t:String){main.post{if(scan===this){scan=null;search.stopped();if(!closed.get())DeviceReports.event("nsd.discovery.stop")}}}
        override fun onStartDiscoveryFailed(t:String,c:Int){main.post {if(!closed.get() && scan===this){scan=null;runCatching{nsd.stopServiceDiscovery(this)};failed(search,c,"nsd.discovery.failed")}}}
        override fun onStopDiscoveryFailed(t:String,c:Int){}
        override fun onServiceFound(info:NsdServiceInfo){main.post {if(!closed.get() && scan===this){DeviceReports.event("nsd.service.found",sample=true);todo.addLast(info);resolve()}}}
        override fun onServiceLost(info:NsdServiceInfo){main.post {
            if(closed.get() || scan!==this)return@post
            DeviceReports.event("nsd.service.lost",sample=true)
            val peer=keys.remove(info.serviceName)?:return@post
            if(peer !in keys.values && peer !in confirmed) forget(peer)
        }}
    }
    @Suppress("DEPRECATION")
    private fun resolve(){
        if(resolving||todo.isEmpty()||closed.get())return
        resolving=true
        val network=discoveryNetwork
        val next=todo.removeFirst()
        runCatching { nsd.resolveService(next,object:NsdManager.ResolveListener{
            override fun onResolveFailed(n:NsdServiceInfo,c:Int){main.post{if(!closed.get()){DeviceReports.event("nsd.resolve.failed",c,sample=true);resolving=false;resolve()}}}
            override fun onServiceResolved(n:NsdServiceInfo){main.post {
                if(closed.get())return@post
                if(network!=discoveryNetwork){resolving=false;resolve();return@post}
                val peer=n.attributes["k"]?.decodeToString().orEmpty()
                val host=if (android.os.Build.VERSION.SDK_INT >= 34) {
                    n.hostAddresses.firstOrNull { it is Inet4Address } ?: n.hostAddresses.firstOrNull()
                } else n.host
                if(peer.length==175&&peer!=identity.id&&host!=null&&n.port>0 && wifiNetworkFor(host)!=null){
                    DeviceReports.event("nsd.resolve.ok",sample=true)
                    keys[n.serviceName]=peer
                    candidate(peer,InetSocketAddress(host,n.port))
                } else if(peer!=identity.id)DeviceReports.event("nsd.resolve.filtered",sample=true)
                resolving=false;resolve()
            }}
        }) }.onFailure{DeviceReports.event("nsd.resolve.failed",error=DeviceReports.category(it),sample=true);resolving=false;main.post{resolve()}}
    }
    fun open(){
        if(socket!=null)return
        lock=runCatching{wifi?.createMulticastLock("govorun")?.apply{setReferenceCounted(false);acquire()}}.getOrNull()
        Thread({
            runCatching {
                val previousPort=hints.getInt("listener",0)
                val server=if(previousPort in 1024..65535)
                    runCatching{ServerSocket(previousPort,96)}.getOrElse{ServerSocket(0,96)}
                    else ServerSocket(0,96)
                hints.edit().putInt("listener",server.localPort).apply()
                socket=server
                if(closed.get()){server.close();return@Thread}
                val info=NsdServiceInfo().apply{
                    serviceName="Gov-"+randomId().take(12);serviceType=type;port=server.localPort
                    setAttribute("k",identity.id)
                }
                main.post {
                    if (closed.get()) return@post
                    service=info
                    DeviceReports.event("tcp.listen",1)
                    startDiscovery()
                    ready()
                }
                while(!closed.get()){
                    val client=server.accept()
                    try {inbox.execute{read(client)}}catch(e:RejectedExecutionException){client.close()}
                }
            }.onFailure { error ->
                main.post {
                    if (!closed.get()) {
                        DeviceReports.event("network.open.failed",error=DeviceReports.category(error),cause=error)
                        issue("Не удалось запустить локальную связь. Проверьте Wi-Fi.")
                    }
                }
            }
        },"govorun-listener").start()
    }
    private fun read(client:Socket){
        runCatching {
            client.use { s ->
                require(wifiNetworkFor(s.inetAddress)!=null)
                s.soTimeout=8000
                val challenge=randomBytes(16)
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
                        DeviceReports.event("tcp.verified",sample=true)
                        endpoints[sender] = InetSocketAddress(remote, returnPort)
                        if(sender in known && remote is Inet4Address){
                            val hint="${remote.hostAddress}:$returnPort"
                            if(hints.getString(sender,null)!=hint)hints.edit().putString(sender,hint).apply()
                        }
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
        }.onFailure{if(!closed.get())DeviceReports.event("tcp.receive.failed",error=DeviceReports.category(it),sample=true)}
    }
    private fun forget(peer:String) {
        live.forget(peer)
        endpoints.remove(peer)
        if (confirmed.remove(peer)) presence(peer,false)
    }
    fun networkChanged(address:String,contacts:List<String>) {
        if(address!=localAddress) {
            if(localAddress!=null)endpoints.keys.toList().forEach(::forget)
            nextCachedProbe=0
            DeviceReports.event("network.changed",if(address.isEmpty())0 else 1)
        }
        localAddress=address
        known=contacts.toSet()
        val entry=wifiAddresses().firstOrNull{it.second.address is Inet4Address}
        radio.refresh(address,entry?.first,entry?.second,known,known.any{it !in confirmed})
        val now=SystemClock.elapsedRealtime()
        if(address.isNotEmpty() && now>=nextCachedProbe) {
            nextCachedProbe=now+60000
            for(peer in known)if(peer !in confirmed && !endpoints.containsKey(peer)){
                hints.getString(peer,null)?.let{rememberInvite(peer,it)}
            }
        }
        live.expired(now).forEach(::forget)
        live.probes(now).forEach{send(it,"""{"type":"probe","room":""}"""){}}
        startDiscovery()
    }
    private fun candidate(peer:String,addr:InetSocketAddress) {
        if (peer in confirmed && endpoints[peer]==addr) return
        if (endpoints[peer]!=addr) forget(peer)
        endpoints[peer]=addr
        DeviceReports.event("tcp.probe",sample=true)
        send(peer,"""{"type":"probe","room":""}""") {}
    }
    fun hasRoute(peer: String): Boolean = peer in confirmed

    private fun wifiAddresses():List<Pair<Network,android.net.LinkAddress>> {
        val active=connectivity.activeNetwork
        return connectivity.allNetworks.filter { network ->
            val caps=connectivity.getNetworkCapabilities(network)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }.sortedBy { if(it==active)0 else 1 }.flatMap { network ->
            connectivity.getLinkProperties(network)?.linkAddresses.orEmpty().map { network to it }
        }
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

    fun probeAdmin(peer:String,hint:String){if(endpoints[peer]==null)rememberInvite(peer,hint)}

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
                DeviceReports.event("tcp.connect.failed",error=DeviceReports.category(it),sample=true)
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
        scan?.let{runCatching{nsd.stopServiceDiscovery(it)}};reg?.let{runCatching{nsd.unregisterService(it)}}
        runCatching{socket?.close()};runCatching{lock?.release()}
        radio.close()
        inbox.shutdownNow();outgoing.forEach{it.shutdownNow()}
    }
}
