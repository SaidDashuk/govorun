package ru.govorun.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import ru.govorun.intercom.hex

@Serializable internal data class ReplicaFile(val room: String, val author: String, val id: String, val total: Int)
@Serializable internal data class ReplicaEnvelope(val room: String, val author: String, val recipient: String,
    val id: String, val ciphertext: String, val attachment: String = "", val target: String = "")

/** Shared nodes store recipient envelopes and encrypted parts. The keys stay with the participants. */
internal class ReplicaStore(private val root: Path, private val quota: Long, queueRoot: Path = root.resolve("queue")) {
    private val files = root.resolve("parts")
    private val queue = queueRoot
    private val wire = Json { ignoreUnknownKeys = true }
    private var bytesInQueue = 0L
    @Volatile var used: Long = 0
        private set

    init {
        require(quota >= 0)
        Files.createDirectories(files)
        Files.createDirectories(queue)
        used = treeSize(files)
        bytesInQueue = treeSize(queue)
    }

    @Synchronized fun put(file: ReplicaFile, part: Int, body: ByteArray): Boolean {
        if (file.total !in 1..10_923 || part !in 0 until file.total || body.size !in 28..(ARCHIVE_PART + 28)) return false
        val directory = directory(file)
        val path = directory.resolve("$part.part")
        if (Files.isRegularFile(path)) return true // The first complete ciphertext is retained on retry.
        if (used + body.size > quota || Files.getFileStore(files).usableSpace < body.size) return false
        Files.createDirectories(directory)
        atomic(path) { Files.write(it, body) }
        used += body.size
        return true
    }

    fun part(file: ReplicaFile, part: Int): ByteArray? {
        if (file.total !in 1..10_923 || part !in 0 until file.total) return null
        val path = directory(file).resolve("$part.part")
        return if (Files.isRegularFile(path)) Files.newInputStream(path).use { it.readNBytes(ARCHIVE_PART + 29) }
            .takeIf { it.size in 28..(ARCHIVE_PART + 28) } else null
    }

    @Synchronized fun enqueue(envelope: ReplicaEnvelope): Boolean {
        val directory = queue.resolve(key(envelope.room)).resolve(key(envelope.recipient))
        val path = directory.resolve(key(envelope.author, envelope.id) + ".json")
        if (Files.exists(path)) return true
        val body = wire.encodeToString(envelope).encodeToByteArray()
        if (body.size > 32_768 || bytesInQueue + body.size > 64L * 1024 * 1024) return false
        if (envelope.attachment.isNotEmpty() && envelope.target.isNotEmpty()) {
            val permission = grant(envelope.room, envelope.author, envelope.attachment, envelope.recipient)
            Files.createDirectories(permission.parent)
            if (!Files.exists(permission)) atomic(permission) { Files.writeString(it, envelope.target) }
        }
        Files.createDirectories(directory)
        atomic(path) { Files.write(it, body) }
        bytesInQueue += body.size
        return true
    }

    fun permits(room: String, author: String, file: String, reader: String, allowed: (String) -> Boolean): Boolean {
        if (reader == author) return true
        val path = grant(room, author, file, reader)
        return Files.isRegularFile(path) && allowed(Files.readString(path))
    }

    fun envelopes(room: String, receiver: String): List<ReplicaEnvelope> {
        val directory = queue.resolve(key(room)).resolve(key(receiver))
        if (!Files.isDirectory(directory)) return emptyList()
        return Files.list(directory).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".json") }.map { path ->
                runCatching { wire.decodeFromString<ReplicaEnvelope>(Files.readString(path)) }.getOrNull()
            }.filter { it != null && it.room == room && it.recipient == receiver }.toList().filterNotNull()
        }
    }

    @Synchronized fun delivered(room: String, receiver: String, sender: String, id: String) {
        val path = queue.resolve(key(room)).resolve(key(receiver)).resolve(key(sender, id) + ".json")
        if (Files.isRegularFile(path)) {
            val size = Files.size(path)
            if (Files.deleteIfExists(path)) bytesInQueue = (bytesInQueue - size).coerceAtLeast(0)
        }
    }

    private fun directory(file: ReplicaFile) = files.resolve(key(file.room)).resolve(key(file.author, file.id, file.total.toString()))
    private fun grant(room: String, author: String, file: String, reader: String) = queue.resolve(key(room)).resolve("grants")
        .resolve(key(author, file)).resolve(key(reader))
    private fun key(vararg fields: String): String = MessageDigest.getInstance("SHA-256").digest(fields.joinToString("\u0000").encodeToByteArray()).hex()
    private fun treeSize(path: Path) = Files.walk(path).use { files -> files.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum() }
}
