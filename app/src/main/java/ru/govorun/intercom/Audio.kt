package ru.govorun.intercom

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.*
import android.os.*
import org.webrtc.*
import org.webrtc.AudioTrack
import org.webrtc.audio.JavaAudioDeviceModule

class AudioService:Service(){
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(intent?.action=="exit"){end?.invoke();stopSelf();return START_NOT_STICKY}
        val nm=getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("voice","Голосовая связь",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,1,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        val exit=PendingIntent.getService(this,2,Intent(this,AudioService::class.java).setAction("exit"),PendingIntent.FLAG_IMMUTABLE)
        val n=Notification.Builder(this,"voice").setSmallIcon(R.drawable.mark).setContentTitle("Говорун · активная смена")
            .setContentText("Голосовая связь в локальной сети").setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null,"Завершить связь",exit).build()).build()
        try {
            if(Build.VERSION.SDK_INT>=30)startForeground(72,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(72,n)
            Diagnostics.event("audio.service.started")
        } catch(e:RuntimeException) {
            Diagnostics.event("audio.service.failed",e)
            end?.invoke()
            stopSelf()
        }
        return START_NOT_STICKY
    }
    override fun onTaskRemoved(rootIntent:Intent?){end?.invoke();stopSelf()}
    companion object {var end:(()->Unit)?=null}
}

