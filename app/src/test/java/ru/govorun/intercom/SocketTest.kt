package ru.govorun.intercom

import java.net.*
import org.junit.Test
import org.junit.Assume.assumeTrue

// Loopback only. This verifies the number of packets and ciphertext copies, not RF capacity.
class SocketTest {
    private val host=InetAddress.getByName("127.0.0.1")
    private val group=InetAddress.getByName("239.255.71.83")
    private val adapter=NetworkInterface.getByInetAddress(host)
    private val call="abc-def-01234567890123"
    private val key=RadioCipher("socket test, new key per production call")
    private fun read(socket:DatagramSocket,seq:Int) {
        val datagram=DatagramPacket(ByteArray(1500),1500)
        socket.soTimeout=1200
        socket.receive(datagram)
        val (counter,frame)=key.open(call,datagram.data.copyOf(datagram.length))
        check(counter==seq && frame.size in 1..1275)
    }
    @Test fun deliversEachEncryptedFrameDirectlyFromTheFirstFrameToEveryReachableListener(){
        val encoder=voiceEncoder()
        val packet=ByteArray(1200)
        for(size in listOf(2,5,10,30,50,100)) {
            val listeners=mutableListOf<DatagramSocket>()
            DatagramSocket(0,host).use { sender->
                try {
                    repeat(size-1){listeners+=DatagramSocket(0,host)}
                    val endpoints=listeners.mapIndexed { i,socket -> i.toString() to InetSocketAddress(host,socket.localPort) }.toMap()
                    val peers=setOf("offline")+endpoints.keys
                    repeat(5){seq->
                        val n=encoder.encode(ShortArray(320),0,320,packet,0,packet.size)
                        val bytes=key.seal(call,seq,packet.copyOf(n))
                        check(sendVoiceDatagrams(sender,bytes,peers,endpoints::get))
                        listeners.forEach{read(it,seq)}
                    }
                } finally {listeners.forEach{it.close()}}
            }
        }
    }

    @Test fun oneLocalMulticastReachesNinetyNineSockets(){
        assumeTrue(System.getenv("GOVORUN_MULTICAST_TEST")=="1")
        val listeners=mutableListOf<MulticastSocket>()
        try {
            MulticastSocket(0).use { sender->
                sender.networkInterface=adapter;sender.timeToLive=0
                val port=DatagramSocket(0).use{it.localPort}
                val destination=InetSocketAddress(group,port)
                repeat(99) {
                    val listener=MulticastSocket(null)
                    listeners+=listener
                    listener.reuseAddress=true
                    listener.bind(InetSocketAddress(port))
                    listener.joinGroup(destination,adapter)
                }
                val buf=ByteArray(1200)
                val encoder=voiceEncoder()
                repeat(10){i->
                    val n=encoder.encode(ShortArray(320),0,320,buf,0,buf.size)
                    val data=key.seal(call,i,buf.copyOf(n)).apply { this[0]=3 }
                    sender.send(DatagramPacket(data,data.size,destination))
                    listeners.forEach{read(it,i)}
                }
            }
        }finally{listeners.forEach{it.close()}}
    }
}
