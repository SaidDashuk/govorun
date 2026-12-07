package ru.govorun.core

import kotlin.test.*

private class Phone(val key:String, val net:MutableMap<String, Phone>):Port {
    var saved=""
    var calls=mutableListOf<String>()
    var dropFirstJoin = false
    var seq=0
    var mesh=Mesh(key,this,"")
    override fun token()=key+"-"+(++seq)
    override fun now()=1741000000000L + seq
    override fun sign(text:String)=key+"#"+text.hashCode()
    override fun verify(who:String, text:String, signature:String)=signature==who+"#"+text.hashCode()
    override fun output(peer:String, payload:String) {
        if (dropFirstJoin && payload.contains("\"type\":\"join\"")) {
            dropFirstJoin = false
            return
        }
        net[peer]?.mesh?.receive(key,payload)
    }
    override fun persist(value:String) { saved=value }
    override fun voice(peer:String, action:String, data:String) { calls.add(peer+" "+action) }
    val files=mutableListOf<String>()
    override fun file(peer:String, id:String, action:String, data:String) {
        files.add("$peer $action $data")
    }
    override fun changed() {}
}

class MeshTest {
    @Test fun remoteJournalJoinAndCancelSurviveDisconnection() {
        val (a,b)=phones()
        val url=defaultServer()
        a.mesh.create("Смена","Саид","empty")
        val room=a.mesh.current()!!.id
        b.mesh.offline("a")
        a.mesh.offline("b")
        b.mesh.join(a.mesh.inviteWithRoutes("",url),"Иван")
        val ticket=b.mesh.waitingForJoin()!!.ticket
        b.mesh.cloudInput(url,url,"""{"stored":"$ticket"}""")
        assertTrue(b.mesh.waitingForJoin()!!.stored)
        val request="""{"requests":[{"key":"b","room":"$room","name":"Иван","ticket":"$ticket"}]}"""
        repeat(3) { a.mesh.cloudInput(url,url,request) }
        assertEquals(1,a.mesh.pending().size)
        b.mesh.cancelJoin()
        val restored=Mesh(b.key,b,b.saved)
        assertEquals(url,restored.pendingServer(url))
        assertTrue(restored.cloudState(url,url).contains(ticket))
        assertFalse(restored.cloudState("https://example.org/server.php",url).contains(ticket))
        restored.cloudInput(url,url,"""{"cancelled":["$ticket"]}""")
        assertFalse(restored.cloudState(url,url).contains(ticket))
        a.mesh.cloudInput(url,url,request.replace("\"Иван\"","\"Иван\",\"status\":\"cancelled\""))
        assertTrue(a.mesh.pending().isEmpty())
        b.mesh.join(a.mesh.inviteWithRoutes("",url),"Иван")
        val next=b.mesh.waitingForJoin()!!.ticket
        a.mesh.cloudInput(url,url,request.replace(ticket,next))
        assertTrue(a.mesh.approve("b","",""))
        b.mesh.cloudInput(url,url,a.mesh.cloudState(url,url))
        assertEquals(room,b.mesh.current()?.id)
        assertFalse(b.mesh.awaiting())
    }

    @Test fun oneMediaTrackOnlyWhenAllListenersAreReadyAndPermitted() {
        val (a,b,c)=phones()
        a.mesh.create("Событие","А","event")
        for (p in listOf(b,c)) {
            p.mesh.join(a.mesh.invite(),p.key)
            a.mesh.approve(p.key,"",if (p==b) "g0" else "g1")
        }
        a.mesh.mediaPeers(listOf("b","c"),listOf("b","c"))
        a.mesh.prepareVoice("all")
        assertTrue(a.calls.contains(" sfuSet"))
        assertFalse(a.calls.any{it.endsWith("dial")})
        assertTrue(b.calls.contains("a sfuKey"))
        assertTrue(a.mesh.pressVoice("all"))
        assertEquals(1,a.calls.count{it.endsWith("sfuTalk")})
        a.mesh.lockVoice()
        a.mesh.releaseVoice()
        assertTrue(a.mesh.speaking())
        a.mesh.mediaPeers(emptyList(),emptyList())
        assertFalse(a.mesh.speaking())
        assertTrue(a.calls.contains(" sfuMute"))
        a.mesh.prepareVoice("all")
        assertEquals(2,a.calls.count{it.endsWith("dial")})
        a.mesh.edit("deny","a","u:c")
        val before=c.calls.size
        a.mesh.mediaPeers(listOf("b","c"),listOf("b","c"))
        a.mesh.prepareVoice("all")
        assertEquals(before,c.calls.size)
    }

    @Test fun phpEndpointSurvivesQrAndSwitchingProjects() {
        val (a,b)=phones()
        val endpoint="https://caid.ru/govorun/app/server.php"
        assertEquals(endpoint, relayOrigin(endpoint))
        assertEquals("",relayOrigin("https://example.org/../server.php"))
        assertEquals("",relayOrigin("https://example.org/server.php?pass=x"))
        assertEquals("",relayOrigin("https://a@b.example/server.php"))
        a.mesh.create("Первая","Саид","empty")
        val first=a.mesh.current()!!.id
        val url=a.mesh.inviteWithRoutes("10.0.0.3:3799",endpoint)
        assertTrue(b.mesh.join(url,"Иван"))
        assertEquals(endpoint,b.mesh.linkedRelay())
        a.mesh.approve("b","","")
        assertEquals(endpoint,b.mesh.linkedRelay())
        a.mesh.create("Вторая","Имя","event")
        a.mesh.inviteWithRoutes("","https://crew.local:9443/server.php")
        a.mesh.select(first)
        assertEquals(endpoint,a.mesh.linkedRelay())
    }

