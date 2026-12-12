package ru.govorun.intercom

import android.content.*
import android.graphics.Bitmap
import androidx.core.net.toUri
import android.os.Build
import android.Manifest
import android.provider.Settings as SystemSettings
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
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
internal val onAirRed=Color(0xFFD62235)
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
            if (s.ownerName.isNotBlank()) Text(s.ownerName, color = sub, fontSize = 13.sp, lineHeight = 17.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if(s.mesh.accepted()&&s.page!="help"&&!s.page.startsWith("doc/")){
            IconButton(onClick={s.navigate("help")}){Icon(Icons.Default.Settings,"Помощь и настройки")}
        }
    }
    HorizontalDivider(color=sub.copy(alpha=.12f))
}
@Composable internal fun Govorun(s:Session){
    val render=s.revision
    val context = LocalContext.current
    val notificationPrompt = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { s.changed() }
    val localPrompt=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(),s::lanPermissionResult)
    val requestLocal:()->Unit={
        val permission=s.networkPermission
        val canExplain=permission!=null && (context as? android.app.Activity)?.shouldShowRequestPermissionRationale(permission)==true
        if(permission!=null && s.permissionState()==0 && (!s.askedLanPermission() || canExplain)){
            s.markLanPrompt()
            localPrompt.launch(permission)
        } else {
            s.checkAfterSettings=true
            context.startActivity(Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS,("package:"+context.packageName).toUri()))
        }
    }
    val requestNotifications: () -> Unit = {
        if (Build.VERSION.SDK_INT >= 33 && s.shouldRequestNotifications()) {
            s.markNotificationsRequested()
            notificationPrompt.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            context.startActivity(Intent(SystemSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(SystemSettings.EXTRA_APP_PACKAGE, context.packageName))
        }
    }
    val acceptedForNetwork=s.mesh.accepted()
    val needsLocal=s.needsLanGrant
    LaunchedEffect(acceptedForNetwork,needsLocal) {
        if(acceptedForNetwork && needsLocal && !s.askedLanPermission())requestLocal()
    }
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
            page=="requests" || page=="deviceLogs" -> {{s.navigate("admin")}}
            page=="mix" || page=="journal" || page=="access" -> {{s.navigate("help")}}
            page!="" -> {{s.navigate("")}}
            current!=null -> {s::leaveProject}
            else ->null
        }
        BackHandler(enabled=back!=null){back?.invoke()}
        Surface(color=bg,modifier=Modifier.fillMaxSize()){
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                Brand(s,back)
                if(s.mesh.awaiting()&&accepted) Row(Modifier.fillMaxWidth().background(accent.copy(alpha=.10f)).padding(start=15.dp),verticalAlignment=Alignment.CenterVertically){
                    Text(s.joinStatus(),Modifier.weight(1f),fontSize=13.sp)
                    TextButton(onClick={s.mesh.cancelJoin()}){Text("Отменить")}
                }
                if(accepted && page=="" && (needsLocal || s.discoveryCode==7 || !s.wifiReady ||
                    (current!=null && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=android.content.pm.PackageManager.PERMISSION_GRANTED)))
                    TextButton(onClick={s.navigate("access")}){Text("Проверить разрешения и связь")}
                Box(Modifier.weight(1f).fillMaxWidth()){
                    when{
                        page.startsWith("doc/")->Document(page.substringAfter('/'))
                        !accepted->Welcome(s,openDoc)
                        page=="journal"->JournalScreen(s)
                        page=="access"->DeviceAccess(s,requestLocal,requestNotifications)
                        page=="help"->Settings(s, openDoc, requestNotifications,requestLocal)
                        page=="new"->CreateProject(s)
                        page=="join"->JoinProject(s)
                        current==null->Projects(s,render)
                        page=="invite"->Invitation(s,current,render)
                        page in listOf("admin","member","matrix")->Admin(s,current,render)
                        page=="chat"->Chat(s,current,render)
                        page=="files"->ProjectFiles(s,current)
                        page=="mix"->Mix(s,current,render)
                        page=="deviceLogs"->DeviceLogs(s,current)
                        page=="requests"->JoinJournal(s, current)
                        else->Console(s,current,render)
                    }
                }
            }
        }
        val warning=s.alert.ifBlank {s.mesh.error()}
        val request = s.requestModal
        var showCrash by remember { mutableStateOf(Diagnostics.available && Diagnostics.journal.hasCrash()) }
        if(showCrash && accepted) {
            val dismiss={ showCrash=false; Diagnostics.journal.acknowledge() }
            AlertDialog(onDismissRequest=dismiss,title={Text("Обнаружен предыдущий сбой")},
                text={Text("Сведения о сбое сохранены на телефоне. Вы можете посмотреть их и поделиться журналом.")},
                confirmButton={TextButton(onClick={dismiss();s.navigate("journal")}){Text("Открыть журнал")}},
                dismissButton={TextButton(onClick=dismiss){Text("Позже")}})
        } else if (request != null && accepted) {
            JoinApproval(s, request)
        } else if (warning.isNotEmpty()) {
            val done={s.alert="";s.mesh.dismiss()}
            AlertDialog(onDismissRequest=done,title={Text("Говорун")},text={Text(warning)},confirmButton={TextButton(onClick=done){Text("Понятно")}})
        } else if (accepted && s.showVpnNotice) {
            AlertDialog(onDismissRequest=s::dismissVpnNotice,title={Text("VPN и локальная связь")},
                text={Text("VPN включён. Связь с участниками по Wi-Fi пока не подтверждена. "+vpnHelp)},
                confirmButton={TextButton(onClick={s.dismissVpnNotice();s.checkAfterSettings=true;openVpnSettings(context)}){Text("Настройки VPN")}},
                dismissButton={TextButton(onClick=s::dismissVpnNotice){Text("Понятно")}})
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
        Caption("Голос работает только в общей Wi-Fi сети, в том числе без интернета. Когда интернет доступен, сервер проекта получает ФИО, состав группы и зашифрованный архив сообщений и файлов до удаления проекта. По умолчанию используется caid.ru. Отправку технической диагностики можно отдельно включить в настройках.")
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
@Composable private fun Settings(s: Session, doc: (String) -> Unit, requestNotifications: () -> Unit,requestLocal:()->Unit) {
    val context = LocalContext.current
    var editRelay by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf("") }
    Form("Помощь и настройки") {
        Kicker("Говорун · "+BuildConfig.VERSION_NAME)
        Caption("Разработка Саида Нигматулина")
        Tile("Разрешения и связь","Wi-Fi, микрофон и работа при блокировке"){s.navigate("access")}
        Tile(if (s.light) "Тёмная тема" else "Светлая тема") { s.switchTheme() }
        if (s.active != null) Tile("Громкость участников") { s.navigate("mix") }
        Tile("Сервер синхронизации", s.relaySetting.substringBefore('#')+"\n"+s.serverStatus()) {
            editRelay = true
        }
        if (s.mesh.projects().any { it.isAdmin(s.me) } && !s.notificationsAllowed)
            Tile("Уведомления о заявках", "Разрешить баннеры в настройках телефона", click = requestNotifications)
        Tile("Синхронизировать проекты", "Повторить поиск заявок и обновлений") { s.sync() }
        if(s.discoveryCode!=0) {
            if(s.discoveryCode==7)Tile("Разрешить доступ к локальной сети",
                if(s.needsLanGrant)"Разрешение Android требуется для связи между телефонами" else "Android отклонил поиск в Wi-Fi · код 7",click=requestLocal)
            if(!s.needsLanGrant)Tile("Повторить локальный поиск","Последний код Android · "+s.discoveryCode){s.retryLan()}
        }
        Toggle("Отправка диагностики на сервер",
            "События связи, коды ошибок и модель телефона. До 7 дней. Доступ у администратора проекта и оператора сервера.\n"+s.reportServer.substringBefore('#'),
            DeviceReports.enabled(s.reportServer),s::reportToggle)
        if(DeviceReports.enabled(s.reportServer))Tile("Отправить диагностику сейчас",DeviceReports.status(),click=s::sendReportsNow)
        Tile("Журнал сбоев","Последние действия, ошибки и отправка отчёта") {
            if(Diagnostics.available) s.navigate("journal") else s.alert="Хранилище журнала недоступно"
        }
        Tile("Синхронизировать файлы сейчас","Разрешить мобильный трафик для текущей очереди") { s.filesNow() }
        Tile("Диагностика связи","Подключения и потери входящего звука") { s.diagnostics { report=it } }
        if(report.isNotEmpty()) {
            Caption(report)
            TextButton(onClick={
                val share=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,report)
                context.startActivity(Intent.createChooser(share,"Поделиться диагностикой"))
            }) {Text("Поделиться без личных данных")}
        }
        var wipe by remember { mutableStateOf(false) }
        Tile("Удалить локальные вложения", "Если других копий нет, восстановить файл не получится") { wipe = true }
        if (wipe) AlertDialog(onDismissRequest = { wipe = false }, title = { Text("Удалить файлы с телефона?") },
            confirmButton = { TextButton(onClick = { wipe = false; s.clearFiles() }) { Text("Удалить") } },
            dismissButton = { TextButton(onClick = { wipe = false }) { Text("Отмена") } })
        Kicker("Документы")
        documents.forEach { (key, title) -> Tile(title) { doc(key) } }
        Tile("Связаться с разработчиком", "max-telega.ru/1") {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, "https://max-telega.ru/1".toUri())) }
                .onFailure { s.alert = "Адрес для связи · https://max-telega.ru/1" }
        }
    }
    if (editRelay) {
        var address by remember { mutableStateOf(s.relaySetting) }
        var error by remember { mutableStateOf(false) }
        var check by remember { mutableStateOf("") }
        val scanner=rememberLauncherForActivityResult(ScanContract()) { res ->
            res.contents?.let { value ->
                address=serverInvite(value)
                error=address.isBlank()
                check=""
            }
        }
        AlertDialog(onDismissRequest = { editRelay = false }, title = { Text("Сервер синхронизации") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Caption("Для новых проектов. Действующие проекты сохраняют свой сервер.")
                    Field("HTTPS-адрес", address, 600) { address = it; error = false;check="" }
                    TextButton(onClick={ scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false)) }) {Text("Сканировать QR сервера")}
                    TextButton(onClick={ address=defaultServer();error=false;check="" }) {Text("Вернуть caid.ru")}
                    TextButton(onClick={check="Проверяем…";val draft=address;s.testServer(draft){if(address==draft)check=it}}) {Text("Проверить соединение")}
                    if(check.isNotEmpty()) Caption(check)
                    s.mesh.linkedRelay().takeIf{it.isNotEmpty()}?.let {Caption("Сервер проекта · "+it.substringBefore('#'))}
                    if (error) Caption("Проверьте HTTPS-адрес сервера")
                }
            },
            confirmButton = { TextButton(onClick = {
                if (s.setRelay(address)) editRelay = false else error = true
            }) { Text("Сохранить") } },
            dismissButton = { TextButton(onClick = { editRelay = false }) { Text("Отмена") } })
    }
}
@Composable private fun JoinApproval(s: Session, request: Join) {
    LaunchedEffect(request.notificationKey()) { s.stop() }
    val dismiss = { s.dismissRequest(request) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Новая заявка") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(request.name, fontWeight = FontWeight.Bold)
                Caption("Хочет вступить в проект «" + s.mesh.projectTitle(request.room) + "».")
                TextButton(onClick = dismiss) { Text("Позже") }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (s.mesh.approveRequest(request, "", "")) dismiss()
            }) { Text("Одобрить") }
        },
        dismissButton = {
            TextButton(onClick = { s.mesh.rejectRequest(request); dismiss() }) { Text("Отклонить") }
        }
    )
}
@Composable private fun JoinJournal(s: Session, room: Room) {
    if (!room.isAdmin(s.me)) return
    Form("Журнал заявок", room.title) {
        val history = s.mesh.joinHistory(room.id)
        if (history.isEmpty()) Caption("Заявок пока нет")
        for (request in history) {
            val status = when (request.status) {
                "pending" -> "Ожидает решения"
                "approved" -> "Одобрена"
                "rejected" -> "Отклонена"
                else -> "Отозвана"
            }
            val time = if (request.at > 0) java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                java.text.DateFormat.SHORT).format(java.util.Date(request.at)) else ""
            val detail = listOf(status, time).filter(String::isNotEmpty).joinToString(" · ")
            if (request.status == "pending") Tile(request.name, detail) { s.presentRequest(request) }
            else Column(Modifier.fillMaxWidth().background(card, shape).padding(16.dp)) {
                Text(request.name, fontWeight = FontWeight.SemiBold)
                Caption(detail)
            }
        }
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun Projects(s:Session,revision:Int){
    PullToRefreshBox(isRefreshing=s.refreshing,onRefresh=s::refreshStatuses,modifier=Modifier.fillMaxSize()) {
        Form("Мои проекты","Для связи на площадке подключите телефоны к одной сети Wi-Fi."){
            Action("Создать новый проект"){s.navigate("new")}
            Tile("Присоединиться","Сканировать QR-код или вставить ссылку"){s.navigate("join")}
            val requests=s.mesh.joinRequests()
            if(requests.isNotEmpty()){
                Kicker("Заявки на вступление")
                for(request in requests)Tile(request.name,s.mesh.projectTitle(request.room)){s.presentRequest(request)}
            }
            if(s.mesh.projects().isNotEmpty())Kicker("Ваши проекты")
            for(r in s.mesh.projects()){
                Tile(r.title,kindName(r.kind)+"  ·  В проекте "+s.mesh.availableIn(r.id)+" / "+r.people.size){
                    s.target("");s.mesh.select(r.id);s.navigate("")
                }
            }
            TextButton(onClick=s::refreshStatuses){Text("Обновить статусы")}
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
        val endpoint=serverInvite(link.substringAfter("&relay=","").substringBefore('&')).ifEmpty{s.relaySetting}
        if(link.isNotBlank()) Caption("Сервер проекта · "+endpoint)
        Action("Отправить заявку",link.isNotBlank()&&name.isNotBlank()){
            if(s.mesh.requestMembership(link,name)){s.inviteLink="";s.navigate("")}else s.alert="Проверьте ссылку проекта"
        }
    }
}
@Composable private fun Invitation(s:Session,r:Room,revision:Int){
    val ctx=LocalContext.current
    val url = s.inviteUri()
    val qr=remember(url){
        val m=MultiFormatWriter().encode(url,BarcodeFormat.QR_CODE,768,768)
        Bitmap.createBitmap(IntArray(m.width*m.height){if(m[it%m.width,it/m.width])0xff071218.toInt()else -1},m.width,m.height,Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    Form(r.title,kindName(r.kind)+"  ·  Приглашение"){
        Image(qr,"QR-код проекта",Modifier.align(Alignment.CenterHorizontally).widthIn(max=338.dp).fillMaxWidth().aspectRatio(1f).clip(shape))
        Caption("Покажите код участнику. Заявку подтверждает администратор проекта.")
        Action("Поделиться ссылкой"){ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,url),"Пригласить в Говорун"))}
        Tile("Копировать ссылку"){ctx.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Говорун",url));s.alert="Ссылка скопирована"}
        if(r.isAdmin(s.me))Tile("Управление проектом","Заявки · "+s.mesh.pending().size+"    Группы · "+r.groups.size+"    Роли · "+r.roles.size){s.navigate("admin")}
        Action("К пульту"){s.navigate("")}
    }
}
