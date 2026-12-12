package ru.govorun.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

private val reportJson = Json { ignoreUnknownKeys = true }
private val events = """
    test.enabled app.start app.exit app.crash screen.foreground
    screen.background screen.open network.state network.changed network.open.failed
    permission.state permission.prompt permission.result nsd.publish.start nsd.publish.ok
    nsd.publish.failed nsd.discovery.start nsd.discovery.ok nsd.discovery.stop nsd.discovery.failed
    nsd.service.found nsd.service.lost nsd.resolve.ok nsd.resolve.failed nsd.resolve.filtered
    udp.ready udp.join.failed udp.announce.sent udp.announce.failed udp.beacon.valid
    udp.beacon.rejected tcp.listen tcp.probe tcp.connect.failed tcp.receive.failed
    tcp.verified peer.online peer.offline peer.count relay.connected
    relay.failed relay.exchange relay.file.failed join.pending join.approved
    selection.group selection.person selection.all ptt.press ptt.stop
    ptt.lock ptt.timeout ptt.received mic.state mic.failed
    playback.failed message.sent message.received file.transfer snapshot.audio
    snapshot.known runtime.step
""".trim().split(Regex("\\s+")).toSet()
private val errors = setOf("permission","timeout","unreachable","socket","auth","io","state","argument","other","native","anr","memory")

@Serializable
data class DiagnosticEvent(val id:String, val at:Long, val code:String, val value:Int, val count:Int, val error:String, val trace:String="")

@Serializable private data class QueuedDiagnostic(val room:String,val event:DiagnosticEvent)
@Serializable private data class DiagnosticState(
    var server:String="", val queue:MutableList<QueuedDiagnostic> = mutableListOf(), var delivered:Long=0
)

data class DiagnosticBatch(val server:String,val room:String,val events:List<DiagnosticEvent>) {
    val receipt get()=events.last().id
    fun request(platform:String,version:String,system:String,model:String)=buildJsonObject {
        put("method","diagWrite");put("room",room)
        put("platform",platform);put("version",version.take(48));put("system",system.take(64));put("model",model.take(96))
        put("events",reportJson.encodeToJsonElement(events))
    }.toString()
}

// Platform callers serialize access. The persisted opt-in is specific to this installation and server.
class DiagnosticQueue(saved:String) {
    private val state=runCatching {reportJson.decodeFromString<DiagnosticState>(saved)}.getOrElse{DiagnosticState()}
    private var origin=""
    private var project=""
    val pending get()=state.queue.size
    val lastSent get()=state.delivered
    fun saved()=reportJson.encodeToString(state)
    fun context(server:String,room:String){origin=server;project=room}
    fun enabled(server:String)=server.isNotEmpty() && state.server==server
    fun enable(server:String){if(!enabled(server)){disable();state.server=server}}
    fun disable(){state.server="";state.queue.clear();state.delivered=0}
    fun record(id:String,at:Long,code:String,value:Int,count:Int,error:String)=recordTrace(id,at,code,value,count,error,"")
    fun recordTrace(id:String,at:Long,code:String,value:Int,count:Int,error:String,trace:String):Boolean {
        if(!enabled(origin) || code !in events || id.isEmpty() || id.length>64)return false
        state.queue.add(QueuedDiagnostic(project,DiagnosticEvent(id,at,code,value,count,error.takeIf{it in errors}.orEmpty(),trace.takeIf{it.length<=400 && it.matches(traceFormat)}.orEmpty())))
        while(state.queue.size>512)state.queue.removeAt(0)
        return true
    }
    fun batch(server:String):DiagnosticBatch? {
        if(!enabled(server))return null
        val room=state.queue.firstOrNull()?.room ?:return null
        return DiagnosticBatch(server,room,state.queue.asSequence().filter{it.room==room}.take(48).map{it.event}.toList())
    }
    fun ack(batch:DiagnosticBatch){
        if(!enabled(batch.server))return
        val ids=batch.events.map{it.id}.toSet()
        state.queue.removeAll{it.room==batch.room && it.event.id in ids}
    }
    fun postpone(batch:DiagnosticBatch) {
        if(!enabled(batch.server))return
        val ids=batch.events.map{it.id}.toSet()
        val deferred=state.queue.filter{it.room==batch.room && it.event.id in ids}
        state.queue.removeAll(deferred.toSet())
        state.queue.addAll(deferred)
    }
    fun delivered(batch:DiagnosticBatch,at:Long){if(enabled(batch.server)){ack(batch);state.delivered=at}}
}

