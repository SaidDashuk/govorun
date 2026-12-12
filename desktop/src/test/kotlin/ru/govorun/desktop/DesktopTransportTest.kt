package ru.govorun.desktop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import ru.govorun.intercom.Identity

class DesktopTransportTest {
    @Test fun mobileFormatCarriesRussianTextAndTheTcpReturnPort() {
        val sender = Identity()
        val receiver = Identity()
        val challenge = ByteArray(16) { it.toByte() }
        val frame = ByteArrayOutputStream()
        writeControl(frame, sender, receiver.id, challenge, """{"type":"probe","room":"Проект"}""", 41702)
        val restored = readControl(ByteArrayInputStream(frame.toByteArray()), receiver, challenge)
        assertEquals(sender.id, restored.sender)
        assertEquals(41702, restored.returnPort)
        assertEquals("""{"type":"probe","room":"Проект","returnPort":41702}""", restored.payload)
    }

    @Test fun aCapturedFrameCannotBeReplayedOnAnotherConnection() {
        val sender = Identity()
        val receiver = Identity()
        val frame = ByteArrayOutputStream()
        writeControl(frame, sender, receiver.id, ByteArray(16), """{"type":"probe"}""", 41702)
        assertFails { readControl(ByteArrayInputStream(frame.toByteArray()), receiver, ByteArray(16) { 1 }) }
    }
}
