package ru.govorun.core

import kotlin.test.*

private class Phone(val key:String, val net:MutableMap<String, Phone>):Port {
    var saved=""
    var calls=mutableListOf<String>()
    var logs=0
    var dropFirstJoin = false
    var legacyVoiceSender = false
    var clock=0L
    var seq=0
    var lastRx=""
    var mesh=Mesh(key,this,"")
    override fun token()=key+"-"+(++seq)
    override fun now()=1741000000000L + seq + clock
    override fun sign(text:String)=key+"#"+text.hashCode()
    override fun verify(who:String, text:String, signature:String)=signature==who+"#"+text.hashCode()
    override fun output(peer:String, payload:String) {
        if (payload.contains("\"type\":\"log\""))logs++
        if (dropFirstJoin && payload.contains("\"type\":\"join\"")) {
            dropFirstJoin = false
            return
        }
        val wire = if (legacyVoiceSender) payload.replace(",\"directAudio\":true", "") else payload
        net[peer]?.mesh?.receive(key,wire)
    }
    override fun persist(value:String) { saved=value }
    override fun voice(peer:String, action:String, data:String) { calls.add(peer+" "+action); if(action=="rx") lastRx=data }
    val files=mutableListOf<String>()
    override fun file(peer:String, id:String, action:String, data:String) {
        files.add("$peer $action $data")
    }
    override fun changed() {}
}

class MeshTest {
    @Test fun concurrentTitleAndAdminRevocationConvergeAfterReconnection() {
        val (owner, assistant) = phones()
        owner.mesh.create("Смена", "Владелец", "event")
        assistant.mesh.join(owner.mesh.invite(), "Помощник")
        assertTrue(owner.mesh.approve("b", "", "g0"))
        assertTrue(owner.mesh.edit("admin", "b", "1"))
        owner.mesh.offline("b")
        assistant.mesh.offline("a")
        assertTrue(assistant.mesh.edit("title", "", "Готовность"))
        assertTrue(owner.mesh.edit("admin", "b", "0"))
        assistant.mesh.online("a")
        owner.mesh.online("b")
        owner.mesh.sync()
        assertEquals("Готовность", owner.mesh.current()!!.title)
        assertEquals(owner.mesh.current()!!.title, assistant.mesh.current()!!.title)
        assertFalse(assistant.mesh.current()!!.isAdmin("b"))
    }

    @Test fun sharedFilesReachTheProjectAndGroupFilesStayInTheirGroup() {
        val (director, camera) = phones()
        director.mesh.create("Эфир", "Режиссёр", "event")
        camera.mesh.join(director.mesh.invite(), "Оператор")
        director.mesh.approve("b", "", "g1")
        val hash = "a".repeat(64)
        assertTrue(director.mesh.publishFile("", "Расписание.pdf", hash, 44))
        assertTrue(director.mesh.publishFile("g0", "Закрытый план.pdf", hash, 55))
        assertEquals(listOf("Расписание.pdf"), camera.mesh.library().map { it.text })
        assertEquals(2, director.mesh.library().size)
    }

    @Test fun oneCallRingsOnLinkedDevicesAndOnlyTheFirstAnswerCanSpeak() {
        val (director, monitor) = phones()
        val phone = Phone("c", director.net).also { director.net["c"] = it }
        for (other in listOf(director, monitor)) { other.mesh.online("c"); phone.mesh.online(other.key) }
        director.mesh.create("Эфир", "Режиссёр", "event")
        monitor.mesh.join(director.mesh.invite(), "Второй режиссёр")
        director.mesh.approve("b", "", "g0")
        phone.mesh.join(director.mesh.invite(), "Второй режиссёр · телефон")
        director.mesh.approve("c", "", "g0")
        assertTrue(director.mesh.edit("linkDevice", "c", "b"))

        assertTrue(director.mesh.call("b"))
        assertEquals("ringing", monitor.mesh.conversation().state)
        assertEquals("ringing", phone.mesh.conversation().state)
        assertFalse(" tx" in phone.calls)
        phone.mesh.answerCall()
        assertEquals("active", phone.mesh.conversation().state)
        assertEquals("", monitor.mesh.conversation().state)
        monitor.mesh.answerCall()
        assertFalse(" tx" in monitor.calls)
        assertEquals("c", director.mesh.conversation().peer)
        director.mesh.endConversation()
        assertEquals("", phone.mesh.conversation().state)
        assertContains(phone.calls, " stop")
    }

