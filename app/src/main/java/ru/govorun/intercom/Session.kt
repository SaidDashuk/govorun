package ru.govorun.intercom

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import ru.govorun.core.*
import java.io.*
import java.util.concurrent.Executors

internal class Session(private val app:Application):AndroidViewModel(app),Port {
    private val db=Vault(app)
    private val id=Identity(db.fetch("device")).also {db.store("device",it.export())}
    private val handler=Handler(Looper.getMainLooper())
    private val io=Executors.newSingleThreadExecutor()
    private val transfers=Executors.newSingleThreadExecutor()
    private val local=Executors.newSingleThreadExecutor()
    var revision by mutableIntStateOf(0)
    var alert by mutableStateOf("")
    var inviteLink by mutableStateOf("")
    var page by mutableStateOf("")
    var to by mutableStateOf("")
        private set
    var light by mutableStateOf(db.fetch("theme")=="light")
    private val settings = app.getSharedPreferences("intercom-ui", 0)
    private val notices = RequestAlerts(app)
    private val dismissed = mutableSetOf<String>()
    private val localPeers = mutableSetOf<String>()
    private var relayPeers = emptySet<String>()
    private val recentRelayPeers = mutableMapOf<String, Long>()
    private var netStartedAt = 0L
    private var retryAt = 0L
    private var probeAt = 0L
    private var mediaGrant: MediaConfig? = null
    private val media = MediaRoom(app,id.id,::mediaFailed)
    private fun mediaFailed() { mesh.stop();voiceMessage="Связь прервалась. Повторите передачу" }
    private var joinStartedAt = 0L
    private var lastJoinTicket = ""
    private var foreground = false
    private var preferredRequest by mutableStateOf("")
    var relaySetting by mutableStateOf(db.fetch("relay").orEmpty().ifEmpty{defaultServer()})
        private set
    var usingRelay by mutableStateOf(false)
        private set
    var voiceMessage by mutableStateOf("")
        private set
    val mesh=Mesh(id.id,this,db.fetch("net").orEmpty())
    val me get()=id.id
    private val relay = RelayLink(id, ::updateRelayRoutes, { address, data, hints ->
        runCatching { mesh.cloudInput(address,relaySetting,data) }.onFailure { alert="Не удалось проверить ответ сервера" }
        hints.forEach { (key, endpoint) -> if(key in mesh.contactIds()) lan?.rememberInvite(key,endpoint) }
    }, { mediaGrant=it; changed() }) { peer, payload ->
        if (peer !in relayPeers && peer !in localPeers) {
            recentRelayPeers[peer] = SystemClock.elapsedRealtime() + 12_000
            mesh.online(peer)
        }
        receive(peer, payload)
    }
    private val levels=mutableMapOf<String,Double>()
    private var talk:Talk?=null
    val connectedCalls get()=talk?.connected ?: 0
    fun volume(peer:String)=(levels[peer] ?: 1.0).toFloat()
    fun level(peer:String,value:Double) {
        levels[peer]=value.coerceIn(0.0,1.0)
        talk?.level(peer,value)
    }
    private fun audioEngine():Talk = talk ?: Talk(app,mesh::signal, { peer, call ->
        mesh.failVoice(peer,call)
        if(!mesh.speaking()) voiceMessage="Сбой соединения · см. журнал"
    },::changed,levels,{ peer -> if (lan?.hasRoute(peer)==true) emptyList() else relay.iceServers })
        .also { talk=it }

    private fun audioStep(stage:String, block:()->Unit):Boolean {
        try { block();return true }
        catch(e:Throwable) {
            if(e !is Exception && e !is LinkageError) throw e
            Diagnostics.event(stage+".failed",e)
            voiceMessage="Сбой аудио · см. журнал"
            return false
        }
    }
    private var lan: Lan? = null
    val active get() = mesh.current()
    private var shownProject = active?.id
    val ownerName get() = active?.member(me)?.name ?: mesh.display()
    val requestModal get() = mesh.joinRequests().let { requests ->
        requests.firstOrNull { it.notificationKey() == preferredRequest } ?:
            requests.firstOrNull { it.notificationKey() !in dismissed }
    }
    val notificationsAllowed get() = notices.allowed()
    private val tick = object : Runnable {
        override fun run() {
            refreshRoutes()
            warmVoice()
            handler.postDelayed(this, 400)
        }
    }
    init {
        AudioService.end={disableAudio()}
        if(mesh.accepted())network()
    }
    fun network() {
        if (lan != null || !mesh.accepted()) return
        netStartedAt = SystemClock.elapsedRealtime()
        lan = Lan(app, id, ::localPresence, ::receive, { alert = it }, ::changed)
        runCatching { lan?.open() }.onFailure { Diagnostics.event("network.failed",it); alert = "Нет доступа к сети" }
        handler.post(tick)
        changed()
    }

