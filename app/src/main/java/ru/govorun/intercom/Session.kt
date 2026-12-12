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
    private var syncAt=0L
    private var netStartedAt = 0L
    var wifiReady by mutableStateOf(wifiConnected(app))
        private set
    private var nextStatus = 0L
    private val vpnNotice = VpnNotice()
    var vpnActive by mutableStateOf(false)
        private set
    var showVpnNotice by mutableStateOf(false)
        private set
    fun dismissVpnNotice() { vpnNotice.dismiss(); showVpnNotice=false }

    var refreshing by mutableStateOf(false)
        private set
    private val endRefresh=Runnable { refreshing=false }
    private var probeAt = 0L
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
    private val secondary=mutableMapOf<String,RelayLink>()
    private val relay=makeRelay(true)
    private fun makeRelay(primary:Boolean):RelayLink=RelayLink(app,id,db,{ ok->
        if(primary){
            if(usingRelay!=ok)DeviceReports.event(if(ok)"relay.connected" else "relay.failed")
            usingRelay=ok;changed()
        }
    },
        { origin,data,accepted ->if(origin==reportServer)finishRefresh();mesh.cloudInput(origin,relaySetting,data);mesh.archived(accepted)
            val theme=mesh.deviceTheme()
            if(theme.isNotEmpty() && light!=(theme=="light")){light=theme=="light";db.store("theme",theme)}
        },
        { origin,peer,payload,done ->
            if(mesh.archiveInput(origin,relaySetting,peer,payload)) {
                DeviceReports.event("message.received",sample=true)
                local.execute { if(!writeFailed) done() }
            }
        },::notice)
    @Volatile private var writeFailed=false
    private val levels=mutableMapOf<String,Double>()
    @Volatile private var talk:Talk?=null
    private var ring: android.media.Ringtone? = null
    fun volume(peer:String)=(levels[peer] ?: 1.0).toFloat()
    fun level(peer:String,value:Double) {
        levels[peer]=value.coerceIn(0.0,1.0)
        talk?.level(peer,value)
    }
    private fun audioEngine():Talk = talk ?: Talk(app,requireNotNull(lan),mesh::audioArrived,mesh::stop) { id ->
        mesh.failTransmission(id)
        voiceMessage="Передача остановлена. Проверьте Wi-Fi и микрофон"
    }.also { engine->levels.forEach{(peer,v)->engine.level(peer,v)};talk=engine }

    private fun audioStep(stage:String, block:()->Unit):Boolean {
        try { block();return true }
        catch(e:Throwable) {
            if(e !is Exception && e !is LinkageError) throw e
            DeviceReports.event(if(stage.contains("rx"))"playback.failed" else "mic.failed",error=DeviceReports.category(e))
            Diagnostics.event(stage+".failed",e)
            voiceMessage="Сбой аудио · см. журнал"
            return false
        }
    }
    private var networkStarted=false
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
            mesh.voiceTick()
            handler.postDelayed(this,if(active!=null)400L else if(foreground)1000L else 3000L)
        }
    }
    init {
        if(mesh.deviceTheme().isEmpty() && !db.fetch("theme").isNullOrEmpty())mesh.setTheme(light)
        AudioService.end={disableAudio()}
        AudioService.leave={if(active==null && mesh.awaiting())mesh.cancelJoin() else leaveProject()}
        reportContext()
        if(mesh.accepted())network()
    }
    fun network() {
        if(!mesh.accepted() || networkStarted)return
        networkStarted=true
        netStartedAt=SystemClock.elapsedRealtime()
        reportContext()
        alignLan()
        handler.post(tick)
        changed()
    }

    private fun closeLan(){
        val previous=lan ?:return
        mesh.stopAll();talk?.dispose();talk=null
        previous.close();lan=null
        localPeers.toList().forEach{localPresence(it,false)}
    }
    private fun alignLan() {
        if(!networkStarted)return
        if(!mayOpenLan(Build.VERSION.SDK_INT,permissionState()==1)){closeLan();return}
        if(lan!=null)return
        val next=Lan(app,id,::localPresence,::receive,{alert=it},{call,bytes,ip->talk?.packet(call,bytes,ip)},::changed)
        lan=next
        runCatching{next.open()}.onFailure{Diagnostics.event("network.failed",it);alert="Нет доступа к Wi-Fi"}
        DeviceReports.event("permission.state",Build.VERSION.SDK_INT,permissionState())
    }

    fun foreground(value: Boolean) {
        foreground = value
        DeviceReports.event(if(value)"screen.foreground" else "screen.background")
        if(value)alignLan()
        Diagnostics.event(if(value) "screen.foreground" else "screen.background")
        if (!value) {
            mesh.releaseVoice()
        } else {
            updateProjectService(true)
            refreshRoutes()
            changed()
        }
    }
    fun resumed(){
        wifiReady=wifiConnected(app)
        if(checkAfterSettings){checkAfterSettings=false;retryLan()}
        updateProjectService(true)
        changed()
    }
    private fun updateProjectService(retry:Boolean=false){
        val pending=active==null && mesh.awaiting()
        val title=(active?.title ?: "Заявка на вступление".takeIf {pending})?.takeIf { mesh.accepted() && !needsLanGrant }
        AudioService.project(app,title,foreground,retry,pending)
    }
    fun leaveProject(){
        disableAudio()
        target("")
        mesh.home()
        page=""
    }
    private fun finishRefresh(){handler.removeCallbacks(endRefresh);refreshing=false}
    fun refreshStatuses(){
        if(!networkStarted)return
        refreshing=true
        handler.removeCallbacks(endRefresh)
        handler.postDelayed(endRefresh,7000)
        nextStatus=0;syncAt=0;probeAt=0
        lan?.requestStatus()
        refreshRoutes()
        relay.sync();secondary.values.forEach {it.sync()}
    }

    private fun receive(peer: String, value: String) {
        if(value.length<=8192 && DeviceReports.enabled(reportServer)) {
            when(runCatching{org.json.JSONObject(value).optString("type")}.getOrNull()){
                "note"->DeviceReports.event("message.received",sample=true)
                "join"->DeviceReports.event("join.pending",sample=true)
            }
        }
        runCatching { mesh.receive(peer, value) }.onFailure { Diagnostics.event("packet.failed",it); alert = "Пакет не прошёл проверку" }
    }

    private fun localPresence(peer: String, up: Boolean) {
        DeviceReports.event(if(up)"peer.online" else "peer.offline",sample=true)
        if(up) {localPeers.add(peer);mesh.online(peer)}
        else {localPeers.remove(peer);mesh.offline(peer)}
    }

    private fun refreshRoutes() {
        if(!networkStarted)return
        val now = SystemClock.elapsedRealtime()
        val wait = mesh.waitingForJoin()
        if (wait != null && wait.ticket != lastJoinTicket) {
            lastJoinTicket = wait.ticket
            joinStartedAt = now
            nextStatus = 0
            probeAt = 0L
        }
        if (wait != null && wait.lan.isNotEmpty() && now>=probeAt && lan?.hasRoute(wait.admins.first())!=true) {
            probeAt = now+if(wait.delivered)60_000 else 10_000
            lan?.rememberInvite(wait.admins.first(), wait.lan)
        }
        if(wait==null) mesh.bindServer(relaySetting)
        val origin=mesh.pendingServer(relaySetting)
        val started=if (wait!=null) joinStartedAt else netStartedAt
        if(now>=syncAt) {
            reportContext()
            wifiReady=wifiConnected(app)
            vpnActive=vpnOnDefaultRoute(app)
            val recipients=wait?.admins ?: active?.people?.keys.orEmpty()
            showVpnNotice=vpnNotice.update(vpnActive, foreground && !needsLanGrant && (active!=null || wait!=null),
                recipients.any { it in localPeers }, now)
            alignLan()
            syncAt=now+1800
            lan?.networkChanged(lan?.inviteAddress().orEmpty(),mesh.contactIds())
            val use=now-started>=1000 && (mesh.hasWork() || DeviceReports.enabled(origin)) && currentProtocol(origin)
            val other=if(use)mesh.statusServers(relaySetting).filter {it!=origin}.toSet() else emptySet()
            for(stale in secondary.keys-other)secondary.remove(stale)?.close()
            if(use){
                configureServer(relay,origin)
                for(server in other)configureServer(secondary.getOrPut(server){makeRelay(false)},server)
            }else relay.configure("","{}",emptyList(),emptyList())
        }
        if(now>=nextStatus){
            nextStatus=now+60_000
            mesh.adminRoutes().forEach {lan?.probeAdmin(it.admin,it.address)}
            mesh.refreshStatus()
            changed()
        }
    }

    private fun configureServer(link:RelayLink,server:String){
        link.configure(server,mesh.cloudState(server,relaySetting),mesh.outbox(server,relaySetting),mesh.attachments(server,relaySetting),
            active?.isAdmin(me) == true && mesh.linkedRelay().ifEmpty { relaySetting } == server)
    }
    val reportServer get()=mesh.pendingServer(relaySetting)
    private fun reportContext(){
        val server=reportServer
        val room=active?.id.orEmpty().takeIf{mesh.waitingForJoin()==null && mesh.linkedRelay().ifEmpty{relaySetting}==server}.orEmpty()
        DeviceReports.context(server,room)
    }
    fun reportToggle(on:Boolean) {
        reportContext()
        DeviceReports.toggle(reportServer,on)
        if(on) {
            lan?.snapshot()
            DeviceReports.event("permission.state",Build.VERSION.SDK_INT,permissionState())
            DeviceReports.event("peer.count",mesh.contactIds().size,localPeers.count{it in mesh.contactIds()})
            DeviceReports.event("snapshot.audio",talk?.received?.toInt() ?:0,mesh.liveListeners)
            DeviceReports.event(if(usingRelay)"relay.connected" else "relay.failed")
        }
        syncAt=0;refreshRoutes();changed()
    }
    fun loadReports(room:String,device:String,done:(org.json.JSONObject?)->Unit){
        if(active?.id!=room || active?.isAdmin(me)!=true){done(null);return}
        relay.readReports(reportServer,room,device){done(it.takeIf{active?.id==room && active?.isAdmin(me)==true})}
    }
    val networkPermission get()=localNetworkPermission(Build.VERSION.SDK_INT)
    fun permissionState():Int {
        val permission=networkPermission ?:return -1
        return if(app.checkSelfPermission(permission)==PackageManager.PERMISSION_GRANTED)1 else 0
    }
    val needsLanGrant get()=!mayOpenLan(Build.VERSION.SDK_INT,permissionState()==1)
    val discoveryCode get()=if(needsLanGrant)7 else lan?.discoveryCode ?:0
    var checkAfterSettings=false
    fun askedLanPermission()=settings.getBoolean("asked-"+networkPermission,false)
    fun markLanPrompt(){
        settings.edit().putBoolean("asked-"+networkPermission,true).apply()
        DeviceReports.event("permission.prompt",Build.VERSION.SDK_INT)
    }
    fun lanPermissionResult(ok:Boolean){
        DeviceReports.event("permission.result",Build.VERSION.SDK_INT,if(ok)1 else 0)
        if(ok)retryLan() else {alignLan();changed()}
    }
    fun retryLan(){
        // Recreate listeners and Wi-Fi-bound sockets so an earlier OS denial cannot persist in them.
        if(lan!=null && (lan?.discoveryCode!=0 || needsLanGrant))closeLan()
        alignLan()
        lan?.retry()
        DeviceReports.event("permission.state",Build.VERSION.SDK_INT,permissionState())
        updateProjectService(true)
        syncAt=0;refreshRoutes();changed()
    }
    fun connectionLabel()="Wi-Fi"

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
        syncAt=0
        refreshRoutes()
        return true
    }

    fun sync() { refreshStatuses() }
    fun filesNow(){sync();relay.filesNow()}
    fun sendReportsNow(){
        if(!DeviceReports.enabled(reportServer))return
        lan?.snapshot();DeviceReports.retry(reportServer)
        DeviceReports.event("permission.state",Build.VERSION.SDK_INT,permissionState())
        refreshStatuses()
    }
    fun diagnostics(result:(String)->Unit) {
        val local=active?.members()?.count{it.id!=me && mesh.isOnline(it.id)} ?:0
        result("Говорун "+BuildConfig.VERSION_NAME+" · Android\nЛокально · "+local+
            "   Подтвердили звук · "+mesh.liveListeners+"\nРассылка · адресная"+
            "\nКадров отправлено · "+(talk?.sent?:0)+"\nПакетов получено · "+(talk?.received?:0)+"   Восстановление · "+(talk?.concealed?:0)+
            "\nСинхронизация · "+serverStatus())
    }
    fun testServer(value:String,result:(String)->Unit) {
        val address=serverInvite(value)
        if(!currentProtocol(address)) {result("Для проверки нужен полный адрес server.php");return}
        relay.test(address,result)
    }
    fun serverStatus() = when {
        !relay.connected -> "Нет соединения с сервером"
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

    fun switchTheme(){light=!light;mesh.setTheme(light);db.store("theme",if(light)"light" else "dark")}

    fun navigate(where: String) {
        DeviceReports.event("screen.open",reportScreens.indexOf(where))
        stop()
        page = where
        if (where.isNotEmpty()) mesh.prepareVoice("")
    }

    private val reportScreens=listOf("","help","journal","admin","deviceLogs","chat","invite","join","new","mix","member","matrix","requests")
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
        if(type!="none")DeviceReports.event("selection."+type,mesh.audience(to).size)
        Diagnostics.event("select.$type.done recipients="+mesh.audience(to).size)
    }

    fun lockPtt(){if(!mesh.latched()){mesh.lockVoice();if(mesh.latched())DeviceReports.event("ptt.lock")}}
    fun startConversation(person: String) { if (!mesh.call(person)) notice("Звонок недоступен") }
    fun openConference(group: String) { if (!mesh.enterConference(group)) notice("Не удалось войти в конференцию") }
    fun warmVoice() { mesh.voiceTick() }
    fun stop() { mesh.stop() }
    fun disableAudio() { mesh.stopAll(); talk?.let { audioStep("voice.disable") { it.disable() } }; changed() }

    fun pressIntercom(): Boolean {
        if (mesh.latched()) { mesh.stop(); return false }
        val recipients=mesh.audience(to)
        DeviceReports.event("ptt.press",recipients.size,localPeers.size)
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
        DeviceReports.event("mic.state",if(allowed)1 else 0)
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
            reportContext()
            nextStatus=0;syncAt=0
            to = ""
        }
        updateProjectService()
        val ringing = mesh.conversation().state == "ringing"
        if (ringing && ring == null) {
            ring = runCatching {
                android.media.RingtoneManager.getRingtone(app, android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE))
                    ?.apply { isLooping = true; play() }
            }.getOrNull()
        } else if (!ringing && ring != null) { ring?.stop(); ring = null }
        revision++
        notices.update(mesh.joinRequests(), mesh::projectTitle)
    }
    override fun persist(value:String){
        syncAt=0L
        local.execute{runCatching{db.store("net",value);writeFailed=false}.onFailure{writeFailed=true;notice("Не удалось сохранить изменения. Проверьте память.")}}
    }
    override fun token()=randomId()
    override fun now()=System.currentTimeMillis()
    override fun sign(text:String)=id.signature(text)
    override fun verify(who:String,text:String,signature:String)=id.check(who,text,signature)
    override fun output(peer: String, payload: String) {
        lan?.send(peer,payload) { Diagnostics.event("lan.control.failed") }
    }
    override fun voice(peer:String,action:String,data:String) {
        when(action){"timeout"->DeviceReports.event("ptt.timeout");"stop"->DeviceReports.event("ptt.stop");"rx"->DeviceReports.event("ptt.received")}
        if(action=="timeout"){ voiceMessage="Нет подтверждения звука. Проверьте Wi-Fi";return }
        if(!action.startsWith("heard"))Diagnostics.event("lan.$action")
        val ok=audioStep("lan.$action") {
            val engine=if(action=="rx" || action=="tx") audioEngine() else talk
            if (action == "tx") check(engine?.enable() == true)
            engine?.action(peer,action,data)
        }
        if(!ok && action=="tx") handler.post{mesh.failTransmission(data.substringBefore('|'))}
    }
    fun has(hash:String)=db.has(hash)
    fun attach(uri:Uri, libraryGroup: String? = null){
        val room=active?.id?:return
        val destination=to
        val resolver=app.contentResolver
        io.execute {
            runCatching {
                val name=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use{
                    if(it.moveToFirst())it.getString(0)else null }?:"Вложение"
                val (hash,size)=requireNotNull(resolver.openInputStream(uri)).use{db.ingest(it)}
                handler.post{
                    val sent = room == active?.id && if (libraryGroup != null) mesh.publishFile(libraryGroup, name.take(250), hash, size)
                        else to == destination && mesh.chat(destination,name.take(250),hash,size)
                    if(!sent)
                        alert="Отправка отменена. Проверьте проект и адресата."
                    else changed()
                }
            }.onFailure{notice("Не удалось прочитать файл")}
        }
    }
    fun requestFile(note: Note) {
        val local = mesh.request(note.id)
        configureServer(relay, mesh.pendingServer(relaySetting))
        relay.filesNow()
        if (local) notice("Запрос отправлен участникам в локальной сети")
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
        if(action=="send")DeviceReports.event("file.transfer",sample=true)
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
        AudioService.project(app,null,false);AudioService.leave=null;AudioService.end=null;mesh.stopAll();lan?.close();relay.close();secondary.values.forEach {it.close()};talk?.dispose()
        transfers.shutdownNow();io.shutdownNow();local.execute{db.close()};local.shutdown()
    }
}