    @Test fun groupConferenceStartsMutedAndDisconnectsAfterAccessIsRevoked() {
        val (director, camera) = phones()
        director.mesh.create("Эфир", "Режиссёр", "event")
        camera.mesh.join(director.mesh.invite(), "Оператор")
        director.mesh.approve("b", "", "g0")
        assertTrue(director.mesh.enterConference("g0"))
        assertTrue(camera.mesh.enterConference("g0"))
        assertEquals(2, director.mesh.conferenceSize("g0"))
        assertFalse(" tx" in camera.calls)
        camera.mesh.conversationMute(false)
        assertContains(camera.calls, " tx")
        assertTrue(director.mesh.edit("groups", "b", ""))
        assertEquals("", camera.mesh.conversation().state)
        assertEquals(1, director.mesh.conferenceSize("g0"))
        assertContains(camera.calls, " stop")
    }

    @Test fun renamingTheProjectReplicatesWithoutStoppingAnOpenMicrophone() {
        val (director, camera) = phones()
        director.mesh.create("Съёмка", "Режиссёр", "event")
        camera.mesh.join(director.mesh.invite(), "Оператор")
        director.mesh.approve("b", "", "g0")
        assertTrue(camera.mesh.start("u:a"))
        assertTrue(director.mesh.edit("title", "", "Новая смена"))
        assertEquals("Новая смена", camera.mesh.current()!!.title)
        assertTrue(camera.mesh.speaking())
        assertFalse(" stop" in camera.calls)
    }

    @Test fun revokingTheCurrentTalkRouteStopsItsMicrophone() {
        val (director, camera) = phones()
        director.mesh.create("Съёмка", "Режиссёр", "event")
        camera.mesh.join(director.mesh.invite(), "Оператор")
        director.mesh.approve("b", "", "g0")
        assertTrue(camera.mesh.start("u:a"))
        assertTrue(director.mesh.edit("deny", "b", "u:a"))
        assertFalse(camera.mesh.speaking())
        assertContains(camera.calls, " stop")
    }

    @Test fun onlineRequiresBeingInTheSameProjectAndRecoversAfterReturning() {
        val (director,camera)=phones()
        director.mesh.create("Съёмка","Режиссёр","event")
        val project=director.mesh.current()!!.id
        camera.mesh.join(director.mesh.invite(),"Оператор")
        director.mesh.approve("b","","g0")
        assertTrue(director.mesh.isOnline("b"))
        camera.mesh.home()
        assertFalse(director.mesh.isOnline("b"))
        assertTrue(director.mesh.audience("all").isEmpty())
        assertFalse(camera.mesh.isOnline("b"))
        camera.mesh.create("Другая смена","Оператор","empty")
        assertFalse(director.mesh.isOnline("b"))
        camera.mesh.select(project)
        assertTrue(director.mesh.isOnline("b"))
    }

    @Test fun pendingMembershipOnDashboardAppearsWithoutGoingOnAir() {
        val (owner,visitor)=phones()
        owner.mesh.create("Эфир","Анна","event")
        val link=owner.mesh.invite()
        assertTrue(visitor.mesh.requestMembership(link,"Иван"))
        val request=owner.mesh.pending().single()
        owner.mesh.home()
        assertTrue(owner.mesh.approveRequest(request,"","g0"))
        assertNull(visitor.mesh.current())
        val room=visitor.mesh.projects().single()
        owner.mesh.select(room.id)
        assertFalse(owner.mesh.isOnline("b"))
        visitor.mesh.select(room.id)
        assertTrue(owner.mesh.isOnline("b"))
    }

