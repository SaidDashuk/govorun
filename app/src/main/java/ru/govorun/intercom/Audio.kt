package ru.govorun.intercom

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.*
import android.os.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import io.github.jaredmdobson.concentus.*
import java.net.InetAddress
import java.util.concurrent.*
import ru.govorun.core.VoiceBuffer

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

internal fun voiceEncoder()=OpusEncoder(16000,1,OpusApplication.OPUS_APPLICATION_VOIP).apply {
    bitrate=24000
    complexity=4
    useInbandFEC=true
    packetLossPercent=8
}

// The main thread handles button state only. Capture, reception and playback have separate clocks.
internal class Talk(private val app:Application,private val lan:Lan,
                    private val heard:(String,String,Boolean)->Unit,private val failed:(String)->Unit) {
    private val main=Handler(Looper.getMainLooper())
    private val am=app.getSystemService(AudioManager::class.java)
    private val levels=ConcurrentHashMap<String,Double>()
    private val capture=Executors.newSingleThreadExecutor()
    private val playback=Executors.newSingleThreadScheduledExecutor()
    private val rx=ConcurrentHashMap<String,Stream>()
    private val decode=ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,ArrayBlockingQueue(96),ThreadPoolExecutor.DiscardOldestPolicy())
    private val format=AudioFormat.Builder().setSampleRate(16000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
    private val attributes=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes).setOnAudioFocusChangeListener({ if(it<0)AudioService.end?.invoke() },main).build()
    private val changed=object:AudioDeviceCallback(){
        override fun onAudioDevicesRemoved(removed:Array<out AudioDeviceInfo>){
            if(removed.any{it.type in setOf(3,4,7,8,11,22,26,27,30)})AudioService.end?.invoke()
        }
    }
    private var active=false
    private var service=false
    private var output:AudioTrack?=null
    private var timer:ScheduledFuture<*>?=null
    @Volatile private var tx=""
    private val audience=ConcurrentHashMap.newKeySet<String>()
    private val groupSeen=ConcurrentHashMap<String,Long>()
    @Volatile var received=0L
    @Volatile var concealed=0L
    private class Stream(val peer:String,secret:String,val priority:Boolean){
        val key=RadioCipher(secret)
        val buffer=VoiceBuffer()
        val decoder by lazy { OpusDecoder(16000,1) }
        var notified=-1L
        @Volatile var last=-10000L
    }
    fun level(peer:String,value:Double){levels[peer]=value}
    fun enable(mic:Boolean=true):Boolean {
        if(!active){
            if(am.requestAudioFocus(focus)!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED)return false
            active=true
            am.mode=AudioManager.MODE_IN_COMMUNICATION
            am.registerAudioDeviceCallback(changed,main)
            if(Build.VERSION.SDK_INT>=31)runCatching{
                am.availableCommunicationDevices.firstOrNull{it.type in setOf(3,4,7,11,22,26)}?.let {am.setCommunicationDevice(it)}
            }
        }
        if(mic && !service){
            app.startForegroundService(Intent(app,AudioService::class.java))
            service=true
        }
        return true
    }
    fun action(peer:String,action:String,data:String){
        when(action){
            "tx" -> {
                val fields=data.split('|')
                val id=fields[0]
                audience.clear();audience.addAll(fields[2].split(','))
                groupSeen.clear()
                tx=id
                capture.execute { if(tx==id) record(id,fields[1]) }
            }
            "stop" -> if(tx==data) {
                tx=""
                audience.clear()
                if(service){service=false;app.stopService(Intent(app,AudioService::class.java))}
                if(rx.isEmpty())releaseFocus()
            }
            "left" -> if(tx==data)audience.remove(peer)
            "direct" -> if(tx==data)groupSeen[peer]=-10000L
            "heardGroup" -> if(tx==data)groupSeen[peer]=SystemClock.elapsedRealtime()
            "rx" -> {
                val fields=data.split('|')
                rx[fields[0]]=Stream(peer,fields[1],fields[2]=="1")
            }
            "end" -> {
                rx.remove(data)
                if(rx.isEmpty()) stopPlayback()
            }
        }
    }
    @android.annotation.SuppressLint("MissingPermission")
    private fun record(id:String,secret:String) {
        var recorder:AudioRecord?=null
        var echo:AcousticEchoCanceler?=null
        var noise:NoiseSuppressor?=null
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val key=RadioCipher(secret)
            val encoder=voiceEncoder()
            val min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
            val input=AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(format.setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()).setBufferSizeInBytes(maxOf(min,3200)).build()
            recorder=input
            echo=runCatching { AcousticEchoCanceler.create(input.audioSessionId)?.apply{enabled=true} }.getOrNull()
            noise=runCatching { NoiseSuppressor.create(input.audioSessionId)?.apply{enabled=true} }.getOrNull()
            if(tx!=id)return
            input.startRecording()
            check(input.recordingState==AudioRecord.RECORDSTATE_RECORDING)
            Diagnostics.event("mic.recording")
            val pcm=ShortArray(320)
            val buf=ByteArray(1200)
            val start=SystemClock.elapsedRealtime()
            var seq=0
            while(tx==id && !Thread.currentThread().isInterrupted) {
                var offset=0
                while(offset<320 && tx==id) {
                    val n=input.read(pcm,offset,320-offset,AudioRecord.READ_BLOCKING)
                    check(n>0)
                    offset+=n
                }
                if(tx!=id)break
                val length=encoder.encode(pcm,0,320,buf,0,buf.size)
                val datagram=key.seal(id,seq++,buf.copyOf(length))
                val now=SystemClock.elapsedRealtime()
                val repair=audience.filterTo(mutableSetOf()){peer->
                    groupSeen[peer]?.let{now-it>3500} ?: (now-start>=650)
                }
                if(tx==id)lan.transmit(datagram,audience,repair)
            }
        } catch(e:Exception) {
            Diagnostics.event("mic.send.failed",e)
            main.post{ if(tx==id)failed(id) }
        } finally {
            runCatching{recorder?.stop()}
            echo?.release();noise?.release();recorder?.release()
        }
    }
    fun packet(id:String,data:ByteArray,source:InetAddress) {
        val stream=rx[id] ?:return
        if(!lan.matches(stream.peer,source))return
        decode.execute {
            if(rx[id]!==stream)return@execute
            val (index,opus)=runCatching{stream.key.open(id,data)}.getOrNull() ?:return@execute
            val now=SystemClock.elapsedRealtime()
            if(!synchronized(stream){stream.buffer.add(index,opus,now)})return@execute
            received++
            stream.last=now
            if(stream.notified<0 || now-stream.notified>=180){
                stream.notified=now
                main.post {
                    if(rx[id]===stream) {
                        if(timer==null && runCatching{enable(false)}.getOrDefault(false)){
                            timer=playback.scheduleAtFixedRate({runCatching{mix()}.onFailure{
                                Diagnostics.event("playback.failed",it)
                                main.post{stopPlayback()}
                            }},0,20,TimeUnit.MILLISECONDS)
                        }
                        if(timer!=null)heard(stream.peer,id,data[0].toInt()==3)
                    }
                }
            }
        }
    }
    private fun mix(){
        val now=SystemClock.elapsedRealtime()
        val duck=rx.values.any{it.priority && now-it.last<250}
        val samples=IntArray(320)
        var any=false
        for(stream in rx.values){
            val data=synchronized(stream){stream.buffer.pull(now)} ?:continue
            val pcm=ShortArray(320)
            if(data.isEmpty())concealed++
            val count=stream.decoder.decode(if(data.isEmpty()) null as ByteArray? else data,0,data.size,pcm,0,320,false)
            if(count<=0)continue
            val gain=(levels[stream.peer] ?: 1.0)*if(duck && !stream.priority)0.15 else 1.0
            for(i in 0 until minOf(320,count))samples[i]+=(pcm[i]*gain).toInt()
            any=true
        }
        if(!any)return
        val track=output ?: AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(16000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(1920,AudioTrack.getMinBufferSize(16000,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT)))
            .setTransferMode(AudioTrack.MODE_STREAM).build().also{output=it;it.play()}
        val pcm=ShortArray(320){samples[it].coerceIn(-32768,32767).toShort()}
        check(track.write(pcm,0,pcm.size,AudioTrack.WRITE_BLOCKING)>=0)
    }
    private fun stopPlayback(){
        timer?.cancel(false);timer=null
        if(!playback.isShutdown)playback.execute{output?.release();output=null}
        if(rx.isEmpty() && tx.isEmpty())releaseFocus()
    }
    private fun releaseFocus(){
        if(!active)return
        active=false
        runCatching{am.unregisterAudioDeviceCallback(changed)}
        if(Build.VERSION.SDK_INT>=31)runCatching{am.clearCommunicationDevice()}
        am.abandonAudioFocusRequest(focus)
        am.mode=AudioManager.MODE_NORMAL
    }
    fun disable(){
        tx="";rx.clear();audience.clear()
        if(service){service=false;app.stopService(Intent(app,AudioService::class.java))}
        stopPlayback()
        releaseFocus()
    }
    fun dispose(){disable();capture.shutdownNow();decode.shutdownNow();playback.shutdown()}
}
