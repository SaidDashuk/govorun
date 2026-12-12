package ru.govorun.intercom

import android.net.LinkAddress
import android.net.Network
import android.os.SystemClock
import java.io.IOException
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class RadioSocket(private val identity:Identity,
    private val remote:(String)->InetAddress?,
    private val announce:(String,InetSocketAddress)->Unit,
    private val packet:(String,ByteArray,InetAddress)->Unit) {
    private val group=InetAddress.getByName("239.255.71.83")
    private val port=45733
    // A receive thread can already hold a packet when a permission or network change closes the radio.
    private val work=ThreadPoolExecutor(1,1,0L,TimeUnit.SECONDS,LinkedBlockingQueue(),ThreadPoolExecutor.DiscardPolicy())
    @Volatile private var udp:MulticastSocket?=null
    @Volatile private var networkKey=""
    @Volatile var joined=false
        private set
    private var next=0L
    private val last=mutableMapOf<String,Pair<String,Long>>()
    @Synchronized fun requestAnnouncement(){next=0}
    @Synchronized fun refresh(address:String,network:Network?,link:LinkAddress?,contacts:Set<String>,missing:Boolean) {
        val host=link?.address
        known=contacts
        val key=if(network==null || host==null || address.isEmpty()) "" else "$network/$address"
        val now=SystemClock.elapsedRealtime()
        if(key==networkKey && now<next)return
        next=now+10000+kotlin.random.Random.nextLong(-900,901)
        if(key!=networkKey){
            networkKey=key
            udp?.close()
            udp=null
            joined=false
        }
        if(key.isEmpty() || network==null || host==null)return
        work.execute {
            if(key!=networkKey)return@execute
            runCatching {
                if(udp==null) {
                    val s=MulticastSocket(null)
                    try {
                        s.reuseAddress=true
                        runCatching { s.broadcast=true }
                        s.bind(InetSocketAddress(port))
                        try {network.bindSocket(s)} catch(e:SocketException){
                            DeviceReports.event("network.open.failed",2,DeviceReports.systemError(e),DeviceReports.category(e),sample=true,cause=e)
                            throw e
                        }
                        // Group discovery is optional. Its socket options must not prevent direct audio.
                        val member=runCatching {
                            val nic=requireNotNull(NetworkInterface.getByInetAddress(host))
                            s.networkInterface=nic
                            s.timeToLive=1
                            s.joinGroup(InetSocketAddress(group,port),nic)
                        }.onFailure{DeviceReports.event("udp.join.failed",error=DeviceReports.category(it),sample=true)}.isSuccess
                        synchronized(this) {
                            if(key!=networkKey){s.close();return@execute}
                            joined=member
                            udp=s
                        }
                        Thread({listen(s)},"govorun-udp").start()
                        DeviceReports.event("udp.ready",if(joined)1 else 0)
                        Diagnostics.event("lan.udp.ready multicast=$joined")
                    } catch(e:Exception){s.close();throw e}
                }
                val info="GV3|"+identity.id+"|"+address.substringAfter(':')+"|"+randomId()
                val data=(info+"|"+identity.signature(info)).toByteArray()
                val targets=mutableListOf(group)
                if(missing && host is Inet4Address && link.prefixLength in 1..30){
                    val ip=ByteBuffer.wrap(host.address).int
                    val broadcast=ip or (-1 ushr link.prefixLength)
                    targets.add(InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(broadcast).array()))
                }
                for((index,target) in targets.withIndex())runCatching {
                    val socket=udp ?:return@execute
                    socket.send(DatagramPacket(data,data.size,target,port))
                    DeviceReports.event("udp.announce.sent",index,sample=true)
                }.onFailure{DeviceReports.event("udp.announce.failed",index,DeviceReports.systemError(it),DeviceReports.category(it),sample=true,cause=it)}
            }.onFailure { DeviceReports.event("udp.announce.failed",error=DeviceReports.category(it),sample=true);Diagnostics.event("lan.announce.failed",it) }
        }
    }
    @Volatile private var known=emptySet<String>()
    private fun listen(s:MulticastSocket) {
        val buf=ByteArray(1500)
        while(!s.isClosed) {
            val pkt=DatagramPacket(buf,buf.size)
            try { s.receive(pkt) } catch(_:Exception){break}
            if(udp!==s || pkt.length<4)continue
            val data=buf.copyOf(pkt.length)
            if(data[0].toInt()==71 && data.size<550) {
                val a=data.decodeToString().split('|')
                if(a.size!=5 || a[0]!="GV3" || a[1] !in known)continue
                val p=a[2].toIntOrNull()?.takeIf{it in 1..65535} ?:continue
                work.execute {
                    val now=SystemClock.elapsedRealtime()
                    val seen=last[a[1]]
                    if(udp!==s || seen?.first==a[3] || (seen!=null && now-seen.second<1000))return@execute
                    if(identity.check(a[1],a.take(4).joinToString("|"),a[4])){
                        DeviceReports.event("udp.beacon.valid",sample=true)
                        last[a[1]]=a[3] to now
                        announce(a[1],InetSocketAddress(pkt.address,p))
                    } else DeviceReports.event("udp.beacon.rejected",error="auth",sample=true)
                }
            } else RadioCipher.id(data)?.let{packet(it,data,pkt.address)}
        }
    }
    fun transmit(frame:ByteArray,peers:Set<String>) {
        val s=udp ?:throw SocketException("Wi-Fi unavailable")
        val sent = sendVoiceDatagrams(s,frame,peers) { peer -> remote(peer)?.let { InetSocketAddress(it,port) } }
        if(!sent)throw SocketException("No reachable peers")
    }
    @Synchronized fun close() {networkKey="";udp?.close();udp=null;joined=false;work.shutdownNow()}
}

/** Reuse the sealed frame for every recipient. An offline peer must not silence the other listeners. */
internal fun sendVoiceDatagrams(socket: DatagramSocket, frame: ByteArray, peers: Set<String>,
                                destination: (String) -> InetSocketAddress?): Boolean {
    var sent = false
    for (peer in peers) {
        val address = destination(peer) ?: continue
        try {
            socket.send(DatagramPacket(frame, frame.size, address))
            sent = true
        } catch (_: IOException) {
            // The caller handles the case where every destination failed.
        }
    }
    return sent
}