    private fun phones():List<Phone>{
        val net=mutableMapOf<String,Phone>()
        for(k in listOf("a","b","c"))net[k]=Phone(k,net)
        for((id,p) in net)for(other in net.keys-id)p.mesh.online(other)
        return net.values.toList()
    }

    @Test fun missedRequestIsRetriedBySyncAfterDiscovery() {
        val (admin, guest) = phones()
        assertTrue(admin.mesh.create("Съёмка","Иван","empty"))
        guest.dropFirstJoin = true
        assertTrue(guest.mesh.join(admin.mesh.invite(),"Елена"))
        assertTrue(admin.mesh.pending().isEmpty())
        assertEquals(false, guest.mesh.waitingForJoin()?.delivered)
        guest.mesh.sync()
        assertEquals("Елена", admin.mesh.pending().single().name)
        assertEquals(true, guest.mesh.waitingForJoin()?.delivered)
        guest.mesh.sync()
        assertEquals(1, admin.mesh.pending().size)
        assertTrue(admin.mesh.approve("b","",""))
        assertFalse(guest.mesh.awaiting())
    }

    @Test fun allRoutesReachEachPermittedPersonOnce() {
        val (admin, guest, other) = phones()
        val room = admin.mesh
        assertTrue(room.create("Эфир","Саша","event"))
        assertTrue(guest.mesh.join(room.invite(),"Анна"))
        assertTrue(room.approve("b","","g0"))
        assertTrue(other.mesh.join(room.invite(),"Илья"))
        assertTrue(room.approve("c","","g1"))
        assertTrue(room.edit("deny","a","u:c"))
        assertEquals(listOf("b"), room.audience("all"))
        val call = admin.calls.size
        assertTrue(room.start("all"))
        assertEquals(listOf("b dial", "b talk"), admin.calls.drop(call))
        room.stop()
        assertFalse(room.chat("all","Сообщение","",0))
    }

    @Test fun requestsOfAnInactiveProjectCanBeDecidedAndRestored() {
        val (admin, guest) = phones()
        val room = admin.mesh
        assertTrue(room.create("Сцена", "Иван", "empty"))
        val invite = room.invite()
        val scene = room.current()!!.id
        assertTrue(room.create("Другой проект", "Иван", "empty"))
        assertTrue(guest.mesh.join(invite, "Лена"))
        assertTrue(room.pending().isEmpty())
        val request = room.joinRequests().single()
        room.rejectRequest(request)
        assertFalse(guest.mesh.awaiting())
        assertEquals("rejected", room.joinHistory(scene).single().status)
        assertTrue(guest.mesh.join(invite, "Лена"))
        assertTrue(room.approveRequest(room.joinRequests().single(), "", ""))
        assertEquals("Другой проект", room.current()!!.title)
        val restored = Mesh(admin.key, admin, admin.saved)
        assertEquals(listOf("approved", "rejected"), restored.joinHistory(scene).map { it.status })
        assertTrue(guest.mesh.current()!!.belongs(guest.key, "g0").not())
    }

    @Test fun aPreparedChannelClosesTheMicrophoneOnReleaseOrSecondPress() {
        val (admin, guest) = phones()
        val room = admin.mesh
        room.create("Смена", "Иван", "empty")
        guest.mesh.join(room.invite(), "Лена")
        room.approve("b", "", "")
        room.prepareVoice("u:b")
        assertEquals(listOf("b dial"), admin.calls)
        assertFalse(room.speaking())

        assertTrue(room.pressVoice("u:b"))
        room.releaseVoice()
        assertFalse(room.speaking())
        assertEquals("b mute", admin.calls.last())
        assertTrue(room.pressVoice("u:b"))
        room.lockVoice()
        room.releaseVoice()
        assertTrue(room.speaking())
        assertTrue(room.latched())
        assertFalse(room.pressVoice("u:b"))
        assertFalse(room.speaking())
        assertEquals(listOf("b dial", "b talk", "b mute", "b talk", "b mute"), admin.calls)
    }

    @Test fun approvalKeepsTheRelayAddressFromTheInvitation() {
        val (admin, guest) = phones()
        admin.mesh.create("Смена", "Иван", "empty")
        val link = admin.mesh.inviteWithRoutes("192.168.0.4:5000", "https://relay.example.org")
        assertTrue(guest.mesh.join(link, "Лена"))
        assertEquals("192.168.0.4:5000", guest.mesh.waitingForJoin()?.lan)
        assertEquals("https://relay.example.org", guest.mesh.waitingForJoin()?.relay)
        assertTrue(admin.mesh.approve("b", "", ""))
        assertEquals("https://relay.example.org", guest.mesh.linkedRelay())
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
