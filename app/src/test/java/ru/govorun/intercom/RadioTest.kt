package ru.govorun.intercom

import io.github.jaredmdobson.concentus.*
import org.junit.Test

class RadioTest {
    @Test fun firstVoiceFrameUsesTheDirectWireFormatAndStillOpensWithTheLegacyHint() {
        val key = RadioCipher("test transmission")
        val id = "first-frame"
        val audio = byteArrayOf(21, 22)
        val first = key.seal(id, 0, audio)
        org.junit.Assert.assertEquals("first frame must be marked unicast", 4, first[0].toInt())
        val legacy = first.copyOf().also { it[0] = 3 }
        org.junit.Assert.assertArrayEquals(audio, key.open(id, legacy).second)
    }

    @Test fun opusRoundTripAndPacketIntegrity() {
        val id="a".repeat(22)
        val key=RadioCipher("test secret")
        val encoder=voiceEncoder()
        val decoder=OpusDecoder(16000,1)
        val pcm=ShortArray(320) { i -> if(i==150) 8000 else 0 }
        val encoded=ByteArray(1200)
        val size=encoder.encode(pcm,0,320,encoded,0,encoded.size)
        val datagram=key.seal(id,3,encoded.copyOf(size))
        check(RadioCipher.id(datagram)==id)
        val (index,payload)=key.open(id,datagram)
        check(index==3 && decoder.decode(payload,0,payload.size,ShortArray(320),0,320,false)==320)
        check(decoder.decode(null as ByteArray?,0,0,ShortArray(320),0,320,false)==320)
        datagram[datagram.lastIndex]=(datagram.last()+1).toByte()
        check(runCatching{key.open(id,datagram)}.isFailure)
    }
}
