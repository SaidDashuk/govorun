package ru.govorun.intercom

import android.app.Application
import android.os.SystemClock
import io.livekit.android.LiveKit
import io.livekit.android.RoomOptions
import io.livekit.android.e2ee.BaseKeyProvider
import io.livekit.android.e2ee.E2EEOptions
import io.livekit.android.room.Room
import io.livekit.android.room.participant.ParticipantTrackPermission
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.govorun.core.MediaConfig
import java.security.MessageDigest

internal fun publicHandle(id:String)=MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).hex()

internal class MediaRoom(private val app:Application,private val me:String,private val failed:()->Unit) {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val lock=Mutex()
    private var provider:BaseKeyProvider?=null
    private var room:Room?=null
    private var id=""
    private var attempt=0L
    private var connecting=false
    private var allowed=false
    private var microphone=false
    private var serial=0
    private val keys=mutableMapOf<String,String>()
    private val identities=mutableMapOf<String,String>()
    private fun handle(key:String)=identities.getOrPut(key){publicHandle(key)}
    fun configure(grant:MediaConfig?,active:String,needed:Boolean) {
        if (!needed || grant==null || active.isEmpty() || grant.room!=handle(active) || !grant.url.startsWith("wss://")) {
            if(room!=null) leave()
            return
        }
        if (room!=null && id!=grant.room) leave()
        if (connecting || room?.state==Room.State.CONNECTED || room?.state==Room.State.RECONNECTING) return
        if (SystemClock.elapsedRealtime()<attempt) return
        if(room!=null) leave()
        attempt=SystemClock.elapsedRealtime()+15000
        runCatching {
            Diagnostics.event("media.connect")
            LiveKit.init(app)
            val k=BaseKeyProvider(enableSharedKey=false,discardFrameWhenCryptorNotReady=true)
            val current=LiveKit.create(app,options=RoomOptions(e2eeOptions=E2EEOptions(keyProvider=k)))
            room=current
            provider=k
            id=grant.room
            connecting=true
            scope.launch {
                try {
                    current.connect(grant.url,grant.token)
                    if (room!==current) { current.disconnect();return@launch }
                    Diagnostics.event("media.connected")
                    current.localParticipant.setTrackSubscriptionPermissions(false)
                    keys.forEach { (who,key)->k.setKey(key,handle(who)) }
                } catch (e:Exception) {
                    if (current===room) Diagnostics.event("media.connect.failed",e)
                    if (current===room) leave()
                } finally { if(room===current) connecting=false }
            }
        }.onFailure{Diagnostics.event("media.init.failed",it);leave()}
    }
    fun participants(peers:List<String>):List<String> {
        val current=room ?: return emptyList()
        if(connecting || current.state!=Room.State.CONNECTED) return emptyList()
        val online=current.remoteParticipants.keys.map {it.value}.toSet()
        return peers.filter {handle(it) in online}
    }
    fun action(peer:String,action:String,data:String) {
        val current=room
        when(action) {
            "sfuKey" -> {
                keys[peer]=data
                provider?.setKey(data,handle(peer))
            }
            "sfuReset" -> {
                keys.keys.forEach{provider?.setKey(randomId(),handle(it))}
                keys.clear()
            }
            "sfuSet" -> {
                allowed=false
                val users=data.substringAfter('|').split(',')
                if (current==null || participants(users).size!=users.size) return
                provider?.setKey(data.substringBefore('|'),handle(me)) ?: return
                current.localParticipant.setTrackSubscriptionPermissions(false,users.map {
                    ParticipantTrackPermission(participantIdentity=handle(it),allTracksAllowed=true)
                })
                allowed=true
            }
            "sfuClear" -> {
                allowed=false
                current?.localParticipant?.setTrackSubscriptionPermissions(false)
                microphone(false)
            }
            "sfuTalk" -> microphone(true)
            "sfuMute" -> microphone(false)
        }
    }
    private fun microphone(enable:Boolean) {
        val current=room ?: return
        val n=++serial
        scope.launch {
            lock.withLock {
                if(current!==room || n!=serial) return@withLock
                if(enable && !allowed) { failed();return@withLock }
                if(!enable && !microphone) return@withLock
                try {
                    check(current.localParticipant.setMicrophoneEnabled(enable))
                    microphone=enable
                    if(enable && (serial!=n || current!==room)) {
                        check(current.localParticipant.setMicrophoneEnabled(false))
                        microphone=false
                    }
                } catch (e:Exception) {
                    Diagnostics.event("media.microphone.failed",e)
                    if(current===room) { leave();failed() }
                }
            }
        }
    }
    private fun leave() {
        val old=room
        serial++
        room=null
        id=""
        keys.clear()
        provider=null
        allowed=false
        microphone=false
        connecting=false
        old?.disconnect()
        old?.release()
    }
    fun incomingStats(callback:(Long,Long)->Unit) {
        val current=room
        if (current==null || current.state!=Room.State.CONNECTED) {callback(0,0);return}
        current.getSubscriberRTCStats { report ->
            val audio=report.statsMap.values.filter{it.type=="inbound-rtp"}
            val received=audio.sumOf{ (it.members["packetsReceived"] as? Number)?.toLong() ?: 0L }
            val lost=audio.sumOf{ ((it.members["packetsLost"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L) }
            scope.launch {callback(received,lost)}
        }
    }
    fun close() { leave();scope.cancel() }
}
