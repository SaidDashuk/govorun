package ru.govorun.desktop

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import ru.govorun.intercom.Identity
import ru.govorun.intercom.url

internal const val DEVICE_ID_LENGTH = 175
internal const val MAX_CONTROL_SIZE = 8_388_608

internal data class IncomingControl(val sender: String, val returnPort: Int, val payload: String, val type: String)

internal fun readControl(source: InputStream, identity: Identity, challenge: ByteArray): IncomingControl {
    val input = DataInputStream(source)
    val length = input.readInt()
    require(length in DEVICE_ID_LENGTH + 29..MAX_CONTROL_SIZE)
    val sender = ByteArray(DEVICE_ID_LENGTH).also(input::readFully).decodeToString()
    val body = ByteArray(length - DEVICE_ID_LENGTH).also(input::readFully)
    val prefix = challenge.url() + "|"
    val opened = identity.decrypt(sender, body)
    require(opened.startsWith(prefix))
    val payload = opened.removePrefix(prefix)
    val fields = Json.parseToJsonElement(payload) as JsonObject
    val port = (fields["returnPort"] as? JsonPrimitive)?.intOrNull ?: 0
    val type = (fields["type"] as? JsonPrimitive)?.content.orEmpty()
    return IncomingControl(sender, port, payload, type)
}

internal fun writeControl(target: OutputStream, identity: Identity, peer: String, challenge: ByteArray, payload: String, port: Int) {
    val fields = Json.parseToJsonElement(payload) as JsonObject
    val announced = JsonObject(fields + ("returnPort" to JsonPrimitive(port)))
    val body = identity.encrypt(peer, challenge.url() + "|" + announced.toString())
    require(body.size + DEVICE_ID_LENGTH <= MAX_CONTROL_SIZE)
    DataOutputStream(target).apply {
        writeInt(DEVICE_ID_LENGTH + body.size)
        write(identity.id.toByteArray(Charsets.US_ASCII))
        write(body)
        flush()
    }
}