    @Test fun approvalViaServerPreservesTheQrAdminRouteForOfflineUse() {
        val (owner,guest)=phones()
        val origin=defaultServer()
        owner.mesh.create("Смена","Автор","event")
        val qr=owner.mesh.inviteWithRoutes("192.168.20.8:43100",origin)
        owner.mesh.offline("b");guest.mesh.offline("a")
        guest.mesh.requestMembership(qr,"Гость")
        val ticket=guest.mesh.waitingForJoin()!!.ticket
        assertFalse("192.168.20.8" in guest.mesh.cloudState(origin,origin))
        owner.mesh.cloudInput(origin,origin,"""{"requests":[{"key":"b","room":"${owner.mesh.current()!!.id}","name":"Гость","ticket":"$ticket"}]}""")
        assertTrue(owner.mesh.approve("b","","g0"))
        guest.mesh.cloudInput(origin,origin,owner.mesh.cloudState(origin,origin))
        val restored=Mesh("b",guest,guest.saved)
        assertNull(restored.current())
        assertEquals("a",restored.adminRoutes().single().admin)
        assertEquals("192.168.20.8:43100",restored.adminRoutes().single().address)
    }

    @Test fun briefRepairsMissedDepartureAndQueriesAllConfiguredServers() {
        val (owner,member)=phones()
        val one="https://first.example/server.php";val two="https://second.example/server.php"
        owner.mesh.create("Один","Саид","event")
        member.mesh.join(owner.mesh.inviteWithRoutes("",one),"Иван")
        owner.mesh.approve("b","","g0")
        val dropped=owner.net.remove("a")
        member.mesh.home()
        assertTrue(owner.mesh.isOnline("b"))
        owner.net["a"]=dropped!!
        owner.mesh.refreshStatus()
        assertFalse(owner.mesh.isOnline("b"))
        member.mesh.create("Два","Иван","empty");member.mesh.bindServer(two);member.mesh.home()
        assertTrue(member.mesh.statusServers(two).containsAll(listOf(one,two)))
        assertFalse(member.mesh.cloudState(one,two).contains("Два"))
    }

    @Test fun ownerAndAppointedAdminHaveDifferentSubscriberLabels() {
        val (owner,member)=phones()
        owner.mesh.create("Площадка","Саид","event")
        member.mesh.join(owner.mesh.invite(),"Мария");owner.mesh.approve("b","","g0")
        val room=owner.mesh.current()!!
        assertEquals("Саид (владелец)",room.subscriberName("a"))
        assertEquals("Мария",room.subscriberName("b"))
        owner.mesh.edit("admin","b","1")
        assertEquals("Мария (админ)",room.subscriberName("b"))
        owner.mesh.edit("admin","b","0")
        assertEquals("Мария",room.subscriberName("b"))
    }

    @Test fun dashboardReceivesTextOverWifiAsSoonAsItIsSent() {
        val (owner,member)=phones()
        owner.mesh.create("Смена","Автор","event")
        val id=owner.mesh.current()!!.id
        member.mesh.join(owner.mesh.invite(),"Участник");owner.mesh.approve("b","","g0")
        member.mesh.home()
        assertFalse(owner.mesh.isOnline("b"))
        assertTrue(owner.mesh.chat("u:b","Сбор у камеры","",0))
        // Inspect the saved local state before re-entering could trigger another exchange.
        val restored=Mesh("b",member,member.saved)
        restored.select(id)
        assertEquals("Сбор у камеры",restored.notes("u:a").single().text)
    }

    @Test fun dashboardStillReachesProjectAdminsWithoutAdvertisingVoicePresence() {
        val (owner,member)=phones()
        owner.mesh.create("Смена","Автор","event")
        member.mesh.join(owner.mesh.invite(),"Участник")
        owner.mesh.approve("b","","g0")
        member.mesh.home()
        assertContains(member.mesh.contactIds(),"a")
        assertFalse(owner.mesh.pressVoice("u:b"))
    }

