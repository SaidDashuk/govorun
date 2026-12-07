package ru.govorun.core

import kotlinx.serialization.*
import kotlinx.serialization.json.*

// One queue per endpoint. The client never resends an envelope to a different server.
@Serializable data class ReceivedFrame(val id:String,val from:String,val body:String)
@Serializable data class IceConfig(val urls:List<String> = emptyList(),val user:String="",val credential:String="")
@Serializable data class MediaConfig(val url:String,val token:String,val room:String)
@Serializable data class GatewayReply(val ready:Boolean=false,val ice:IceConfig=IceConfig(),val media:MediaConfig?=null)
@Serializable data class RelayReply(val online:List<String>,val accepted:List<String>,val receive:List<ReceivedFrame>,
    val ice:IceConfig=IceConfig(),val hints:Map<String,String> = emptyMap(),val gateway:String="",val ticket:String="")
@Serializable private data class Envelope(val id:String,val to:String,val body:String,val room:String="")
private data class Pending(val msg:Envelope,val at:Long)
private val codec=Json{ignoreUnknownKeys=true}

class RelayWire(val address:String) {
    val modern=currentProtocol(address)
    val pin=address.substringAfter("#sha256=","")
    private val waiting=ArrayDeque<Pending>()
    private val seen=linkedSetOf<String>()
    private val ack=mutableSetOf<String>()
    private var batch=emptyList<Envelope>()
    private var sentAck=emptyList<String>()
    private var lastDirectory=""
    private var directory=""
    private var after=0L
    private var retry=0L
    private var failures=0
    private var notified=false
    var connected=false
        private set
    fun url(method:String)=address.substringBefore('#')+if(modern) "" else "/v1/relay/$method"
    fun challenge(nonce:String)=(if(modern) "govorun/2:" else "govorun-relay/1:")+nonce
    fun open(id:String,nonce:String,proof:String)=buildJsonObject{
        if(modern) put("method","open")
        put("id",id)
        if (nonce.isNotEmpty()) {put("nonce",nonce);put("proof",proof)}
    }.toString()
    private fun data(raw:String):JsonObject {
        val root=codec.parseToJsonElement(raw).jsonObject
        if (!modern) return root
        require(root["success"]?.jsonPrimitive?.boolean==true)
        val d=root.getValue("data").jsonObject
        require(d["service"]?.jsonPrimitive?.content=="govorun" && d["version"]?.jsonPrimitive?.int==2)
        return d
    }
    fun readField(raw:String,name:String):String?=runCatching{data(raw).getValue(name).jsonPrimitive.content}.getOrNull()
    fun directoryReply(raw:String):String=runCatching{data(raw).toString()}.getOrDefault("{}")
    fun enqueue(peer:String,id:String,payload:String,encrypted:String,at:Long):Boolean {
        if (waiting.size>=256 || address.isEmpty()) return false
        val room=if (modern) {
            val packet=runCatching{codec.parseToJsonElement(payload).jsonObject}.getOrNull() ?: return false
            // These are persisted as part of the signed directory exchange.
            if(packet["type"]?.jsonPrimitive?.content in listOf("join","joinAck","joinCancel","reject")) return false
            packet["room"]?.jsonPrimitive?.content ?: return false
        } else ""
        if (modern && encrypted.length>=3000000) return false
        waiting.add(Pending(Envelope(id,peer,encrypted,room),at))
        return true
    }
    fun signal(){notified=true}
    fun due(now:Long,state:String,lan:String):Boolean =
        address.isNotEmpty() && now>=retry && (now>=after || notified || waiting.isNotEmpty() || (modern && lastDirectory!=state+lan))
    fun request(now:Long,state:String,lan:String,peers:List<String>):String {
        notified=false
        directory=state+lan
        while (waiting.isNotEmpty() && now-waiting.first().at>30000) waiting.removeFirst()
        var remaining=if (modern) 5500000-state.encodeToByteArray().size else 11500000
        batch=waiting.take(24).takeWhile { remaining-=it.msg.body.length+640;remaining>=0 }.map{it.msg}
        sentAck=ack.take(64)
        return buildJsonObject {
            if (modern) {
                put("method","exchange")
                put("lan",lan)
                val dir=codec.parseToJsonElement(state).jsonObject
                put("state",if (directory!=lastDirectory || !connected) dir else JsonObject(dir.filterKeys{it!="books" && it!="rejected"}))
                put("ack",codec.encodeToJsonElement(sentAck))
            } else put("contacts",codec.encodeToJsonElement(peers.take(256)))
            put("send",codec.encodeToJsonElement(batch))
        }.toString()
    }
    fun complete(raw:String,now:Long,pushed:Boolean):RelayReply?=runCatching{
        val reply=codec.decodeFromJsonElement<RelayReply>(data(raw))
        val ids=if(modern) batch.map{it.id}.toSet() else reply.accepted.toSet()
        waiting.removeAll { it.msg.id in ids }
        ack.removeAll(sentAck.toSet())
        val frames=reply.receive.filter {
            if(modern) ack.add(it.id)
            val fresh=seen.add(it.id)
            if(seen.size>4096) seen.remove(seen.first())
            fresh
        }
        lastDirectory=directory
        after=now+when {
            !modern -> 1600L
            reply.receive.isNotEmpty() -> 350L
            pushed -> 30000L
            else -> 6000L
        }
        failures=0
        retry=0
        connected=true
        reply.copy(receive=frames)
    }.getOrNull()
    fun failed(now:Long) {
        if (++failures>=2) connected=false
        retry=now+(1500L shl (failures-1).coerceAtMost(4))
        after=retry
    }
    fun gateway(raw:String):GatewayReply?=runCatching{codec.decodeFromString<GatewayReply>(raw)}.getOrNull()
}
