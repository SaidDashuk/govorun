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
import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import ru.govorun.core.*
import java.io.*
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class RelayLink(private val app:Application, private val identity:Identity, private val db:Vault,
    private val change:(Boolean)->Unit, private val directory:(String,String,List<String>)->Unit,
    private val receive:(String,String,String,()->Unit)->Unit, private val notice:(String)->Unit) {
    private data class Config(val origin:String="",val state:String="{}",val jobs:List<ArchiveJob> = emptyList(),
                              val files:List<Note> = emptyList(), val fast: Boolean = false)
    private val files=Executors.newSingleThreadExecutor()
    @Volatile private var transferring=false
    @Volatile private var manual=false
    private var lastFiles=0L
    private val connectivity=app.getSystemService(ConnectivityManager::class.java)
    private val main=Handler(Looper.getMainLooper())
    private val worker=Executors.newSingleThreadScheduledExecutor()
    private val normal=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(3,TimeUnit.SECONDS).readTimeout(6,TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).build()
    @Volatile private var config=Config()
    @Volatile private var stopped=false
    @Volatile var connected=false
        private set
    @Volatile var latency=0L
        private set
    private var wire=RelayWire("")
    private var token=""
    private var http=normal
    private var synced=emptyList<String>()
    init {worker.scheduleWithFixedDelay({runCatching{exchange()}.onFailure{Diagnostics.event("sync.cycle.failed",it)}},0,600,TimeUnit.MILLISECONDS)}
    fun configure(origin:String,state:String,jobs:List<ArchiveJob>,files:List<Note>,fast:Boolean=false){
        config=Config(origin,state,jobs,files,fast)
    }
    fun filesNow(){manual=true;sync()}
    private fun work(action:()->Unit) {
        if (!stopped) runCatching {worker.execute { if (!stopped) action() }}
    }
    private fun notifyUi(origin:String,action:()->Unit) {
        main.post { if (!stopped && config.origin==origin) action() }
    }
    private fun status(ok:Boolean){
        if(connected==ok)return
        connected=ok
        notifyUi(wire.address){change(ok)}
    }
    private fun exchange(){
        val current=config
        val origin=current.origin
        if(origin!=wire.address){
            wire=RelayWire(origin);token="";http=client(wire.pin);synced=emptyList()
            status(false);lastFiles=0
        }
        if(origin.isEmpty() || stopped)return
        wire.idlePollMs = if (current.fast) 1600L else 60000L
        val now=System.currentTimeMillis()
        val keys=current.jobs.map{it.id}
        if(keys!=synced) {
            wire.resetPending()
            for(job in current.jobs) {
                val body=identity.encrypt(job.peer,"archive/3|"+job.id+"|"+job.payload).url()
                wire.enqueue(job.peer,job.id,job.payload,body,now)
            }
            synced=keys
        }
        if(!wire.due(now,current.state,"")){flushReports(origin);return}
        runCatching {
            authenticate()
            val start=System.nanoTime()
            val raw=post("exchange",wire.request(now,current.state,"",emptyList()),token)
            latency=(System.nanoTime()-start)/1000000
            if(config.origin!=origin || stopped)return
            val reply=requireNotNull(wire.complete(raw,System.currentTimeMillis(),false))
            val data=wire.directoryReply(raw)
            notifyUi(origin){directory(origin,data,reply.accepted)}
            status(true)
            if(DeviceReports.enabled(origin))DeviceReports.event("relay.exchange",sample=true)
            for(f in reply.receive) {
                val plain=runCatching{identity.decrypt(f.from,f.body.decode())}.getOrNull()
                val prefix="archive/3|"+f.id+"|"
                if(plain==null || !plain.startsWith(prefix)){wire.acknowledge(f.id);continue}
                val link=wire
                notifyUi(origin){receive(origin,f.from,plain.removePrefix(prefix)){
                    work{ if(wire===link)link.acknowledge(f.id) }
                }}
            }
            if(!transferring && (manual || now-lastFiles>25000))startFiles(current,now)
        }.onFailure{
            if(DeviceReports.enabled(origin))DeviceReports.event("relay.failed",error=DeviceReports.category(it),sample=true)
            if(wire.connected)Diagnostics.event("sync.failed",it)
            wire.failed(now)
            if(!wire.connected)status(false)
        }
        flushReports(origin)
    }
    private fun startFiles(current:Config,now:Long){
        val allow=manual
        val network=connectivity.activeNetwork
        if(!allow && (network==null || connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)!=true))return
        manual=false
        lastFiles=now
        val connection=if(allow) http else http.newBuilder().socketFactory(network!!.socketFactory)
            .connectionPool(ConnectionPool()).dns(object:Dns{override fun lookup(hostname:String)=network.getAllByName(hostname).toList()}).build()
        val url=wire.url("exchange")
        val auth=token
        transferring=true
        files.execute {
            var errors=0
            try {
                val queue=current.files
                for(note in queue){
                    if(stopped || config.origin!=current.origin)break
                    if(!config.files.any{it.id==note.id})continue
                    val mine=note.author==identity.id
                    if(mine && (db.fetch("uploaded-"+note.id)=="1" || !db.has(note.fileHash)))continue
                    if(!mine && (db.has(note.fileHash) || (!allow && db.fetch("downloaded-"+note.id)=="1")))continue
                    runCatching {
                        exchangeFile(note,mine){part ->
                            check(!stopped && config.origin==current.origin && config.files.any{it.id==note.id})
                            val req=Request.Builder().url(url).header("Authorization","Bearer $auth")
                                .post(part.toString().toRequestBody("application/json".toMediaType())).build()
                            connection.newCall(req).execute().use {
                                check(it.code==200)
                                JSONObject(it.peekBody(600000).string()).getJSONObject("data")
                            }
                        }
                        db.store((if(mine)"uploaded-" else "downloaded-")+note.id,"1")
                        if(!mine)notifyUi(current.origin){change(connected)}
                    }.onFailure{errors++;DeviceReports.event("relay.file.failed",error=DeviceReports.category(it),sample=true);Diagnostics.event("sync.file.deferred",it)}
                    if(errors>=3)break
                }
                if(allow)notice(if(errors==0)"Синхронизация файлов завершена" else "Часть файлов пока недоступна")
            } finally {transferring=false}
        }
    }
    private fun exchangeFile(n:Note,mine:Boolean,call:(JSONObject)->JSONObject){
        val step=196608
        val total=maxOf(1L,(n.size+step-1)/step).also{require(it in 1..65536)}.toInt()
        val key=SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(n.fileSecret.toByteArray()),"AES")
        fun request(i:Int)=JSONObject().put("method","part3").put("room",n.room).put("sender",n.author)
            .put("file",n.id).put("part",i).put("total",total)
        fun crypt(i:Int,raw:ByteArray):ByteArray{
            val c=Cipher.getInstance("AES/GCM/NoPadding")
            if(mine)c.init(Cipher.ENCRYPT_MODE,key)
            else c.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,raw.copyOf(12)))
            c.updateAAD((n.id+"|"+i+"|"+total).toByteArray())
            return if(mine)c.iv+c.doFinal(raw) else c.doFinal(raw,12,raw.size-12)
        }
        if(mine){
            val buf=ByteArrayOutputStream(step)
            var index=0
            val offset=db.fetch("offset-"+n.id)?.toIntOrNull() ?:0
            fun flush(){
                if(index>=offset){
                    val response=call(request(index).put("body",crypt(index,buf.toByteArray()).url()))
                    check(response.getInt("stored")==index)
                    db.store("offset-"+n.id,(index+1).toString())
                }
                index++;buf.reset()
            }
            db.stream(n.fileHash){bytes->
                var off=0
                while(off<bytes.size){
                    val count=minOf(step-buf.size(),bytes.size-off)
                    buf.write(bytes,off,count);off+=count
                    if(buf.size()==step)flush()
                }
            }
            if(buf.size()>0 || index==0)flush()
            check(index==total)
        }else{
            val tmp=File.createTempFile("download-",".partial",app.cacheDir)
            try {
                tmp.outputStream().buffered().use { out->
                    repeat(total) { i->
                        val response=call(request(i))
                        check(response.optInt("total")==total)
                        val bytes=crypt(i,response.getString("body").decode())
                        check(bytes.size==minOf(step.toLong(),n.size-i.toLong()*step).toInt())
                        out.write(bytes)
                    }
                }
                tmp.inputStream().buffered().use{db.ingest(it,n.fileHash,n.size)}
            } finally {tmp.delete()}
        }
    }
    private fun authenticate() {
        if(token.isEmpty()){
            val nonce=requireNotNull(wire.readField(post("open",wire.open(identity.id,"","")),"nonce"))
            val proof=identity.signature(wire.challenge(nonce))
            token=requireNotNull(wire.readField(post("open",wire.open(identity.id,nonce,proof)),"token"))
        }
    }
    private class ResponseError(val status:Int):IOException("HTTP "+status)
    private fun flushReports(origin:String) {
        val batch=DeviceReports.batch(origin) ?:return
        var code=0
        val ok=runCatching {
            authenticate()
            val reply=post("diagWrite",DeviceReports.body(batch),token,batch)
            check(wire.readField(reply,"ack")==batch.receipt)
        }.onFailure {code=(it as? ResponseError)?.status ?: -1}.isSuccess
        DeviceReports.finish(batch,ok,code)
        notifyUi(origin){change(connected)}
    }
    fun readReports(origin:String,room:String,device:String,done:(JSONObject?)->Unit)=work {
        val result=runCatching {
            check(origin==wire.address && config.origin==origin)
            authenticate()
            val request=JSONObject().put("method","diagRead").put("room",room)
            if(device.isNotEmpty())request.put("device",device)
            JSONObject(post("diagRead",request.toString(),token)).getJSONObject("data")
        }.getOrNull()
        main.post {if(!stopped)done(result.takeIf{config.origin==origin})}
    }
    private fun post(method:String,body:String,auth:String="",batch:DiagnosticBatch?=null):String {
        val request=Request.Builder().url(wire.url(method)).post(body.toRequestBody("application/json".toMediaType()))
        if(auth.isNotBlank()) request.header("Authorization","Bearer $auth")
        val call=http.newCall(request.build())
        if(batch!=null)DeviceReports.begin(batch,call)
        call.execute().use {
            if (it.code==401) token=""
            if(it.code!=200)throw ResponseError(it.code)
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
        files.shutdownNow()
        normal.dispatcher.cancelAll()
        worker.shutdownNow()
    }
}