    fun foreground(value: Boolean) {
        foreground = value
        Diagnostics.event(if(value) "screen.foreground" else "screen.background")
        if (!value) {
            // A permission prompt or a screen change cannot resume microphone transmission.
            mesh.stop()
        } else {
            refreshRoutes()
            changed()
        }
    }

    private fun receive(peer: String, value: String) {
        runCatching { mesh.receive(peer, value) }.onFailure { Diagnostics.event("packet.failed",it); alert = "Пакет не прошёл проверку" }
    }

    private fun localPresence(peer: String, up: Boolean) {
        val before = peer in localPeers
        if (up) localPeers.add(peer) else localPeers.remove(peer)
        val remote = peer in relayPeers || peer in recentRelayPeers
        if (up || remote) {
            mesh.online(peer)
            if (before != up && remote) mesh.routeChanged(peer)
        } else mesh.offline(peer)
    }

    private fun updateRelayRoutes(peers: Set<String>) {
        val changed = peers union relayPeers
        relayPeers = peers
        for (peer in changed) {
            if (peer in localPeers) continue
            if (peer in peers || peer in recentRelayPeers) mesh.online(peer) else mesh.offline(peer)
        }
        usingRelay = relay.connected
        changed()
    }

    private fun refreshRoutes() {
        if (lan == null) return
        val now = SystemClock.elapsedRealtime()
        val wait = mesh.waitingForJoin()
        if (wait != null && wait.ticket != lastJoinTicket) {
            lastJoinTicket = wait.ticket
            joinStartedAt = now
            retryAt = 0
            probeAt = 0L
        }
        if (wait != null && wait.lan.isNotEmpty() && now>=probeAt && !wait.delivered) {
            probeAt = now+3000
            lan?.rememberInvite(wait.admins.first(), wait.lan)
        }
        if(wait==null) mesh.bindServer(relaySetting)
        val origin=mesh.pendingServer(relaySetting)
        val started=if (wait!=null) joinStartedAt else netStartedAt
        val contacts=mesh.contactIds()
        val remote=contacts.filterNot{it in localPeers}
        val addr=lan?.inviteAddress().orEmpty()
        lan?.networkChanged(addr)
        val use=now-started>=1000 && mesh.hasWork() && (wait==null || !wait.delivered || wait.stored)
        val state=if(use && currentProtocol(origin)) mesh.cloudState(origin,relaySetting) else "{}"
        relay.configure(if(use) origin else "",remote,state,addr)
        media.configure(mediaGrant,active?.id.orEmpty(),use && remote.any {it in relayPeers} && wait==null)
        mesh.mediaPeers(media.participants(contacts),remote)
        for (peer in recentRelayPeers.filterValues { it <= now }.keys.toList()) {
            recentRelayPeers.remove(peer)
            if (peer !in relayPeers && peer !in localPeers) mesh.offline(peer)
        }
        if (wait != null && now >= retryAt) {
            retryAt = now + if (wait.delivered) 12_000 else 3_000
            mesh.retryJoin()
            changed()
        }
    }

    fun connectionLabel(): String {
        val peers = mesh.audience(to)
        return if (peers.any { it !in localPeers }) "Интернет" else "Wi-Fi"
    }

    fun joinStatus(): String {
        val wait = mesh.waitingForJoin() ?: return ""
        if (wait.delivered) return "Ждём подтверждения администратора"
        if (wait.stored) return "Заявка на сервере. Ждём решения администратора"
        val elapsed = SystemClock.elapsedRealtime() - joinStartedAt
        if (elapsed < 1_000) return "Ищем администратора в Wi-Fi…"
        return if (mesh.linkedRelay().ifEmpty { relaySetting }.isEmpty())
            "Администратор пока недоступен. Проверьте Wi-Fi на обоих телефонах."
        else "Ищем администратора через интернет…"
    }

    fun setRelay(value: String): Boolean {
        val origin = if(value.isBlank()) defaultServer() else serverInvite(value)
        if (value.isNotBlank() && origin.isEmpty()) return false
        relaySetting = origin
        db.store("relay", origin)
        refreshRoutes()
        return true
    }

