package ru.govorun.intercom

import android.os.Handler
import android.os.Looper
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.webrtc.PeerConnection
import ru.govorun.core.*

internal class RelayLink(
    private val identity: Identity,
    private val routes: (Set<String>) -> Unit,
    private val directory: (String,String,Map<String,String>) -> Unit,
    private val media: (MediaConfig?) -> Unit,
    private val receive: (String,String) -> Unit,
) {
    private data class Config(val origin:String="",val contacts:List<String> = emptyList(),val state:String="{}",val lan:String="")
    private val main=Handler(Looper.getMainLooper())
    private val worker=Executors.newSingleThreadScheduledExecutor()
    private val normal=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(3,TimeUnit.SECONDS).readTimeout(6,TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).build()
    @Volatile private var config=Config()
    @Volatile private var stopped=false
    @Volatile var connected=false
        private set
    @Volatile var pushed=false
        private set
    @Volatile var latency=0L
        private set
    @Volatile var iceServers:List<PeerConnection.IceServer> = emptyList()
        private set
    private var wire=RelayWire("")
    private var token=""
    private var http=normal
    private var reported=emptySet<String>()
    private var socket:WebSocket?=null
    private var gateway=""
    private var lastPong=0L
    private var pingAt=0L
    private var reconnectAt=0L
    private var socketFails=0

    init {worker.scheduleWithFixedDelay({runCatching{exchange()}},0,150,TimeUnit.MILLISECONDS)}

    fun configure(origin:String,contacts:List<String>,state:String,lan:String) {
        config=Config(origin,contacts,state,lan)
    }

    private fun work(action:()->Unit) {
        if (!stopped) runCatching {worker.execute { if (!stopped) action() }}
    }
    fun send(peer:String,payload:String) {
        val origin=config.origin
        if (origin.isBlank()) return
        work {
            if (config.origin!=origin || wire.address!=origin) return@work
            val id=randomId()
            val now=System.currentTimeMillis()
            val body=runCatching{identity.encrypt(peer,"relay/1|$id|$now|$payload").url()}.getOrNull() ?: return@work
            wire.enqueue(peer,id,payload,body,now)
        }
    }
    private fun notifyUi(origin:String,action:()->Unit) {
        main.post { if (!stopped && config.origin==origin) action() }
    }
    private fun update(peers:Set<String>,ok:Boolean) {
        val changed=peers!=reported || connected!=ok
        reported=peers
        connected=ok
        if(changed) notifyUi(wire.address){routes(peers)}
    }
    private fun ice(config:IceConfig) {
        iceServers=config.urls.filter { it.startsWith("stun:") || it.startsWith("turn:") || it.startsWith("turns:") }.take(8).map {
            PeerConnection.IceServer.builder(it).setUsername(config.user).setPassword(config.credential).createIceServer()
        }
    }
    private fun closeEvents(failed:Boolean) {
        socket?.cancel()
        socket=null
        gateway=""
        if(failed) {
            reconnectAt=System.currentTimeMillis()+(5000L shl socketFails.coerceAtMost(4))
            socketFails++
            if(pushed) wire.signal()
        }
        pushed=false
    }
    private fun ticket(reply:RelayReply) {
        if (!reply.gateway.startsWith("wss://") || reply.ticket.isEmpty()) {
            if(socket!=null) closeEvents(false)
            return
        }
        val now=System.currentTimeMillis()
        if(now<reconnectAt) return
        if(gateway!=reply.gateway) closeEvents(false)
        if(socket==null) {
            gateway=reply.gateway
            lastPong=now
            pingAt=now+20000
            val request=Request.Builder().url(gateway).build()
            val client=if (request.url.host==java.net.URI(wire.address).host) http else normal
            socket=client.newWebSocket(request,object:WebSocketListener(){
                override fun onMessage(webSocket:WebSocket,text:String)=work {
                    if(socket!==webSocket) return@work
                    lastPong=System.currentTimeMillis()
                    when(text) {
                        "sync" -> wire.signal()
                        "pong" -> Unit
                        else -> {
                            val info=wire.gateway(text) ?: return@work
                            if(!info.ready) return@work
                            socketFails=0
                            pushed=true
                            ice(info.ice)
                            notifyUi(wire.address) { media(info.media) }
                        }
                    }
                }
                override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?)=work {
                    if(socket===webSocket) { Diagnostics.event("events.failed",t);closeEvents(true) }
                }
                override fun onClosing(webSocket:WebSocket,code:Int,reason:String)=work {
                    if(socket===webSocket) closeEvents(true)
                }
            })
        }
        if(socket?.send(reply.ticket)!=true) closeEvents(true)
    }
    private fun exchange() {
        if(stopped) return
        val current=config
        val origin=current.origin
        if(origin!=wire.address) {
            closeEvents(false)
            socketFails=0
            reconnectAt=0
            token=""
            wire=RelayWire(origin)
            http=client(wire.pin)
            iceServers=emptyList()
            update(emptySet(),false)
            notifyUi(origin){media(null)}
        }
        val now=System.currentTimeMillis()
        if(socket!=null && now-lastPong>45000) closeEvents(true)
        if(socket!=null && now>=pingAt) {socket?.send("ping");pingAt=now+20000}
        if (!wire.due(now,current.state,current.lan)) return
        runCatching {
            if (token.isEmpty()) {
                val nonce=requireNotNull(wire.readField(post("open",wire.open(identity.id,"","")),"nonce"))
                val proof=identity.signature(wire.challenge(nonce))
                token=requireNotNull(wire.readField(post("open",wire.open(identity.id,nonce,proof)),"token"))
            }
            if(config.origin!=origin || stopped) return
            val start=System.nanoTime()
            val raw=post("exchange",wire.request(now,current.state,current.lan,current.contacts),token)
            latency=(System.nanoTime()-start)/1000000
            if(config.origin!=origin || stopped) return
            val reply=requireNotNull(wire.complete(raw,System.currentTimeMillis(),pushed))
            if(wire.modern) {
                val data=wire.directoryReply(raw)
                notifyUi(origin){directory(origin,data,reply.hints)}
                runCatching {ticket(reply)}
            } else ice(reply.ice)
            update(reply.online.toSet(),true)
            for(f in reply.receive) {
                val plain=runCatching{identity.decrypt(f.from,f.body.decode())}.getOrNull() ?: continue
                val fields=plain.split('|',limit=4)
                if(fields.size!=4 || fields[0]!="relay/1" || fields[1]!=f.id ||
                    fields[2].toLongOrNull()?.let { it in (now-90000)..(now+90000) }!=true) continue
                notifyUi(origin){receive(f.from,fields[3])}
            }
        }.onFailure {
            if(wire.connected) Diagnostics.event("relay.lost",it)
            wire.failed(System.currentTimeMillis())
            if(!wire.connected) update(emptySet(),false)
        }
    }
    private fun post(method:String,body:String,auth:String=""):String {
        val request=Request.Builder().url(wire.url(method)).post(body.toRequestBody("application/json".toMediaType()))
        if(auth.isNotBlank()) request.header("Authorization","Bearer $auth")
        http.newCall(request.build()).execute().use {
            if (it.code==401) token=""
            check(it.code==200)
            val source=requireNotNull(it.body).source()
            check(!source.request(12000001L))
            return source.readUtf8()
        }
    }
    private fun client(pin:String):OkHttpClient {
        if(pin.isEmpty()) return normal
        val trust=object:X509TrustManager {
            override fun getAcceptedIssuers()=emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain:Array<X509Certificate>,authType:String):Unit=throw CertificateException()
            override fun checkServerTrusted(chain:Array<X509Certificate>,authType:String) {
                val cert=chain.firstOrNull() ?: throw CertificateException()
                cert.checkValidity()
                if(MessageDigest.getInstance("SHA-256").digest(cert.encoded).hex()!=pin) throw CertificateException()
            }
        }
        val tls=SSLContext.getInstance("TLS").apply{init(null,arrayOf(trust),null)}
        return normal.newBuilder().sslSocketFactory(tls.socketFactory,trust).build()
    }
    fun sync()=work { wire.signal() }
    fun test(address:String,result:(String)->Unit) = work {
        val test=RelayWire(address)
        val start=System.nanoTime()
        val ok=runCatching {
            require(test.modern)
            val request=Request.Builder().url(test.url("")).get().build()
            client(test.pin).newCall(request).execute().use {
                require(it.code==200)
                test.readField(it.peekBody(8192).string(),"status")=="ready"
            }
        }.getOrDefault(false)
        val ms=(System.nanoTime()-start)/1000000
        main.post { if(!stopped) result(if(ok) "Сервер доступен · $ms мс" else "Проверьте адрес, сеть и сертификат сервера") }
    }
    fun close() {
        stopped=true
        socket?.cancel()
        normal.dispatcher.cancelAll()
        worker.shutdownNow()
    }
}
