package ru.govorun.desktop

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.Line
import javax.sound.sampled.Mixer
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import ru.govorun.core.VoiceBuffer
import ru.govorun.intercom.RadioCipher

private const val FRAME_SAMPLES = 320
private const val FRAME_MS = 20L
private val voiceFormat = AudioFormat(16_000f, 16, 1, true, false)
private val captureLine = DataLine.Info(TargetDataLine::class.java, voiceFormat)
private val renderLine = DataLine.Info(SourceDataLine::class.java, voiceFormat)

internal object AudioDevices {
    const val DEFAULT = "Системное устройство"

    fun names(input: Boolean): List<String> = listOf(DEFAULT) + mixers(if (input) captureLine else renderLine).map { it.name }

    fun openInput(name: String): TargetDataLine = (line(name, captureLine) as TargetDataLine).apply { open(voiceFormat, 3_200) }
    fun openOutput(name: String): SourceDataLine = (line(name, renderLine) as SourceDataLine).apply { open(voiceFormat, 1_920) }

    private fun mixers(info: DataLine.Info): List<Mixer.Info> = AudioSystem.getMixerInfo().filter {
        runCatching { AudioSystem.getMixer(it).isLineSupported(info) }.getOrDefault(false)
    }

    private fun line(name: String, info: DataLine.Info): Line = if (name == DEFAULT) AudioSystem.getLine(info) else {
        val mixer = checkNotNull(mixers(info).firstOrNull { it.name == name }) { "Устройство «$name» отключено" }
        AudioSystem.getMixer(mixer).getLine(info)
    }
}

