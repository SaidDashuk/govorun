package ru.govorun.desktop

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import ru.govorun.core.Note
import ru.govorun.intercom.hex
import ru.govorun.intercom.randomBytes

internal const val ARCHIVE_PART = 196_608
internal const val LEGACY_PART = 49_152
internal const val MAX_FILE_SIZE = 2_147_483_648L
private const val OVERHEAD = 28
private val hashPattern = Regex("[a-f0-9]{64}")
private val keyPattern = Regex("[a-zA-Z0-9_-]{1,96}")

internal class PartCipher(secret: ByteArray, private val id: String, private val blocks: Int) {
    private val key = SecretKeySpec(secret, "AES")

    fun seal(part: Int, body: ByteArray): ByteArray {
        val nonce = randomBytes(12)
        return nonce + cipher(Cipher.ENCRYPT_MODE, nonce, part).doFinal(body)
    }

    fun open(part: Int, body: ByteArray): ByteArray {
        require(body.size >= OVERHEAD)
        return cipher(Cipher.DECRYPT_MODE, body.copyOfRange(0, 12), part).doFinal(body, 12, body.size - 12)
    }

    private fun cipher(mode: Int, nonce: ByteArray, part: Int): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, nonce))
        updateAAD("$id|$part|$blocks".encodeToByteArray())
    }
}

internal class ArchivedFile(val id: String, val hash: String, val size: Long, secret: String) {
    constructor(note: Note) : this(note.id, note.fileHash, note.size, note.fileSecret)

    init { require(keyPattern.matches(id) && hashPattern.matches(hash) && size in 0..MAX_FILE_SIZE && secret.isNotEmpty()) }
    val parts = countParts(size, ARCHIVE_PART)
    val cipher = PartCipher(digest().digest(secret.encodeToByteArray()), id, parts)
    fun length(part: Int) = partLength(size, ARCHIVE_PART, part)
    fun seal(part: Int, bytes: ByteArray): ByteArray {
        require(part in 0 until parts && bytes.size == length(part))
        return cipher.seal(part, bytes)
    }
    fun open(part: Int, bytes: ByteArray): ByteArray {
        require(part in 0 until parts && bytes.size == length(part) + OVERHEAD)
        return cipher.open(part, bytes)
    }
}

internal class DesktopStore(private val root: Path) {
    private val blobs = root.resolve("files")
    private val transfers = root.resolve("transfers")
    private val writes = ConcurrentHashMap.newKeySet<String>()
    private val key by lazy {
        secret("files.key") ?: randomBytes(32).also { protect("files.key", it) }
    }

    init { Files.createDirectories(blobs); Files.createDirectories(transfers) }

    fun secret(name: String): ByteArray? {
        val path = root.resolve(name)
        if (!Files.exists(path)) return null
        val bytes = Files.readAllBytes(path)
        return if (Platform.isWindows()) Crypt32Util.cryptUnprotectData(bytes) else bytes
    }

    fun protect(name: String, value: ByteArray) {
        val bytes = if (Platform.isWindows()) Crypt32Util.cryptProtectData(value) else value
        atomic(root.resolve(name)) { Files.write(it, bytes) }
    }

    private fun blob(hash: String): Path = blobs.resolve(hash.also { require(hashPattern.matches(it)) })
    fun has(hash: String): Boolean = hashPattern.matches(hash) && Files.isRegularFile(blob(hash))

    fun import(path: Path): Pair<String, Long> {
        val size = Files.size(path)
        return Files.newInputStream(path).buffered().use { ingest(it, size) } to size
    }

    fun ingest(input: InputStream, size: Long, expected: String? = null): String {
        require(size in 0..MAX_FILE_SIZE) { "Файл превышает 2 ГБ" }
        val temp = Files.createTempFile(blobs, "import-", ".tmp")
        try {
            val hash = digest()
            val salt = randomBytes(16)
            val parts = countParts(size, ARCHIVE_PART)
            val cipher = PartCipher(key, salt.hex(), parts)
            DataOutputStream(BufferedOutputStream(Files.newOutputStream(temp))).use { output ->
                output.writeLong(size)
                output.write(salt)
                repeat(parts) { part ->
                    val length = partLength(size, ARCHIVE_PART, part)
                    val plain = input.readNBytes(length)
                    require(plain.size == length) { "Файл изменился во время чтения" }
                    hash.update(plain)
                    output.write(cipher.seal(part, plain))
                }
                require(input.read() < 0) { "Файл изменился во время чтения" }
            }
            val checked = hash.digest().hex()
            require(expected == null || checked == expected) { "Файл не прошёл проверку SHA-256" }
            Files.move(temp, blob(checked), ATOMIC_MOVE, REPLACE_EXISTING)
            return checked
        } finally { Files.deleteIfExists(temp) }
    }