    @Test fun reconnectUsesCompactSummaryAndRepairsMissingNotes() {
        val (a,b)=phones()
        a.mesh.create("Смена","А","event")
        b.mesh.join(a.mesh.invite(),"Б")
        a.mesh.approve("b","","g0")
        a.mesh.offline("b");b.mesh.offline("a")
        assertTrue(a.mesh.chat("u:b","тест","",0))
        a.logs=0;b.logs=0
        a.mesh.online("b");b.mesh.online("a")
        assertEquals("тест",b.mesh.notes("u:a").single().text)
        assertEquals(0,a.logs+b.logs)
    }
    @Test fun unicastRequestDoesNotCreateFalseDeliveryOrSpeaking() {
        val (a,b,c)=phones()
        a.legacyVoiceSender = true
        a.mesh.create("Смена","А","event")
        for(p in listOf(b,c)){p.mesh.join(a.mesh.invite(),p.key);a.mesh.approve(p.key,"","g0")}
        assertTrue(a.mesh.pressVoice("all"))
        assertTrue("b direct" in a.calls)
        assertTrue("c direct" in a.calls)
        assertEquals(0, a.mesh.liveListeners)
        assertFalse(b.mesh.isTalking("a"))
        a.clock+=6700
        a.mesh.voiceTick()
        assertFalse(a.mesh.speaking())
        a.legacyVoiceSender = false
        a.calls.clear()
        assertTrue(a.mesh.pressVoice("all"))
        assertFalse(a.calls.any { it.endsWith(" direct") })
    }
    @Test fun devicePreferencesAreVersionedAndBoundToConfiguredServer() {
        val (a,_,_)=phones()
        val url=defaultServer()
        a.mesh.setTheme(true)
        assertContains(a.mesh.cloudState(url,url),"\"theme\":\"light\"")
        assertFalse(a.mesh.cloudState("other",url).contains("light"))
        val remote="""{"theme":"dark","themeAt":1920000000000}"""
        a.mesh.cloudInput("other",url,remote)
        a.mesh.cloudInput(url,url,"""{"theme":"dark","themeAt":1}""")
        assertEquals("light",a.mesh.deviceTheme())
        a.mesh.cloudInput(url,url,remote)
        assertEquals("dark",Mesh(a.key,a,a.saved).deviceTheme())
    }
    @Test fun archiveSurvivesOfflineRestartAndCannotInjectRadioControl() {
        val (a,b,c)=phones()
        val url=defaultServer()
        a.mesh.create("Смена","А","event")
        for(p in listOf(b,c)){p.mesh.join(a.mesh.invite(),p.key);a.mesh.approve(p.key,"","g0")}
        a.mesh.offline("b");b.mesh.offline("a")
        assertTrue(a.mesh.chat("u:b","Камера","",0))
        val restored=Mesh("a",a,a.saved)
        assertTrue(restored.outbox("https://example.org/server.php",url).isEmpty())
        val frame=restored.outbox(url,url).single()
        assertEquals("b",frame.peer)
        assertFalse(b.mesh.archiveInput(url,url,"a","""{"type":"ptt3","room":"${a.mesh.current()!!.id}"}"""))
        assertTrue(b.mesh.archiveInput(url,url,"a",frame.payload))
        assertTrue(b.mesh.archiveInput(url,url,"a",frame.payload))
        assertEquals(1,b.mesh.notes("u:a").size)
        assertTrue(b.calls.isEmpty())
        restored.archived(listOf(frame.id))
        assertTrue(Mesh("a",a,a.saved).outbox(url,url).isEmpty())
    }
    @Test fun localVoiceUsesOneEncoderAndControlIsNotSound() {
        val (a,b,c)=phones()
        a.mesh.create("Работа","Режиссёр","event")
        for (p in listOf(b,c)) {p.mesh.join(a.mesh.invite(),p.key);a.mesh.approve(p.key,"","g0")}
        assertTrue(a.mesh.pressVoice("all"))
        assertEquals(listOf(" tx"),a.calls)
        assertFalse(b.mesh.isTalking("a"))
        assertTrue("a rx" in b.calls)
        a.mesh.stop()
        assertFalse(b.mesh.isTalking("a"))
    }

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

