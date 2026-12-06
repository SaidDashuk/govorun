package ru.govorun.intercom

import android.content.Context
import android.net.nsd.*
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.net.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

// Bonjour only announces the public device key. Every envelope is bound to a fresh
// challenge chosen by the recipient. TCP connections carry one length-prefixed frame.
internal class Lan(
    context:Context, val identity:Identity, val presence:(String,Boolean)->Unit,
    val message:(String,String)->Unit,val issue:(String)->Unit
) {
    private val nsd=context.getSystemService(NsdManager::class.java)
    private val wifi=context.applicationContext.getSystemService(WifiManager::class.java)
    private val main=Handler(Looper.getMainLooper())
    private val inbox=ThreadPoolExecutor(2,12,15,TimeUnit.SECONDS,ArrayBlockingQueue(96))
    private val outgoing=Array(8){Executors.newSingleThreadExecutor()}
    private val endpoints=ConcurrentHashMap<String,InetSocketAddress>()
    private val keys=mutableMapOf<String,String>()
    private val todo=ArrayDeque<NsdServiceInfo>()
    private var resolving=false
    private val closed=AtomicBoolean(false)
    private var socket:ServerSocket?=null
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
            if(peer !in keys.values){endpoints.remove(peer);presence(peer,false)}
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
                val host=n.host
                if(peer.length==175&&peer!=identity.id&&host!=null&&n.port>0){
                    keys[n.serviceName]=peer
                    endpoints[peer]=InetSocketAddress(host,n.port)
                    presence(peer,true)
                }
                resolving=false;resolve()
            }}
        }) }.onFailure{resolving=false;main.post{resolve()}}
    }
    fun open(){
        if(socket!=null)return
        lock=wifi?.createMulticastLock("govorun")?.apply{setReferenceCounted(false);acquire()}
        Thread({
            runCatching {
                val server=ServerSocket(0,96)
                socket=server
                if(closed.get()){server.close();return@Thread}
                val info=NsdServiceInfo().apply{
                    serviceName="Gov-"+randomId().take(12);serviceType=type;port=server.localPort
                    setAttribute("k",identity.id)
                }
                nsd.registerService(info,NsdManager.PROTOCOL_DNS_SD,reg)
                nsd.discoverServices(type,NsdManager.PROTOCOL_DNS_SD,scan)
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
                s.soTimeout=8000
                val challenge=ByteArray(16).also(secure::nextBytes)
                s.getOutputStream().write(challenge)
                val input=DataInputStream(s.getInputStream())
                val len=input.readInt()
                require(len in 204..8_388_608)
                val sender=ByteArray(175).also(input::readFully).decodeToString()
                val payload=identity.decrypt(sender,ByteArray(len-175).also(input::readFully))
                require(payload.startsWith(challenge.url()+"|"))
                main.post{if(!closed.get())message(sender,payload.substringAfter('|'))}
                s.getOutputStream().write(1)
            }
        }
    }
    fun send(peer:String,payload:String){
        if(closed.get())return
        val addr=endpoints[peer]?:return
        outgoing[peer.hashCode().and(7)].execute {
            runCatching {
                Socket().use { s ->
                    s.soTimeout=9000;s.connect(addr,4000)
                    val input=DataInputStream(s.getInputStream())
                    val nonce=ByteArray(16).also(input::readFully)
                    val bytes=identity.encrypt(peer,nonce.url()+"|"+payload)
                    val out=DataOutputStream(s.getOutputStream())
                    out.writeInt(175+bytes.size);out.write(identity.id.toByteArray());out.write(bytes);out.flush()
                    check(input.read()==1)
                }
            }.onFailure { main.post{ if(!closed.get()&&endpoints[peer]==addr)issue("Нет подтверждения от устройства. Проверьте Wi-Fi и повторите синхронизацию.") } }
        }
    }
    fun close(){
        if(!closed.compareAndSet(false,true))return
        runCatching{nsd.stopServiceDiscovery(scan)};runCatching{nsd.unregisterService(reg)}
        runCatching{socket?.close()};runCatching{lock?.release()}
        inbox.shutdownNow();outgoing.forEach{it.shutdownNow()}
    }
}