    fun export(hash: String, destination: Path) = atomic(destination) { target ->
        Files.newOutputStream(target).buffered().use { output -> stream(hash) { _, bytes -> output.write(bytes) } }
    }

    fun stream(hash: String, handle: (Int, ByteArray) -> Unit) {
        DataInputStream(Files.newInputStream(blob(hash)).buffered()).use { input ->
            val size = input.readLong().also { require(it in 0..MAX_FILE_SIZE) }
            val salt = ByteArray(16).also(input::readFully)
            val total = countParts(size, ARCHIVE_PART)
            val cipher = PartCipher(key, salt.hex(), total)
            val verified = digest()
            repeat(total) { part ->
                val bytes = ByteArray(partLength(size, ARCHIVE_PART, part) + OVERHEAD).also(input::readFully)
                val plain = cipher.open(part, bytes)
                verified.update(plain)
                handle(part, plain)
            }
            require(input.read() < 0 && verified.digest().hex() == hash)
        }
    }

    fun download(file: ArchivedFile, getPart: (Int) -> ByteArray) {
        if (has(file.hash) || !writes.add(file.id)) return
        val staging = transfers.resolve(file.id + ".parts")
        try {
            val stride = ARCHIVE_PART + OVERHEAD
            RandomAccessFile(staging.toFile(), "rw").use { out ->
                val completeLength = file.size + file.parts.toLong() * OVERHEAD
                val offset = if (out.length() == completeLength) file.parts else (out.length() / stride).toInt().coerceIn(0, file.parts - 1)
                out.setLength(if (offset == file.parts) completeLength else offset.toLong() * stride)
                out.seek(out.length())
                for (index in offset until file.parts) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val ciphertext = getPart(index)
                    file.open(index, ciphertext)
                    out.write(ciphertext)
                }
            }
            try {
                readParts(staging, file.parts, { file.length(it) }, file::open).use { ingest(it, file.size, file.hash) }
            } catch (error: Exception) {
                Files.deleteIfExists(staging)
                throw error
            }
            Files.deleteIfExists(staging)
        } finally { writes.remove(file.id) }
    }

    fun receiveLegacy(id: String, hash: String, size: Long, block: String) {
        require(keyPattern.matches(id) && hashPattern.matches(hash) && size in 0..MAX_FILE_SIZE)
        if (has(hash)) return
        val staging = transfers.resolve("$id.legacy")
        val parts = countParts(size, LEGACY_PART)
        val cipher = PartCipher(key, "legacy/$id", parts)
        if (block == "end") {
            try {
                if (size == 0L) ingest(InputStream.nullInputStream(), 0, hash)
                else readParts(staging, parts, { partLength(size, LEGACY_PART, it) }, cipher::open).use { ingest(it, size, hash) }
            } finally { Files.deleteIfExists(staging) }
        } else {
            val part = block.substringBefore(':').toInt()
            require(part in 0 until parts)
            val decoded = java.util.Base64.getUrlDecoder().decode(block.substringAfter(':'))
            require(decoded.size == partLength(size, LEGACY_PART, part))
            RandomAccessFile(staging.toFile(), "rw").use { out ->
                if (part == 0) out.setLength(0)
                val offset = part.toLong() * (LEGACY_PART + OVERHEAD)
                require(out.length() == offset) { "Часть файла пропущена. Повторите скачивание." }
                out.seek(offset)
                out.write(cipher.seal(part, decoded))
            }
        }
    }
}

private fun readParts(path: Path, count: Int, length: (Int) -> Int, open: (Int, ByteArray) -> ByteArray): InputStream {
    val source = DataInputStream(Files.newInputStream(path).buffered())
    return object : InputStream() {
        private var next = 0
        private var part: InputStream = InputStream.nullInputStream()

        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255
        }

        override fun read(bytes: ByteArray, offset: Int, lengthRequested: Int): Int {
            if (lengthRequested == 0) return 0
            while (true) {
                val copied = part.read(bytes, offset, lengthRequested)
                if (copied >= 0) return copied
                if (next == count) return -1
                val body = ByteArray(length(next) + OVERHEAD).also(source::readFully)
                part = open(next++, body).inputStream()
            }
        }

        override fun close() = source.close()
    }
}

internal fun atomic(destination: Path, write: (Path) -> Unit) {
    val temporary = Files.createTempFile(destination.parent, ".govorun-", ".tmp")
    try {
        write(temporary)
        Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally { Files.deleteIfExists(temporary) }
}

private fun digest() = MessageDigest.getInstance("SHA-256")
private fun countParts(size: Long, length: Int): Int = maxOf(1, ((size + length - 1) / length).toInt())
private fun partLength(size: Long, length: Int, index: Int): Int = minOf(length.toLong(), size - index.toLong() * length).toInt()
