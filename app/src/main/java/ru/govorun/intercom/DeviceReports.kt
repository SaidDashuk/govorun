package ru.govorun.intercom

import android.app.Application
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import okhttp3.Call
import ru.govorun.core.DiagnosticBatch
import ru.govorun.core.diagnosticStageIndex
import ru.govorun.core.DiagnosticQueue
import java.io.IOException
import java.net.*
import java.util.UUID

internal object DeviceReports {
    private var prefs:SharedPreferences?=null
    private var queue=DiagnosticQueue("")
    private var origin=""
    private var room=""
    private var activeCall:Call?=null
    private val recent=mutableMapOf<String,Pair<Int,Long>>()
    private var after=0L
    private var delay=15000L
    var failure=0
        private set
    @Synchronized fun install(app:Application) {
        prefs=app.getSharedPreferences("opt-in-reports",0)
        queue=DiagnosticQueue(prefs?.getString("queue","").orEmpty())
        context(prefs?.getString("origin","").orEmpty(),prefs?.getString("room","").orEmpty())
    }
    @Synchronized fun context(server:String,project:String) {
        if(server==origin && project==room)return
        if(server!=origin){activeCall?.cancel();activeCall=null;after=0;delay=15000;failure=0}
        origin=server;room=project;recent.clear()
        queue.context(server,project)
        if(queue.enabled(server))prefs?.edit()?.putString("origin",server)?.putString("room",project)?.apply()
        else if(prefs?.contains("origin")==true)prefs?.edit()?.remove("origin")?.remove("room")?.apply()
    }
    @Synchronized fun enabled(server:String)=queue.enabled(server)
    @Synchronized fun toggle(server:String,on:Boolean) {
        activeCall?.cancel();activeCall=null;after=0;delay=15000;failure=0;recent.clear()
        if(on)queue.enable(server) else queue.disable()
        prefs?.edit()?.putString("origin",if(on)origin else "")?.putString("room",if(on)room else "")?.putString("queue",queue.saved())?.commit()
        if(on)event("test.enabled")
    }
    fun systemError(e:Throwable?):Int {
        var cause=e
        repeat(5){
            if(cause is android.system.ErrnoException)return cause.errno
            val message=cause?.message.orEmpty()
            when {
                message.contains("EPERM") || message.contains("Operation not permitted",true)->return android.system.OsConstants.EPERM
                message.contains("EACCES") || message.contains("Permission denied",true)->return android.system.OsConstants.EACCES
                message.contains("ENETUNREACH") || message.contains("Network is unreachable",true)->return android.system.OsConstants.ENETUNREACH
            }
            cause=cause?.cause ?:return 0
        }
        return 0
    }
    fun category(e:Throwable?):String {
        val errno=systemError(e)
        if(errno!=0 && (errno==android.system.OsConstants.EPERM || errno==android.system.OsConstants.EACCES))return "permission"
        return when(e) {
        null->"";is SecurityException->"permission";is SocketTimeoutException->"timeout"
        is ConnectException,is NoRouteToHostException,is UnknownHostException->"unreachable"
        is SocketException->"socket";is IOException->"io";is IllegalArgumentException->"argument"
        is IllegalStateException->"state";else->"other"
        }
    }
    @Synchronized fun local(stage:String,cause:Throwable?) {
        if(!queue.enabled(origin))return
        val index=diagnosticStageIndex(stage.substringBefore(' '))
        if(index>=0 || cause!=null)event("runtime.step",index,error=category(cause),sample=true,cause=cause)
    }
    @Synchronized fun event(code:String,value:Int=0,count:Int=0,error:String="",sample:Boolean=false,cause:Throwable?=null) {
        if(!queue.enabled(origin))return
        if(sample){
            val now=SystemClock.elapsedRealtime()
            val state=31*(31*value+count)+error.hashCode()
            val key=if(code.startsWith("udp.announce."))code+"."+value else code
            val last=recent[key]
            if(last?.first==state && now-last.second<30000)return
            recent[key]=state to now
        }
        val trace=if(cause==null)"" else buildString {
            append(cause.javaClass.name)
            for(frame in cause.stackTrace.take(6)){
                val symbol=frame.className+"#"+frame.methodName+":"+frame.lineNumber
                if(length+symbol.length>=400)break
                append('|').append(symbol)
            }
        }
        if(queue.recordTrace(UUID.randomUUID().toString(),System.currentTimeMillis(),code,value,count,error,trace)){
            val edit=prefs?.edit()?.putString("queue",queue.saved())
            if(code=="app.crash")edit?.commit() else edit?.apply()
        }
    }
    @Synchronized fun batch(server:String):DiagnosticBatch? =
        if(server!=origin || SystemClock.elapsedRealtime()<after)null else queue.batch(server)
    @Synchronized fun begin(batch:DiagnosticBatch,call:Call) {
        check(origin==batch.server && queue.batch(origin)?.events?.firstOrNull()?.id==batch.events.first().id)
        activeCall=call
    }
    @Synchronized fun finish(batch:DiagnosticBatch,ok:Boolean,status:Int) {
        activeCall=null
        if(!queue.enabled(batch.server) || batch.server!=origin)return
        if(ok) {
            queue.delivered(batch,System.currentTimeMillis());delay=15000;failure=0
        } else {
            failure=status
            if(status==403)queue.postpone(batch)
            delay=(delay*2).coerceAtMost(300000)
        }
        after=SystemClock.elapsedRealtime()+delay
        prefs?.edit()?.putString("queue",queue.saved())?.apply()
    }
    @Synchronized fun retry(server:String){if(queue.enabled(server))after=0}
    @Synchronized fun status():String {
        val sent=queue.lastSent.takeIf{it>0}?.let(::reportTime) ?: "ещё не отправлялось"
        return "В очереди · "+queue.pending+"   Последняя отправка · "+sent+
            if(failure==0)"" else if(failure>0)"   Ответ сервера · "+failure else "   Ожидание соединения"
    }
    fun body(batch:DiagnosticBatch)=batch.request("android",BuildConfig.VERSION_NAME,
        "Android "+Build.VERSION.RELEASE+" SDK "+Build.VERSION.SDK_INT,Build.MANUFACTURER+" "+Build.MODEL)
}
internal fun reportTime(ms:Long)=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.MEDIUM).format(java.util.Date(ms))
