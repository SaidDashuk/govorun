package ru.govorun.intercom

import android.media.AudioDeviceInfo.*
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioRouteTest {
    @Test fun receiverIsNeverTheFallbackForIntercom() {
        assertEquals(TYPE_BUILTIN_SPEAKER, preferredOutputType(listOf(TYPE_BUILTIN_EARPIECE, TYPE_BUILTIN_SPEAKER), TYPE_BUILTIN_EARPIECE))
        assertEquals(null, preferredOutputType(listOf(TYPE_BUILTIN_EARPIECE), null))
    }
    @Test fun headsetTakesOverSpeakerAndAnExistingExternalRouteIsHonoured() {
        val offered=listOf(TYPE_BUILTIN_SPEAKER, TYPE_WIRED_HEADSET, TYPE_BLUETOOTH_SCO)
        assertEquals(TYPE_WIRED_HEADSET, preferredOutputType(offered, TYPE_BUILTIN_SPEAKER))
        assertEquals(TYPE_BLUETOOTH_SCO, preferredOutputType(offered, TYPE_BLUETOOTH_SCO))
        assertEquals(TYPE_BLUETOOTH_A2DP, preferredOutputType(listOf(TYPE_BUILTIN_SPEAKER, TYPE_BLUETOOTH_A2DP), null))
        assertEquals(TYPE_USB_HEADSET, preferredOutputType(listOf(TYPE_USB_HEADSET, TYPE_BUILTIN_SPEAKER), null))
        assertEquals(TYPE_BUILTIN_SPEAKER, preferredOutputType(listOf(TYPE_BUILTIN_SPEAKER), TYPE_BLUETOOTH_SCO))
    }
}
