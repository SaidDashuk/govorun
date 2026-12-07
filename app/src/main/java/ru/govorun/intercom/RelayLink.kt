package ru.govorun.intercom

import android.os.Handler
import android.os.Looper
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection

/** An opt-in relay exchanges encrypted envelopes. LAN traffic continues to use Lan. */
internal class RelayLink(
    private val identity: Identity,
    private val routes: (Set<String>) -> Unit,
    private val receive: (String, String) -> Unit,
) {
    private data class Config(val origin: String, val contacts: List<String>)
    private data class Frame(val id: String, val peer: String, val body: String, val created: Long)

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val pending = ArrayDeque<Frame>()
    private val received = LinkedHashSet<String>()
    @Volatile private var config = Config("", emptyList())
    @Volatile private var stopped = false
    @Volatile var connected = false
        private set
    @Volatile var iceServers: List<PeerConnection.IceServer> = emptyList()
        private set
    private var token = ""
    private var sessionOrigin = ""
    private var reported = emptySet<String>()
    private var failures = 0
    private var nextTick = 0L

    init { worker.scheduleWithFixedDelay(::exchange, 0, 850, TimeUnit.MILLISECONDS) }

    fun configure(origin: String, contacts: List<String>) {
        config = Config(origin, contacts.take(256))
    }

    fun send(peer: String, payload: String) {
        val origin = config.origin
        if (stopped || origin.isEmpty()) return
        worker.execute {
            if (config.origin != origin) return@execute
            val id = randomId()
            val at = System.currentTimeMillis()
            val encrypted = runCatching {
                identity.encrypt(peer, "relay/1|$id|$at|$payload").url()
            }.getOrNull() ?: return@execute
            if (pending.size < 256) pending.add(Frame(id, peer, encrypted, at))
        }
    }

    private fun exchange() {
        if (stopped) return
        val current = config
        if (current.origin != sessionOrigin) {
            if (sessionOrigin.isNotEmpty()) pending.clear()
            token = ""
            sessionOrigin = current.origin
            failures = 0
            nextTick = 0
            iceServers = emptyList()
            update(emptySet(), false)
        }
        if (current.origin.isEmpty() || System.currentTimeMillis() < nextTick) return
        runCatching {
            if (token.isEmpty()) {
                val init = JSONObject().put("id", identity.id)
                val nonce = post(current.origin, "open", init).getString("nonce")
                val proof = identity.signature("govorun-relay/1:$nonce")
                token = post(current.origin, "open", init.put("nonce", nonce).put("proof", proof)).getString("token")
            }
            val now = System.currentTimeMillis()
            pending.removeAll { now - it.created > 30_000 }
            val out = JSONArray()
            var bytes = 0
            for (frame in pending) {
                if (bytes + frame.body.length > 11_500_000) break
                out.put(JSONObject().put("id", frame.id).put("to", frame.peer).put("body", frame.body))
                bytes += frame.body.length + 300
                if (out.length() == 24) break
            }
            val batch = JSONObject().put("contacts", JSONArray(current.contacts)).put("send", out)
            val response = post(current.origin, "exchange", batch, token)
            if (config.origin != current.origin || stopped) return
            val accepted = strings(response.optJSONArray("accepted")).toSet()
            pending.removeAll { it.id in accepted }
            val ice = response.optJSONObject("ice")
            iceServers = strings(ice?.optJSONArray("urls")).map { url ->
                PeerConnection.IceServer.builder(url)
                    .setUsername(ice?.optString("user").orEmpty())
                    .setPassword(ice?.optString("credential").orEmpty()).createIceServer()
            }
            val frames = response.optJSONArray("receive") ?: JSONArray()
            for (i in 0 until frames.length()) {
                val f = frames.getJSONObject(i)
                val peer = f.getString("from")
                val id = f.getString("id")
                if (id in received) continue
                val raw = runCatching { identity.decrypt(peer, f.getString("body").decode()) }.getOrNull() ?: continue
                val fields = raw.split('|', limit = 4)
                if (fields.size != 4 || fields[0] != "relay/1" || fields[1] != id ||
                    fields[2].toLongOrNull()?.let { it in (now - 90_000)..(now + 90_000) } != true) continue
                received.add(id)
                if (received.size > 4096) received.remove(received.first())
                main.post { if (!stopped && config.origin == current.origin) receive(peer, fields[3]) }
            }
            update(strings(response.optJSONArray("online")).toSet(), true)
            failures = 0
        }.onFailure {
            token = ""
            failures++
            nextTick = System.currentTimeMillis() + (1500L * failures.coerceAtMost(10))
            if (failures >= 2) update(emptySet(), false)
        }
    }

    private fun strings(values: JSONArray?): List<String> =
        if (values == null) emptyList() else (0 until values.length()).map { values.getString(it) }

    private fun update(peers: Set<String>, up: Boolean) {
        val changed = peers != reported || connected != up
        val origin = sessionOrigin
        reported = peers
        connected = up
        if (changed) main.post { if (!stopped && config.origin == origin) routes(peers) }
    }

    private fun post(origin: String, method: String, body: JSONObject, auth: String = ""): JSONObject {
        val connection = URL("$origin/v1/relay/$method").openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = 2200
            connection.readTimeout = 4000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            if (auth.isNotEmpty()) connection.setRequestProperty("Authorization", "Bearer $auth")
            val bytes = body.toString().toByteArray()
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            check(connection.responseCode == 200)
            val limit = 12_000_000
            connection.inputStream.use {
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val count = it.read(chunk)
                    if (count < 0) break
                    require(buffer.size() + count <= limit)
                    buffer.write(chunk, 0, count)
                }
                return JSONObject(buffer.toString(Charsets.UTF_8.name()))
            }
        } finally { connection.disconnect() }
    }

    fun close() {
        stopped = true
        worker.shutdownNow()
    }
}
