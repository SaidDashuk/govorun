package ru.govorun.core

/** Elapsed milliseconds on a single device. No clock synchronisation with other phones. */
class PresenceBook {
    private val last=mutableMapOf<String,Long>()
    private val pending=mutableSetOf<String>()
    fun seen(peer:String,now:Long) { last[peer]=now; pending.remove(peer) }
    fun forget(peer:String) { last.remove(peer);pending.remove(peer) }
    fun probes(now:Long)=last.filter { (id,at)->now-at in 20000L..29999L && pending.add(id) }.keys.toList()
    fun expired(now:Long)=last.filterValues{now-it>=30000}.keys.toList().also { it.forEach(::forget) }
}

/** A tunnel can coexist with a working LAN. Warn only while a local connection is missing. */
class VpnNotice {
    private var waitingSince: Long? = null
    private var dismissed = false

    fun update(detected: Boolean, looking: Boolean, reachable: Boolean, now: Long): Boolean {
        if (!detected) dismissed = false
        if (!detected || !looking || reachable) {
            waitingSince = null
            return false
        }
        val start = waitingSince ?: now.also { waitingSince = it }
        return !dismissed && now - start >= 5000
    }

    fun dismiss() { dismissed = true }
}

/** One instance per freshly keyed stream, called on a serial audio queue.
 * null = wait. Empty frame = one missing 20 ms packet, ask Opus for PLC. */
class VoiceBuffer {
    private val frames=mutableMapOf<Int,ByteArray>()
    private var expected=-1
    private var last=-1
    private var deadline=0L
    private var previous=0L
    private var jitter=0.0
    private var playing=false
    fun add(seq:Int,frame:ByteArray,now:Long):Boolean {
        if(seq<0 || frame.size !in 1..1275 || seq in frames || (playing && seq<expected)) return false
        if(last<0 || seq>expected+12 || now-previous>300) {
            if(last>=0 && seq<=last)return false
            frames.clear()
            expected=seq
            playing=false
            deadline=now+(40+jitter.toLong()*2).coerceIn(40L,120L)
        } else if(seq>last) {
            val delta=kotlin.math.abs((now-previous)-(seq-last)*20L)
            jitter+=(delta-jitter)/8
        } else if(!playing && seq<expected && last-seq<6) expected=seq
        if(seq<expected)return false
        frames[seq]=frame
        if(seq>last){last=seq;previous=now}
        return true
    }
    fun hasPending():Boolean = frames.isNotEmpty()
    fun pull(now:Long):ByteArray? {
        if(expected<0 || now<deadline || expected>last) return null
        playing=true
        deadline=maxOf(now-10,deadline)+20
        return frames.remove(expected++) ?: ByteArray(0)
    }
}