    fun sync() {mesh.sync();relay.sync()}
    fun diagnostics(result:(String)->Unit) {
        val contacts=mesh.contactIds()
        val visible=contacts.count{it in localPeers}
        val remote=contacts.count{it in relayPeers && it !in localPeers}
        val room=media.participants(contacts).size
        val report="Говорун ${BuildConfig.VERSION_NAME} · Android\n"+serverStatus()+
            "\nWi-Fi · $visible   Через сервер · $remote\nМедиасервер · $room   TURN · "+
            (if (relay.iceServers.isEmpty()) "нет параметров" else "получены параметры")
        result(report+"\nНет статистики входящего звука")
        val stats:(Long,Long)->Unit = { p,l ->
            media.incomingStats { a,b ->
                val total=p+l+a+b
                if(total>0) result(report+"\nПринято · ${p+a}   Потеряно · ${l+b} ("+
                    String.format(java.util.Locale.ROOT,"%.2f",100.0*(l+b)/total)+"%)")
            }
        }
        val engine=talk
        audioStep("voice.stats") { if(engine==null) stats(0,0) else engine.incomingStats(stats) }
    }
    fun testServer(value:String,result:(String)->Unit) {
        val address=serverInvite(value)
        if(!currentProtocol(address)) {result("Для проверки нужен полный адрес server.php");return}
        relay.test(address,result)
    }
    fun serverStatus() = when {
        !relay.connected -> "Нет соединения с сервером"
        relay.pushed -> "События онлайн · ${relay.latency} мс"
        else -> "HTTPS · ${relay.latency} мс"
    }
    fun inviteUri() = mesh.inviteWithRoutes(lan?.inviteAddress().orEmpty(), mesh.linkedRelay().ifEmpty { relaySetting })

    fun shouldRequestNotifications(): Boolean = !notices.allowed() && !settings.getBoolean("asked_notifications", false)

    fun markNotificationsRequested() { settings.edit().putBoolean("asked_notifications", true).apply() }

    fun dismissRequest(request: Join) {
        dismissed.add(request.notificationKey())
        preferredRequest = ""
        changed()
    }

    fun presentRequest(request: Join) { preferredRequest = request.notificationKey() }

    fun openIntent(intent: Intent) {
        if (intent.action == OPEN_REQUEST) {
            preferredRequest = intent.getStringExtra("joinRequest").orEmpty()
        } else {
            intent.dataString?.let(::link)
        }
    }

    private fun notice(text: String) { handler.post { alert = text } }

    fun switchTheme(){light=!light;db.store("theme",if(light)"light" else "dark")}

    fun navigate(where: String) {
        stop()
        page = where
        if (where.isNotEmpty()) mesh.prepareVoice("")
    }

    fun target(destination: String) {
        if (destination == to) return
        val type=when {
            destination.startsWith("g:") -> "group"
            destination.startsWith("u:") -> "person"
            destination=="all" -> "all"
            else -> "none"
        }
        Diagnostics.event("select.$type.begin")
        stop()
        // Tear down the previous outgoing channel. Selection never opens a new one.
        mesh.prepareVoice("")
        to = destination
        voiceMessage=""
        Diagnostics.event("select.$type.done recipients="+mesh.audience(to).size)
    }

    fun warmVoice() {
        if (foreground && page.isEmpty() && mesh.speaking()) mesh.prepareVoice(to)
    }
    fun stop() { mesh.stop() }
    fun disableAudio() { mesh.stopAll(); talk?.let { audioStep("voice.disable") { it.disable() } }; changed() }

