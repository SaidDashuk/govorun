package ru.govorun.core

import kotlinx.serialization.*
import kotlinx.serialization.json.Json

// All calls into Mesh run on the platform's UI thread. The Port owns I/O and device keys.
interface Port {
    fun token():String
    fun now():Long
    fun sign(text:String):String
    fun verify(who:String,text:String,signature:String):Boolean
    fun output(peer:String,payload:String)
    fun persist(value:String)
    fun voice(peer:String,action:String,data:String)
    fun file(peer:String,id:String,action:String,data:String)
    fun changed()
}

@Serializable
data class Change(val room:String,val seq:Long,val key:String,val actor:String,val op:String,
    val target:String,val value:String,val name:String="",val groups:String="",val sig:String="")

@Serializable
data class Note(val room:String,val id:String,val author:String,val target:String,val text:String,
    val fileHash:String,val size:Long,val at:Long,val authorName:String,val sig:String="",val revision:String="",val fileSecret:String="",
    val library:Boolean=false)

@Serializable private data class PendingNote(val peer:String,val note:String)
data class ArchiveJob(val id:String,val peer:String,val payload:String)
data class ReplicaJob(val room: String, val id: String, val peer: String, val target: String, val attachment: String, val payload: String)
data class AuditEntry(val sequence: Long, val actor: String, val device: String, val operation: String,
    val target: String, val previous: String, val value: String, val applied: Boolean)


@Serializable
data class Join(
    val room: String, val key: String, val name: String,
    val ticket: String = "", val at: Long = 0, val status: String = "pending"
)
@Serializable
data class Wait(
    val room: String, val admins: List<String>, val name: String,
    val ticket: String = "", val lan: String = "", val relay: String = "",
    val delivered: Boolean = false, val stored: Boolean = false, val stayOnList:Boolean=false,
)
@Serializable data class AdminRoute(val admin:String,val address:String)
@Serializable
private data class Directory(val rooms:List<String>, val books:Map<String,List<Change>>,
    val waiting:Wait?, val rejected:List<Join>, val active:String, val cancelled:List<Wait>,
    val theme:String="",val themeAt:Long=0)
@Serializable
private data class DirectoryReply(val theme:String="",val themeAt:Long=0,val requests:List<Join> = emptyList(),
    val books:Map<String,List<Change>> = emptyMap(), val decision:String = "", val stored:String="", val cancelled:List<String> = emptyList())
@Serializable
private data class State(
    val books:MutableMap<String,MutableList<Change>> = mutableMapOf(),
    val messages:MutableList<Note> = mutableListOf(),var active:String="",
    var waiting:Wait?=null,val cancelled:MutableList<Wait> = mutableListOf(),val requests:MutableList<Join> = mutableListOf(),
    val blocked:MutableSet<String> = mutableSetOf(),val hidden:MutableSet<String> = mutableSetOf(),
    var theme:String="",var themeAt:Long=0,
    var accept:String="",var acceptedAt:Long=0,var display:String="",
    val awaitingArchive:MutableMap<String,PendingNote> = mutableMapOf(),
    val roomRelays: MutableMap<String, String> = mutableMapOf(),
    val inviteRoutes:MutableMap<String,AdminRoute> = mutableMapOf()
)
@Serializable
private data class Packet(val type:String,val room:String,val subject:String="",val text:String="",
    val key:String="",val edits:List<Change> = emptyList(),val notes:List<Note> = emptyList(),
    val inRoom:Boolean?=null,val conversations:Boolean=false,val directAudio:Boolean=false)
private val json=Json { ignoreUnknownKeys=true; encodeDefaults=false }
private const val version="2026-12-07.4"
private const val prefix="govorun://join/"

class Mesh(val me:String, private val port:Port, saved:String) {
    private val state=if(saved.isEmpty()) State() else json.decodeFromString<State>(saved)
    private val rooms=mutableMapOf<String,Room>()
    private val links=mutableSetOf<String>()
    private val voiceRoom=mutableMapOf<String,String>()
    private val conversationDevices=mutableSetOf<String>()
    private var publishedRoom=state.active
    private var voiceVisible=true
    private var voiceLocked = false
    private val pendingFiles=mutableMapOf<String,String>()
    private val known=state.messages.map{it.id}.toMutableSet()
    private var activeTarget=""
    private var lastError=""
    init { state.books.forEach { (id,book)-> rebuild(id,book)?.let {rooms[id]=it} } }
    fun accepted()=state.accept==version
    fun acceptedAt()=state.acceptedAt
    fun accept() {state.accept=version;state.acceptedAt=port.now();save()}
    fun display()=state.display
    fun current()=rooms[state.active]?.takeIf {me in it.people}
    fun projects()=rooms.values.filter{me in it.people && it.id !in state.hidden}
    fun pending() = joinHistory(state.active).filter { it.status == "pending" }
    fun linked(peer: String): Boolean = peer in links
    fun room(id: String): Room? = rooms[id]?.takeIf { me in it.people }
    fun projectServer(id: String, fallback: String): String = state.roomRelays[id] ?: fallback

    fun joinRequests(): List<Join> = state.requests.filter {
        it.status == "pending" && rooms[it.room]?.isAdmin(me) == true
    }

    fun joinHistory(room: String): List<Join> =
        state.requests.filter { it.room == room && rooms[room]?.isAdmin(me) == true }.asReversed()

