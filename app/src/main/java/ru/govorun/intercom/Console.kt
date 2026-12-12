package ru.govorun.intercom

import android.content.*
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import com.google.zxing.*
import com.journeyapps.barcodescanner.*
import ru.govorun.core.*
@Composable internal fun Console(s:Session,r:Room,revision:Int) {
    val m=s.mesh
    val me=s.me
    val open=m.speaking()
    val context = LocalContext.current
    val locked = m.latched()
    val t = s.to
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), s::microphoneResult)
    val start = rememberUpdatedState<() -> Boolean>({
        if (!m.latched() && m.audience(s.to).isNotEmpty() &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Diagnostics.event("permission.microphone.request")
            microphone.launch(Manifest.permission.RECORD_AUDIO)
            false
        } else s.pressIntercom()
    })
    var tab by remember(r.id) {
        mutableIntStateOf(when {
            t == "all" -> 2
            t.startsWith("u:") || r.groups.isEmpty() -> 1
            else -> 0
        })
    }
    var lastGroup by remember(r.id) { mutableStateOf(t.takeIf { it.startsWith("g:") }.orEmpty()) }
    var lastSubscriber by remember(r.id) { mutableStateOf(t.takeIf { it.startsWith("u:") }.orEmpty()) }
    var search by remember(r.id) { mutableStateOf("") }
    val count = m.audience(t).size
    LaunchedEffect(t) {
        if(t.isNotEmpty()) Diagnostics.event("select.rendered recipients=$count")
    }
    val ready = count > 0
    val person = r.member(t.drop(2))
    val myRole=r.people[me]?.role.orEmpty()
    Column(Modifier.fillMaxSize().padding(horizontal=15.dp)){
        Row(Modifier.fillMaxWidth().padding(top=9.dp),verticalAlignment=Alignment.CenterVertically){
            Column(Modifier.weight(1f).clickable{s.leaveProject()}.padding(vertical=6.dp)){
                Text(r.title+"  ⌄",fontSize=21.sp,fontWeight=FontWeight.Bold,maxLines=1,overflow=TextOverflow.Ellipsis)
                Text("●  "+s.connectionLabel()+"  ·  "+r.members().count{m.isOnline(it.id)}+" / "+r.people.size+"  ·  "+myRole.ifBlank{"Участник"},fontSize=12.sp,color=accent,maxLines=1)
            }
            IconButton(onClick={s.navigate("invite")}){Icon(Icons.Default.Add,"Пригласить по QR-коду")}
            if(r.isAdmin(me))TextButton(onClick={s.navigate(if(m.pending().isEmpty()) "admin" else "requests")}){Text(if(m.pending().isEmpty())"Админ" else "Заявки "+m.pending().size)}
        }
        Row(Modifier.fillMaxWidth().padding(vertical=6.dp),horizontalArrangement=Arrangement.spacedBy(6.dp)){
            listOf("Группы","Абоненты","Все").forEachIndexed{i,v->
                val c=if(tab==i)accent else sub
                Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(if(tab==i)c.copy(.12f)else card)
                    .clickable {
                        Diagnostics.event(when(i){0->"tab.groups";1->"tab.people";else->"tab.all"})
                        tab = i
                        search = ""
                        s.target(when (i) { 0 -> lastGroup; 1 -> lastSubscriber; else -> "all" })
                    }.padding(vertical=13.dp),contentAlignment=Alignment.Center){
                    Text(v,color=c,fontWeight=FontWeight.SemiBold)
                }
            }
        }
        if (tab != 2 && (if(tab==1)r.people.size else r.groups.size)>8) Field("Поиск",search){search=it}
        val filter=search.trim()
        val visible = when (tab) {
            0 -> r.groups.keys.map { "g:$it" }
            1 -> r.people.keys.filter { it != me && it !in r.stations && r.principal(it) == it }.map { "u:$it" }
            else -> emptyList()
        }
        val list=visible.filter {r.label(it).contains(filter,true)||r.member(it.drop(2))?.name?.contains(filter,true)==true}
        LazyColumn(Modifier.weight(1f).fillMaxWidth(),contentPadding=PaddingValues(vertical=8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
            if (tab == 2) item {
                Tile("Все доступные", "Получателей в сети · $count", selected = true) { s.target("all") }
            }
            if(tab != 2 && list.isEmpty())item{
                Tile(if(search!="")"Нет совпадений" else if(tab==0)"Создать группу" else "Пригласить команду",
                    if(search!="")"Сбросить фильтр" else if(tab==0)"Проект пока без групп" else "Показать QR-код"){
                    if(search!="")search="" else s.navigate(if(tab==0&&r.isAdmin(me))"admin" else "invite")
                }
            }
            items(list,key={it}){dest->
                val personal=dest.startsWith("u:")
                val selected=t==dest
                val recipients=m.audience(dest)
                val available=if(personal)m.isOnline(dest.drop(2)) else recipients.isNotEmpty()
                val highlight=if(selected)accent else if(available)sub else sub.copy(.50f)
                Row(Modifier.fillMaxWidth().clip(shape).background(if(selected)accent.copy(.10f)else card)
                    .border(1.dp,if(selected)accent else sub.copy(alpha=.08f),shape).clickable {
                        if (personal) lastSubscriber = dest else lastGroup = dest
                        s.target(dest)
                    }.padding(horizontal=14.dp,vertical=13.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
                    Text(if(personal)"●" else "#",color=if(available)accent else sub,fontSize=if(personal)12.sp else 22.sp,fontFamily=FontFamily.Monospace)
                    Column(Modifier.weight(1f)){
                        Text(r.label(dest).ifBlank{"Без роли"},fontWeight=FontWeight.SemiBold,fontSize=17.sp,color=if(selected)accent else MaterialTheme.colorScheme.onSurface)
                        Caption(if(personal)r.subscriberName(dest.drop(2)) else if(!m.readable(dest)&&m.allowed(dest))"Только отправка" else "Участников · "+r.members().count{dest.drop(2) in it.memberships})
                    }
                    Text(when{
                        personal&&m.isTalking(dest.drop(2))->"Говорит"
                        !m.allowed(dest)->"Нет прав"
                        personal->if(available)"В сети" else "Не в сети"
                        else->recipients.size.toString()+" в сети"
                    },color=highlight,fontSize=12.sp)
                }
            }
        }
        val voice=m.conversation()
        val micAction: (() -> Unit) -> Unit = { action ->
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) action()
            else microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp),verticalAlignment=Alignment.CenterVertically) {
            when (voice.state) {
                "ringing" -> {
                    Text("Звонит ${r.member(voice.peer)?.name.orEmpty()}", Modifier.weight(1f), maxLines=1, overflow=TextOverflow.Ellipsis)
                    TextButton(onClick={micAction { m.answerCall() }}) { Text("Принять") }
                }
                "dialing", "answering" -> Text("Вызов · ${r.member(voice.peer)?.name.orEmpty()}",Modifier.weight(1f))
                "active", "conference" -> {
                    Text(if(voice.group.isEmpty())r.member(voice.peer)?.name.orEmpty() else r.groups[voice.group].orEmpty(),Modifier.weight(1f),maxLines=1)
                    TextButton(onClick={if(voice.muted)micAction { m.conversationMute(false) } else m.conversationMute(true)}) {
                        Text(if(voice.muted) "Включить микрофон" else "Выключить микрофон")
                    }
                }
                else -> {
                    if(t.startsWith("u:") && m.canCall(t.drop(2))) TextButton(onClick={micAction { s.startConversation(t.drop(2)) }}) { Text("Позвонить") }
                    if(t.startsWith("g:") && r.belongs(me,t.drop(2)) && m.allowed(t)) TextButton(onClick={s.openConference(t.drop(2))}) {
                        Text("Конференция · ${m.conferenceSize(t.drop(2))}/12")
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick={s.navigate("files")}) { Text("Файлы") }
                }
            }
            if(voice.state.isNotEmpty()) TextButton(onClick={m.endConversation()}) { Text(if(voice.state=="conference")"Выйти" else "Завершить") }
        }
        val destination = when {
            t == "all" -> "Все доступные · $count"
            !r.known(t) -> "Выберите адресата"
            else -> r.label(t).ifBlank { "Без роли" } + (person?.let { " · " + it.name } ?: " · получателей $count")
        }
        Text(destination, color = if (open) onAirRed else MaterialTheme.colorScheme.onSurface,
            fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 9.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
        Row(Modifier.fillMaxWidth().heightIn(min = 83.dp).padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
            val live = if (open) m.liveListeners else 0
            val ink = if (open) Color.White else if (ready) deep else sub
            val action = if (locked) "ОСТАНОВИТЬ" else "ИНТЕРКОМ"
            val hint = when {
                open && live == 0 -> "Подключение…"
                locked -> "Передача · $live из $count"
                open -> "Передача · $live из $count"
                s.voiceMessage.isNotEmpty() && ready -> s.voiceMessage
                t.isEmpty() -> "Выберите адресата"
                t != "all" && !m.allowed(t) -> "Нет прав на передачу"
                !ready -> "Нет доступных получателей"
                else -> "Удерживайте или свайпните вверх"
            }
            Box(Modifier.weight(1f).heightIn(min = 83.dp).clip(shape)
                .background(if (open) onAirRed else if (ready) mint else card)
                .semantics {
                    contentDescription = action + " · " + hint
                    role = Role.Button
                    onClick {
                        if (open) s.stop() else if (start.value()) s.lockPtt()
                        true
                    }
                }
                .pointerInput(s, r.id) {
                    val lockDistance = 52.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val started = start.value()
                        var released = false
                        try {
                            while (true) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    released = true
                                    if (started) m.releaseVoice()
                                    change.consume()
                                    break
                                }
                                if (started && down.position.y - change.position.y >= lockDistance)
                                    s.lockPtt()
                                change.consume()
                            }
                        } finally {
                            if (started && !released) s.stop()
                        }
                    }
                }, contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(9.dp)) {
                    Text(action, color = ink, fontWeight = FontWeight.Black, letterSpacing = 1.2.sp, fontSize = 20.sp)
                    Text(hint, color = ink, fontSize = 12.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
            IconButton(onClick={s.navigate("chat")},enabled=r.known(t)&&(m.allowed(t)||m.readable(t)),
                modifier=Modifier.size(51.dp).background(card,shape)){
                Canvas(Modifier.size(26.dp)){
                    val w=size.width;val h=size.height
                    val p=Path().apply{moveTo(.12f*w,.14f*h);lineTo(.88f*w,.14f*h);lineTo(.88f*w,.71f*h);lineTo(.43f*w,.71f*h);lineTo(.18f*w,.9f*h);lineTo(.18f*w,.71f*h);lineTo(.12f*w,.71f*h);close()}
                    drawPath(p,if(r.known(t))mint else Color.Gray,style=androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx(),join=StrokeJoin.Round))
                    drawLine(Color.Gray,androidx.compose.ui.geometry.Offset(w*.3f,h*.41f),androidx.compose.ui.geometry.Offset(w*.69f,h*.41f),2.dp.toPx())
                }
                Spacer(Modifier.semantics{contentDescription="Чат и файлы"})
            }
        }
    }
}

