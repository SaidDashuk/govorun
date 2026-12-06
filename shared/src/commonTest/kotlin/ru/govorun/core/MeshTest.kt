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
    override fun file(peer:String, id:String, action:String, data:String) {}
    override fun changed() {}
}

class MeshTest {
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
