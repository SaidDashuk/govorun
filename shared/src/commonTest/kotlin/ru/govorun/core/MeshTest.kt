package ru.govorun.core

import kotlin.test.*

private class Phone(val key:String, val net:MutableMap<String, Phone>):Port {
    var saved=""
    var calls=mutableListOf<String>()
    var seq=0
    var mesh=Mesh(key,this,"")
    override fun token()=key+"-"+(++seq)
    override fun now()=1741000000000L + seq
    override fun sign(text:String)=key+"#"+text.hashCode()
    override fun verify(who:String, text:String, signature:String)=signature==who+"#"+text.hashCode()
    override fun output(peer:String, payload:String) { net[peer]?.mesh?.receive(key,payload) }
    override fun persist(value:String) { saved=value }
    override fun voice(peer:String, action:String, data:String) { calls.add(peer+" "+action) }
    val files=mutableListOf<String>()
    override fun file(peer:String, id:String, action:String, data:String) {
        files.add("$peer $action $data")
    }
    override fun changed() {}
}

class MeshTest {
    private fun phones():List<Phone>{
        val net=mutableMapOf<String,Phone>()
        for(k in listOf("a","b","c"))net[k]=Phone(k,net)
        for((id,p) in net)for(other in net.keys-id)p.mesh.online(other)
        return net.values.toList()
    }

    @Test fun emptyProjectCanAdmitByQrAndContinueWithoutCreator(){
        val (pa,pb,pc)=phones()
        val a=pa.mesh;val b=pb.mesh;val c=pc.mesh
        assertTrue(a.create("Связь","Оля","empty"))
        assertFalse(a.invite().isBlank())
        assertTrue(b.join(a.invite(),"Анна"))
        a.reject("b")
        assertFalse(b.awaiting())
        assertNull(b.current())
        assertTrue(b.join(a.invite(),"Анна"))
        assertTrue(a.approve("b","",""))
        assertEquals("empty",b.current()!!.kind)
        assertTrue(b.current()!!.roles.isEmpty())
        assertTrue(b.current()!!.groups.isEmpty())
        assertTrue(a.edit("admin","b","1"))
        b.offline("a"); c.offline("a");a.offline("b");a.offline("c")
        assertTrue(c.join(b.invite(),"Илья"))
        assertTrue(b.approve("c","",""))
        assertTrue(b.newGroup("Сцена"))
        val group=c.current()!!.groupKeys().single()
        for(key in listOf("b","c"))assertTrue(b.edit("groups",key,group))
        assertTrue(c.chat("g:$group","Проверка связи","",0))
        assertEquals("Проверка связи",b.notes("g:$group").single().text)
        assertTrue(c.start("u:b"))
        c.home()
        assertFalse(c.speaking())
        assertTrue(pc.calls.any{it=="b close-out"})
        c.select(c.projects().single().id)
        assertEquals("Сцена",c.current()!!.groups[group])
    }

    @Test fun attachmentIsPulledOnlyByAnAuthorizedReceiver(){
        val (pa,pb,pc)=phones()
        val a=pa.mesh;val b=pb.mesh;val c=pc.mesh
        a.create("Репортаж","Саша","event")
        b.join(a.invite(),"Таня"); a.approve("b","","g0")
        c.join(a.invite(),"Артём"); a.approve("c","","g1")
        val hash="a".repeat(64)
        assertTrue(a.chat("g:g0","План.pdf",hash,3))
        val n=b.notes("g:g0").single()
        assertTrue(pa.files.isEmpty())
        assertFalse(c.request(n.id))
        assertTrue(b.request(n.id))
        assertEquals(listOf("b send $hash"),pa.files)
        a.respondFile("b",n.id,"0:YWJj")
        a.respondFile("b",n.id,"end")
        assertEquals(listOf("a receive $hash|3|0:YWJj","a receive $hash|3|end"),pb.files)
        assertTrue(pc.files.isEmpty())
        a.respondFile("b",n.id,"0:YWJj")
        assertEquals(2,pb.files.size)
    }