@Composable internal fun Chat(s:Session,r:Room,revision:Int){
    val t=s.to;val me=s.me;val m=s.mesh
    val person=r.member(t.drop(2))
    var draft by remember(t){mutableStateOf("")}
    var exporting by remember{mutableStateOf<Note?>(null)}
    val upload=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->uri?.let{s.attach(it)}}
    val download=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")){uri->if(uri!=null)exporting?.let{s.export(it,uri)}}
    val items=m.notes(t)
    val state=rememberLazyListState()
    LaunchedEffect(items.size){if(items.isNotEmpty())state.scrollToItem(items.lastIndex)}
    Column(Modifier.fillMaxSize().padding(15.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
        Kicker(if(person!=null)"Личная переписка" else if(m.readable(t))"Групповой чат" else "Только отправка")
        Text(r.label(t).ifBlank{"Без роли"},fontSize=19.sp,fontWeight=FontWeight.Bold)
        Caption(person?.name?:if(m.readable(t))"История доступна будущим участникам группы" else "Вам видны только ваши сообщения")
        LazyColumn(Modifier.weight(1f),state=state,verticalArrangement=Arrangement.spacedBy(8.dp)){
            items(items,key={it.id}){n->
                val mine=n.author==me
                Box(Modifier.fillMaxWidth(),contentAlignment=if(mine)Alignment.CenterEnd else Alignment.CenterStart){
                    Column(Modifier.fillMaxWidth(.9f).background(if(mine)accent.copy(.14f)else card,shape).padding(13.dp)){
                        Caption((if(mine)"Вы" else n.authorName)+" · "+java.text.SimpleDateFormat("dd.MM HH:mm",java.util.Locale.getDefault()).format(java.util.Date(n.at)))
                        androidx.compose.foundation.text.selection.SelectionContainer{Text(n.text)}
                        if(n.fileHash.isNotEmpty()){
                            val local=s.has(n.fileHash)
                            TextButton(onClick={
                                if(local){exporting=n;download.launch(n.text.substringAfterLast('/'))}
                                else s.requestFile(n)
                            }){Text((if(local)"Сохранить" else "Скачать")+" · "+android.text.format.Formatter.formatFileSize(LocalContext.current,n.size))}
                        }
                    }
                }
            }
        }
        if(person!=null)TextButton(onClick={if(m.blocked(person.id))m.block(person.id,false)else m.report(person.id,"Личный чат")}){
            Text(if(m.blocked(person.id))"Разблокировать" else "Пожаловаться и заблокировать")
        }
        if(m.allowed(t)){
            Row(verticalAlignment=Alignment.CenterVertically){
                IconButton(onClick={upload.launch(arrayOf("*/*"))}){Icon(Icons.Default.Add,"Вложить файл")}
                OutlinedTextField(value=draft,onValueChange={draft=it.take(4096)},placeholder={Text("Сообщение")},maxLines=4,modifier=Modifier.weight(1f),shape=shape)
                IconButton(onClick={if(m.chat(t,draft,"",0)){DeviceReports.event("message.sent");draft=""}},enabled=draft.isNotBlank()){Icon(Icons.Default.Send,"Отправить")}
            }
        }else Caption("Передача этому адресату запрещена")
    }
}

