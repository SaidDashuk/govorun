package ru.govorun.intercom

import android.net.LinkAddress
import android.net.Network
import android.os.SystemClock
import java.net.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// GVR3: delivery hint, length, ASCII call token, counter (big endian), Opus + AES-GCM tag.
// The delivery hint may change when the same ciphertext is retransmitted directly.
internal class RadioCipher(secret:String) {
    private val key=SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()),"AES")
    private fun crypt(mode:Int,index:Int,header:ByteArray,data:ByteArray):ByteArray {
        val nonce=ByteBuffer.allocate(12).putLong(0).putInt(index).array()
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode,key,GCMParameterSpec(128,nonce))
        cipher.updateAAD(header)
        return cipher.doFinal(data)
    }
    fun seal(id:String,index:Int,data:ByteArray):ByteArray {
        val header=byteArrayOf(id.length.toByte())+id.toByteArray()+ByteBuffer.allocate(4).putInt(index).array()
        return byteArrayOf(3)+header+crypt(Cipher.ENCRYPT_MODE,index,header,data)
    }
    fun open(id:String,data:ByteArray):Pair<Int,ByteArray> {
        require(id(data)==id)
        val pos=2+id.length
        val index=ByteBuffer.wrap(data,pos,4).int
        require(index>=0)
        return index to crypt(Cipher.DECRYPT_MODE,index,data.copyOfRange(1,pos+4),data.copyOfRange(pos+4,data.size))
    }
    companion object {
        fun id(bytes:ByteArray):String? {
            if(bytes.size !in 24..1400 || bytes[0].toInt() !in 3..4)return null
            val n=bytes[1].toInt()
            if(n !in 1..64 || bytes.size<=22+n)return null
            return String(bytes,2,n,Charsets.US_ASCII)
        }
    }
}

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
                    val nic=requireNotNull(NetworkInterface.getByInetAddress(host))
                    val s=MulticastSocket(null)
                    try {
                        s.reuseAddress=true
                        s.broadcast=true
                        s.bind(InetSocketAddress(port))
                        try {network.bindSocket(s)} catch(e:SocketException){
                            DeviceReports.event("network.open.failed",2,DeviceReports.systemError(e),DeviceReports.category(e),sample=true,cause=e)
                            throw e
                        }
                        s.networkInterface=nic
                        s.timeToLive=1
                        val member=runCatching{s.joinGroup(InetSocketAddress(group,port),nic)}.onFailure{DeviceReports.event("udp.join.failed",error=DeviceReports.category(it),sample=true)}.isSuccess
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
    fun transmit(frame:ByteArray,peers:Set<String>,fallback:Set<String>) {
        val s=udp ?:throw SocketException("Wi-Fi unavailable")
        val multi=peers.size>1 && joined && runCatching {
            s.send(DatagramPacket(frame,frame.size,group,port))
        }.isSuccess
        val targets=if(multi)fallback else peers
        if(targets.isEmpty())return
        val single=frame.copyOf().apply{this[0]=4}
        var sent=multi
        for(peer in targets) {
            val ip=remote(peer) ?:continue
            if(runCatching {s.send(DatagramPacket(single,single.size,ip,port))}.isSuccess)sent=true
        }
        if(!sent)throw SocketException("No reachable peers")
    }
    @Synchronized fun close() {networkKey="";udp?.close();udp=null;joined=false;work.shutdownNow()}
}