internal class Talk(private val app:Application,val signal:(String,String,String,String)->Unit,
                    val failed:(String,String)->Unit,val refresh:()->Unit,
                    private val levels:MutableMap<String,Double>,
                    private val iceFor: (String) -> List<PeerConnection.IceServer>) {
    private val main=Handler(Looper.getMainLooper())
    private val am=app.getSystemService(AudioManager::class.java)
    private val sessions=mutableMapOf<String,Call>()
    private var mic:AudioSource?=null
    private val factory:PeerConnectionFactory
    init {
        Diagnostics.event("webrtc.initialize")
        if(!initialized){
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
            initialized=true
        }
        Diagnostics.event("webrtc.audio_module")
        val module=JavaAudioDeviceModule.builder(app).createAudioDeviceModule()
        Diagnostics.event("webrtc.factory")
        factory=try { PeerConnectionFactory.builder().setAudioDeviceModule(module).createPeerConnectionFactory() }
                finally { module.release() }
        Diagnostics.event("webrtc.ready")
    }
    private var enabled = false
    private var captureService = false
    var connected=0;private set
    private val focus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setOnAudioFocusChangeListener({if(it<0)AudioService.end?.invoke()},main).build()
    private val deviceChanged=object: AudioDeviceCallback(){
        override fun onAudioDevicesRemoved(removed:Array<out AudioDeviceInfo>){
            if(removed.any{it.type in setOf(3,4,7,8,11,22,26,27,30)})AudioService.end?.invoke()
        }
    }
    fun enable(): Boolean {
        if (!acquireAudio()) return false
        if (!captureService) {
            app.startForegroundService(Intent(app, AudioService::class.java))
            captureService = true
        }
        return true
    }

    private fun acquireAudio(): Boolean {
        if (enabled) return true
        if (am.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        am.mode=AudioManager.MODE_IN_COMMUNICATION
        am.registerAudioDeviceCallback(deviceChanged,main)
        if(Build.VERSION.SDK_INT>=31)runCatching{
            am.availableCommunicationDevices.firstOrNull{ it.type in setOf(3,4,7,11,22,26) }?.let{am.setCommunicationDevice(it)}
        }
        enabled=true;refresh();return true
    }
    fun disable(){
        sessions.values.toList().forEach { it.close() }
        if (enabled) {
            enabled = false
            runCatching { am.unregisterAudioDeviceCallback(deviceChanged) }
            if (Build.VERSION.SDK_INT >= 31) runCatching { am.clearCommunicationDevice() }
            am.abandonAudioFocusRequest(focus)
            am.mode = AudioManager.MODE_NORMAL
        }
        if (captureService) {
            captureService = false
            app.stopService(Intent(app, AudioService::class.java))
        }
        refresh()
    }
    fun incomingStats(callback:(Long,Long)->Unit) {
        val connections=sessions.values.filterNot{it.out}.mapNotNull { it.pc }
        if(connections.isEmpty()) {callback(0,0);return}
        var remaining=connections.size
        var received=0L
        var lost=0L
        connections.forEach { pc ->
            pc.getStats { report ->
                val incoming=report.statsMap.values.filter { it.type=="inbound-rtp" }
                val got=incoming.sumOf { (it.members["packetsReceived"] as? Number)?.toLong() ?: 0L }
                val missing=incoming.sumOf { ((it.members["packetsLost"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L) }
                main.post {
                    received+=got
                    lost+=missing
                    if(--remaining==0) callback(received,lost)
                }
            }
        }
    }
    fun dispose(){disable();factory.dispose()}
    fun level(peer:String,value:Double){
        levels[peer]=value.coerceIn(0.0,1.0)
        sessions["i"+peer]?.playback?.setVolume(levels.getValue(peer))
    }
    fun action(peer:String,action:String,data:String){
        val out = action in setOf("dial", "answer", "close-out", "talk", "mute")
        val key=(if(out)"o" else "i")+peer
        val id=data.substringBefore('|')
        when (action) {
            "talk" -> sessions[key]?.takeIf { it.id == id }?.let { if (!it.transmit()) main.post { it.fail() } }
            "mute" -> sessions[key]?.takeIf { it.id == id }?.detachMicrophone()
            "listen" -> acquireAudio()
            "close-out","close-in"->sessions[key]?.takeIf{it.id==id}?.close()
            "answer"->sessions[key]?.takeIf{it.id==id}?.remote(data.substringAfter('|'))
            "dial","offer"->{
                sessions[key]?.close()
                val call=Call(id,peer,key,out)
                sessions[key]=call
                runCatching {call.open(data.substringAfter('|'))}.onFailure{
                    Diagnostics.event("webrtc.open.failed",it)
                    main.post{call.fail()}
                }
            }
        }
    }
    private fun releaseSourceIfIdle() {
        if (sessions.values.none { it.hasMicrophone }) {
            mic?.dispose()
            mic = null
        }
    }

    private inner class Call(val id:String,val peer:String,val key:String,val out:Boolean):PeerConnection.Observer{
        var pc:PeerConnection?=null
        private var local: AudioTrack? = null
        private var sender: RtpSender? = null
        private var answerReceived = false
        val hasMicrophone get() = local != null
        var playback:AudioTrack?=null
        var sent=false
        var live=false
        fun alive()=sessions[key]===this
        fun open(data:String){
            val config=PeerConnection.RTCConfiguration(iceFor(peer)).apply{
                sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy=PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }
            Diagnostics.event("webrtc.peer.create")
            val conn=requireNotNull(factory.createPeerConnection(config,this));pc=conn
            if(out){
                Diagnostics.event("webrtc.transceiver.create")
                val init = RtpTransceiver.RtpTransceiverInit(
                    RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("gov")
                )
                sender = requireNotNull(conn.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, init)).sender
                Diagnostics.event("webrtc.offer.create")
                conn.createOffer(Description(), MediaConstraints())
            }else remote(data)
            main.postDelayed({if(alive()&&!live){Diagnostics.event("webrtc.timeout");fail()}},12000)
        }
        fun transmit(): Boolean {
            if (!alive() || !out || !enabled) return false
            if (local != null) return true
            val target = sender ?: return false
            Diagnostics.event("webrtc.microphone.attach")
            val source = mic ?: factory.createAudioSource(MediaConstraints()).also { mic = it }
            val track = factory.createAudioTrack("mic-$id", source)
            if (!target.setTrack(track, false)) {
                track.dispose()
                releaseSourceIfIdle()
                return false
            }
            local = track
            return true
        }

        fun detachMicrophone() {
            val track = local ?: return
            local = null
            track.setEnabled(false)
            sender?.setTrack(null, false)
            track.dispose()
            releaseSourceIfIdle()
        }

        fun remote(sdp:String){
            if (out && answerReceived) return
            answerReceived = out
            val type=if(out) SessionDescription.Type.ANSWER else SessionDescription.Type.OFFER
            pc?.setRemoteDescription(Description(!out),SessionDescription(type,sdp))
        }
        private inner class Description(val answer:Boolean=false):SdpObserver{
            override fun onCreateSuccess(sdp:SessionDescription){main.post{
                if(alive())pc?.setLocalDescription(Description(),sdp)
            }}
            override fun onSetSuccess(){main.post{
                if(answer&&alive())pc?.createAnswer(Description(),MediaConstraints())
                if(alive()&&pc?.iceGatheringState()==PeerConnection.IceGatheringState.COMPLETE)publish()
            }}
            override fun onCreateFailure(e:String){Diagnostics.event("webrtc.sdp.create.failed");main.post{fail()}}
            override fun onSetFailure(e:String){Diagnostics.event("webrtc.sdp.set.failed");main.post{fail()}}
        }
        fun publish(){
            if(!alive()||sent)return
            val sdp=pc?.localDescription?.description?:return
            sent=true;signal(peer,id,if(out)"offer" else "answer",sdp)
        }
        fun fail(){if(alive()){close();failed(peer,id)}}
        fun close(){
            if(!alive())return
            sessions.remove(key)
            detachMicrophone()
            playback?.setEnabled(false);playback=null
            sender = null
            pc?.close();pc?.dispose();pc=null
            if(live&&out)connected--
            refresh()
        }
        override fun onIceGatheringChange(state:PeerConnection.IceGatheringState){
            if(state==PeerConnection.IceGatheringState.COMPLETE)main.post{publish()}
        }
        override fun onIceConnectionChange(state:PeerConnection.IceConnectionState){
            main.post {
                if(!alive())return@post
                Diagnostics.event("webrtc.ice."+state.name)
                when(state){
                    PeerConnection.IceConnectionState.CONNECTED,PeerConnection.IceConnectionState.COMPLETED->
                        if(!live){live=true;if(out)connected++;refresh()}
                    PeerConnection.IceConnectionState.DISCONNECTED,PeerConnection.IceConnectionState.FAILED->fail()
                    else->Unit
                }
            }
        }
        override fun onAddTrack(r:RtpReceiver,streams:Array<out MediaStream>){
            main.post{if(alive()){
                val audio=r.track() as? AudioTrack?:return@post
                playback=audio
                audio.setEnabled(!out);audio.setVolume(levels[peer]?:1.0)
            }}
        }
        override fun onSignalingChange(s:PeerConnection.SignalingState){}
        override fun onIceConnectionReceivingChange(v:Boolean){}
        override fun onIceCandidate(c:IceCandidate){}
        override fun onIceCandidatesRemoved(c:Array<out IceCandidate>){}
        override fun onAddStream(s:MediaStream){}
        override fun onRemoveStream(s:MediaStream){}
        override fun onDataChannel(c:DataChannel){c.close()}
        override fun onRenegotiationNeeded(){}
    }
    companion object {private var initialized=false}
}