    @Test fun priorityTimeoutAndStaleAudioAreBoundToOneTransmission() {
        val (a,b,c)=phones()
        a.mesh.create("Смена","А","event")
        for(p in listOf(b,c)){p.mesh.join(a.mesh.invite(),p.key);a.mesh.approve(p.key,"","g0")}
        a.mesh.start("all")
        assertEquals("1",b.lastRx.substringAfterLast('|'))
        val first=b.lastRx.substringBefore('|')
        b.mesh.audioArrived("a",first,true)
        assertTrue(b.mesh.isTalking("a"))
        assertEquals(1,a.mesh.liveListeners)
        b.clock+=700
        b.mesh.voiceTick()
        assertFalse(b.mesh.isTalking("a"))
        a.mesh.stop()
        a.mesh.edit("priority","a","0")
        a.mesh.start("all")
        assertEquals("0",b.lastRx.substringAfterLast('|'))
        b.mesh.audioArrived("a",first,false)
        assertFalse(b.mesh.isTalking("a"))
        a.mesh.lockVoice()
        a.clock+=7000
        a.mesh.voiceTick()
        assertFalse(a.mesh.latched())
        assertTrue(a.mesh.pressVoice("u:b"))
        a.mesh.offline("b")
        assertFalse(a.mesh.speaking())
        assertTrue(a.mesh.pressVoice("u:c"))
    }

    @Test fun aHundredParticipantsUseOneStream() {
        for(size in listOf(2,5,10,30,50,100)) {
            val net=mutableMapOf<String,Phone>()
            val sender=Phone("a",net)
            val m=sender.mesh
            m.create("Смена","А","film")
            for(n in 1 until size){
                val peer="p$n"
                m.receive(peer,"""{"type":"join","room":"${m.current()!!.id}","text":"Guest$n","key":"k$n"}""")
                assertTrue(m.approve(peer,"","g0"))
            }
            for(n in 1 until size){
                m.online("p$n")
                m.receive("p$n","""{"type":"brief","room":"${m.current()!!.id}","key":"reply","inRoom":true}""")
            }
            assertEquals(size-1,m.audience("all").size)
            assertTrue(m.start("all"))
            assertEquals(listOf(" tx"),sender.calls)
            m.stop()
            assertEquals(" stop",sender.calls.last())
        }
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
        assertEquals(listOf(" tx"), admin.calls.drop(call))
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
        assertTrue(admin.calls.isEmpty())
        assertFalse(room.speaking())

        assertTrue(room.pressVoice("u:b"))
        room.releaseVoice()
        assertFalse(room.speaking())
        assertEquals(" stop", admin.calls.last())
        assertTrue(room.pressVoice("u:b"))
        room.lockVoice()
        room.releaseVoice()
        assertTrue(room.speaking())
        assertTrue(room.latched())
        assertFalse(room.pressVoice("u:b"))
        assertFalse(room.speaking())
        assertEquals(listOf(" tx", " stop", " tx", " stop"), admin.calls)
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
        assertTrue(pc.calls.any{it==" stop"})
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
        assertTrue(pb.calls.any{it=="a rx"})
        assertFalse(pc.calls.any{it=="a rx"})
        a.stop()
        assertFalse(a.speaking())
        val restored=Mesh("a",pa,pa.saved)
        assertEquals(3,restored.current()!!.people.size)
        assertFalse(restored.speaking())
        assertFalse(restored.current()!!.can("b","u:a"))
        assertEquals("личная",restored.notes("u:b").single().text)
    }
}