    @Test fun offlineRemovalClosesProjectAtNextDiscovery(){
        val (pa,pb)=phones()
        val a=pa.mesh;val b=pb.mesh
        a.create("Смена","Павел","event")
        b.join(a.invite(),"Лена"); a.approve("b","","g0")
        assertEquals("event",b.current()!!.kind)
        a.offline("b"); b.offline("a")
        assertTrue(a.edit("remove","b",""))
        assertTrue(a.newGroup("Закрытая встреча"))
        b.online("a");a.online("b")
        assertNull(b.current())
        assertTrue(b.projects().isEmpty())
        assertFalse("Закрытая встреча" in pb.saved)
        assertTrue(b.join(a.invite(),"Лена"))
        assertTrue(a.approve("b","","g1"))
        assertTrue(b.current()!!.belongs("b","g1"))
    }

    @Test fun projectSwitchDoesNotCarryChatsOrPendingVoice(){
        val (pa,pb)=phones()
        val a=pa.mesh;val b=pb.mesh
        assertTrue(a.create("День 1","Катя","event"))
        b.join(a.invite(),"Сергей");a.approve("b","","g0")
        val first=a.current()!!.id
        assertTrue(a.chat("u:b","День первый","",0))
        assertTrue(a.start("u:b"))
        assertTrue(a.create("День 2","Катя","empty"))
        assertFalse(a.speaking())
        assertTrue(a.notes("u:b").isEmpty())
        assertFalse(a.chat("u:b","Здесь его нет","",0))
        a.select(first)
        assertEquals("День первый",a.notes("u:b").single().text)
        assertEquals(2,a.projects().size)
    }

    @Test fun joinOnlyAfterApprovalAndHistoryIsScoped() {
        val net=mutableMapOf<String,Phone>()
        val pa=Phone("a",net);val pb=Phone("b",net);val pc=Phone("c",net)
        net.putAll(mapOf("a" to pa,"b" to pb,"c" to pc))
        val a=pa.mesh;val b=pb.mesh;val c=pc.mesh
        a.create("Студия","Иван")
        assertTrue(a.invite().startsWith("govorun://join/"))
        for((key,phone) in net)for(id in net.keys-key)phone.mesh.online(id)
        assertFalse(b.join("wrong","Елена"))
        assertTrue(b.join(a.invite(),"Елена"))
        assertEquals(1,a.pending().size)
        assertNull(b.current())
        assertTrue(a.approve("b","Гафер","g0"))
        assertEquals(2,b.current()!!.people.size)
        assertTrue(a.edit("groups","a","g0"))
        assertTrue(a.chat("g:g0","общая","",0))
        assertTrue(a.chat("u:b","личная","",0))
        assertEquals("личная",b.notes("u:a").single().text)
        assertTrue(c.join(a.invite(),"Пётр"))
        assertTrue(a.approve("c","Гафер","g0"))
        c.sync()
        assertEquals("общая",c.notes("g:g0").single().text)
        assertTrue(c.notes("u:a").isEmpty())
        assertFalse(b.edit("admin","b","1"))
        assertTrue(a.edit("admin","c","1"))
        assertTrue(c.edit("deny","b","u:a"))
        assertFalse(b.chat("u:a","нет","",0))
        assertFalse(b.start("u:a"))
        assertTrue(a.start("u:b"))
        assertTrue(pa.calls.any{it=="b dial"})
        assertFalse(pa.calls.any{it=="c dial"})
        a.stop()
        assertFalse(a.speaking())
        val restored=Mesh("a",pa,pa.saved)
        assertEquals(3,restored.current()!!.people.size)
        assertFalse(restored.speaking())
        assertFalse(restored.current()!!.can("b","u:a"))
        assertEquals("личная",restored.notes("u:b").single().text)
    }
}
