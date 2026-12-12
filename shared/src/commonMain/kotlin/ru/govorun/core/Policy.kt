package ru.govorun.core

import kotlinx.serialization.Serializable

fun presets()=listOf("Режиссер","Второй режиссер","ОперПост","Гафер","Асс.по актерам")
fun groupNames()=listOf("Операторы","Художники","Постановщики","Грим","Костюм","Администрация","Звук","Светики")

@Serializable
data class Seat(val id:String, val name:String, var role:String, var admin:Boolean=false,
                var memberships:Set<String> = emptySet())

@Serializable
data class Room(val id:String, var title:String, val kind:String="film", val groups:MutableMap<String,String> = mutableMapOf(),
    val people:MutableMap<String,Seat> = mutableMapOf(), val rules:MutableMap<String,Boolean> = mutableMapOf(),
    val roles:MutableList<String> = presets().toMutableList(),
    val linkedDevices: MutableMap<String, String> = mutableMapOf(),
    val stations: MutableMap<String, Boolean> = mutableMapOf()) {
    companion object {
        fun create(id:String,title:String,key:String,name:String,kind:String="film"):Room {
            require(kind in listOf("film","event","empty"))
            val r=Room(id,title,kind)
            val defaults=when(kind){
                "event"->listOf("Режиссерская","Операторская")
                "empty"->emptyList()
                else->groupNames()
            }
            defaults.forEachIndexed { i,g -> r.groups["g$i"]=g }
            if(kind!="film")r.roles.clear()
            if(kind=="event")r.roles.addAll(listOf("Режиссер","Оператор-постановщик"))
            val membership=when(kind){"empty"->emptySet();"event"->setOf("g0");else->setOf("g5")}
            r.people[key]=Seat(key,name,r.roles.firstOrNull().orEmpty(),true,membership)
            return r
        }
    }
    fun priority(key:String)=key in people && (rules["priority|$key"] ?: (key==id.substringAfter('~') && kind!="empty"))
    fun subscriberName(key:String):String {
        val person=people[key] ?:return ""
        return when {
            key==id.substringAfter('~')->person.name+" (владелец)"
            person.admin->person.name+" (админ)"
            else->person.name
        }
    }
    fun isAdmin(key:String)=people[key]?.admin==true
    fun principal(device: String): String = linkedDevices[device] ?: device
    fun devices(person: String): List<String> = people.keys.filter { principal(it) == principal(person) && it !in stations }
    fun add(actor:String,key:String,name:String,role:String,set:Set<String>):Boolean {
        if(!isAdmin(actor)||key in people||key.isBlank()||key.length>220||name.isBlank()||name.length>100||
           role.length>60||!groups.keys.containsAll(set)) return false
        people[key]=Seat(key,name,role,false,set)
        if(role.isNotBlank()&&role !in roles) roles.add(role)
        return true
    }
    fun known(t:String)=when {
        t=="files" -> true
        t.startsWith("g:")-> t.drop(2) in groups
        t.startsWith("u:")-> t.drop(2) in people
        else->false
    }
    fun can(key:String,t:String):Boolean {
        val p=people[key]?:return false
        if(!known(t)||t=="u:$key")return false
        if(t=="files")return key !in stations
        return rules["$key|$t"] ?: (t.startsWith("u:")||t.drop(2) in p.memberships)
    }
    fun history(key:String,t:String)=people[key]?.let {p->
        known(t) && when { t=="files" -> key !in stations; t.startsWith("g:") -> t.drop(2) in p.memberships; else -> t!="u:$key" }
    }?:false
    fun audience(key:String,t:String):Set<String> {
        if(!can(key,t))return emptySet()
        if(t=="files")return people.keys.filterTo(mutableSetOf()) { it!=key && it !in stations }
        if(t.startsWith("u:"))return setOf(t.drop(2))
        return people.values.filter { it.id!=key && t.drop(2) in it.memberships }.map {it.id}.toSet()
    }
    fun voiceAudience(key: String, target: String): Set<String> {
        if (key !in people || key in stations || target == "files") return emptySet()
        if (target != "all") return audience(key, target).filterTo(mutableSetOf()) { it !in stations }
        return buildSet {
            for (peer in people.keys) if (peer !in stations && can(key, "u:$peer")) add(peer)
            for (group in groups.keys) addAll(audience(key, "g:$group").filter { it !in stations })
        }
    }
    fun change(actor:String,op:String,key:String,value:String):Boolean {
        if(!isAdmin(actor))return false
        val p=people[key]
        when(op) {
            "title" -> {
                if (value.isBlank() || value.length > 80) return false
                title = value
            }
            "linkDevice" -> {
                if (p == null || key in stations) return false
                if (value.isEmpty()) return linkedDevices.remove(key) != null
                if (key == value || value !in people || value in stations || value in linkedDevices || key in linkedDevices.values) return false
                linkedDevices[key] = value
            }
            "station" -> {
                if (p == null || p.admin || key in linkedDevices || key in linkedDevices.values || value !in setOf("0", "1")) return false
                stations[key] = value == "1"
            }
            "group"->{
                if(key.isBlank()||key.length>100||'|' in key||',' in key||value.isBlank()||value.length>60)return false
                groups[key]=value
            }
            "delGroup"->{
                if(groups.remove(key)==null)return false
                people.values.forEach { it.memberships=it.memberships-key }
                rules.keys.filter{ it.endsWith("|g:$key") }.forEach { rules.remove(it) }
            }
            "role"->{
                if(p==null||value.length>60)return false
                p.role=value
                if(value.isNotBlank()&&value !in roles) roles.add(value)
            }
            "newRole"->{
                if(value.isBlank()||value.length>60||value in roles)return false
                roles.add(value)
            }
            "delRole"->{
                if(people.values.any {it.role==value} || !roles.remove(value)) return false
            }
            "groups"->{
                val set=value.split(',').filter {it.isNotBlank()}.toSet()
                if(p==null||!groups.keys.containsAll(set))return false
                p.memberships=set
            }
            "priority"->{
                if(p==null || value !in setOf("0","1"))return false
                rules["priority|$key"]=value=="1"
            }
            "admin","remove"->{
                if(p==null || (p.admin&&people.values.count {it.admin}==1&&(op=="remove"||value!="1")))return false
                if (op == "admin" && key in stations) return false
                if(op=="admin")p.admin=value=="1" else {
                    people.remove(key)
                    linkedDevices.remove(key)
                    linkedDevices.values.removeAll { it == key }
                    stations.remove(key)
                    rules.remove("priority|$key")
                    rules.keys.filter{ it.startsWith("$key|")||it.endsWith("|u:$key") }.forEach { rules.remove(it) }
                }
            }
            "deny","allow","default"->{
                if(p==null||!known(value)||value=="u:$key")return false
                if(op=="default")rules.remove("$key|$value") else rules["$key|$value"]=op=="allow"
            }
            else-> return false
        }
        return true
    }
    fun members()=people.values.toList()
    fun groupKeys()=groups.keys.toList()
    fun roleNames()=roles.toList()
    fun total()=people.size
    fun label(t:String)=if(t.startsWith("u:"))people[t.drop(2)]?.role.orEmpty() else groups[t.drop(2)].orEmpty()
    fun member(id:String)=people[id]
    fun belongs(id:String,group:String)=people[id]?.memberships?.contains(group)==true
}

fun thread(me:String,to:String)=if(to.startsWith("g:"))to else listOf(me,to.drop(2)).sorted().joinToString("|","d:")
fun branches(path:List<String>,who:String):List<String>{
    val index=path.indexOf(who)
    return if(index<0)emptyList() else path.drop(index*4+1).take(4)
}
