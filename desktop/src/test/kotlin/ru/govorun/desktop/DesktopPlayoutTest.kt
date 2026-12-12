package ru.govorun.desktop

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import java.io.ByteArrayOutputStream
import io.github.jaredmdobson.concentus.OpusDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import javax.sound.sampled.SourceDataLine
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ru.govorun.intercom.RadioCipher

class DesktopPlayoutTest {
    @Test fun endMarkerPreservesAShortCommandOnTheWindowsSoundDevice() {
        org.junit.Assume.assumeTrue(System.getenv("GOVORUN_WINDOWS_AUDIO_TEST")=="1")
        val heard = java.util.concurrent.CountDownLatch(1)
        val played = java.util.concurrent.atomic.AtomicReference<SourceDataLine>()
        val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val peer = InetAddress.getLoopbackAddress()
        DesktopAudio({ _, remote -> remote == peer }, { _, _ -> }, { _, _, _ -> heard.countDown() },
            { _, message -> failures.add(message) }, failures::add,
            { name -> AudioDevices.openOutput(name).also { played.set(it) } }).use { audio ->
            // Silence on a dedicated output line exercises the real driver without using the microphone.
            audio.level("phone", 0f)
            val encoder = OpusEncoder(16000, 1, OpusApplication.OPUS_APPLICATION_VOIP)
            val cipher = RadioCipher("short-phrase-key")
            audio.action("phone", "rx", "short|short-phrase-key|0")
            for (seq in 0..5) {
                val bytes = ByteArray(1200)
                val n = encoder.encode(ShortArray(320),0,320,bytes,0,bytes.size)
                audio.packet("short",cipher.seal("short",seq,bytes.copyOf(n)),peer)
                Thread.sleep(20)
            }
            assertTrue(heard.await(2, TimeUnit.SECONDS))
            audio.action("phone","finish","short")
            val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
            while ((played.get()==null || played.get().isOpen) && System.nanoTime()<limit) Thread.sleep(10)
            assertEquals(6L,audio.frames)
            assertEquals(6L,audio.outputFrames,failures.toString())
            assertTrue(failures.isEmpty(),failures.toString())
        }
    }

    @Test fun continuousMobileFramesSurviveABlockingWindowsOutput() {
        val total = 125
        val rendered = AtomicInteger()
        val tone = ShortArray(320) { (sin(it * 2 * Math.PI * 400 / 16000) * 6000).toInt().toShort() }
        val encoder = OpusEncoder(16000, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply { bitrate = 24000 }
        val cipher = RadioCipher("mobile-session-secret")
        val reference = ByteArrayOutputStream()
        val decoder = OpusDecoder(16000, 1)
        val frames = List(total) { i ->
            val output = ByteArray(1200)
            val size = encoder.encode(tone, 0, tone.size, output, 0, output.size)
            val pcm = ShortArray(320)
            assertEquals(pcm.size, decoder.decode(output, 0, size, pcm, 0, pcm.size, false))
            val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            pcm.forEach { bytes.putShort(it) }
            reference.write(bytes.array())
            cipher.seal("command", i, output.copyOf(size))
        }
        val played = ByteArrayOutputStream()
        val speaker = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SourceDataLine::class.java)) { _, method, args ->
            when (method.name) {
                "write" -> {
                    val size = args[2] as Int
                    // The driver and codec consume part of each 20 ms period.
                    Thread.sleep(8)
                    played.write(args[0] as ByteArray, args[1] as Int, size)
                    rendered.addAndGet(size / 640)
                    size
                }
                "available", "getBufferSize" -> 1920
                "isOpen", "isRunning" -> true
                else -> null
            }
        } as SourceDataLine
        val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val loopback = InetAddress.getLoopbackAddress()
        DesktopAudio({ _, source -> source == loopback }, { _, _ -> }, { _, _, _ -> },
            { _, message -> failures.add(message) }, failures::add, { speaker }).use { audio ->
            audio.action("phone", "rx", "command|mobile-session-secret|0")
            val start = System.nanoTime()
            for ((i, frame) in frames.withIndex()) {
                // Simulate the capture HAL releasing two 20 ms frames at a time.
                val due = start + TimeUnit.MILLISECONDS.toNanos((i / 2) * 40L)
                while (System.nanoTime() < due) LockSupport.parkNanos(due - System.nanoTime())
                audio.packet("command", frame, loopback)
            }
            val limit = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(450)
            while (rendered.get() < total && System.nanoTime() < limit) Thread.sleep(5)
            assertEquals(total.toLong(), audio.frames)
            assertTrue(failures.isEmpty(), failures.toString())
            assertEquals(total, rendered.get(), "PCM frames written to the Windows device")
            assertEquals(0L, audio.missingFrames)
            assertContentEquals(reference.toByteArray(), played.toByteArray())
        }
    }
}
