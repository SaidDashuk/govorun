package ru.govorun.intercom

import android.content.*
import android.database.sqlite.*
import android.security.keystore.*
import java.security.KeyStore
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec
import java.io.*
import java.security.MessageDigest

internal class Vault(private val ctx:Context):SQLiteOpenHelper(ctx,"rooms.db",null,1) {
    private val master:SecretKey=run {
        val store=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
        store.getKey("govorun.local",null) as? SecretKey ?: KeyGenerator.getInstance("AES","AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("govorun.local",KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    override fun onCreate(db:SQLiteDatabase){db.execSQL("CREATE TABLE vault (k TEXT PRIMARY KEY,v BLOB NOT NULL)")}
    override fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int){}
    private fun seal(k:String,b:ByteArray):ByteArray{
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE,master);c.updateAAD(k.toByteArray());return c.iv+c.doFinal(b)
    }
    private fun read(k:String,b:ByteArray):ByteArray {
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE,master,GCMParameterSpec(128,b.copyOf(12)))
        c.updateAAD(k.toByteArray());return c.doFinal(b,12,b.size-12)
    }
    fun fetch(k:String):String?=readableDatabase.rawQuery("SELECT v FROM vault WHERE k=?",arrayOf(k)).use { cur->
        if(cur.moveToFirst())read(k,cur.getBlob(0)).decodeToString() else null
    }
    fun store(k:String,v:String) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO vault(k,v) VALUES (?,?)",arrayOf(k,seal(k,v.toByteArray())))
    }
    private fun path(hash:String):File {
        require(hash.matches(Regex("[a-f0-9]{64}")))
        return File(ctx.noBackupFilesDir,hash)
    }
    fun has(hash:String)=hash.isNotEmpty()&&path(hash).exists()
    // Local encrypted file is a sequence of independently authenticated chunks.
    fun ingest(input:InputStream,expected:String?=null,expectedSize:Long?=null):Pair<String,Long> {
        val tmp=File.createTempFile("gov-",".partial",ctx.noBackupFilesDir)
        val digest=MessageDigest.getInstance("SHA-256")
        var count=0L
        try {
            DataOutputStream(tmp.outputStream().buffered()).use {out->
                val buf=ByteArray(49152);var index=0
                while(true){
                    val n=input.read(buf);if(n<0)break
                    digest.update(buf,0,n);count+=n
                    val sealed=seal("attachment-"+index++,buf.copyOf(n))
                    out.writeInt(sealed.size);out.write(sealed)
                }
            }
            val hash=digest.digest().hex()
            require(expected==null||(hash==expected&&count==expectedSize))
            if(!has(hash))check(tmp.renameTo(path(hash)))
            return hash to count
        } finally {tmp.delete()}
    }
    fun stream(hash:String,send:(ByteArray)->Unit) {
        val d=MessageDigest.getInstance("SHA-256")
        DataInputStream(path(hash).inputStream().buffered()).use{input->
            var index=0
            while(input.available()>0){
                val len=input.readInt();require(len in 28..49200)
                val plain=read("attachment-"+index++,ByteArray(len).also(input::readFully))
                d.update(plain);send(plain)
            }
        }
        check(d.digest().hex()==hash)
    }
    fun eraseFiles(){
        ctx.noBackupFilesDir.listFiles()?.filter { it.name.matches(Regex("[0-9a-f]{64}")) }?.forEach {it.delete()}
    }
}