private val traceFormat=Regex("""[A-Za-z0-9_.$:#|<>-]+""")
private val runtimeStages="""
    audio.service.started audio.service.failed mic.recording mic.send.failed playback.failed
    permission.microphone.request select.rendered tab.groups tab.people tab.all
    sync.cycle.failed sync.failed sync.file.deferred voice.enable.failed voice.disable.failed
    network.failed packet.failed select.group.begin select.person.begin select.all.begin
    select.group.done select.person.done select.all.done audio.focus.denied lan.control.failed
    lan.tx lan.rx lan.stop lan.end lan.left lan.direct lan.tx.failed lan.rx.failed lan.stop.failed
    lan.end.failed lan.direct.failed lan.announce.failed
""".trim().split(Regex("""\s+"""))
fun diagnosticStageIndex(stage:String)=runtimeStages.indexOf(stage)
fun diagnosticTitle(code:String,value:Int,count:Int,error:String):String {
    val title=when(code){
        "runtime.step"->runtimeStages.getOrNull(value) ?: "Ошибка приложения"
        "test.enabled"->"Отправка включена"
        "app.start"->"Запуск приложения"
        "app.crash"->"Сбой приложения"
        "app.exit"->"Предыдущий процесс завершён"
        "network.state"->"Wi-Fi "+(if(value==1)"доступен" else "недоступен")+", multicast "+(if(count==1)"доступен" else "недоступен")
        "network.changed"->"Смена сети"
        "permission.state"->"Android API $value · "+(if(value>=37)"доступ к локальной сети " else "доступ к устройствам поблизости ")+when(count){1->"разрешён";0->"не предоставлен";else->"не применяется"}
        "permission.prompt"->"Запрошено системное разрешение · Android API $value"
        "permission.result"->"Ответ Android · "+(if(count==1)"доступ разрешён" else "доступ отклонён")
        "network.open.failed"->if(value==2)"Не удалось привязать UDP к Wi-Fi"+(if(count!=0)" · errno $count" else "") else "Не удалось открыть локальное соединение"
        "nsd.publish.ok"->"Телефон объявлен в локальной сети"
        "nsd.publish.start"->"Публикация адреса"
        "nsd.publish.failed"->"Ошибка публикации · код $value"
        "nsd.discovery.start"->"Запуск поиска"
        "nsd.discovery.ok"->"Поиск запущен"
        "nsd.discovery.failed"->"Ошибка поиска · код $value"
        "nsd.service.found"->"Обнаружен сервис Говоруна"
        "nsd.resolve.ok"->"Получен адрес сервиса"
        "nsd.resolve.failed"->"Ошибка получения адреса · код $value"
        "udp.ready"->"Открыт UDP · multicast "+(if(value==1)"доступен" else "недоступен")
        "udp.announce.sent"->if(value==1)"Маяк отправлен широковещательно" else "Маяк отправлен в multicast"
        "udp.announce.failed"->"Ошибка отправки маяка"+(if(count!=0)" · errno $count" else "")
        "udp.beacon.valid"->"Подпись маяка соседа подтверждена"
        "tcp.probe"->"Попытка связаться с соседом"
        "tcp.verified"->"Личность соседа подтверждена"
        "tcp.connect.failed"->"Соединение с соседом не установлено"
        "peer.online"->"Сосед появился в сети"
        "peer.offline"->"Потеряна связь с соседом"
        "peer.count","snapshot.known"->"Устройств проекта · $value, на связи · $count"
        "relay.connected"->"Сервер доступен"
        "relay.failed"->"Связь с сервером недоступна"
        "ptt.press"->"Нажат интерком · доступных адресатов $value"
        "ptt.timeout"->"Нет подтверждения звука"
        else->code+" · $value / $count"
    }
    return if(error.isEmpty())title else title+" · "+error
}
