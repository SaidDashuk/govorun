package ru.govorun.intercom

import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import ru.govorun.core.*
import java.io.*
import java.util.concurrent.Executors

internal class Session(private val app:Application):AndroidViewModel(app),Port {
    private val db=Vault(app)
    private val id=Identity(db.fetch("device")).also {db.store("device",it.export())}
    private val handler=Handler(Looper.getMainLooper())
    private val io=Executors.newSingleThreadExecutor()
    private val transfers=Executors.newSingleThreadExecutor()
    private val local=Executors.newSingleThreadExecutor()
    var revision by mutableIntStateOf(0)
    var alert by mutableStateOf("")
    var inviteLink by mutableStateOf("")
    var page by mutableStateOf("")
    var to by mutableStateOf("")
    var light by mutableStateOf(db.fetch("theme")=="light")
    var locked by mutableStateOf(false)
    val mesh=Mesh(id.id,this,db.fetch("net").orEmpty())
    val me get()=id.id
    val talk by lazy { Talk(app,mesh::signal,{peer,call->
        mesh.failVoice(peer,call);alert="Голосовой канал прерван. Проверьте связь и аудиорежим собеседника."
    },::changed) }
    private var lan:Lan?=null
    val active get()=mesh.current()
    init {
        AudioService.end={disableAudio()}
        if(mesh.accepted())network()
    }
    fun network(){
        if(lan!=null||!mesh.accepted())return
        lan=Lan(app,id,{key,on->if(on)mesh.online(key)else mesh.offline(key)},
            {key,value->runCatching{mesh.receive(key,value)}.onFailure{alert="Пакет не прошёл проверку"}},{alert=it})
        runCatching{lan!!.open()}.onFailure{alert="Нет доступа к сети"}
    }
    fun switchTheme(){light=!light;db.store("theme",if(light)"light" else "dark")}
    fun notice(text:String){handler.post{alert=text}}
    fun navigate(where:String){stop();page=where}
    fun target(t:String){stop();to=t}
    fun stop(){locked=false;mesh.stop()}
    fun enableAudio(){
        if(app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            alert="Микрофон недоступен. Разрешите доступ в настройках телефона.";return
        }
        if(!runCatching{talk.enable()}.getOrDefault(false))alert="Не удалось включить голос. Проверьте разрешения и закройте другие звонки."
    }
    fun disableAudio(){stop();mesh.stopAll();talk.disable();changed()}
    fun begin(latch:Boolean=false){
        if(!talk.enabled){alert="Сначала включите звук";return}
        if(!mesh.start(to)){alert="Нет доступных адресатов или передача запрещена";return}
        locked=latch
    }
    fun link(value:String){
        if(value.isBlank())return
        if(!value.trim().startsWith("govorun://join/")){alert="Нужна ссылка проекта «Говорун»";return}
        inviteLink=value.trim();navigate("join")
    }
    override fun changed(){
        if(!mesh.speaking())locked=false
        revision++
    }
    override fun persist(value:String){
        local.execute{runCatching{db.store("net",value)}.onFailure{notice("Не удалось сохранить изменения. Проверьте память.")}}
    }
    override fun token()=randomId()
    override fun now()=System.currentTimeMillis()
    override fun sign(text:String)=id.signature(text)
    override fun verify(who:String,text:String,signature:String)=id.check(who,text,signature)
    override fun output(peer:String,payload:String){lan?.send(peer,payload)}
    override fun voice(peer:String,action:String,data:String){talk.action(peer,action,data)}
    fun has(hash:String)=db.has(hash)
    fun attach(uri:Uri){
        val room=active?.id?:return
        val destination=to
        val resolver=app.contentResolver
        io.execute {
            runCatching {
                val name=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use{
                    if(it.moveToFirst())it.getString(0)else null }?:"Вложение"
                val (hash,size)=requireNotNull(resolver.openInputStream(uri)).use{db.ingest(it)}
                handler.post{
                    if(room!=active?.id||to!=destination||!mesh.chat(destination,name.take(250),hash,size))
                        alert="Отправка отменена. Проверьте проект и адресата."
                    else changed()
                }
            }.onFailure{notice("Не удалось прочитать файл")}
        }
    }
    fun export(n:Note,uri:Uri){
        io.execute{
            runCatching{
                requireNotNull(app.contentResolver.openOutputStream(uri)).use{out->db.stream(n.fileHash){out.write(it)}}
                notice("Файл сохранён")
            }.onFailure{notice("Не удалось сохранить файл")}
        }
    }
    override fun file(peer:String,id:String,action:String,data:String){
        if(action=="send"&&has(data)){
            transfers.execute {
                runCatching{
                    var i=0
                    db.stream(data){chunk->
                        val block=(i++).toString()+":"+chunk.url()
                        handler.post{mesh.respondFile(peer,id,block)}
                        Thread.sleep(16)
                    }
                    handler.post{mesh.respondFile(peer,id,"end")}
                }
            }
        }else if(action=="receive"){
            io.execute{
                val hash=data.substringBefore("|")
                val len=data.substringAfter('|').substringBefore('|').toLongOrNull()?:return@execute
                val block=data.substringAfter('|').substringAfter('|')
                if(!hash.matches(Regex("[a-f0-9]{64}")))return@execute
                val tmp=File(app.cacheDir,"part-$hash")
                runCatching{
                    if(block=="end"){
                        if(len==0L)tmp.writeBytes(byteArrayOf())
                        tmp.inputStream().buffered().use{db.ingest(it,hash,len)}
                        tmp.delete();handler.post{changed();alert="Вложение загружено"}
                    } else {
                        val index=block.substringBefore(':').toLong()
                        val bytes=block.substringAfter(':').decode()
                        require(index>=0&&bytes.size<=49152)
                        if(index==0L)tmp.delete()
                        require(tmp.length()==index*49152L&&tmp.length()+bytes.size<=len)
                        tmp.appendBytes(bytes)
                    }
                }.onFailure{tmp.delete();notice("Передача файла прервана. Запросите ещё раз.")}
            }
        }
    }
    fun clearFiles(){io.execute {db.eraseFiles();handler.post{changed();alert="Копии вложений удалены"}}}
    override fun onCleared(){
        AudioService.end=null;mesh.stopAll();lan?.close();talk.dispose()
        transfers.shutdownNow();io.shutdownNow();local.execute{db.close()};local.shutdown()
    }
}
