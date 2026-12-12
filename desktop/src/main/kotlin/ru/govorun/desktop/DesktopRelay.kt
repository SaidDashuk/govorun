package ru.govorun.desktop

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ru.govorun.core.ArchiveJob
import ru.govorun.core.Note
import ru.govorun.core.RelayWire
import ru.govorun.intercom.Identity
import ru.govorun.intercom.decode
import ru.govorun.intercom.hex
import ru.govorun.intercom.url

internal data class RelayWork(val directory: String, val jobs: List<ArchiveJob>, val attachments: List<Note>, val fast: Boolean)

internal class DesktopRelay(
    val address: String,
    private val identity: Identity,
    private val store: DesktopStore,
    private val onStatus: (Boolean, Long, Int) -> Unit,
    private val onDirectory: (String, List<String>) -> Unit,
    private val onFrame: (String, String, () -> Unit) -> Unit,
    private val onFiles: () -> Unit,
    private val voiceBusy: () -> Boolean,
) : AutoCloseable {
    private val sync = Executors.newSingleThreadScheduledExecutor { daemon(it, "govorun-server") }
    private val files = Executors.newSingleThreadExecutor { daemon(it, "govorun-files-server") }
    private val wire = RelayWire(address)
    private val http = httpClient(wire.pin)
    @Volatile private var configuration: RelayWork? = null
    @Volatile private var closed = false
    @Volatile private var transferring = false
    private val requested = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val completed = mutableSetOf<String>()
    private val attempted = mutableMapOf<String, Long>()
    private var jobKeys = emptyList<String>()
    private var token = ""
    private var until = 0L
    private var retryFilesAt = 0L

    init { sync.scheduleWithFixedDelay({ if (!closed) exchange() }, 0, 400, TimeUnit.MILLISECONDS) }

    fun update(work: RelayWork) { configuration = work }
    fun fetch(id: String) { requested.add(id) }

    private fun exchange() {
        val work = configuration ?: return
        val now = System.currentTimeMillis()
        try {
            wire.idlePollMs = if (work.fast) 1_600 else 30_000
            val keys = work.jobs.map { it.id }
            if (jobKeys != keys) {
                wire.resetPending()
                for (job in work.jobs) {
                    val sealed = identity.encrypt(job.peer, "archive/3|${job.id}|${job.payload}").url()
                    wire.enqueue(job.peer, job.id, job.payload, sealed, now)
                }
                jobKeys = keys
            }
            if (wire.due(now, work.directory, "")) {
                val raw = post("exchange", wire.request(now, work.directory, "", emptyList()), true)
                val reply = checkNotNull(wire.complete(raw, System.currentTimeMillis(), false))
                onDirectory(wire.directoryReply(raw), reply.accepted)
                onStatus(true, System.currentTimeMillis() - now, work.jobs.size)
                for (frame in reply.receive) {
                    val prefix = "archive/3|${frame.id}|"
                    val payload = runCatching { identity.decrypt(frame.from, frame.body.decode()) }.getOrNull()
                    if (payload == null || !payload.startsWith(prefix)) wire.acknowledge(frame.id)
                    else onFrame(frame.from, payload.removePrefix(prefix)) {
                        if (!closed) sync.execute { wire.acknowledge(frame.id); wire.signal() }
                    }
                }
            }
            if (wire.connected && !transferring && now >= retryFilesAt && wire.modern) {
                retryFilesAt = now + 3_000
                transferring = true
                files.execute { try { transfer(work.attachments) } finally { transferring = false } }
            }
        } catch (_: Exception) {
            wire.failed(now)
            if (!wire.connected) onStatus(false, -1, work.jobs.size)
        }
    }

    private fun transfer(attachments: List<Note>) {
        val now = System.currentTimeMillis()
        for (note in attachments.sortedByDescending { it.id in requested }) {
            if (closed || voiceBusy()) return
            if (note.size !in 0..MAX_FILE_SIZE) continue
            val mine = note.author == identity.id
            if (mine) {
                if (!store.has(note.fileHash) || note.id in completed) continue
            } else {
                if (store.has(note.fileHash)) { requested.remove(note.id); continue }
                if (note.id !in requested) continue
            }
            if (now - (attempted[note.id] ?: 0L) < 3_000) continue
            attempted[note.id] = now
            runCatching {
                val file = ArchivedFile(note)
                if (mine) {
                    val progressKey = "upload-${file.id}"
                    val offset = store.secret(progressKey)?.decodeToString()?.toIntOrNull() ?: 0
                    store.stream(file.hash) { index, bytes ->
                        if (index < offset) return@stream
                        val data = part(note, file, index, file.seal(index, bytes))
                        check(data["stored"]?.jsonPrimitive?.intOrNull == index)
                        store.protect(progressKey, (index + 1).toString().encodeToByteArray())
                    }
                    completed.add(note.id)
                } else {
                    store.download(file) { index ->
                        val data = part(note, file, index, null)
                        check(data["total"]?.jsonPrimitive?.intOrNull == file.parts)
                        data.getValue("body").jsonPrimitive.content.decode()
                    }
                    if (store.has(note.fileHash)) { requested.remove(note.id); onFiles() }
                }
            }
            return
        }
    }

    private fun part(note: Note, file: ArchivedFile, index: Int, ciphertext: ByteArray?): JsonObject {
        check(!closed && configuration?.attachments.orEmpty().any { it.id == note.id })
        if (voiceBusy()) throw IllegalStateException("Приоритет голоса")
        Thread.sleep(215)
        val payload = buildJsonObject {
            put("method", "part3")
            put("room", note.room)
            put("sender", note.author)
            put("file", note.id)
            put("part", index)
            put("total", file.parts)
            if (ciphertext != null) put("body", ciphertext.url())
        }
        val response = Json.parseToJsonElement(post("exchange", payload.toString(), true)).jsonObject
        return response.getValue("data").jsonObject
    }

    @Synchronized private fun authenticate(refresh: String = ""): String {
        val now = System.currentTimeMillis()
        if (token.isNotEmpty() && token != refresh && now < until) return token
        val nonce = checkNotNull(wire.readField(post("open", wire.open(identity.id, "", ""), false), "nonce"))
        val signed = identity.signature(wire.challenge(nonce))
        token = checkNotNull(wire.readField(post("open", wire.open(identity.id, nonce, signed), false), "token"))
        until = now + 54 * 60_000
        return token
    }

    private fun post(method: String, json: String, authorized: Boolean): String {
        val authorization = if (authorized) authenticate() else ""
        fun request(bearer: String): Pair<Int, String> {
            val builder = HttpRequest.newBuilder(URI(wire.url(method))).timeout(Duration.ofSeconds(9))
                .header("Content-Type", "application/json")
            if (bearer.isNotEmpty()) builder.header("Authorization", "Bearer $bearer")
            val response = http.send(builder.POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofInputStream())
            val body = response.body().use { it.readNBytes(MAX_CONTROL_SIZE + 1) }
            check(body.size <= MAX_CONTROL_SIZE)
            return response.statusCode() to body.decodeToString()
        }
        var reply = request(authorization)
        if (reply.first == 401 && authorized) reply = request(authenticate(authorization))
        check(reply.first == 200) { "HTTP ${reply.first}" }
        return reply.second
    }

    override fun close() {
        closed = true
        sync.shutdownNow()
        files.shutdownNow()
        http.shutdownNow()
    }
}

private fun httpClient(pin: String): HttpClient {
    val builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER)
    if (pin.isNotEmpty()) {
        val context = SSLContext.getInstance("TLS")
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) { throw CertificateException() }
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException()
                leaf.checkValidity()
                if (MessageDigest.getInstance("SHA-256").digest(leaf.encoded).hex() != pin) throw CertificateException()
            }
        }
        context.init(null, arrayOf(trust), null)
        builder.sslContext(context)
    }
    return builder.build()
}