    fun projectTitle(id: String): String = rooms[id]?.title.orEmpty()
    fun audit(limit: Int): List<AuditEntry> {
        val current = current()?.takeIf { it.isAdmin(me) } ?: return emptyList()
        val book = state.books[current.id].orEmpty().sortedWith(order())
        val start = book.firstOrNull() ?: return emptyList()
        val room = Room.create(start.room, start.value, start.actor, start.name, start.target)
        val entries = ArrayDeque<AuditEntry>()
        for (change in book.drop(1)) {
            val actor = room.member(change.actor)?.name ?: current.member(change.actor)?.name.orEmpty()
            val target = room.member(change.target)?.name ?: room.groups[change.target] ?: change.name.ifEmpty { change.target }
            val previous = when (change.op) {
                "title" -> room.title
                "group", "delGroup" -> room.groups[change.target].orEmpty()
                "role" -> room.member(change.target)?.role.orEmpty()
                "groups" -> room.member(change.target)?.memberships.orEmpty().mapNotNull { room.groups[it] }.joinToString(", ")
                "admin" -> if (room.isAdmin(change.target)) "1" else "0"
                "allow", "deny", "default" -> if (room.can(change.target, change.value)) "Разрешено" else "Запрещено"
                "priority" -> if (room.priority(change.target)) "1" else "0"
                else -> ""
            }
            val applied = apply(room, change)
            val value = when (change.op) {
                "allow", "deny", "default" -> (if (room.can(change.target, change.value)) "Разрешено" else "Запрещено") +
                    " · " + when {
                        change.value.startsWith("u:") -> room.member(change.value.drop(2))?.name.orEmpty()
                        else -> room.groups[change.value.drop(2)].orEmpty()
                    }
                "groups" -> change.value.split(',').mapNotNull { room.groups[it] }.joinToString(", ")
                else -> change.value
            }
            entries.addLast(AuditEntry(change.seq, actor, change.actor, change.op, target, previous, value, applied))
            if (entries.size > limit.coerceIn(1, 500)) entries.removeFirst()
        }
        return entries.reversed()
    }
    fun awaiting() = state.waiting != null
    fun waitingForJoin(): Wait? = state.waiting

    fun cancelJoin() {
        val wait = state.waiting ?: return
        state.waiting = null
        if (!wait.delivered || wait.stored) {
            state.cancelled.add(wait)
            if (state.cancelled.size>32) state.cancelled.removeAt(0)
        }
        save()
        wait.admins.forEach { send(it, Packet("joinCancel", wait.room, key = wait.ticket)) }
    }
    fun isOnline(peer:String)=current()?.let { isOnlineIn(it.id,peer) } ?: false
    fun isOnlineIn(room:String,peer:String):Boolean {
        if(rooms[room]?.people?.containsKey(peer)!=true)return false
        return if(peer==me)voiceVisible && state.active==room else peer in links && voiceRoom[peer]==room
    }
    fun availableIn(room:String)=rooms[room]?.people?.keys?.count { isOnlineIn(room,it) } ?: 0
    fun setVoiceAvailable(value:Boolean) {
        if(voiceVisible==value)return
        voiceVisible=value
        if(!value)stopAll()
        current()?.let { announceRoom(it,false) }
        port.changed()
    }
    private fun announceRoom(room:Room,request:Boolean){
        if(me !in room.people)return
        for(peer in links.toList())if(peer in room.people && !blocked(peer))
            send(peer,summary(room,peer,if(request)"" else "reply"))
    }
    fun talkingTo()=activeTarget
    fun speaking()=activeTarget.isNotEmpty()
    fun latched() = voiceLocked
    fun error()=lastError
    fun dismiss(){lastError="";port.changed()}
    fun blocked(id:String)=id in state.blocked
    fun status(reason:String){lastError=reason;port.changed()}
    private fun save(){
        val previous=publishedRoom
        publishedRoom=state.active
        port.persist(json.encodeToString(state))
        if(previous!=publishedRoom){
            rooms[previous]?.let { announceRoom(it,false) }
            current()?.let { announceRoom(it,true) }
        }
        port.changed()
    }
    private fun send(peer:String,p:Packet){
        if(peer in links && peer!=me)port.output(peer,json.encodeToString(p))
    }
    private fun verify(e:Change)=port.verify(e.actor,json.encodeToString(e.copy(sig="")),e.sig)
    private fun verify(n:Note)=port.verify(n.author,json.encodeToString(n.copy(sig="")),n.sig)
    private fun order()=compareBy<Change>({it.seq},{
        if(it.op=="deny"||it.op=="remove"||it.op=="admin"&&it.value=="0")1 else 0
    },{it.key})
    private fun apply(r:Room,e:Change):Boolean=when(e.op){
        "add"->r.add(e.actor,e.target,e.name,e.value,e.groups.split(',').filter{it.isNotBlank()}.toSet())
        else->r.change(e.actor,e.op,e.target,e.value)
    }
    private fun rebuild(id:String,edits:List<Change>,authorities:MutableSet<String>?=null):Room? {
        val sorted=edits.sortedWith(order())
        val first=sorted.firstOrNull()?:return null
        if(first.op!="create"||first.seq!=0L||first.actor!=id.substringAfter('~')||
            first.target !in listOf("film","event","empty"))return null
        val r=Room.create(id,first.value,first.actor,first.name,first.target)
        authorities?.add(first.actor)
        for(e in sorted.drop(1)) if(apply(r,e) && e.op=="admin" && r.isAdmin(e.target)) authorities?.add(e.target)
        return r
    }
    private fun merge(peer:String,p:Packet){
        if(p.edits.isEmpty())return
        val old=rooms[p.room]
        val request=state.waiting?.takeIf{it.room==p.room && peer in it.admins}
        if(old==null && request==null)return
        if(old!=null && peer !in old.people && request==null)return
        val book=state.books[p.room].orEmpty()
        val ids=book.map{it.key}.toSet()
        val fresh=p.edits.filter{it.key !in ids}.distinctBy{it.key}
        if(fresh.isEmpty()||book.size+fresh.size>4096||fresh.any{it.room!=p.room||it.seq<0||it.seq>Long.MAX_VALUE/2||!verify(it)})return
        val authorities = mutableSetOf<String>()
        val r=rebuild(p.room,book+fresh,authorities)?:return
        val accepted=fresh.filter { it.actor in authorities }
        if (accepted.isEmpty()) return
        val union=(book+accepted).sortedWith(order())
        if(old==null && (me !in r.people||!r.isAdmin(peer)))return
        state.books[p.room]=union.toMutableList();rooms[p.room]=r
        if (p.room == state.active) reconcileVoice(r)
        markApproved(r)
        if(request!=null && me in r.people){
            if (request.relay.isNotEmpty()) state.roomRelays[p.room] = request.relay
            rememberAdmin(r,request.admins,request.lan)
            if(!request.stayOnList){stopAll();state.active=p.room}
            state.display=request.name;state.waiting=null;state.hidden.remove(p.room)
        }
        if(me !in r.people){
            state.inviteRoutes.remove(p.room)
            state.messages.removeAll { it.room==p.room }
            if(state.active==p.room)state.active=""
            lastError="Доступ к проекту отозван"
        }else {
            state.messages.removeAll {it.room==p.room && it.target.startsWith("g:") && !r.history(me,it.target) && it.author!=me}
        }
        save()
        if(me in r.people) {
            // Only newly observed operations are forwarded, with duplicate suppression.
            for(other in links.toList())if(other!=peer && other in r.people)send(other,Packet("log",p.room,edits=accepted))
            if(request!=null || old?.member(me)?.memberships!=r.member(me)?.memberships)sync()
        }
    }
    private fun sign(e:Change)=e.copy(sig=port.sign(json.encodeToString(e)))
    fun create(title:String,name:String,kind:String="film"):Boolean {
        if(title.isBlank()||name.isBlank()||title.length>80||name.length>100||kind !in listOf("film","event","empty"))return false
        stopAll()
        val id=port.token()+"~"+me
        val e=sign(Change(id,0,port.token(),me,"create",kind,title.trim(),name.trim()))
        val book=mutableListOf(e)
        state.books[id]=book;rooms[id]=rebuild(id,book)!!
        state.active=id;state.display=name.trim();state.waiting=null;save()
        return true
    }
    fun select(id:String) {
        if(rooms[id]?.people?.containsKey(me)!=true)return
        stopAll();state.active=id;save();sync()
    }
    fun home(){
        stopAll();state.active=""
        state.waiting=state.waiting?.copy(stayOnList=true)
        save()
    }
    fun invite(): String = inviteWithRoutes("", "")

