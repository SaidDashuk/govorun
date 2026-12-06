package ru.govorun.intercom

import android.content.*
import android.graphics.Bitmap
import androidx.core.net.toUri
import android.os.Build
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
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
internal val mint=Color(0xFF5FF2C5)
internal val deep=Color(0xFF0B1017)
internal val amber=Color(0xFFFFC575)
internal val surface=Color(0xFF18222C)
internal val accent @Composable get()= MaterialTheme.colorScheme.primary
internal val sub @Composable get()= MaterialTheme.colorScheme.onSurfaceVariant
internal val bg @Composable get()= MaterialTheme.colorScheme.surface
internal val card @Composable get()= MaterialTheme.colorScheme.surfaceVariant
internal val shape=RoundedCornerShape(18.dp)
internal fun kindName(k:String)=when(k){"empty"->"Своя группа";"event"->"Съёмка мероприятия";else->"Киногруппа"}
internal val documents=linkedMapOf("terms" to "Условия использования","license" to "Лицензионное соглашение","privacy" to "Политика конфиденциальности","rules" to "Правила общения и обмена файлами","admin" to "Правила для администратора","consent" to "Согласия и разрешения","limits" to "Ограничения связи","notices" to "Сторонние компоненты","guide" to "Как пользоваться")
@Composable internal fun Kicker(text:String)=Text(text.uppercase(),fontFamily=FontFamily.Monospace,fontSize=11.sp,letterSpacing=1.4.sp,color=accent,fontWeight=FontWeight.Bold)
@Composable internal fun Caption(text:String)=Text(text,fontSize=13.sp,lineHeight=19.sp,color=sub)
@Composable internal fun Heading(text:String)=Text(text,fontSize=27.sp,lineHeight=31.sp,fontWeight=FontWeight.Bold,letterSpacing=(-.7).sp)
@Composable internal fun Action(text:String,enabled:Boolean=true,click:()->Unit) {
    Button(onClick=click,enabled=enabled,shape=shape,modifier=Modifier.fillMaxWidth().heightIn(min=55.dp)){
        Text(text,fontSize=16.sp,fontWeight=FontWeight.SemiBold)
    }
}
@Composable internal fun Tile(name:String,desc:String="",selected:Boolean=false,click:()->Unit) {
    Row(Modifier.fillMaxWidth().clip(shape).background(if(selected)accent.copy(alpha=.12f)else card)
        .border(1.dp,if(selected)accent else sub.copy(alpha=.12f),shape).clickable(onClick=click)
        .padding(16.dp),verticalAlignment=Alignment.CenterVertically){
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)){
            Text(name,fontWeight=FontWeight.SemiBold,fontSize=16.sp)
            if(desc.isNotEmpty())Caption(desc)
        }
        Text(if(selected)"✓" else "›",fontSize=22.sp,color=if(selected)accent else sub)
    }
}
@Composable internal fun Field(label:String,text:String,limit:Int=100,change:(String)->Unit) {
    OutlinedTextField(value=text,onValueChange={change(it.take(limit))},label={Text(label)},singleLine=true,shape=RoundedCornerShape(15.dp),modifier=Modifier.fillMaxWidth())
}
@Composable internal fun Form(title:String="",subtitle:String="",body:@Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=19.dp,vertical=12.dp),
        verticalArrangement=Arrangement.spacedBy(13.dp)){
        if(title.isNotEmpty())Heading(title)
        if(subtitle.isNotEmpty())Caption(subtitle)
        body()
        Spacer(Modifier.height(18.dp))
    }
}
@Composable private fun Brand(s:Session,back:(()->Unit)?){
    Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=7.dp),verticalAlignment=Alignment.CenterVertically){
        if(back!=null)IconButton(onClick=back){Text("‹",fontSize=36.sp)} else
            Image(painterResource(R.drawable.mark),null,Modifier.size(47.dp))
        Column(Modifier.weight(1f).padding(start=7.dp)){
            Text("ГОВОРУН",fontSize=19.sp,fontWeight=FontWeight.Black,letterSpacing=2.sp)
            Text("Разработка Саида Нигматулина",color=sub,fontSize=11.sp,lineHeight=15.sp,maxLines=2)
        }
        if(s.mesh.accepted()&&s.page!="help"&&!s.page.startsWith("doc/")){
            IconButton(onClick={s.navigate("help")}){Icon(Icons.Default.Settings,"Помощь и настройки")}
        }
    }
    HorizontalDivider(color=sub.copy(alpha=.12f))
}
@Composable internal fun Govorun(s:Session){
    val render=s.revision
    val colors=if(s.light)lightColorScheme(primary=Color(0xFF00634F),surface=Color(0xFFF5F8F9),surfaceVariant=Color(0xFFE5EDEF),onSurface=deep,onSurfaceVariant=Color(0xFF465462))
        else darkColorScheme(primary=mint,onPrimary=deep,background=deep,surface=deep,onSurface=Color(0xFFEAF0F7),surfaceVariant=surface,onSurfaceVariant=Color(0xFFA0B0C3))
    MaterialTheme(colorScheme=colors){
        val page=s.page
        val accepted=s.mesh.accepted()
        val current=s.active
        var prev by remember{mutableStateOf("")}
        val openDoc:(String)->Unit={prev=s.page;s.navigate("doc/"+it)}
        val back:(()->Unit)?=when{
            page.startsWith("doc/") -> {{s.navigate(prev)}}
            !accepted -> null
            page=="member" -> {{s.navigate("admin")}}
            page=="matrix" -> {{s.navigate("member")}}
            page!="" -> {{s.navigate("")}}
            current!=null -> {{s.disableAudio();s.target("");s.mesh.home()}}
            else ->null
        }
        BackHandler(enabled=back!=null){back?.invoke()}
        Surface(color=bg,modifier=Modifier.fillMaxSize()){
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                Brand(s,back)
                if(s.mesh.awaiting()&&accepted) Row(Modifier.fillMaxWidth().background(accent.copy(alpha=.10f)).padding(start=15.dp),verticalAlignment=Alignment.CenterVertically){
                    Text("Ждём подтверждения администратора",Modifier.weight(1f),fontSize=13.sp)
                    TextButton(onClick={s.mesh.cancelJoin()}){Text("Отменить")}
                }
                Box(Modifier.weight(1f).fillMaxWidth()){
                    when{
                        page.startsWith("doc/")->Document(page.substringAfter('/'))
                        !accepted->Welcome(s,openDoc)
                        page=="help"->Settings(s,openDoc)
                        page=="new"->CreateProject(s)
                        page=="join"->JoinProject(s)
                        current==null->Projects(s,render)
                        page=="invite"->Invitation(s,current,render)
                        page in listOf("admin","member","matrix")->Admin(s,current,render)
                        page=="chat"->Chat(s,current,render)
                        page=="mix"->Mix(s,current,render)
                        else->Console(s,current,render)
                    }
                }
            }
        }
        val warning=s.alert.ifBlank {s.mesh.error()}
        if(warning.isNotEmpty()){
            val done={s.alert="";s.mesh.dismiss()}
            AlertDialog(onDismissRequest=done,title={Text("Говорун")},text={Text(warning)},confirmButton={TextButton(onClick=done){Text("Понятно")}})
        }
    }
}
@Composable private fun Welcome(s:Session,doc:(String)->Unit){
    var terms by remember{mutableStateOf(false)}
    var license by remember{mutableStateOf(false)}
    Form {
        Image(painterResource(R.drawable.mark),"Говорун",Modifier.size(88.dp))
        Kicker("01   /   Служебная связь")
        Heading("Вся съёмочная группа на связи")
        Caption("Общайтесь в общей сети Wi-Fi без регистрации. Голос не записывается. История групп, включая ваши сообщения, доступна будущим участникам.")
        for((k,checked) in listOf("license" to license,"terms" to terms)){
            Row(verticalAlignment=Alignment.CenterVertically){
                Checkbox(checked,{if(k=="license")license=it else terms=it})
                TextButton(onClick={doc(k)}){Text("Принимаю · "+documents.getValue(k))}
            }
        }
        for(k in listOf("privacy","rules","consent","limits"))TextButton(onClick={doc(k)}){Text(documents.getValue(k))}
        Action("Продолжить",terms&&license){s.mesh.accept();s.network()}
        Caption("Если условия не подходят, закройте приложение. До принятия поиск устройств не запускается.")
    }
}
@Composable private fun Document(k:String){
    val ctx=LocalContext.current
    val text=remember(k){ctx.assets.open("$k.txt").bufferedReader().use{it.readText()}}
    Form(documents.getValue(k)){SelectionContainerForText(text)}
}
@Composable private fun SelectionContainerForText(text:String){
    androidx.compose.foundation.text.selection.SelectionContainer {Text(text,fontSize=15.sp,lineHeight=23.sp)}
}
@Composable private fun Settings(s:Session,doc:(String)->Unit){
    val ctx=LocalContext.current
    Form("Помощь и настройки"){
        Kicker("Говорун  /  0.1 · Альфа")
        Caption("Разработка Саида Нигматулина\nТестовая сборка для локальной сети. Не используйте как единственную связь на эфире.")
        Tile("Связаться с разработчиком","max-telega.ru/1 · требуется интернет"){
            runCatching{ctx.startActivity(Intent(Intent.ACTION_VIEW,"https://max-telega.ru/1".toUri()))}.onFailure{s.alert="Адрес для связи · https://max-telega.ru/1"}
        }
        Tile(if(s.light)"Тёмная тема" else "Светлая тема"){s.switchTheme()}
        Tile("Синхронизировать проекты","Запросить журналы и историю у доступных участников"){s.mesh.sync();s.alert="Запросы отправлены доступным участникам"}
        var wipe by remember{mutableStateOf(false)}
        Tile("Удалить локальные вложения","Если других копий нет, восстановить файл не получится"){wipe=true}
        if(wipe)AlertDialog(onDismissRequest={wipe=false},title={Text("Удалить файлы с телефона?")},confirmButton={TextButton(onClick={wipe=false;s.clearFiles()}){Text("Удалить")}},dismissButton={TextButton(onClick={wipe=false}){Text("Отмена")}})
        Kicker("Документы  /  06.12.2026")
        documents.forEach{(k,v)->Tile(v){doc(k)}}
    }
}
@Composable private fun Projects(s:Session,revision:Int){
    Form("Мои проекты","Подключите все телефоны к одной сети Wi-Fi. Интернет для разговора не нужен."){
        Action("Создать новый проект"){s.navigate("new")}
        Tile("Присоединиться","Сканировать QR-код или вставить ссылку"){s.navigate("join")}
        if(s.mesh.projects().isNotEmpty())Kicker("Ваши сети")
        for(r in s.mesh.projects()){
            Tile(r.title,kindName(r.kind)+"  ·  "+r.people.size+" участников"){
                s.target("");s.mesh.select(r.id);s.navigate("")
            }
        }
    }
}
@Composable private fun CreateProject(s:Session){
    var title by remember{mutableStateOf("")}
    var name by remember{mutableStateOf(s.mesh.display())}
    var kind by remember{mutableStateOf("film")}
    Form("Создать новый проект"){
        Field("Название проекта",title,80){title=it}
        Field("Ваши ФИО",name){name=it}
        Kicker("Стартовые настройки")
        for((k,desc) in listOf("film" to "8 групп · 5 ролей\n"+groupNames().joinToString(", ")+"\n"+presets().joinToString(", "),
            "event" to "Режиссерская и Операторская группы\nРежиссер и Оператор-постановщик",
            "empty" to "Пустой проект. Создавайте группы и роли сами, приглашайте команду по QR-коду.")){
            Tile(kindName(k),desc,kind==k){kind=k}
        }
        Caption("Вы станете администратором. Все настройки можно менять после создания проекта.")
        Action("Создать и показать QR-код",name.isNotBlank()&&title.isNotBlank()){
            if(s.mesh.create(title.trim(),name.trim(),kind)){s.target("");s.navigate("invite")}
        }
    }
}
@Composable private fun JoinProject(s:Session){
    var name by remember{mutableStateOf(s.mesh.display())}
    var link by remember(s.inviteLink){mutableStateOf(s.inviteLink)}
    val scanner=rememberLauncherForActivityResult(ScanContract()){res->res.contents?.let{link=it}}
    Form("Вступить в проект","Для сканирования понадобится камера. Также можно вставить ссылку вручную. Ваши ФИО увидят администраторы и участники проекта."){
        Field("Ваши ФИО",name){name=it}
        Tile("Сканировать QR-код"){scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false).setPrompt("Наведите камеру на приглашение").setOrientationLocked(false))}
        Field("Ссылка на проект",link,2048){link=it}
        Action("Отправить заявку",link.isNotBlank()&&name.isNotBlank()){
            if(s.mesh.join(link,name)){s.inviteLink="";s.navigate("")}else s.alert="Проверьте ссылку проекта"
        }
    }
}
@Composable private fun Invitation(s:Session,r:Room,revision:Int){
    val ctx=LocalContext.current
    val url=s.mesh.invite()
    val qr=remember(url){
        val m=MultiFormatWriter().encode(url,BarcodeFormat.QR_CODE,768,768)
        Bitmap.createBitmap(IntArray(m.width*m.height){if(m[it%m.width,it/m.width])0xff071218.toInt()else -1},m.width,m.height,Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    Form(r.title,kindName(r.kind)+"  ·  Приглашение"){
        Image(qr,"QR-код проекта",Modifier.align(Alignment.CenterHorizontally).widthIn(max=338.dp).fillMaxWidth().aspectRatio(1f).clip(shape))
        Caption("Покажите код участнику в той же сети Wi-Fi. Заявку подтверждает один из администраторов.")
        Action("Поделиться ссылкой"){ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,url),"Пригласить в Говорун"))}
        Tile("Копировать ссылку"){ctx.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Говорун",url));s.alert="Ссылка скопирована"}
        if(r.isAdmin(s.me))Tile("Управление проектом","Заявки · "+s.mesh.pending().size+"    Группы · "+r.groups.size+"    Роли · "+r.roles.size){s.navigate("admin")}
        Action("К пульту"){s.navigate("")}
    }
}
