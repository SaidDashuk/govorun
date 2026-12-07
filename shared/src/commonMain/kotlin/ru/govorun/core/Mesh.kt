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
    val fileHash:String,val size:Long,val at:Long,val authorName:String,val sig:String="",val revision:String="")

@Serializable
data class Join(
    val room: String, val key: String, val name: String,
    val ticket: String = "", val at: Long = 0, val status: String = "pending"
)
@Serializable
data class Wait(
    val room: String, val admins: List<String>, val name: String,
    val ticket: String = "", val lan: String = "", val relay: String = "",
    val delivered: Boolean = false, val stored: Boolean = false,
)
@Serializable
private data class Directory(val rooms:List<String>, val books:Map<String,List<Change>>,
    val waiting:Wait?, val rejected:List<Join>, val active:String, val cancelled:List<Wait>)
@Serializable
private data class DirectoryReply(val requests:List<Join> = emptyList(),
    val books:Map<String,List<Change>> = emptyMap(), val decision:String = "", val stored:String="", val cancelled:List<String> = emptyList())
@Serializable
private data class State(
    val books:MutableMap<String,MutableList<Change>> = mutableMapOf(),
    val messages:MutableList<Note> = mutableListOf(),var active:String="",
    var waiting:Wait?=null,val cancelled:MutableList<Wait> = mutableListOf(),val requests:MutableList<Join> = mutableListOf(),
    val blocked:MutableSet<String> = mutableSetOf(),val hidden:MutableSet<String> = mutableSetOf(),
    var accept:String="",var acceptedAt:Long=0,var display:String="",
    val roomRelays: MutableMap<String, String> = mutableMapOf()
)
@Serializable
private data class Packet(val type:String,val room:String,val subject:String="",val text:String="",
    val key:String="",val edits:List<Change> = emptyList(),val notes:List<Note> = emptyList())
private val json=Json { ignoreUnknownKeys=true; encodeDefaults=false }
private const val version="2026-12-07.3"
private const val prefix="govorun://join/"

class Mesh(val me:String, private val port:Port, saved:String) {
    private val state=if(saved.isEmpty()) State() else json.decodeFromString<State>(saved)
    private val rooms=mutableMapOf<String,Room>()
    private val links=mutableSetOf<String>()
    private data class Outgoing(val id: String, var offered: Boolean = false)
    private data class Incoming(val id: String, val warm: Boolean, var speaking: Boolean)
    private val outgoing = mutableMapOf<String, Outgoing>()
    private val incoming = mutableMapOf<String, Incoming>()
    private var preparedTarget = ""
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

    fun joinRequests(): List<Join> = state.requests.filter {
        it.status == "pending" && rooms[it.room]?.isAdmin(me) == true
    }

    fun joinHistory(room: String): List<Join> =
        state.requests.filter { it.room == room && rooms[room]?.isAdmin(me) == true }.asReversed()

