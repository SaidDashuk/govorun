package ru.govorun.core

import kotlin.test.*

class RelayWireTest {
    @Test fun waitBeforeRetryingARefusedArchive() {
        val w=RelayWire(defaultServer())
        w.enqueue("b","id","""{"type":"note","room":"r"}""","cipher",1)
        w.request(1,state,"",emptyList())
        assertNotNull(w.complete(response,5,false))
        assertFalse(w.due(1000,state,""))
        assertTrue(w.due(30005,state,""))
    }
    @Test fun noVoiceOrLocalAddressCanReachPhp() {
        val w=RelayWire(defaultServer())
        for(type in listOf("voiceOffer","sfuStart","ptt3","pttEnd","offer","chunk","probe"))
            assertFalse(w.enqueue("b","id","""{"type":"$type","room":"r"}""","cipher",0))
        assertFalse(w.request(1,"{}","192.168.1.2:7755",emptyList()).contains("192.168.1.2"))
    }
    private val addr=defaultServer()
    private val state="""{"rooms":["r"],"books":{"r":[1]},"active":"r"}"""
    private val response="""{"success":true,"data":{"service":"govorun","version":2,"online":[],"accepted":[],"receive":[]}}"""
    @Test fun idleSocketAndOfflineBackoff() {
        val w=RelayWire(addr)
        assertTrue(w.due(1000,state,""))
        assertTrue(w.request(1000,state,"",emptyList()).contains("books"))
        assertNotNull(w.complete(response,1000,true))
        repeat(599){assertFalse(w.due(1000+100L*it,state,""))}
        assertTrue(w.due(61000,state,""))
        assertFalse(w.due(1010,state,"10.0.0.2:4555"))
        w.signal()
        assertTrue(w.due(1050,state,""))
        assertFalse(w.request(1050,state,"",emptyList()).contains("books"))
        w.failed(1100)
        assertFalse(w.due(2590,state,""))
        assertTrue(w.due(2600,state,""))
        w.failed(2700)
        assertFalse(w.connected)
        assertFalse(w.due(5699,state,""))
        assertTrue(w.due(5700,state,""))
    }
    @Test fun duplicateDeliveryIsAcknowledgedOnceAndDoesNotWakeTheDeviceAgain() {
        val w=RelayWire(addr)
        val raw=response.replace("\"receive\":[]",""""receive":[{"id":"one","from":"b","body":"abc"}]""")
        w.request(0,state,"",emptyList())
        assertEquals(1,w.complete(raw,1000,true)?.receive?.size)
        w.acknowledge("one")
        assertFalse(w.due(1100,state,""))
        assertTrue(w.due(1350,state,""))
        assertContains(w.request(1350,state,"",emptyList()),"\"ack\":[\"one\"]")
        assertEquals(0,w.complete(response,1350,true)?.receive?.size)
        assertNull(w.complete("{}",1500,true))
        assertNull(w.complete(response.replace("govorun","other"),1600,true))
    }
    @Test fun pinIsLocalAndPlaintextNeverEntersTheQueue() {
        val pin="ab".repeat(32)
        val w=RelayWire(addr+"#sha256="+pin)
        assertEquals(addr,w.url("exchange"))
        assertEquals(pin,w.pin)
        assertFalse(w.enqueue("b","id","""{"type":"join","room":"r"}""","private",1))
        assertTrue(w.enqueue("b","msg","""{"type":"note","room":"r","text":"secret"}""","encrypted",2))
        val req=w.request(3,state,"",emptyList())
        assertContains(req,"encrypted")
        assertFalse(req.contains("secret"))
        assertFalse(req.contains(pin))
        val old=RelayWire("https://example.org")
        assertEquals("https://example.org/v1/relay/open",old.url("open"))
        assertEquals("govorun-relay/1:x",old.challenge("x"))
    }
}
