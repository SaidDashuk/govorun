package ru.govorun.intercom

import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// GVR3 authenticates the length, stream ID and counter. The delivery hint can change on retransmission.
class RadioCipher(secret: String) {
    private val key = SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()), "AES")

    private fun crypt(mode: Int, index: Int, header: ByteArray, data: ByteArray): ByteArray {
        val nonce = ByteBuffer.allocate(12).putLong(0).putInt(index).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(header)
        return cipher.doFinal(data)
    }

    fun seal(id: String, index: Int, data: ByteArray): ByteArray {
        val header = byteArrayOf(id.length.toByte()) + id.toByteArray() + ByteBuffer.allocate(4).putInt(index).array()
        return byteArrayOf(4) + header + crypt(Cipher.ENCRYPT_MODE, index, header, data)
    }

    fun open(id: String, data: ByteArray): Pair<Int, ByteArray> {
        require(id(data) == id)
        val pos = 2 + id.length
        val index = ByteBuffer.wrap(data, pos, 4).int
        require(index >= 0)
        return index to crypt(Cipher.DECRYPT_MODE, index, data.copyOfRange(1, pos + 4), data.copyOfRange(pos + 4, data.size))
    }

    companion object {
        fun id(bytes: ByteArray): String? {
            if (bytes.size !in 24..1400 || bytes[0].toInt() !in 3..4) return null
            val length = bytes[1].toInt()
            if (length !in 1..64 || bytes.size <= 22 + length) return null
            return String(bytes, 2, length, Charsets.US_ASCII)
        }
    }
}