    fun inviteWithRoutes(lan: String, relay: String): String {
        val room = current() ?: return ""
        val admins = room.members().filter { it.admin }
            .sortedWith(compareBy({ it.id != me }, { !isOnline(it.id) }))
            .take(4).joinToString(",") { it.id }
        return buildString {
            append(prefix).append(room.id).append("?via=").append(admins)
            if (lan.isNotEmpty() && room.isAdmin(me)) append("&lan=").append(lan)
            val origin = bindServer(relay)
            if (origin.isNotEmpty()) append("&relay=").append(origin.replace("#","%23"))
        }
    }

    fun join(link:String,name:String)=join(link,name,false)
    fun requestMembership(link:String,name:String)=join(link,name,true)
    private fun join(link: String, name: String,stayOnList:Boolean): Boolean {
        val value = link.trim()
        if (!value.startsWith(prefix) || name.isBlank() || name.length > 100 || value.length > 2048)
            return false
        val id = value.removePrefix(prefix).substringBefore('?')
        val query = value.substringAfter('?', "").split('&')
            .associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val admins = query["via"].orEmpty().split(',').distinct()
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,64}~[A-Za-z0-9._-]{1,220}")) ||
            admins.size > 4 || admins.any { !it.matches(Regex("[A-Za-z0-9._-]{1,220}")) }) return false
        val source = query["relay"].orEmpty()
        if (source.isNotEmpty() && serverInvite(source).isEmpty()) return false
        val existing=rooms[id]
        if(existing!=null && me in existing.people){
            rememberAdmin(existing,admins,query["lan"].orEmpty())
            select(id);return true
        }
        cancelJoin()
        state.waiting = Wait(id, admins, name.trim(), port.token(), query["lan"].orEmpty().take(24),
            serverInvite(source),stayOnList=stayOnList)
        state.display = name.trim()
        save()
        retryJoin()
        return true
    }

    fun retryJoin() {
        val previous = state.waiting ?: return
        val wait = if (previous.ticket.isEmpty()) previous.copy(ticket = port.token()) else previous
        if (wait != previous) { state.waiting = wait; save() }
        for (admin in wait.admins) {
            if (state.waiting?.ticket != wait.ticket) break
            send(admin, Packet("join", wait.room, text = wait.name, key = wait.ticket))
        }
    }

    fun bindServer(fallback: String): String {
        val room=current() ?: return relayOrigin(fallback)
        val known=state.roomRelays[room.id]
        if (!known.isNullOrEmpty()) return known
        val chosen=relayOrigin(fallback)
        if (chosen.isNotEmpty()) {
            state.roomRelays[room.id]=chosen
            port.persist(json.encodeToString(state))
        }
        return chosen
    }

    fun pendingServer(defaultAddress:String):String {
        val wait=state.waiting
        if (wait!=null) return wait.relay.ifEmpty{defaultAddress}
        return state.cancelled.firstOrNull()?.relay?.ifEmpty{defaultAddress}
            ?: linkedRelay().ifEmpty { defaultAddress }
    }
    fun statusServers(defaultAddress:String):List<String> = buildSet {
        add(pendingServer(defaultAddress))
        for(room in projects())add(state.roomRelays[room.id] ?: defaultAddress)
        for(wait in state.cancelled)add(wait.relay.ifEmpty{defaultAddress})
    }.filter { currentProtocol(it) }
    fun hasWork()=state.waiting!=null || state.cancelled.isNotEmpty() || projects().isNotEmpty()
    // Signed change journals never include chat, files, private keys or the user's other servers.
    fun deviceTheme()=state.theme
    fun setTheme(light:Boolean) {
        state.theme=if(light)"light" else "dark"
        state.themeAt=maxOf(state.themeAt+1,port.now())
        save()
    }
    fun cloudState(server:String, defaultAddress:String):String {
        val owned=projects().filter { (state.roomRelays[it.id] ?: defaultAddress)==server }
        val wait=state.waiting?.takeIf{ it.relay.ifEmpty { defaultAddress }==server }
        val books=owned.filter{ it.isAdmin(me) }.associate{ it.id to state.books.getValue(it.id).toList() }
        val decisions=state.requests.filter{it.room in books && it.status=="rejected"}.takeLast(128)
        return json.encodeToString(Directory(owned.map{it.id},books,wait?.copy(lan="",relay="",stayOnList=false),decisions,
            current()?.id?.takeIf{ id -> owned.any{ it.id==id } }.orEmpty(),
            state.cancelled.filter{it.relay.ifEmpty{defaultAddress}==server}.map {it.copy(lan="",relay="",stayOnList=false)},
            if(server==defaultAddress) state.theme else "", if(server==defaultAddress) state.themeAt else 0))
    }

    fun cloudInput(server:String, defaultAddress:String, response:String) {
        val data=runCatching{json.decodeFromString<DirectoryReply>(response)}.getOrNull() ?: return
        if(server==defaultAddress && data.themeAt in (state.themeAt+1)..4102444800000L &&
            (data.theme=="dark" || data.theme=="light")) {
            state.theme=data.theme
            state.themeAt=data.themeAt
            save()
        }
        fun local(id:String) = (state.roomRelays[id] ?: defaultAddress)==server
        if (state.cancelled.removeAll { it.relay.ifEmpty{defaultAddress}==server && it.ticket in data.cancelled }) save()
        for (item in data.requests) {
            val room=rooms[item.room] ?: continue
            if (local(item.room) && item.key!=me && !blocked(item.key) && room.isAdmin(me)) {
                handleJoin(room,item.key,Packet(if(item.status=="cancelled") "joinCancel" else "join",
                    item.room,key=item.ticket,text=item.name))
            }
        }
        val wait=state.waiting?.takeIf { it.relay.ifEmpty{ defaultAddress }==server }
        if (wait!=null && wait.ticket.isNotEmpty() && data.stored==wait.ticket && !wait.stored) {
            state.waiting=wait.copy(stored=true)
            save()
        }
        if (wait!=null && wait.ticket.isNotEmpty() && data.decision==wait.ticket) {
            state.waiting=null
            lastError="Администратор отклонил заявку"
            save()
        }
        for ((id,book) in data.books) {
            val origin=if (wait?.room==id && state.waiting!=null) wait.admins.firstOrNull{ admin->
                book.any{it.actor==admin && it.op=="add" && it.target==me}
            } ?: wait.admins.firstOrNull() else rooms[id]?.takeIf {local(id)}?.members()?.firstOrNull{it.admin}?.id
            if (origin!=null) merge(origin,Packet("log",id,edits=book))
        }
    }
    fun linkedRelay(): String = state.waiting?.relay?.ifEmpty { null } ?: state.roomRelays[state.active].orEmpty()

    private fun rememberAdmin(room:Room,admins:List<String>,hint:String) {
        val admin=admins.firstOrNull() ?:return
        if(room.isAdmin(admin) && hint.matches(Regex("""\d{1,3}(\.\d{1,3}){3}:\d{1,5}""")))
            state.inviteRoutes[room.id]=AdminRoute(admin,hint)
    }
    fun adminRoutes():List<AdminRoute> = state.inviteRoutes.mapNotNull { (id,route)->
        val room=rooms[id]
        route.takeIf { room!=null && me in room.people && room.isAdmin(it.admin) && !blocked(it.admin) }
    }.distinct()
    fun contactIds():List<String> = buildSet {
        state.waiting?.let { addAll(it.admins) }
        for(room in projects())addAll(room.people.keys)
        for(request in joinRequests())add(request.key)
        remove(me)
        removeAll(state.blocked)
    }.toList()

    private fun markApproved(room: Room) {
        for (i in state.requests.indices) {
            val request = state.requests[i]
            if (request.room == room.id && request.status == "pending" && request.key in room.people)
                state.requests[i] = request.copy(status = "approved")
        }
    }

    private fun change(room: Room, op: String, key: String, value: String, name: String = "", groups: String = ""): Boolean {
        if (!room.isAdmin(me)) return false
        val book = state.books.getValue(room.id)
        val entry = sign(Change(room.id, book.maxOf { it.seq } + 1, port.token(), me,
            op, key, value.trim(), name, groups))
        val before = room.people.keys.toSet()
        if (!apply(room, entry)) return false
        if (state.active == room.id) {
            reconcileVoice(room)
            if (me !in room.people) state.active = ""
        }
        book.add(entry)
        markApproved(room)
        save()
        for (peer in (before + room.people.keys).intersect(links.toSet())) {
            val complete = op == "add" && key == peer
            send(peer, Packet("log", room.id, edits = if (complete) book.toList() else listOf(entry)))
        }
        return true
    }

    fun edit(op: String, key: String, value: String): Boolean {
        if (op !in setOf("title","priority","admin","remove","role","groups","group","newRole","delRole","delGroup","allow","deny","default","linkDevice","station")) return false
        val room = current() ?: return false
        return change(room, op, key, value)
    }

    fun newGroup(name: String) = edit("group", port.token(), name)

    fun approve(key: String, role: String, groups: String): Boolean {
        val request = pending().firstOrNull { it.key == key } ?: return false
        return approveRequest(request, role, groups)
    }

    fun approveRequest(request: Join, role: String, groups: String): Boolean {
        val room = rooms[request.room] ?: return false
        val pending = matchRequest(request) ?: return false
        return change(room, "add", pending.key, role, pending.name, groups)
    }

    fun reject(key: String) {
        pending().firstOrNull { it.key == key }?.let { rejectRequest(it) }
    }

    fun rejectRequest(request: Join) {
        val pending = matchRequest(request) ?: return
        val i = state.requests.indexOf(pending)
        state.requests[i] = pending.copy(status = "rejected")
        save()
        send(pending.key, Packet("reject", pending.room, key = pending.ticket))
    }

    private fun matchRequest(request: Join): Join? = joinHistory(request.room).firstOrNull {
        it.key == request.key && it.ticket == request.ticket && it.status == "pending"
    }
    fun block(key:String,on:Boolean){
        if(key==me)return
        if(on)state.blocked.add(key)else state.blocked.remove(key)
        stopAll();save()
    }
    fun report(key:String,text:String){
        val r=current()?:return
        if(key !in r.people||key==me)return
        val msg="Жалоба на "+r.member(key)!!.name+" · "+text.take(280)
        r.members().filter{it.admin&&it.id!=me&&it.id!=key}.forEach{send(it.id,Packet("report",r.id,key,msg))}
        block(key,true)
    }
    fun online(id:String){
        if(id==me||!links.add(id))return
        exchange(id)
        if (state.waiting?.admins?.contains(id) == true) retryJoin()
        port.changed()
    }
    fun offline(id:String){
        links.remove(id)
        voiceRoom.remove(id)
        conversationDevices.remove(id)
        dropVoicePeer(id)
        conversations.reconcile()
        port.changed()
    }
    private fun dropVoicePeer(id:String) {
        endReception(id)
        if(id in txPeers) {
            txPeers=txPeers-id
            listeners.remove(id)
            if(txPeers.isEmpty()) stop() else port.voice(id,"left",txId)
        }
    }
    // Compare identifiers before copying signed history. A manual sync bypasses these hints.
    private fun summary(r:Room,peer:String,reply:String=""):Packet {
        val book=state.books.getValue(r.id).map{it.key}
        val messages=state.messages.filter{availableTo(r,it,peer)}.map{it.id}.sorted()
        return Packet("brief",r.id,"${book.size}/${book.hashCode()}","${messages.size}/${messages.hashCode()}",reply,
            inRoom=voiceVisible && state.active==r.id, conversations=true)
    }
    private fun exchange(id:String,force:Boolean=false){
        for(r in projects()){
            val book=state.books.getValue(r.id)
            if(id !in r.people) {
                // An absent device may have missed its revocation. Never send later edits or chat.
                val lastRemoval=book.indexOfLast { it.op=="remove" && it.target==id }
                if(lastRemoval>=0)send(id,Packet("log",r.id,edits=book.take(lastRemoval+1)))
                continue
            }
            if(force) {
                send(id,Packet("log",r.id,edits=book.toList()))
                send(id,Packet("history",r.id))
            } else send(id,summary(r,id))
        }
    }
    fun refreshStatus() {
        retryJoin()
        for(peer in links.toList())exchange(peer)
    }
    fun sync() {
        retryJoin()
        links.toList().forEach { exchange(it,true) }
    }
    fun notes(t:String):List<Note>{
        val r=current()?:return emptyList()
        if(!r.known(t))return emptyList()
        return state.messages.filter{ n->
            !n.library && n.room==r.id && n.author !in state.blocked &&
                if(t.startsWith("g:"))n.target==t&&(r.history(me,t)||n.author==me)
                else (n.author==me && n.target==t || n.author==t.drop(2)&&n.target=="u:$me")
        }.sortedWith(compareBy({it.at},{it.id}))
    }
    fun readable(t:String)=current()?.history(me,t)==true
    fun allowed(t:String):Boolean=current()?.can(me,t)==true && !(t.startsWith("u:")&&blocked(t.drop(2)))
    fun audience(t:String):List<String> = current()?.voiceAudience(me,t).orEmpty().filter{voiceVisible&&isOnline(it)&&!blocked(it)}.sorted()
    fun chat(t:String,text:String,hash:String,size:Long):Boolean {
        if (t == "files") return false
        return postNote(t,text,hash,size,false)
    }
    fun publishFile(group: String, name: String, hash: String, size: Long): Boolean =
        hash.isNotEmpty() && size in 0..2_147_483_648L && postNote(if (group.isEmpty()) "files" else "g:$group",name,hash,size,true)

    fun library(): List<Note> = current()?.let { r ->
        state.messages.filter { it.library && it.room == r.id && availableTo(r,it,me) }.sortedWith(compareBy({ it.at }, { it.id }))
    }.orEmpty()

    fun projectAttachments(): List<Note> = projectAttachments(state.active)
    fun projectAttachments(project: String): List<Note> = room(project)?.let { r ->
        state.messages.filter { it.room == r.id && it.fileHash.isNotEmpty() && availableTo(r,it,me) }.sortedByDescending { it.at }
    }.orEmpty()

    fun replicaJobs(project: String, alreadySent: Set<String>): List<ReplicaJob> {
        val r = room(project) ?: return emptyList()
        return state.messages.asReversed().asSequence().filter { it.room == project && it.author == me && r.can(me,it.target) }
            .flatMap { note ->
                val attachment = if (note.fileHash.isEmpty()) "" else note.id
                val payload by lazy { json.encodeToString(Packet("note", project, subject = attachment, notes = listOf(note))) }
                r.audience(me,note.target).asSequence().filter { it !in r.stations && !blocked(it) && availableTo(r,note,it) &&
                    "${note.id}/$it" !in alreadySent }
                    .map { ReplicaJob(project,note.id,it,note.target,attachment,payload) }
            }.take(24).toList()
    }

    private fun postNote(t:String,text:String,hash:String,size:Long,library:Boolean):Boolean {
        val r=current()?:return false
        if(!allowed(t)||text.isBlank()||text.length>4096||size<0||
            (hash.isNotEmpty()&&!hash.matches(Regex("[0-9a-f]{64}"))))return false
        val temp=Note(r.id,port.token(),me,t,text.trim(),hash,size,port.now(),r.people.getValue(me).name,revision=state.books.getValue(r.id).last().key,
            fileSecret=if(hash.isEmpty()) "" else port.token()+port.token(),library=library)
        val n=temp.copy(sig=port.sign(json.encodeToString(temp)))
        state.messages.add(n);known.add(n.id)
        val recipients=r.audience(me,t).filter { it!=me && !blocked(it) }
        for(peer in recipients)state.awaitingArchive[port.token()]=PendingNote(peer,n.id)
        save()
        recipients.forEach{send(it,Packet("note",r.id,notes=listOf(n)))}
        return true
    }
    // The durable outbox contains references, never duplicate copies of message bodies.
    fun outbox(server:String,defaultAddress:String):List<ArchiveJob> {
        if(state.awaitingArchive.isEmpty())return emptyList()
        val notes=state.messages.associateBy { it.id }
        return state.awaitingArchive.asSequence().mapNotNull { (id,p) ->
            val n=notes[p.note] ?:return@mapNotNull null
            val r=rooms[n.room] ?:return@mapNotNull null
            if((state.roomRelays[n.room]?:defaultAddress)!=server || n.author!=me ||
                !r.can(me,n.target) || !availableTo(r,n,p.peer)) return@mapNotNull null
            ArchiveJob(id,p.peer,json.encodeToString(Packet("note",r.id,
                subject=if(n.fileHash.isEmpty()) "" else n.id,notes=listOf(n))))
        }.take(24).toList()
    }
    fun archived(ids:List<String>) {
        if(ids.isNotEmpty() && state.awaitingArchive.keys.removeAll(ids.toSet()))save()
    }
    fun archiveInput(server:String,defaultAddress:String,peer:String,payload:String):Boolean {
        val p=runCatching { json.decodeFromString<Packet>(payload) }.getOrNull() ?:return false
        val n=p.notes.singleOrNull() ?:return false
        if(p.type!="note" || n.room!=p.room || n.author!=peer ||
            (state.roomRelays[p.room]?:defaultAddress)!=server) return false
        val r=rooms[p.room] ?:return false
        if(me !in r.people || peer !in r.people || blocked(peer))return true
        insert(peer,p,r)
        return n.id in known || !availableTo(r,n,me)
    }
    fun attachments(server:String,defaultAddress:String):List<Note> = state.messages.asSequence().filter {
        it.fileSecret.isNotEmpty() && it.fileHash.isNotEmpty() && !blocked(it.author) &&
            (state.roomRelays[it.room]?:defaultAddress)==server &&
            rooms[it.room]?.let { r -> me in r.people && (it.author==me || availableTo(r,it,me)) }==true
    }.toList()
    private fun availableTo(r:Room,n:Note,peer:String):Boolean {
        if(n.room!=r.id || peer !in r.people||peer in state.blocked)return false
        if (n.author in state.blocked) return false
        val group = n.target.startsWith("g:") || n.target=="files"
        if(peer==me)return n.author==me || (if(group) r.history(me,n.target) else n.target=="u:$me")
        return if(group)r.history(peer,n.target) &&
            (r.history(me,n.target)||n.author==me)
        else n.author==me && n.target=="u:$peer" || n.author==peer && n.target=="u:$me"
    }
    private fun insert(peer:String,p:Packet,r:Room){
        var added=false
        val history=p.type=="backlog"
        for(n in p.notes) {
            val group = n.target.startsWith("g:") || n.target=="files"
            if(n.room!=r.id||n.author in state.blocked||n.id in known||n.text.length !in 1..4096||
                n.id.length>96||n.size<0||(n.fileHash!=""&&!n.fileHash.matches(Regex("[0-9a-f]{64}"))))continue
            if(n.library && (n.fileHash.isEmpty() || !group || n.size>2_147_483_648L) || n.target=="files" && !n.library)continue
            if(n.author!=peer && (!history||!group||!r.history(peer,n.target)))continue
            if(if(group) !r.history(me,n.target) else n.target!="u:$me"||peer!=n.author)continue
            val book=state.books.getValue(r.id)
            val idx=book.indexOfFirst{it.key==n.revision}
            if(idx<0||!verify(n))continue
            val policy=if(!history||idx==book.lastIndex)r else rebuild(r.id,book.take(idx+1))?:continue
            if(!policy.can(n.author,n.target)||policy.member(n.author)?.name!=n.authorName)continue
            if(!r.can(n.author,n.target)&&n.author==peer)continue
            state.messages.add(n);known.add(n.id);added=true
        }
        if(added)save()
    }
    fun request(id:String):Boolean{
        val r=current()?:return false
        val n=state.messages.firstOrNull{it.id==id&&it.room==r.id&&it.fileHash.isNotEmpty()}?:return false
        if(!availableTo(r,n,me))return false
        val peers=if(n.target.startsWith("g:")||n.target=="files")r.members().filter{r.history(it.id,n.target)}.map{it.id}+n.author else listOf(n.author,n.target.drop(2))
        val remote=peers.distinct().filter{it in links&&!blocked(it)}
        if(remote.isEmpty())return false
        pendingFiles[id]=""
        remote.forEach{send(it,Packet("want",r.id,id))}
        return true
    }
    fun respondFile(peer:String,id:String,data:String) {
        val r=current()?:return
        val n=state.messages.firstOrNull{it.id==id&&availableTo(r,it,peer)}?:return
        if(n.fileHash.isEmpty()||data.length>100000)return
        send(peer,Packet("chunk",r.id,id,text=data))
    }
    // Only authenticated LAN packets can enter this state machine. Receiving a key
    // schedules a decoder. Actual audio, not a control event, lights the talk indicator.
    private data class Reception(val id:String,val target:String,val priority:Boolean,var last:Long=0L,
        var ack:Long=0L,var joined:Long=0L,var heard:Boolean=false)
    private val listening=mutableMapOf<String,Reception>()
    private val listeners=mutableMapOf<String,Long>()
    private var txId=""
    private var txPeers=emptySet<String>()
    private var startedAt=0L
    private val conversations = Conversations(me, port, { current()?.takeIf { voiceVisible } },
        { it in conversationDevices && isOnline(it) && !blocked(it) }) { peer, type, key, subject, text ->
        send(peer, Packet(type, state.active, subject, text, key, directAudio = type == "media4"))
    }
    fun conversation(): Conversation = conversations.snapshot()
    fun canCall(person: String) = conversations.canCall(person)
    fun call(person: String) = conversations.dial(person)
    fun answerCall() = conversations.answer()
    fun enterConference(group: String) = conversations.conference(group)
    fun conferenceSize(group: String) = conversations.count(group)
    fun conversationMute(value: Boolean) = conversations.mute(value)
    fun endConversation() = conversations.end()
    val liveListeners get()=listeners.size
    fun isTalking(peer:String)=listening[peer]?.heard==true
    fun canPrioritize(peer:String)=current()?.priority(peer)==true
    fun prepareVoice(target:String) {
        if(speaking() && target!=activeTarget) stop()
    }
    fun start(t:String):Boolean {
        stop()
        val peers=audience(t).toSet()
        if(peers.isEmpty()) return false
        conversations.pause(true)
        val room=state.active
        val id=port.token()
        val secret=port.token()+port.token()
        activeTarget=t
        txPeers=peers
        txId=id
        startedAt=port.now()
        peers.forEach { send(it, Packet("ptt3",room,t,secret,id,directAudio=true)) }
        port.voice("","tx",id+"|"+secret+"|"+peers.joinToString(","))
        port.changed()
        return true
    }
    fun pressVoice(target:String):Boolean {
        if(voiceLocked) { stop();return false }
        return start(target)
    }
    fun lockVoice() {
        if(speaking() && !voiceLocked){voiceLocked=true;port.changed()}
    }
    fun releaseVoice() { if(!voiceLocked) stop() }
    fun stop() {
        val id=txId
        val peers=txPeers
        activeTarget=""
        voiceLocked=false
        txId=""
        txPeers=emptySet()
        listeners.clear()
        if(id.isEmpty()) return
        port.voice("","stop",id)
        peers.forEach { send(it,Packet("pttEnd",state.active,key=id)) }
        conversations.pause(false)
        port.changed()
    }
    fun failTransmission(id:String) {
        if(id==txId && id.isNotEmpty()) stop() else conversations.failed(id)
    }
    private fun endReception(peer:String, finish:Boolean=false) {
        val rx=listening.remove(peer) ?: return
        port.voice(peer,if(finish)"finish" else "end",rx.id)
        port.changed()
    }
    fun stopAll() {
        conversations.clear()
        stop()
        listening.keys.toList().forEach { endReception(it) }
        pendingFiles.clear()
    }
    private fun reconcileVoice(room: Room) {
        if (!room.people.containsKey(me)) {
            stopAll()
            return
        }
        if (speaking() && !room.voiceAudience(me, activeTarget).containsAll(txPeers)) stop()
        for ((peer, reception) in listening.toMap()) {
            if (me !in room.voiceAudience(peer, reception.target) ||
                reception.target == "all" && reception.priority != room.priority(peer)
            ) endReception(peer)
        }
        conversations.reconcile()
    }
    fun routeChanged(peer:String) {
        if(peer in txPeers) stop()
        endReception(peer)
    }
    fun needDirect(peer:String,id:String) {
        if(listening[peer]?.id==id)send(peer,Packet("pttDirect",state.active,key=id))
        else conversations.direct(peer,id)
    }
    fun audioArrived(peer:String,id:String,multicast:Boolean) {
        if (conversations.heard(peer,id,multicast)) return
        val rx=listening[peer]?.takeIf{it.id==id} ?:return
        val now=port.now()
        rx.last=now
        if(!rx.heard){rx.heard=true;port.changed()}
        if(rx.ack==0L || now-rx.ack>=2000) {
            rx.ack=now
            send(peer,Packet("pttAck",state.active,text=if(multicast)"m" else "u",key=id))
        }
    }
    fun voiceTick() {
        conversations.tick()
        val now=port.now()
        for((peer,rx) in listening.toMap()) {
            if(rx.heard && now-rx.last>650) { rx.heard=false;port.changed() }
            if(now-maxOf(rx.last,rx.joined)>6000) endReception(peer)
        }
        if(listeners.entries.removeAll{now-it.value>4500}) port.changed()
        if(speaking() && listeners.isEmpty() && now-startedAt>=6500) {
            stop()
            port.voice("","timeout","")
        }
    }
    private fun receiveRadio(r:Room,peer:String,p:Packet) {
        if(!voiceVisible || r.id!=state.active || peer !in links || p.key.length !in 1..64 ||
            p.key.any{it !in "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ-_"}) return
        when (p.type) {
            "ptt3" -> {
                if(me !in r.voiceAudience(peer,p.subject) || p.text.length !in 4..128 || '|' in p.text) return
                if(listening[peer]?.id==p.key) return
                endReception(peer)
                val priority=p.subject=="all" && r.priority(peer)
                listening[peer]=Reception(p.key,p.subject,priority,joined=port.now())
                port.voice(peer,"rx",p.key+"|"+p.text+"|"+if(priority) "1" else "0")
                if (!p.directAudio) needDirect(peer,p.key)
            }
            "pttDirect" -> if(txId==p.key && peer in txPeers) port.voice(peer,"direct",p.key)
            "pttEnd" -> if(listening[peer]?.id==p.key) endReception(peer,finish=true)
            "pttAck" -> if(txId==p.key && peer in txPeers) {
                if(listeners.put(peer,port.now())==null) port.changed()
                port.voice(peer,if(p.text=="m") "heardGroup" else "heardDirect",p.key)
            }
        }
    }

    private fun handleJoin(room: Room, peer: String, packet: Packet) {
        if (!room.isAdmin(me) || packet.key.length > 96) return
        if (packet.type == "joinCancel") {
            val i = state.requests.indexOfLast {
                it.room == room.id && it.key == peer && it.ticket == packet.key && it.status == "pending"
            }
            if (i >= 0) { state.requests[i] = state.requests[i].copy(status = "cancelled"); save() }
            return
        }
        if (peer in room.people) {
            send(peer, Packet("log", room.id, edits = state.books.getValue(room.id)))
            return
        }
        if (packet.text.isBlank() || packet.text.length > 100) return
        val previous = state.requests.indexOfLast { it.room == room.id && it.key == peer && it.ticket == packet.key }
        if (previous >= 0 && state.requests[previous].status == "rejected" && packet.key.isNotEmpty()) {
            send(peer, Packet("reject", room.id, key = packet.key))
            return
        }
        if (previous < 0 || (packet.key.isEmpty() && state.requests[previous].status != "pending")) {
            for (i in state.requests.indices) {
                val request = state.requests[i]
                if (request.room == room.id && request.key == peer && request.status == "pending")
                    state.requests[i] = request.copy(status = "cancelled")
            }
            state.requests.add(Join(room.id, peer, packet.text, packet.key, port.now()))
            save()
        }
        send(peer, Packet("joinAck", room.id, key = packet.key))
    }
    private fun sendHistory(r:Room,peer:String) {
        state.messages.filter {availableTo(r,it,peer)&&it.author!=peer}.chunked(32)
            .forEach{send(peer,Packet("backlog",r.id,notes=it))}
    }
    fun receive(peer:String,payload:String){
        if(peer==me||peer.isBlank()||payload.length>8_388_608)return
        val p=runCatching{json.decodeFromString<Packet>(payload)}.getOrNull()?:return
        if(p.type=="log"){merge(peer,p);return}
        val req=state.waiting
        if (req?.room == p.room && peer in req.admins && (p.key == req.ticket || p.key.isEmpty())) {
            if (p.type == "joinAck") {
                if (!req.delivered) { state.waiting = req.copy(delivered = true); save() }
                return
            }
            if (p.type == "reject") {
                state.waiting = null
                lastError = "Администратор отклонил заявку"
                save()
                return
            }
        }
        val r=rooms[p.room]?:return
        if(me !in r.people||peer in state.blocked)return
        if (p.type == "join" || p.type == "joinCancel") {
            handleJoin(r, peer, p)
            return
        }
        if(peer !in r.people)return
        when(p.type){
            "brief"->{
                if (p.conversations) conversationDevices.add(peer)
                if(p.inRoom!=null && peer in links){
                    val previous=voiceRoom[peer]
                    if(p.inRoom)voiceRoom[peer]=r.id else if(previous==r.id)voiceRoom.remove(peer)
                    if(previous!=voiceRoom[peer]){
                        if(previous==state.active)dropVoicePeer(peer)
                        conversations.reconcile()
                        port.changed()
                    }
                }
                val mine=summary(r,peer,"reply")
                if(mine.subject!=p.subject)send(peer,Packet("log",r.id,edits=state.books.getValue(r.id).toList()))
                if(mine.text!=p.text) sendHistory(r,peer)
                if(p.key!="reply" && (p.inRoom!=null || mine.text!=p.text || mine.subject!=p.subject))send(peer,mine)
            }
            "history"->sendHistory(r,peer)
            "note","backlog"->insert(peer,p,r)
            "report"->if(r.isAdmin(me))status(r.title+" · "+r.member(peer)!!.name+" · "+p.text.take(380))
            "want"->state.messages.firstOrNull{it.id==p.subject&&it.fileHash!=""&&availableTo(r,it,peer)}?.let{
                port.file(peer,it.id,"send",it.fileHash)
            }
            "chunk"->{
                if(p.room!=state.active||p.text.length>100000)return
                val n=state.messages.firstOrNull{it.id==p.subject&&it.room==r.id}?:return
                val who=pendingFiles[n.id]?:return
                if((who!=""&&who!=peer)||(!availableTo(r,n,peer)&&n.author!=peer))return
                pendingFiles[n.id]=peer
                port.file(peer,n.id,"receive",n.fileHash+"|"+n.size+"|"+p.text)
                if(p.text=="end")pendingFiles.remove(n.id)
            }
            "ptt3","pttAck","pttDirect","pttEnd" -> receiveRadio(r,peer,p)
            "offer4","answer4","connect4","keep4","end4","conference4","leave4","media4","mediaEnd4","mediaHeard4","mediaDirect4" ->
                if (r.id == state.active && voiceVisible) conversations.receive(peer,p.type,p.key,p.subject,p.text,p.directAudio)
        }
    }
}
