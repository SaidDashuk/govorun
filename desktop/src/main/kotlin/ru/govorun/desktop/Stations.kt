package ru.govorun.desktop

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import ru.govorun.core.Mesh
import ru.govorun.core.Note
import ru.govorun.intercom.Identity
import ru.govorun.intercom.decode
import ru.govorun.intercom.randomId
import ru.govorun.intercom.url

@Serializable internal data class StationOptions(val name: String, val folder: String, val quota: Long,
    val invites: List<String> = emptyList(), val server: String = ru.govorun.core.defaultServer())

internal data class NodeStatus(val id: String, val name: String, val enabled: Boolean, val healthy: Boolean,
    val storageAllowed: Boolean, val used: Long, val quota: Long)

@Serializable private data class StationPacket(val type: String = "station4", val op: String, val room: String,
    val request: String = "", val envelope: ReplicaEnvelope? = null, val file: ReplicaFile? = null,
    val part: Int = 0, val body: String = "", val ok: Boolean = false, val used: Long = 0, val quota: Long = 0)

private data class PendingStationReply(val peer: String, val room: String, val result: CompletableFuture<StationPacket>)

internal class Stations(private val mesh: Mesh, private val identity: Identity, private val store: DesktopStore,
    private val options: StationOptions?, statePath: Path, private val send: (String, String) -> Boolean,
    private val projectSubmit: ((() -> Unit) -> Unit), private val changed: () -> Unit,
    private val voiceBusy: () -> Boolean, private val defaultServer: () -> String,
) : AutoCloseable {
    private val protocol = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val archive = options?.let {
        val folder = if (it.folder.isBlank()) statePath.resolve("unconfigured") else Path.of(it.folder)
        ReplicaStore(folder, if (it.folder.isBlank()) 0 else it.quota, statePath.resolve("queue"))
    }
    private val io = Executors.newSingleThreadExecutor { daemon(it, "govorun-station-io") }
    private val requests = ConcurrentHashMap<String, PendingStationReply>()
    private val status = mutableMapOf<Pair<String, String>, StationPacket>()
    private val sent = mutableMapOf<String, MutableSet<String>>()
    private val sentAt = mutableMapOf<String, MutableMap<String, Long>>()
    private val uploadRetry = ConcurrentHashMap<String, Long>()
    private val filesDone = ConcurrentHashMap.newKeySet<String>()
    private val downloads = ConcurrentHashMap.newKeySet<String>()
    private var activeUpload = false
    private var next = 0L
    @Volatile private var remote = emptyMap<String, List<String>>()

    fun view(project: String): List<NodeStatus> {
        val room = mesh.room(project) ?: return emptyList()
        return room.stations.map { (id, enabled) ->
            val health = status[project to id]
            NodeStatus(id, room.member(id)?.name.orEmpty(), enabled, mesh.linked(id) && health != null,
                health?.ok == true, health?.used ?: 0, health?.quota ?: 0)
        }
    }

    fun tick(now: Long) {
        if (now < next) return
        next = now + 3_000
        val projects = mesh.projects()
        val nodes = projects.associate { room -> room.id to room.stations.keys.filter(mesh::linked) }
        remote = projects.associate { room -> room.id to nodes[room.id].orEmpty().filter { room.stations[it] == true } }
        for (room in projects) {
            if (options != null) continue
            for (node in nodes[room.id].orEmpty()) {
                transmit(node, StationPacket(op = "health", room = room.id))
                transmit(node, StationPacket(op = "pull", room = room.id))
                val pending = sentAt.getOrPut(node) { mutableMapOf() }
                pending.entries.removeAll { now - it.value > 7_000 }
                for (job in mesh.replicaJobs(room.id, sent[node].orEmpty() + pending.keys)) {
                    val marker = "${job.id}/${job.peer}"
                    val ciphertext = identity.encrypt(job.peer, "replica/4|${job.id}|${job.payload}").url()
                    val envelope = ReplicaEnvelope(job.room, identity.id, job.peer, job.id, ciphertext, job.attachment, job.target)
                    if (transmit(node, StationPacket(op = "enqueue", room = room.id, envelope = envelope))) pending[marker] = now
                }
            }
        }
        if (archive == null && !activeUpload && !voiceBusy()) {
            val note = projects.asSequence().flatMap { mesh.projectAttachments(it.id).asSequence() }.firstOrNull { attachment ->
                attachment.author == identity.id && store.has(attachment.fileHash) && remote[attachment.room].orEmpty().any { key ->
                    val marker = "$key/${attachment.id}"
                    marker !in filesDone && now >= (uploadRetry[marker] ?: 0L)
                }
            }
            if (note != null) upload(note, remote[note.room].orEmpty())
        }
    }

    fun dropped(peer: String) {
        status.keys.removeAll { it.second == peer }
        sentAt.remove(peer)
        requests.values.filter { it.peer == peer }.forEach { it.result.completeExceptionally(IllegalStateException("Узел отключён")) }
    }

    fun receive(peer: String, raw: String): Boolean {
        if (!raw.contains("station4") || raw.length > 450_000) return false
        val packet = runCatching { protocol.decodeFromString<StationPacket>(raw) }.getOrNull() ?: return false
        if (packet.type != "station4") return false
        val room = mesh.room(packet.room) ?: return true
        if (room.member(peer) == null || !mesh.linked(peer)) return true
        val knownNode = peer in room.stations
        val localNode = identity.id in room.stations && archive != null
        val storage = localNode && room.stations[identity.id] == true && options!!.quota > 0 && options.folder.isNotBlank()
        when (packet.op) {
            "health" -> if (localNode) transmit(peer, StationPacket(op = "status", room = room.id,
                used = archive.used, quota = if (options!!.folder.isEmpty()) 0 else options.quota, ok = options.folder.isNotEmpty() && options.quota > 0))
            "status" -> if (knownNode) { status[room.id to peer] = packet; changed() }
            "enqueue" -> if (localNode) {
                val envelope = packet.envelope ?: return true
                if (envelope.room != room.id || envelope.author != peer || room.member(envelope.recipient) == null ||
                    envelope.recipient in room.stations || !validId(envelope.id) || envelope.attachment.isNotEmpty() && !validId(envelope.attachment) ||
                    !room.can(peer,envelope.target) || envelope.recipient !in room.audience(peer,envelope.target)) return true
                io.execute {
                    val saved = runCatching { archive!!.enqueue(envelope) }.getOrDefault(false)
                    transmit(peer, StationPacket(op = "queued", room = room.id, envelope = envelope.copy(ciphertext = ""), ok = saved))
                }
            }
            "queued" -> if (knownNode && packet.ok) packet.envelope?.takeIf { it.author == identity.id }?.let { envelope ->
                val marker = "${envelope.id}/${envelope.recipient}"
                if (sentAt[peer]?.remove(marker) != null) sent.getOrPut(peer) { mutableSetOf() }.add(marker)
            }
            "pull" -> if (localNode) {
                val eligible = room.people.keys.toSet()
                io.execute {
                    runCatching { archive!!.envelopes(room.id, peer).asSequence().filter { it.author in eligible }.take(32).forEach { envelope ->
                        transmit(peer, StationPacket(op = "deliver", room = room.id, envelope = envelope))
                    } }
                }
            }
            "deliver" -> if (knownNode) {
                val envelope = packet.envelope ?: return true
                if (envelope.room != room.id || envelope.recipient != identity.id || room.member(envelope.author) == null || !validId(envelope.id)) return true
                val prefix = "replica/4|${envelope.id}|"
                val payload = runCatching { identity.decrypt(envelope.author, envelope.ciphertext.decode()) }.getOrNull() ?: return true
                if (payload.startsWith(prefix) && mesh.archiveInput(mesh.projectServer(room.id, defaultServer()), defaultServer(), envelope.author, payload.removePrefix(prefix))) {
                    transmit(peer, StationPacket(op = "delivered", room = room.id, envelope = envelope.copy(ciphertext = "")))
                }
            }
            "delivered" -> if (localNode) packet.envelope?.takeIf { it.room == room.id && it.recipient == peer }?.let { envelope ->
                io.execute { runCatching { archive!!.delivered(room.id, peer, envelope.author, envelope.id) } }
            }
            "put", "get" -> {
                val copies = archive ?: return true
                val file = packet.file ?: return true
                if (!storage || file.room != room.id || room.member(file.author) == null || !validId(file.id) || !validId(packet.request)) return true
                if (packet.op == "put" && file.author != peer) return true
                val permitted = packet.op == "get" && copies.permits(room.id, file.author, file.id, peer) { target ->
                    target == "u:$peer" || room.history(peer, target) && (target == "files" || target.startsWith("g:"))
                }
                io.execute {
                    val body = if (permitted)
                        runCatching { copies.part(file, packet.part) }.getOrNull() else null
                    val stored = packet.op == "put" && runCatching { copies.put(file, packet.part, packet.body.decode()) }.getOrDefault(false)
                    transmit(peer, StationPacket(op = "reply", room = room.id, request = packet.request, ok = stored || body != null, body = body?.url().orEmpty()))
                }
            }
            "reply" -> if (knownNode) requests[packet.request]?.takeIf { it.peer == peer && it.room == room.id }?.result?.complete(packet)
        }
        return true
    }

    private fun transmit(peer: String, packet: StationPacket): Boolean = send(peer, protocol.encodeToString(packet))

    private fun exchange(peer: String, packet: StationPacket): StationPacket {
        val id = randomId()
        val future = CompletableFuture<StationPacket>()
        requests[id] = PendingStationReply(peer, packet.room, future)
        return try {
            check(transmit(peer, packet.copy(request = id)))
            future.get(4, TimeUnit.SECONDS)
        } finally { requests.remove(id) }
    }

    private fun upload(note: Note, nodes: List<String>) {
        activeUpload = true
        io.execute {
            val part = ArchivedFile(note)
            val file = ReplicaFile(note.room, note.author, note.id, part.parts)
            try {
                for (node in nodes) {
                    val item = "$node/${note.id}"
                    if (voiceBusy() || item in filesDone || System.currentTimeMillis() < (uploadRetry[item] ?: 0L)) continue
                    runCatching {
                        val marker = "part-$node-${note.id}"
                        val offset = store.secret(marker)?.decodeToString()?.toIntOrNull() ?: 0
                        store.stream(note.fileHash) { index, bytes ->
                            if (index < offset) return@stream
                            check(!voiceBusy() && node in remote[note.room].orEmpty())
                            val reply = exchange(node, StationPacket(op = "put", room = note.room, file = file,
                                part = index, body = part.seal(index, bytes).url()))
                            check(reply.ok)
                            store.protect(marker, (index + 1).toString().encodeToByteArray())
                            Thread.sleep(20)
                        }
                        filesDone.add(item)
                        uploadRetry.remove(item)
                    }.onFailure { uploadRetry[item] = System.currentTimeMillis() + 10_000 }
                }
            } finally { projectSubmit { activeUpload = false; changed() } }
        }
    }

    fun fetch(note: Note, done: (Boolean) -> Unit): Boolean {
        if (remote[note.room].orEmpty().isEmpty() || note.size !in 0..MAX_FILE_SIZE || !downloads.add(note.id)) return false
        io.execute {
            try {
                val part = ArchivedFile(note)
                val file = ReplicaFile(note.room, note.author, note.id, part.parts)
                store.download(part) { index ->
                    val request = StationPacket(op = "get", room = note.room, file = file, part = index)
                    if (voiceBusy()) throw IllegalStateException("Приоритет голоса")
                    remote[note.room].orEmpty().firstNotNullOfOrNull { peer ->
                        runCatching { exchange(peer, request) }.getOrNull()?.takeIf { it.ok }?.body?.decode()
                    } ?: error("Локальная копия пока недоступна")
                }
            } catch (_: Exception) { }
            finally {
                downloads.remove(note.id)
                projectSubmit { done(store.has(note.fileHash)); changed() }
            }
        }
        return true
    }

    override fun close() {
        requests.values.forEach { it.result.cancel(true) }
        io.shutdownNow()
    }

    private fun validId(text: String) = text.length in 1..96 && text.all { it in "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz_-" }
}