@Composable internal fun ProjectFiles(s: Session, room: Room) {
    val context = LocalContext.current
    var group by remember(room.id) { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf<Note?>(null) }
    val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { uri -> s.attach(uri, group) } }
    val download = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) saving?.let { s.export(it, uri) }
    }
    Column(Modifier.fillMaxSize().padding(15.dp), verticalArrangement=Arrangement.spacedBy(9.dp)) {
        Heading("Файлы проекта")
        Row(verticalAlignment=Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                TextButton(onClick={menu=true}){Text(room.groups[group] ?: "Весь проект")}
                DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                    for ((id,label) in listOf("" to "Весь проект") + room.groups.filterKeys { s.mesh.allowed("g:$it") }.toList()) {
                        DropdownMenuItem(text={Text(label)},onClick={group=id;menu=false})
                    }
                }
            }
            Button(onClick={upload.launch(arrayOf("*/*"))}){Text("Добавить файл")}
        }
        val notes=s.mesh.library()
        if(notes.isEmpty())Caption("Файлов пока нет")
        LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            items(notes,key={it.id}) { note ->
                Column(Modifier.fillMaxWidth().background(card,shape).padding(12.dp)) {
                    Text(note.text)
                    Caption(note.authorName+" · "+android.text.format.Formatter.formatFileSize(context,note.size))
                    val local=s.has(note.fileHash)
                    TextButton(onClick={if(local){saving=note;download.launch(note.text.substringAfterLast('/'))} else s.requestFile(note)}) {
                        Text(if(local)"Сохранить" else "Скачать")
                    }
                }
            }
        }
    }
}
@Composable internal fun Mix(s:Session,r:Room,revision:Int){
    Form("Что я слышу","Уровень громкости применяется только на вашем устройстве."){
        for(p in r.members().filter{it.id!=s.me})key(p.id){
            var v by remember{mutableFloatStateOf(s.volume(p.id))}
            Text(p.role.ifBlank{"Без роли"}+" · "+p.name)
            Slider(value=v,onValueChange={v=it;s.level(p.id,it.toDouble())})
            TextButton(onClick={if(s.mesh.blocked(p.id))s.mesh.block(p.id,false)else s.mesh.report(p.id,"Обращение из проекта")}){
                Text(if(s.mesh.blocked(p.id))"Разблокировать" else "Пожаловаться и заблокировать")
            }
        }
    }
}
