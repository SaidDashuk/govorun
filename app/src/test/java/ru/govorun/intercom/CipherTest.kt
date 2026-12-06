package ru.govorun.intercom
import org.junit.Assert.*
import org.junit.Test

class CipherTest {
    @Test fun authenticateBothEndpoints(){
        val a=Identity(); val b=Identity(); val c=Identity()
        val frame=a.encrypt(b.id,"площадка")
        assertEquals("площадка",b.decrypt(a.id,frame))
        assertTrue(runCatching{c.decrypt(a.id,frame)}.isFailure)
        assertTrue(runCatching{b.decrypt(c.id,frame)}.isFailure)
        frame[12]=(frame[12].toInt() xor 1).toByte()
        assertTrue(runCatching{b.decrypt(a.id,frame)}.isFailure)
        assertTrue(b.check(a.id,"данные",a.signature("данные")))
        assertFalse(b.check(a.id,"другое",a.signature("данные")))
        val d=Identity(a.export())
        assertEquals(a.id,d.id)
        assertEquals("два",d.decrypt(b.id,b.encrypt(d.id,"два")))
    }
}
