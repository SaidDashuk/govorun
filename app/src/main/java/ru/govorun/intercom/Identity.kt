package ru.govorun.intercom

import java.math.BigInteger
import java.security.*
import java.security.interfaces.ECPublicKey
import java.security.spec.*
import java.util.Base64
import javax.crypto.*
import javax.crypto.spec.*

internal val secure = SecureRandom()
internal fun ByteArray.url()=Base64.getUrlEncoder().withoutPadding().encodeToString(this)
internal fun String.decode()=Base64.getUrlDecoder().decode(this)
internal fun ByteArray.hex()=joinToString(""){"%02x".format(it.toInt() and 255)}
internal fun randomId()=ByteArray(16).also(secure::nextBytes).url()
private fun BigInteger.fixed():ByteArray=(ByteArray(32)+toByteArray()).takeLast(32).toByteArray()
private fun KeyPair.pub():String=(public as ECPublicKey).w.let{(byteArrayOf(4)+it.affineX.fixed()+it.affineY.fixed()).url()}
private val factory get()=KeyFactory.getInstance("EC")
private fun pair()=KeyPairGenerator.getInstance("EC").apply{initialize(ECGenParameterSpec("secp256r1"))}.generateKeyPair()
private fun restore(s:String)=KeyPair(factory.generatePublic(X509EncodedKeySpec(s.substringBefore('.').decode())),factory.generatePrivate(PKCS8EncodedKeySpec(s.substringAfter('.').decode())))
private fun KeyPair.pack()=public.encoded.url()+"."+private.encoded.url()
private fun parse(s:String):PublicKey{
    val raw=s.decode()
    require(raw.size==65&&raw[0]==4.toByte())
    val p=AlgorithmParameters.getInstance("EC").apply{init(ECGenParameterSpec("secp256r1"))}.getParameterSpec(ECParameterSpec::class.java)
    return factory.generatePublic(ECPublicKeySpec(ECPoint(BigInteger(1,raw.copyOfRange(1,33)),BigInteger(1,raw.copyOfRange(33,65))),p))
}
internal class Identity(bytes:String?=null) {
    private val signing=bytes?.let{restore(it.substringBefore('|'))}?:pair()
    private val exchange=bytes?.let{restore(it.substringAfter('|'))}?:pair()
    val id=signing.pub()+"."+exchange.pub()
    fun export()=signing.pack()+"|"+exchange.pack()
    fun signature(s:String):String=Signature.getInstance("SHA256withECDSA").run {
        initSign(signing.private);update(s.toByteArray());sign().url()
    }
    fun check(who:String,text:String,sig:String)=runCatching {
        Signature.getInstance("SHA256withECDSA").run{
            initVerify(parse(who.substringBefore('.')));update(text.toByteArray());verify(sig.decode())
        }
    }.getOrDefault(false)
    private val keys=object:LinkedHashMap<String,SecretKey>(100,.75f,true){
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,SecretKey>?)=size>512
    }
    @Synchronized private fun key(peer:String)=keys.getOrPut(peer){
        require(peer.length==175&&peer[87]=='.'&&peer!=id)
        val secret=KeyAgreement.getInstance("ECDH").apply {
            init(exchange.private);doPhase(parse(peer.substringAfter('.')),true)
        }.generateSecret()
        val sorted=listOf(peer,id).sorted().joinToString("|")
        val salt="govorun/1".toByteArray()
        fun mac(k:ByteArray,b:ByteArray)=Mac.getInstance("HmacSHA256").apply{init(SecretKeySpec(k,"HmacSHA256"))}.doFinal(b)
        SecretKeySpec(mac(mac(salt,secret),sorted.toByteArray()+byteArrayOf(1)),"AES")
    }
    fun encrypt(peer:String,text:String):ByteArray{
        val iv=ByteArray(12).also(secure::nextBytes)
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE,key(peer),GCMParameterSpec(128,iv))
        c.updateAAD("$id>$peer".toByteArray())
        return iv+c.doFinal(text.toByteArray())
    }
    fun decrypt(peer:String,bytes:ByteArray):String{
        require(bytes.size>=28)
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE,key(peer),GCMParameterSpec(128,bytes.copyOfRange(0,12)))
        c.updateAAD("$peer>$id".toByteArray())
        return c.doFinal(bytes,12,bytes.size-12).decodeToString()
    }
}