    fun projectTitle(id: String): String = rooms[id]?.title.orEmpty()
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
    fun isOnline(peer:String)=peer in links||peer==me
    fun talkingTo()=activeTarget
    fun isTalking(peer:String)=peer in mediaSpeaking || incoming[peer]?.speaking == true
    fun speaking()=activeTarget.isNotEmpty()
    fun latched() = voiceLocked
    fun error()=lastError
    fun dismiss(){lastError="";port.changed()}
    fun blocked(id:String)=id in state.blocked
    fun status(reason:String){lastError=reason;port.changed()}
    private fun save(){ port.persist(json.encodeToString(state));port.changed() }
    private fun send(peer:String,p:Packet){
        if(peer in links && peer!=me)port.output(peer,json.encodeToString(p))
    }
    private fun verify(e:Change)=port.verify(e.actor,json.encodeToString(e.copy(sig="")),e.sig)
    private fun verify(n:Note)=port.verify(n.author,json.encodeToString(n.copy(sig="")),n.sig)
    private fun order()=compareBy<Change>({it.seq},{if(it.op=="deny"||it.op=="remove")1 else 0},{it.key})
    private fun apply(r:Room,e:Change):Boolean=when(e.op){
        "add"->r.add(e.actor,e.target,e.name,e.value,e.groups.split(',').filter{it.isNotBlank()}.toSet())
        else->r.change(e.actor,e.op,e.target,e.value)
    }
    private fun rebuild(id:String,edits:List<Change>):Room? {
        val sorted=edits.sortedWith(order())
        val first=sorted.firstOrNull()?:return null
        if(first.op!="create"||first.seq!=0L||first.actor!=id.substringAfter('~')||
            first.target !in listOf("film","event","empty"))return null
        val r=Room.create(id,first.value,first.actor,first.name,first.target)
        for(e in sorted.drop(1))apply(r,e)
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
        if(fresh.isEmpty()||fresh.any{it.room!=p.room||it.seq<0||it.seq>Long.MAX_VALUE/2||!verify(it)})return
        if(old!=null && fresh.any { !old.isAdmin(it.actor) && !p.edits.any { grant-> grant.op=="admin"&&grant.target==it.actor&&grant.value=="1" } })return
        val union=(book+fresh).sortedWith(order())
        val r=rebuild(p.room,union)?:return
        if(old==null && (me !in r.people||!r.isAdmin(peer)))return
        if(p.room==state.active)stopAll()
        state.books[p.room]=union.toMutableList();rooms[p.room]=r
        markApproved(r)
        if(request!=null && me in r.people){
            if (request.relay.isNotEmpty()) state.roomRelays[p.room] = request.relay
            stopAll();state.active=p.room;state.display=request.name;state.waiting=null;state.hidden.remove(p.room)
        }
        if(me !in r.people){
            state.messages.removeAll { it.room==p.room }
            if(state.active==p.room)state.active=""
            lastError="Доступ к проекту отозван"
        }else {
            state.messages.removeAll {it.room==p.room && it.target.startsWith("g:") && !r.history(me,it.target) && it.author!=me}
        }
        save()
        if(me in r.people) {
            // Only newly observed operations are forwarded, with duplicate suppression.
            for(other in links.toList())if(other!=peer && other in r.people)send(other,Packet("log",p.room,edits=fresh))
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
    fun home(){stopAll();state.active="";save()}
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

    fun join(link: String, name: String): Boolean {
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
        if (rooms[id]?.people?.containsKey(me) == true) { select(id); return true }
        cancelJoin()
        state.waiting = Wait(id, admins, name.trim(), port.token(), query["lan"].orEmpty().take(24),
            serverInvite(source))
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
    fun hasWork()=state.waiting!=null || state.cancelled.isNotEmpty() || projects().isNotEmpty()
    // Signed change journals never include chat, files, private keys or the user's other servers.
    fun cloudState(server:String, defaultAddress:String):String {
        val owned=projects().filter { (state.roomRelays[it.id] ?: defaultAddress)==server }
        val wait=state.waiting?.takeIf{ it.relay.ifEmpty { defaultAddress }==server }
        val books=owned.filter{ it.isAdmin(me) }.associate{ it.id to state.books.getValue(it.id).toList() }
        val decisions=state.requests.filter{it.room in books && it.status=="rejected"}.takeLast(128)
        return json.encodeToString(Directory(owned.map{it.id},books,wait,decisions,
            current()?.id?.takeIf{ id -> owned.any{ it.id==id } }.orEmpty(),
            state.cancelled.filter{it.relay.ifEmpty{defaultAddress}==server}))
    }

    fun cloudInput(server:String, defaultAddress:String, response:String) {
        val data=runCatching{json.decodeFromString<DirectoryReply>(response)}.getOrNull() ?: return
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

    fun contactIds(): List<String> = (state.waiting?.admins ?: current()?.people?.keys.orEmpty())
        .filter { it != me && !blocked(it) }.distinct()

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
            stopAll()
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
        if (op !in setOf("admin","remove","role","groups","group","newRole","delRole","delGroup","allow","deny","default")) return false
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
        outgoing.remove(id)?.let { port.voice(id, "close-out", it.id) }
        incoming.remove(id)?.let { port.voice(id, "close-in", it.id) }
        if (id in mediaAudience) clearOutgoing()
        mediaSpeaking.remove(id)
        mediaCalls.remove(id)
        if (outgoing.isEmpty() && mediaAudience.isEmpty()) { activeTarget = ""; voiceLocked = false }
        port.changed()
    }
    private fun exchange(id:String){
        for(r in projects()){
            val book=state.books.getValue(r.id)
            if(id !in r.people) {
                // An absent device may have missed its revocation. Never send later edits or chat.
                val lastRemoval=book.indexOfLast { it.op=="remove" && it.target==id }
                if(lastRemoval>=0)send(id,Packet("log",r.id,edits=book.take(lastRemoval+1)))
                continue
            }
            send(id,Packet("log",r.id,edits=book.toList()))
            send(id,Packet("history",r.id))
        }
    }
    fun sync() {
        retryJoin()
        links.toList().forEach { exchange(it) }
    }
    fun notes(t:String):List<Note>{
        val r=current()?:return emptyList()
        if(!r.known(t))return emptyList()
        return state.messages.filter{ n->
            n.room==r.id && n.author !in state.blocked &&
                if(t.startsWith("g:"))n.target==t&&(r.history(me,t)||n.author==me)
                else (n.author==me && n.target==t || n.author==t.drop(2)&&n.target=="u:$me")
        }.sortedWith(compareBy({it.at},{it.id}))
    }
    fun readable(t:String)=current()?.history(me,t)==true
    fun allowed(t:String):Boolean=current()?.can(me,t)==true && !(t.startsWith("u:")&&blocked(t.drop(2)))
    fun audience(t:String):List<String> = current()?.voiceAudience(me,t).orEmpty().filter{it in links&&!blocked(it)}.sorted()
    fun chat(t:String,text:String,hash:String,size:Long):Boolean {
        val r=current()?:return false
        if(!allowed(t)||text.isBlank()||text.length>4096||size<0||
            (hash.isNotEmpty()&&!hash.matches(Regex("[0-9a-f]{64}"))))return false
        val temp=Note(r.id,port.token(),me,t,text.trim(),hash,size,port.now(),r.people.getValue(me).name,revision=state.books.getValue(r.id).last().key)
        val n=temp.copy(sig=port.sign(json.encodeToString(temp)))
        state.messages.add(n);known.add(n.id);save()
        audience(t).forEach{send(it,Packet("note",r.id,notes=listOf(n)))}
        return true
    }
    private fun availableTo(r:Room,n:Note,peer:String):Boolean {
        if(n.room!=r.id || peer !in r.people||peer in state.blocked)return false
        return if(n.target.startsWith("g:"))r.history(peer,n.target) &&
            (r.history(me,n.target)||n.author==me)
        else n.author==me && n.target=="u:$peer" || n.author==peer && n.target=="u:$me"
    }
    private fun insert(peer:String,p:Packet,r:Room){
        var added=false
        val history=p.type=="backlog"
        for(n in p.notes) {
            if(n.room!=r.id||n.author in state.blocked||n.id in known||n.text.length !in 1..4096||
                n.id.length>96||n.size<0||(n.fileHash!=""&&!n.fileHash.matches(Regex("[0-9a-f]{64}"))))continue
            if(n.author!=peer && (!history||!n.target.startsWith("g:")||!r.history(peer,n.target)))continue
            if(if(n.target.startsWith("g:")) !r.history(me,n.target) else n.target!="u:$me"||peer!=n.author)continue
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
        if(n !in notes(if(n.target=="u:$me")"u:"+n.author else n.target))return false
        val peers=if(n.target.startsWith("g:"))r.members().filter{r.history(it.id,n.target)}.map{it.id}+n.author else listOf(n.author,n.target.drop(2))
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
    // Tokens for media tracks are distributed only inside authenticated peer envelopes.
    private var readyMedia = emptySet<String>()
    private var remoteMedia = emptySet<String>()
    private var mediaAudience = emptySet<String>()
    private val mediaSpeaking = mutableSetOf<String>()
    private var mediaCall = ""
    private var sendKey = ""
    private val mediaCalls = mutableMapOf<String,String>()
    fun mediaPeers(ready:List<String>,remote:List<String>) {
        val added=ready.toSet()-readyMedia
        readyMedia=ready.toSet()
        remoteMedia=remote.toSet()
        mediaSpeaking.retainAll(readyMedia)
        mediaCalls.keys.retainAll(readyMedia)
        for (peer in added) if (peer in current()?.people.orEmpty() && !blocked(peer))
            send(peer,Packet("sfuReady",state.active))
        if (mediaAudience.isNotEmpty() && (!readyMedia.containsAll(mediaAudience) || mediaAudience.none{it in remoteMedia})) {
            clearOutgoing()
            port.changed()
        }
    }
    fun usingMedia() = mediaAudience.isNotEmpty()
    private fun mediaState(speaking:Boolean) {
        for (who in mediaAudience)
            send(who,Packet(if(speaking) "sfuStart" else "sfuStop",state.active,preparedTarget,key=mediaCall))
    }
    fun prepareVoice(target: String) {
        if (preparedTarget != target) {
            clearOutgoing()
            preparedTarget = target
        }
        val audience = audience(target).toSet()
        val useMedia = audience.isNotEmpty() && audience.any {it in remoteMedia} && readyMedia.containsAll(audience)
        if (mediaAudience.isNotEmpty() && (!useMedia || mediaAudience!=audience)) clearOutgoing()
        if (useMedia && (outgoing.isEmpty() || !speaking())) {
            if (mediaAudience!=audience) {
                clearOutgoing()
                mediaAudience=audience
                mediaCall=port.token()
                val key=port.token()+port.token()
                sendKey=key
                port.voice("","sfuSet",key+"|"+audience.joinToString(","))
                for (who in audience) send(who,Packet("sfuKey",state.active,target,key,mediaCall))
            }
            return
        }
        for (peer in outgoing.keys.toList()) if (peer !in audience) closeOutgoing(peer)
        for (peer in audience) {
            if (peer in outgoing) continue
            val call = Outgoing(port.token())
            outgoing[peer] = call
            port.voice(peer, "dial", call.id)
            if (speaking()) port.voice(peer, "talk", call.id)
        }
    }

    fun start(t: String): Boolean {
        stop()
        prepareVoice(t)
        if (outgoing.isEmpty() && mediaAudience.isEmpty()) return false
        activeTarget = t
        if (mediaAudience.isNotEmpty()) {
            port.voice("","sfuTalk",mediaCall)
            mediaState(true)
        }
        for ((peer, call) in outgoing.toMap()) {
            port.voice(peer, "talk", call.id)
            if (call.offered) sendVoiceState(peer, call.id, true)
        }
        port.changed()
        return true
    }

    fun pressVoice(target: String): Boolean {
        if (voiceLocked) { stop(); return false }
        return start(target)
    }

    fun lockVoice() {
        if (speaking() && !voiceLocked) { voiceLocked = true; port.changed() }
    }

    fun releaseVoice() { if (!voiceLocked) stop() }

    fun stop() {
        val wasSpeaking = speaking()
        activeTarget = ""
        voiceLocked = false
        if (!wasSpeaking) return
        if (mediaAudience.isNotEmpty()) {
            port.voice("","sfuMute",mediaCall)
            mediaState(false)
        }
        for ((peer, call) in outgoing.toMap()) {
            port.voice(peer, "mute", call.id)
            if (call.offered) sendVoiceState(peer, call.id, false)
        }
        port.changed()
    }

    private fun sendVoiceState(peer: String, id: String, speaking: Boolean) =
        send(peer, Packet(if (speaking) "voiceStart" else "voiceStop", state.active, key = id))

    private fun closeOutgoing(peer: String) {
        val call = outgoing.remove(peer) ?: return
        port.voice(peer, "close-out", call.id)
        if (call.offered) send(peer, Packet("hangup", state.active, key = call.id))
    }

    private fun clearOutgoing() {
        stop()
        if (mediaAudience.isNotEmpty()) {
            mediaAudience=emptySet()
            mediaCall=""
            sendKey=""
            port.voice("","sfuClear","")
        }
        outgoing.keys.toList().forEach { closeOutgoing(it) }
    }

    fun stopAll() {
        clearOutgoing()
        preparedTarget = ""
        if (mediaCalls.isNotEmpty()) port.voice("","sfuReset","")
        mediaSpeaking.clear()
        mediaCalls.clear()
        val previous = incoming.toMap()
        incoming.clear()
        for ((peer, call) in previous) port.voice(peer, "close-in", call.id)
        pendingFiles.clear()
    }

    fun routeChanged(peer: String) {
        closeOutgoing(peer)
        incoming.remove(peer)?.let { port.voice(peer, "close-in", it.id) }
        if (peer in mediaAudience || (outgoing.isEmpty() && mediaAudience.isEmpty())) stop()
        port.changed()
    }

    fun signal(peer: String, call: String, action: String, sdp: String) {
        val room = current() ?: return
        val out = outgoing[peer]
        val inc = incoming[peer]
        if (action == "offer" && out?.id == call && peer in room.voiceAudience(me, preparedTarget)) {
            out.offered = true
            send(peer, Packet("voiceOffer", room.id, preparedTarget, sdp, call))
            if (speaking()) sendVoiceState(peer, call, true)
        } else if (action == "answer" && inc?.id == call) {
            send(peer, Packet(if (inc.warm) "voiceAnswer" else "answer", room.id, text = sdp, key = call))
        }
    }

    fun failVoice(peer: String, call: String) {
        if (outgoing[peer]?.id == call) {
            closeOutgoing(peer)
            if (outgoing.isEmpty()) stop()
        }
        if (incoming[peer]?.id == call) {
            incoming.remove(peer)
            port.voice(peer, "close-in", call)
        }
        port.changed()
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
            "history"->state.messages.filter {availableTo(r,it,peer)&&it.author!=peer}.chunked(32).forEach{send(peer,Packet("backlog",r.id,notes=it))}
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
            "sfuReady" -> {
                if (r.id==state.active && peer in mediaAudience && peer in r.voiceAudience(me,preparedTarget) && sendKey.isNotEmpty())
                    send(peer,Packet("sfuKey",r.id,preparedTarget,sendKey,mediaCall))
            }
            "sfuKey" -> {
                if (r.id!=state.active || me !in r.voiceAudience(peer,p.subject) || p.key.isBlank() ||
                    p.text.length !in 2..128 || p.text.any{it=='|'}) return
                mediaCalls[peer]=p.key
                mediaSpeaking.remove(peer)
                port.voice(peer,"sfuKey",p.text)
            }
            "sfuStart","sfuStop" -> {
                if (r.id!=state.active || mediaCalls[peer]!=p.key || me !in r.voiceAudience(peer,p.subject)) return
                if (p.type=="sfuStart") mediaSpeaking.add(peer) else mediaSpeaking.remove(peer)
                port.changed()
            }
            "offer", "voiceOffer" -> {
                if (r.id != state.active || me !in r.voiceAudience(peer, p.subject) || p.key.isEmpty()) return
                if (incoming[peer]?.id == p.key) return
                incoming[peer]?.let { port.voice(peer, "close-in", it.id) }
                val warm = p.type == "voiceOffer"
                incoming[peer] = Incoming(p.key, warm, speaking = !warm)
                port.voice(peer, "offer", p.key + "|" + p.text)
                if (!warm) port.voice(peer, "listen", p.key)
                port.changed()
            }
            "answer", "voiceAnswer" -> if (r.id == state.active && outgoing[peer]?.id == p.key)
                port.voice(peer, "answer", p.key + "|" + p.text)
            "voiceStart", "voiceStop" -> {
                val call = incoming[peer] ?: return
                if (r.id != state.active || call.id != p.key) return
                val speak = p.type == "voiceStart"
                if (call.speaking != speak) {
                    call.speaking = speak
                    port.voice(peer, if (speak) "listen" else "quiet-in", p.key)
                    port.changed()
                }
            }
            "hangup" -> if (incoming[peer]?.id == p.key) {
                incoming.remove(peer)
                port.voice(peer, "close-in", p.key)
                port.changed()
            }
        }
    }
}
