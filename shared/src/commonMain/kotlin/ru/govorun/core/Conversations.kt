package ru.govorun.core

data class Conversation(val state: String = "", val peer: String = "", val group: String = "", val muted: Boolean = true)

/** Session signaling goes over the same verified direct routes as push-to-talk. */
internal class Conversations(
    private val me: String,
    private val port: Port,
    private val room: () -> Room?,
    private val online: (String) -> Boolean,
    private val send: (peer: String, type: String, session: String, subject: String, text: String) -> Unit,
) {
    private data class Call(val id: String, var state: String, var peer: String, val offered: Set<String>, var seen: Long)
    private data class Stream(val id: String, val peers: Set<String>)
    private val groups = mutableMapOf<String, MutableMap<String, Long>>()
    private val receivers = mutableMapOf<String, String>()
    private var call: Call? = null
    private var joined = ""
    private var tx: Stream? = null
    private var muted = true
    private var paused = false
    private var nextPresence = 0L

    fun snapshot(): Conversation = call?.let { Conversation(it.state, it.peer, muted = muted) }
        ?: if (joined.isEmpty()) Conversation() else Conversation("conference", group = joined, muted = muted)

    fun canCall(peer: String): Boolean = room()?.devices(peer).orEmpty().any(::allowed)
    private fun allowed(peer: String): Boolean = room()?.let {
        online(peer) && it.principal(me) != it.principal(peer) && peer !in it.stations &&
            it.can(me, "u:$peer") && it.can(peer, "u:$me")
    } == true

    private fun groupAllowed(peer: String, group: String) = room()?.let {
        it.belongs(peer, group) && it.can(peer, "g:$group") && peer !in it.stations && (peer == me || online(peer))
    } == true

    fun dial(person: String): Boolean {
        if (call != null || joined.isNotEmpty()) return false
        val room = room() ?: return false
        val peers = room.devices(person).filter(::allowed).toSet()
        if (peers.isEmpty()) return false
        val next = Call(port.token(), "dialing", room.principal(person), peers, port.now())
        call = next
        peers.forEach { send(it, "offer4", next.id, "", "") }
        port.changed()
        return true
    }

    fun answer() {
        val current = call?.takeIf { it.state == "ringing" && allowed(it.peer) } ?: return
        current.state = "answering"
        current.seen = port.now()
        send(current.peer, "answer4", current.id, "", "")
        port.changed()
    }

    fun conference(group: String): Boolean {
        if (call != null || joined.isNotEmpty() || !groupAllowed(me, group) || count(group) >= 12) return false
        joined = group
        muted = true
        announceConference("conference4")
        updateStreams()
        port.changed()
        return true
    }

    private fun groupMembers(group: String): List<String> {
        val room = room() ?: return emptyList()
        val now = port.now()
        return (groups[group].orEmpty().filter { (key, at) -> now - at < 15_000 && groupAllowed(key, group) }.keys +
            listOf(me).filter { joined == group && groupAllowed(me, group) }).sorted()
            .distinctBy(room::principal).take(12)
    }

    fun count(group: String): Int = groupMembers(group).size

    fun mute(value: Boolean) {
        if (call?.state != "active" && joined.isEmpty()) return
        muted = value
        updateStreams()
        port.changed()
    }

    fun pause(value: Boolean) {
        paused = value
        updateStreams()
    }

    fun failed(id: String) {
        if (tx?.id == id) mute(true)
    }

    fun end(notify: Boolean = true) {
        val previous = call
        call = null
        if (previous != null && notify) {
            val targets = if (previous.state == "dialing") previous.offered else setOf(previous.peer)
            targets.forEach { send(it, "end4", previous.id, "", "") }
        }
        if (joined.isNotEmpty() && notify) announceConference("leave4")
        val changed = previous != null || joined.isNotEmpty()
        joined = ""
        muted = true
        updateStreams()
        if (changed) port.changed()
    }

    fun clear() {
        end()
        paused = false
        groups.clear()
    }

    private fun announceConference(type: String) {
        room()?.people?.keys?.filter { it != me && groupAllowed(it, joined) }?.forEach {
            send(it, type, "", joined, "")
        }
    }

    private fun confirm(current: Call, peer: String) {
        current.state = "active"
        current.peer = peer
        current.seen = port.now()
        muted = false
        nextPresence = 0
    }

    fun receive(peer: String, type: String, key: String, subject: String, text: String, directAudio: Boolean) {
        val now = port.now()
        val current = call
        if (type == "conference4" || type == "leave4") {
            if (!groupAllowed(peer, subject) || !groupAllowed(me, subject)) return
            val members = groups.getOrPut(subject) { mutableMapOf() }
            val changed = if (type == "leave4") members.remove(peer) != null else members.put(peer, now) == null
            if (changed && type == "conference4" && joined == subject) send(peer, "conference4", "", subject, "")
            reconcile()
            if (changed) port.changed()
            return
        }
        if (!allowed(peer) || key.length !in 1..64 || key.any { it !in "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ-_" }) return
        when (type) {
            "offer4" -> {
                if (current == null && joined.isEmpty()) { call = Call(key, "ringing", peer, emptySet(), now); port.changed() }
                else if (current?.id != key) send(peer, "end4", key, "", "")
            }
            "answer4" -> if (current?.id == key && current.state == "dialing" && peer in current.offered) {
                confirm(current, peer)
                send(peer, "connect4", key, "", "")
                current.offered.filter { it != peer }.forEach { send(it, "end4", key, "", "") }
                updateStreams()
                port.changed()
            } else if (current?.id == key && current.state == "active" && current.peer != peer) send(peer, "end4", key, "", "")
            "connect4" -> if (current?.id == key && current.peer == peer && current.state == "answering") {
                confirm(current, peer); updateStreams(); port.changed()
            }
            "keep4" -> if (current?.id == key && current.peer == peer && current.state == "active") current.seen = now
            "end4" -> if (current?.id == key && current.peer == peer && current.state != "dialing") end(false)
            "media4" -> {
                if (peer !in mediaPeers() || subject != channel() || text.length !in 4..128 || '|' in text) return
                val existing = receivers.put(peer, key)
                if (existing == key) return
                if (existing != null) port.voice(peer, "end", existing)
                port.voice(peer, "rx", "$key|$text|0")
                if (!directAudio) direct(peer,key)
            }
            "mediaEnd4" -> if (receivers[peer] == key) {
                receivers.remove(peer)
                port.voice(peer, "end", key)
            }
            "mediaHeard4" -> if (tx?.id == key && peer in tx!!.peers && text == "m") port.voice(peer, "heardGroup", key)
            "mediaDirect4" -> if (tx?.id == key && peer in tx!!.peers) port.voice(peer, "direct", key)
        }
    }

    private var acknowledgements = mutableMapOf<String, Long>()
    fun heard(peer: String, id: String, multicast: Boolean): Boolean {
        if (receivers[peer] != id) return false
        val now = port.now()
        if (now - (acknowledgements[peer] ?: 0L) >= 2_000) {
            acknowledgements[peer] = now
            send(peer, "mediaHeard4", id, "", if (multicast) "m" else "u")
        }
        return true
    }

    fun direct(peer: String, id: String) {
        if (receivers[peer] == id) send(peer, "mediaDirect4", id, "", "")
    }

    private fun channel(): String = if (joined.isNotEmpty()) "g:$joined" else call?.id.orEmpty()

    private fun mediaPeers(): Set<String> = if (joined.isNotEmpty()) groupMembers(joined).filter { it != me && allowed(it) }.toSet()
        else call?.takeIf { it.state == "active" && allowed(it.peer) }?.let { setOf(it.peer) }.orEmpty()

    private fun updateStreams() {
        val audible = mediaPeers()
        for (peer in receivers.keys - audible) {
            port.voice(peer, "end", receivers.remove(peer)!!)
            acknowledgements.remove(peer)
        }
        val targets = if (muted || paused) emptySet() else audible
        if (tx?.peers.orEmpty() == targets) return
        val previous = tx
        tx = null
        if (previous != null) {
            port.voice("", "stop", previous.id)
            previous.peers.forEach { send(it, "mediaEnd4", previous.id, "", "") }
        }
        if (targets.isEmpty()) return
        val stream = Stream(port.token(), targets)
        val secret = port.token() + port.token()
        tx = stream
        targets.forEach { send(it, "media4", stream.id, channel(), secret) }
        if (tx == stream) port.voice("", "tx", "${stream.id}|$secret|${targets.joinToString(",")}")
    }

    fun reconcile() {
        val current = call
        if (current != null && current.state != "dialing" && !allowed(current.peer)) { end(); return }
        if (joined.isNotEmpty() && (!groupAllowed(me, joined) || me !in groupMembers(joined))) { end(); return }
        updateStreams()
    }

    fun tick() {
        val now = port.now()
        val expired = groups.values.fold(false) { any, members -> members.entries.removeAll { now - it.value >= 15_000 } || any }
        val current = call
        if (current != null && now - current.seen > if (current.state == "active") 14_000 else 25_000) end()
        reconcile()
        if (expired) port.changed()
        if (now < nextPresence) return
        nextPresence = now + 4_000
        if (joined.isNotEmpty()) announceConference("conference4")
        if (call?.state == "active") call?.let { send(it.peer, "keep4", it.id, "", "") }
    }
}