internal class DesktopAudio(
    private val matches: (String, InetAddress) -> Boolean,
    private val transmit: (ByteArray, Set<String>) -> Unit,
    private val heard: (String, String, Boolean) -> Unit,
    private val captureFailed: (String, String) -> Unit,
    private val outputFailed: (String) -> Unit,
    private val openOutput: (String) -> SourceDataLine = AudioDevices::openOutput,
) : AutoCloseable {
    private data class Capture(val id: String, val secret: String, val peers: MutableSet<String>) {
        @Volatile var line: TargetDataLine? = null
    }

    private class Reception(val peer: String, secret: String, val priority: Boolean) {
        val cipher = RadioCipher(secret)
        val buffer = VoiceBuffer()
        val decoder by lazy { OpusDecoder(16_000, 1) }
        @Volatile var last = 0L
        var reported = Long.MIN_VALUE
        @Volatile var finishAt = Long.MAX_VALUE
    }

    private val capture = Executors.newSingleThreadExecutor { daemon(it, "govorun-microphone") }
    private val playout = Executors.newSingleThreadScheduledExecutor { daemon(it, "govorun-speaker") }
    private val decode = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(256),
        { daemon(it, "govorun-decode") }, ThreadPoolExecutor.DiscardOldestPolicy())
    private val streams = ConcurrentHashMap<String, Reception>()
    private val levels = ConcurrentHashMap<String, Float>()
    @Volatile private var current: Capture? = null
    @Volatile private var input = AudioDevices.DEFAULT
    @Volatile private var output = AudioDevices.DEFAULT
    private var device: SourceDataLine? = null
    private var mixTimer: ScheduledFuture<*>? = null
    private var quiet = 0
    private var nextMixAt = 0L
    private var queuedForStart = 0
    private val rendered = AtomicLong()
    val outputFrames get() = rendered.get()
    private var renderError = false
    private val received = AtomicLong()
    private val concealed = AtomicLong()
    val frames get() = received.get()
    val missingFrames get() = concealed.get()

    fun select(input: String, output: String) {
        if (this.input != input) { stopCapture(current?.id); this.input = input }
        if (this.output != output) {
            this.output = output
            playout.execute { releaseSpeaker(); renderError = false }
        }
    }

    fun level(peer: String, value: Float) { levels[peer] = value.coerceIn(0f, 1f) }

    fun action(peer: String, action: String, data: String) {
        when (action) {
            "tx" -> {
                val (id, secret, targets) = data.split('|', limit = 3)
                stopCapture(current?.id)
                val peers = ConcurrentHashMap.newKeySet<String>().apply { addAll(targets.split(',')) }
                val session = Capture(id, secret, peers)
                current = session
                capture.execute { if (current === session) record(session) }
            }
            "stop" -> stopCapture(data)
            "left" -> current?.takeIf { it.id == data }?.peers?.remove(peer)
            "rx" -> {
                val (id, secret, priority) = data.split('|', limit = 3)
                streams.entries.removeIf { it.value.peer == peer && it.value.finishAt != Long.MAX_VALUE }
                streams[id] = Reception(peer, secret, priority == "1")
                playout.execute { if (mixTimer == null) renderError = false }
            }
            "finish" -> streams[data]?.let { stream ->
                // TCP can deliver the end marker before the last Wi-Fi datagrams.
                stream.finishAt = milliseconds() + 160
                playout.execute { if (renderError) streams.remove(data,stream) else if (streams[data] === stream) startMix() }
            }
            "end" -> {
                streams.remove(data)
                if (streams.isEmpty()) playout.execute { if (streams.isEmpty()) stopMix() }
            }
        }
    }

    fun cancelReception(peer: String? = null) {
        streams.entries.removeIf { peer == null || it.value.peer == peer }
        playout.execute { if (streams.isEmpty()) stopMix() }
    }

    private fun stopCapture(id: String?) {
        val session = current?.takeIf { it.id == id } ?: return
        current = null
        runCatching { session.line?.close() }
    }

    private fun record(session: Capture) {
        try {
            val microphone = AudioDevices.openInput(input)
            microphone.use { line ->
                session.line = line
                if (current !== session) return
                line.start()
                val encoder = OpusEncoder(16_000, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                    bitrate = 24_000
                    complexity = 4
                    useInbandFEC = true
                    packetLossPercent = 8
                }
                val cipher = RadioCipher(session.secret)
                val raw = ByteArray(FRAME_SAMPLES * 2)
                val opus = ByteArray(1_200)
                val pcm = ShortArray(FRAME_SAMPLES)
                var index = 0
                while (current === session && session.peers.isNotEmpty()) {
                    var offset = 0
                    while (offset < raw.size && current === session) {
                        val count = line.read(raw, offset, raw.size - offset)
                        if (count <= 0) break
                        offset += count
                    }
                    if (current !== session) return
                    check(offset == raw.size)
                    ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
                    val size = encoder.encode(pcm, 0, FRAME_SAMPLES, opus, 0, opus.size)
                    transmit(cipher.seal(session.id, index++, opus.copyOf(size)), session.peers.toSet())
                }
            }
        } catch (_: Exception) {
            if (current === session) captureFailed(session.id, "Передача остановлена. Проверьте микрофон и локальную сеть.")
        } finally { session.line = null }
    }

    fun inputTest(done: (Int?) -> Unit) {
        if (current != null) { done(null); return }
        capture.execute {
            val peak = runCatching {
                AudioDevices.openInput(input).use { microphone ->
                    microphone.start()
                    val raw = ByteArray(16_000)
                    val bytes = microphone.read(raw, 0, raw.size)
                    check(bytes > 0)
                    val pcm = ByteBuffer.wrap(raw, 0, bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    var peak = 0
                    while (pcm.hasRemaining()) peak = maxOf(peak, abs(pcm.get().toInt()))
                    peak * 100 / 32_768
                }
            }.getOrNull()
            done(peak)
        }
    }

    fun outputTest(done: (Boolean) -> Unit) {
        playout.execute {
            done(runCatching {
                AudioDevices.openOutput(output).use { line ->
                    val bytes = ByteBuffer.allocate(6_400).order(ByteOrder.LITTLE_ENDIAN)
                    repeat(3_200) { i ->
                        val envelope = minOf(i, 3_199 - i, 320) / 320.0
                        bytes.putShort((sin(2 * PI * 520 * i / 16_000) * 3_400 * envelope).toInt().toShort())
                    }
                    line.start()
                    line.write(bytes.array(), 0, bytes.capacity())
                    line.drain()
                }
            }.isSuccess)
        }
    }

    fun packet(id: String, packet: ByteArray, address: InetAddress) {
        val stream = streams[id] ?: return
        if (!matches(stream.peer, address) || decode.isShutdown) return
        decode.execute {
            if (streams[id] !== stream) return@execute
            val (index, opus) = runCatching { stream.cipher.open(id, packet) }.getOrNull() ?: return@execute
            val now = milliseconds()
            if (now >= stream.finishAt || !synchronized(stream) { stream.buffer.add(index, opus, now) }) return@execute
            stream.last = now
            received.incrementAndGet()
            if (stream.reported != Long.MIN_VALUE && now - stream.reported < 180) return@execute
            stream.reported = now
            playout.execute {
                if (streams[id] !== stream || renderError) return@execute
                startMix()
                heard(stream.peer, id, packet[0] == 3.toByte())
            }
        }
    }

    private fun startMix() {
        if (mixTimer != null || renderError) return
        nextMixAt = milliseconds()
        mixTimer = playout.scheduleAtFixedRate({
            runCatching {
                val now = milliseconds()
                // Keep the 16 kHz sample clock even when writing the previous frame took time.
                // After a long suspension only catch up the three frames the line can hold.
                val behind = (now - nextMixAt) / FRAME_MS
                if (behind > 2) nextMixAt += (behind - 2) * FRAME_MS
                while (nextMixAt <= now && mixTimer != null) {
                    val slot = nextMixAt
                    nextMixAt += FRAME_MS
                    mix(slot)
                }
            }.onFailure {
                stopMix()
                renderError = true
                outputFailed("Не удалось воспроизвести голос. Проверьте устройство вывода.")
            }
        }, 0, FRAME_MS, TimeUnit.MILLISECONDS)
    }

    private fun mix(now: Long) {
        val finished = streams.entries.removeIf { (_, stream) ->
            now >= stream.finishAt && synchronized(stream) { !stream.buffer.hasPending() }
        }
        if (streams.isEmpty()) {
            if (finished) device?.let { if (queuedForStart == 1) it.start(); it.drain() }
            stopMix()
            return
        }
        val priority = streams.values.any { it.priority && now - it.last < 250 }
        val samples = IntArray(FRAME_SAMPLES)
        val pcm = ShortArray(FRAME_SAMPLES)
        var audible = false
        for (stream in streams.values) {
            val opus = synchronized(stream) { stream.buffer.pull(now) } ?: continue
            if (opus.isEmpty()) concealed.incrementAndGet()
            val count = stream.decoder.decode(opus.takeIf { it.isNotEmpty() }, 0, opus.size, pcm, 0, FRAME_SAMPLES, false)
            if (count <= 0) continue
            val level = (levels[stream.peer] ?: 1f) * if (priority && !stream.priority) 0.15f else 1f
            for (index in 0 until minOf(count, FRAME_SAMPLES)) samples[index] += (pcm[index] * level).toInt()
            audible = true
        }
        if (!audible) {
            if (++quiet >= 25) releaseSpeaker()
            return
        }
        quiet = 0
        val speaker = device ?: openOutput(output).also { device = it; queuedForStart = 0 }
        val bytes = ByteBuffer.allocate(FRAME_SAMPLES * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) bytes.putShort(sample.coerceIn(-32_768, 32_767).toShort())
        val data = bytes.array()
        var offset = 0
        while (offset < data.size) {
            val count = speaker.write(data, offset, data.size - offset)
            check(count > 0)
            offset += count
        }
        rendered.incrementAndGet()
        if (queuedForStart < 2) {
            queuedForStart++
            if (queuedForStart == 2 || speaker.available() < data.size) {
                speaker.start()
                queuedForStart = 2
            }
        }
    }

    private fun releaseSpeaker() { device?.close(); device = null; queuedForStart = 0 }
    private fun stopMix() { mixTimer?.cancel(false); mixTimer = null; releaseSpeaker() }

    override fun close() {
        stopCapture(current?.id)
        streams.clear()
        capture.shutdownNow()
        decode.shutdownNow()
        playout.execute(::stopMix)
        playout.shutdown()
    }
}

private fun milliseconds() = System.nanoTime() / 1_000_000
