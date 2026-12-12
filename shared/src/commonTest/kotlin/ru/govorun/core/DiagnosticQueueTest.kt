package ru.govorun.core

import kotlin.test.*
import kotlinx.serialization.json.*

class DiagnosticQueueTest {
    @Test fun optInStartsANewQueueAndOptOutDropsItAcrossRestart() {
        val q=DiagnosticQueue("")
        q.context("server","room-a")
        assertFalse(q.record("one",100,"network.state",1,0,""))
        q.enable("server")
        assertTrue(q.record("two",101,"network.state",1,0,""))
        val saved=DiagnosticQueue(q.saved())
        saved.context("server","room-a")
        assertEquals(1,saved.pending)
        val batch=saved.batch("server")!!
        assertEquals(listOf("two"),batch.events.map{it.id})
        saved.disable()
        assertNull(DiagnosticQueue(saved.saved()).batch("server"))
        saved.ack(batch)
        assertEquals(0,saved.pending)
    }
    @Test fun batchesStayOnTheirServerAndWithinTheirProject() {
        val q=DiagnosticQueue("")
        q.context("one","A");q.enable("one");q.record("a",100,"nsd.discovery.failed",7,0,"")
        q.context("one","B");q.record("b",100,"peer.online",1,0,"")
        q.context("two","C")
        assertFalse(q.record("secret",110,"peer.online",0,0,""))
        assertNull(q.batch("two"))
        val a=q.batch("one")!!
        assertEquals("A",a.room)
        q.ack(a)
        assertEquals("B",q.batch("one")!!.room)
        q.enable("two")
        assertNull(q.batch("one"))
        assertEquals(0,q.pending)
    }
    @Test fun rejectsArbitraryMessagesAndBoundsPendingEvents() {
        val q=DiagnosticQueue("")
        q.context("server","");q.enable("server")
        assertFalse(q.record("x",100,"Иван Иванов написал",0,0,""))
        repeat(620){q.record("id-$it",100L+it,"peer.online",1,0,"some private text")}
        assertEquals(512,q.pending)
        val batch=q.batch("server")!!
        assertEquals(48,batch.events.size)
        assertTrue(batch.events.all{it.error.isEmpty()})
    }
}