    fun pressIntercom(): Boolean {
        if (mesh.latched()) { mesh.stop(); return false }
        val recipients=mesh.audience(to)
        if (recipients.isEmpty()) return false
        if (app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return false
        Diagnostics.event("ptt.press recipients="+recipients.size+" lan="+recipients.count { it in localPeers })
        var enabled=false
        if (!audioStep("voice.enable") { enabled=audioEngine().enable() }) return false
        if (!enabled) {
            Diagnostics.event("audio.focus.denied")
            voiceMessage = "Микрофон сейчас недоступен"
            return false
        }
        voiceMessage = ""
        return mesh.pressVoice(to)
    }

    fun microphoneResult(allowed: Boolean) {
        Diagnostics.event("permission.microphone granted=$allowed")
        if (!allowed) voiceMessage = "Разрешите микрофон в настройках телефона"
        else voiceMessage = ""
    }
    fun link(value:String){
        if(value.isBlank())return
        if(!value.trim().startsWith("govorun://join/")){alert="Нужна ссылка проекта «Говорун»";return}
        inviteLink=value.trim();navigate("join")
    }
    override fun changed() {
        val project = active?.id
        if (shownProject != project) {
            shownProject = project
            to = ""
        }
        revision++
        notices.update(mesh.joinRequests(), mesh::projectTitle)
    }
    override fun persist(value:String){
        local.execute{runCatching{db.store("net",value)}.onFailure{notice("Не удалось сохранить изменения. Проверьте память.")}}
    }
    override fun token()=randomId()
    override fun now()=System.currentTimeMillis()
    override fun sign(text:String)=id.signature(text)
    override fun verify(who:String,text:String,signature:String)=id.check(who,text,signature)
    override fun output(peer: String, payload: String) {
        if (lan?.send(peer, payload) { relay.send(peer, payload) } != true) relay.send(peer, payload)
    }
    override fun voice(peer:String,action:String,data:String) {
        // Action comes from Mesh, never from arbitrary message data. Do not log SDP or identifiers.
        Diagnostics.event("voice.$action")
        if(action.startsWith("sfu")) {
            if(!audioStep("media.$action") { media.action(peer,action,data) })
                handler.post { mediaFailed() }
            return
        }
        val ok=audioStep("voice.$action") {
            val engine=if(action=="offer" || action=="dial") audioEngine() else talk
            engine?.action(peer,action,data)
        }
        if(!ok && !action.startsWith("close-")) {
            val call=data.substringBefore('|')
            handler.post { mesh.failVoice(peer,call) }
        }
    }
    fun has(hash:String)=db.has(hash)
    fun attach(uri:Uri){
        val room=active?.id?:return
        val destination=to
        val resolver=app.contentResolver
        io.execute {
            runCatching {
                val name=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use{
                    if(it.moveToFirst())it.getString(0)else null }?:"Вложение"
                val (hash,size)=requireNotNull(resolver.openInputStream(uri)).use{db.ingest(it)}
                handler.post{
                    if(room!=active?.id||to!=destination||!mesh.chat(destination,name.take(250),hash,size))
                        alert="Отправка отменена. Проверьте проект и адресата."
                    else changed()
                }
            }.onFailure{notice("Не удалось прочитать файл")}
        }
    }
    fun export(n:Note,uri:Uri){
        io.execute{
            runCatching{
                requireNotNull(app.contentResolver.openOutputStream(uri)).use{out->db.stream(n.fileHash){out.write(it)}}
                notice("Файл сохранён")
            }.onFailure{notice("Не удалось сохранить файл")}
        }
    }
    override fun file(peer:String,id:String,action:String,data:String){
        if(action=="send"&&has(data)){
            transfers.execute {
                runCatching{
                    var i=0
                    db.stream(data){chunk->
                        val block=(i++).toString()+":"+chunk.url()
                        handler.post{mesh.respondFile(peer,id,block)}
                        Thread.sleep(16)
                    }
                    handler.post{mesh.respondFile(peer,id,"end")}
                }
            }
        }else if(action=="receive"){
            io.execute{
                val hash=data.substringBefore("|")
                val len=data.substringAfter('|').substringBefore('|').toLongOrNull()?:return@execute
                val block=data.substringAfter('|').substringAfter('|')
                if(!hash.matches(Regex("[a-f0-9]{64}")))return@execute
                val tmp=File(app.cacheDir,"part-$hash")
                runCatching{
                    if(block=="end"){
                        if(len==0L)tmp.writeBytes(byteArrayOf())
                        tmp.inputStream().buffered().use{db.ingest(it,hash,len)}
                        tmp.delete();handler.post{changed();alert="Вложение загружено"}
                    } else {
                        val index=block.substringBefore(':').toLong()
                        val bytes=block.substringAfter(':').decode()
                        require(index>=0&&bytes.size<=49152)
                        if(index==0L)tmp.delete()
                        require(tmp.length()==index*49152L&&tmp.length()+bytes.size<=len)
                        tmp.appendBytes(bytes)
                    }
                }.onFailure{tmp.delete();notice("Передача файла прервана. Запросите ещё раз.")}
            }
        }
    }
    fun clearFiles(){io.execute {db.eraseFiles();handler.post{changed();alert="Копии вложений удалены"}}}
    override fun onCleared(){
        handler.removeCallbacks(tick)
        AudioService.end=null;mesh.stopAll();lan?.close();relay.close();media.close();talk?.dispose()
        transfers.shutdownNow();io.shutdownNow();local.execute{db.close()};local.shutdown()
    }
}
