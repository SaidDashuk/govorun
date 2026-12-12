package ru.govorun.core

import kotlinx.serialization.*
import kotlinx.serialization.json.*

// One queue per endpoint. The client never resends an envelope to a different server.
@Serializable data class ReceivedFrame(val id:String,val from:String,val body:String)
@Serializable data class RelayReply(val online:List<String> = emptyList(),val accepted:List<String>,val receive:List<ReceivedFrame>)
@Serializable private data class Envelope(val id:String,val to:String,val body:String,val room:String="",val file:String="")
private data class Pending(val msg:Envelope,val at:Long)
private val codec=Json{ignoreUnknownKeys=true}

class RelayWire(val address:String) {
    val modern=currentProtocol(address)
    val pin=address.substringAfter("#sha256=","")
    private val waiting=ArrayDeque<Pending>()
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
    var idlePollMs = 60000L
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
        if (!modern || waiting.size>=24 || encrypted.length>=3000000 || waiting.any{it.msg.id==id})return false
        val packet=runCatching{codec.parseToJsonElement(payload).jsonObject}.getOrNull() ?:return false
        if(packet["type"]?.jsonPrimitive?.content!="note")return false
        val room=packet["room"]?.jsonPrimitive?.content ?:return false
        waiting.add(Pending(Envelope(id,peer,encrypted,room,packet["subject"]?.jsonPrimitive?.content.orEmpty()),at))
        return true
    }
    fun acknowledge(id:String) { ack.add(id) }
    fun resetPending(){waiting.clear()}
    fun signal(){notified=true}
    fun due(now:Long,state:String,lan:String):Boolean =
        address.isNotEmpty() && now>=retry && (now>=after || notified || waiting.isNotEmpty() || (modern && lastDirectory!=state))
    fun request(now:Long,state:String,lan:String,peers:List<String>):String {
        notified=false
        directory=state
        var remaining=if (modern) 5500000-state.encodeToByteArray().size else 11500000
        batch=waiting.take(24).takeWhile { remaining-=it.msg.body.length+640;remaining>=0 }.map{it.msg}
        sentAck=ack.take(64)
        return buildJsonObject {
            if (modern) {
                put("method","sync3")
                put("archive",3)
                val dir=codec.parseToJsonElement(state).jsonObject
                put("state",if (directory!=lastDirectory || !connected) dir else JsonObject(dir.filterKeys{it!="books" && it!="rejected"}))
                put("ack",codec.encodeToJsonElement(sentAck))
            } else put("contacts",codec.encodeToJsonElement(peers.take(256)))
            put("send",codec.encodeToJsonElement(batch))
        }.toString()
    }
    fun complete(raw:String,now:Long,pushed:Boolean):RelayReply?=runCatching{
        val reply=codec.decodeFromJsonElement<RelayReply>(data(raw))
        val ids=reply.accepted.toSet().intersect(batch.map{it.id}.toSet())
        waiting.removeAll { it.msg.id in ids }
        ack.removeAll(sentAck.toSet())
        val frames=reply.receive.filterNot { it.id in ack }
        lastDirectory=directory
        after=now+when {
            !modern -> 1600L
            reply.receive.isNotEmpty() -> 350L
            else -> idlePollMs.coerceIn(1500L, 60000L)
        }
        failures=0
        retry=if(batch.any{it.id !in ids}) now+30000 else 0
        connected=true
        reply.copy(accepted=ids.toList(),receive=frames)
    }.getOrNull()
    fun failed(now:Long) {
        if (++failures>=2) connected=false
        retry=now+(1500L shl (failures-1).coerceAtMost(4))
        after=retry
    }
}
