package ru.govorun.core

import kotlin.test.*

class LocalTest {
    @Test fun vpnNoticeWaitsForLocalDiscoveryAndResetsAfterDisconnect() {
        val notice=VpnNotice()
        assertFalse(notice.update(false,true,false,0))
        assertFalse(notice.update(true,true,false,1000))
        assertFalse(notice.update(true,true,true,3000))
        assertFalse(notice.update(true,true,false,8000))
        assertTrue(notice.update(true,true,false,14000))
        notice.dismiss()
        assertFalse(notice.update(true,true,false,30000))
        assertFalse(notice.update(false,false,false,40000))
        assertFalse(notice.update(true,false,false,50000))
        assertFalse(notice.update(true,true,false,51000))
        assertTrue(notice.update(true,true,false,57000))
    }
    @Test fun probeAtTwentySecondsAndForgetAtThirty() {
        val book=PresenceBook()
        book.seen("a",1000)
        assertTrue(book.probes(20999).isEmpty())
        assertEquals(listOf("a"),book.probes(21000))
        assertTrue(book.probes(21001).isEmpty())
        assertTrue(book.expired(30999).isEmpty())
        assertEquals(listOf("a"),book.expired(31000))
        book.seen("b",0);book.seen("b",29000)
        assertTrue(book.expired(40000).isEmpty())
    }
    @Test fun bufferReordersRejectsDuplicatesAndConcealsOnlySmallGaps() {
        val b=VoiceBuffer()
        assertTrue(b.add(10,byteArrayOf(10),100))
        assertTrue(b.add(12,byteArrayOf(12),125))
        assertTrue(b.add(11,byteArrayOf(11),127))
        assertFalse(b.add(11,byteArrayOf(11),128))
        assertNull(b.pull(129))
        assertEquals(10,b.pull(170)!!.first().toInt())
        assertEquals(11,b.pull(190)!!.first().toInt())
        assertEquals(12,b.pull(210)!!.first().toInt())
        assertFalse(b.add(10,byteArrayOf(10),211))
        b.add(14,byteArrayOf(14),215)
        assertEquals(0,b.pull(230)!!.size)
        assertEquals(14,b.pull(250)!!.first().toInt())
        assertNull(b.pull(500))
    }
}
