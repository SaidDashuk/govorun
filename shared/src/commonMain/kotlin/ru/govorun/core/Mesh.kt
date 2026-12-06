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
data class Join(val room:String,val key:String,val name:String)
@Serializable
data class Wait(val room:String,val admins:List<String>,val name:String)
@Serializable
private data class State(
    val books:MutableMap<String,MutableList<Change>> = mutableMapOf(),
    val messages:MutableList<Note> = mutableListOf(),var active:String="",
    var waiting:Wait?=null,val requests:MutableList<Join> = mutableListOf(),
    val blocked:MutableSet<String> = mutableSetOf(),val hidden:MutableSet<String> = mutableSetOf(),
    var accept:String="",var acceptedAt:Long=0,var display:String=""
)
@Serializable
private data class Packet(val type:String,val room:String,val subject:String="",val text:String="",
    val key:String="",val edits:List<Change> = emptyList(),val notes:List<Note> = emptyList())
private val json=Json { ignoreUnknownKeys=true; encodeDefaults=false }
private const val version="2026-12-06.1"
private const val prefix="govorun://join/"

class Mesh(val me:String, private val port:Port, saved:String) {
    private val state=if(saved.isEmpty()) State() else json.decodeFromString<State>(saved)
    private val rooms=mutableMapOf<String,Room>()
    private val links=mutableSetOf<String>()
    private val sent=mutableMapOf<String,String>()
    private val incoming=mutableMapOf<String,Pair<String,String>>()
    private val pendingFiles=mutableMapOf<String,String>()
    private val known=state.messages.map{it.id}.toMutableSet()
    private var activeTarget=""
    private var generation=""
    private var lastError=""
    init { state.books.forEach { (id,book)-> rebuild(id,book)?.let {rooms[id]=it} } }
    fun accepted()=state.accept==version
    fun acceptedAt()=state.acceptedAt
    fun accept() {state.accept=version;state.acceptedAt=port.now();save()}
    fun display()=state.display
    fun current()=rooms[state.active]?.takeIf {me in it.people}
    fun projects()=rooms.values.filter{me in it.people && it.id !in state.hidden}
    fun pending()=state.requests.filter { it.room==state.active && current()?.isAdmin(me)==true }
    fun awaiting()=state.waiting!=null
    fun cancelJoin(){state.waiting=null;save()}
    fun isOnline(peer:String)=peer in links||peer==me
    fun talkingTo()=activeTarget
    fun isTalking(peer:String)=peer in incoming
    fun speaking()=activeTarget.isNotEmpty()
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
        state.requests.removeAll {it.room==p.room && it.key in r.people}
        if(request!=null && me in r.people){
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
    fun invite():String {
        val r=current()?:return ""
        return prefix+r.id+"?via="+r.members().filter{it.admin}.map{it.id}.sortedBy{!isOnline(it)}.take(4).joinToString(",")
    }
    fun join(link:String,name:String):Boolean{
        val l=link.trim()
        if(!l.startsWith(prefix)||name.isBlank()||name.length>100||l.length>2048||"?via=" !in l)return false
        val id=l.removePrefix(prefix).substringBefore('?')
        val admins=l.substringAfter("?via=").split(',').distinct()
        if(!id.matches(Regex("[A-Za-z0-9_-]{1,64}~[A-Za-z0-9._-]{1,220}"))||
           admins.size>4||admins.any{!it.matches(Regex("[A-Za-z0-9._-]{1,220}"))})return false
        if(rooms[id]?.people?.containsKey(me)==true){select(id);return true}
        state.waiting=Wait(id,admins,name.trim());state.display=name.trim();save()
        admins.forEach{send(it,Packet("join",id,text=name.trim()))}
        return true
    }
    private fun change(op:String,key:String,value:String,name:String="",groups:String=""):Boolean {
        val r=current()?:return false
        if(!r.isAdmin(me))return false
        val book=state.books.getValue(r.id)
        val e=sign(Change(r.id,book.maxOf{it.seq}+1,port.token(),me,op,key,value.trim(),name,groups))
        val before=r.people.keys.toSet()
        if(!apply(r,e))return false
        stopAll()
        book.add(e)
        if(me !in r.people)state.active=""
        state.requests.removeAll{it.room==r.id && it.key in r.people}
        save()
        for(peer in (before+r.people.keys).intersect(links.toSet())) {
            val complete=op=="add" && key==peer
            send(peer,Packet("log",r.id,edits=if(complete)book.toList() else listOf(e)))
        }
        return true
    }
    fun edit(op:String,key:String,value:String):Boolean{
        if(op !in setOf("admin","remove","role","groups","group","newRole","delRole","delGroup","allow","deny","default"))return false
        return change(op,key,value)
    }
    fun newGroup(name:String)=edit("group",port.token(),name)
    fun approve(key:String,role:String,groups:String):Boolean{
        val req=pending().firstOrNull{it.key==key}?:return false
        return change("add",key,role,req.name,groups)
    }
    fun reject(key:String){
        if(!pending().any{it.key==key})return
        state.requests.removeAll{it.room==state.active&&it.key==key}
        send(key,Packet("reject",state.active));save()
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
        state.waiting?.let{if(id in it.admins)send(id,Packet("join",it.room,text=it.name))}
        exchange(id);port.changed()
    }
    fun offline(id:String){
        links.remove(id)
        if(id in sent)stop()
        incoming.remove(id)?.let{port.voice(id,"close-in",it.first)}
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
    fun sync(){links.toList().forEach{exchange(it)}}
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
    fun audience(t:String):List<String> = current()?.audience(me,t).orEmpty().filter{it in links&&!blocked(it)}.sorted()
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
    fun start(t:String):Boolean{
        stop()
        val r=current()?:return false
        if(!allowed(t))return false
        val peers=audience(t)
        if(peers.isEmpty())return false
        activeTarget=t
        generation=port.token()
        peers.forEach{id->sent[id]=generation;port.voice(id,"dial",generation)}
        port.changed()
        return true
    }
    fun stop(){
        val peers=sent.toMap()
        sent.clear();activeTarget="";generation=""
        for((peer,id) in peers){
            port.voice(peer,"close-out",id)
            send(peer,Packet("hangup",state.active,key=id))
        }
        if(peers.isNotEmpty())port.changed()
    }
    fun stopAll(){
        stop()
        val old=incoming.toMap()
        incoming.clear()
        for((peer,pair) in old)port.voice(peer,"close-in",pair.first)
        pendingFiles.clear()
    }
    fun signal(peer:String,call:String,action:String,sdp:String){
        val r=current()?:return
        if(action=="offer"&&sent[peer]==call&&peer in r.audience(me,activeTarget))
            send(peer,Packet("offer",r.id,activeTarget,sdp,call))
        if(action=="answer"&&incoming[peer]?.first==call)
            send(peer,Packet("answer",r.id,text=sdp,key=call))
    }
    fun failVoice(peer:String,call:String){
        if(sent[peer]==call)stop()
        if(incoming[peer]?.first==call){incoming.remove(peer);port.voice(peer,"close-in",call)}
        port.changed()
    }
    fun receive(peer:String,payload:String){
        if(peer==me||peer.isBlank()||payload.length>8_388_608)return
        val p=runCatching{json.decodeFromString<Packet>(payload)}.getOrNull()?:return
        if(p.type=="log"){merge(peer,p);return}
        val req=state.waiting
        if(p.type=="reject"&&req?.room==p.room&&peer in req.admins){
            state.waiting=null;lastError="Администратор отклонил заявку";save();return
        }
        val r=rooms[p.room]?:return
        if(me !in r.people||peer in state.blocked)return
        if(p.type=="join"&&r.isAdmin(me)){
            if(peer in r.people){send(peer,Packet("log",r.id,edits=state.books.getValue(r.id)));return}
            if(p.text.isNotBlank()&&p.text.length<=100&&state.requests.none{it.key==peer&&it.room==r.id}){
                state.requests.add(Join(r.id,peer,p.text));save()
            }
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
            "offer"->{
                if(r.id!=state.active||me !in r.audience(peer,p.subject)||p.key.isEmpty())return
                incoming[peer]?.let{port.voice(peer,"close-in",it.first)}
                incoming[peer]=p.key to p.subject
                port.voice(peer,"offer",p.key+"|"+p.text)
                port.changed()
            }
            "answer"->if(r.id==state.active&&sent[peer]==p.key)port.voice(peer,"answer",p.key+"|"+p.text)
            "hangup"->if(incoming[peer]?.first==p.key){
                incoming.remove(peer);port.voice(peer,"close-in",p.key);port.changed()
            }
        }
    }
}
