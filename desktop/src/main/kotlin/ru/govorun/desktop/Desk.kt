package ru.govorun.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.Image
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.awt.FileDialog
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import ru.govorun.core.Join

private val ink = Color(0xFFEBF0F6)
private val quiet = Color(0xFFAAB7CB)
private val field = Color(0xFF151E2C)
private val canvas = Color(0xFF0C121D)
private val rail = Color(0xFF111928)
private val border = Color(0xFF2D3B50)
private val accent = Color(0xFF74E0CD)
private val onAirRed = Color(0xFFD62235)
private val warning = Color(0xFFF5BE75)
private val danger = Color(0xFFFFA4A3)
private val block = RoundedCornerShape(12.dp)

private enum class Page(val label: String, val admin: Boolean = false) {
    Air("Эфир"), Members("Участники", true), Groups("Группы", true), Matrix("Права связи", true),
    Files("Файлы"), Chat("Чат"), Nodes("Узлы", true), Stats("Статистика", true), Journal("Журнал", true), Audio("Настройки")
}

@Composable
internal fun GovorunDesk(window: ComposeWindow, client: DesktopSession, state: DeskState) {
    var page by remember(state.active) { mutableStateOf(Page.Air) }
    var compact by remember(state.active) { mutableStateOf(false) }
    MaterialTheme(colors = darkColors(primary = accent, secondary = accent, background = canvas, surface = field,
        onPrimary = canvas, onBackground = ink, onSurface = ink, error = danger),
        typography = Typography(defaultFontFamily = FontFamily.SansSerif)) {
        Surface(Modifier.fillMaxSize(), color = canvas) {
            Box {
                when {
                    !state.accepted -> Terms(client::accept)
                    state.active.isEmpty() -> Projects(client, state)
                    else -> Column {
                        ProjectBar(client, state, compact) { compact = !compact; page = Page.Air }
                        Divider(color = border)
                        Row(Modifier.fillMaxSize()) {
                            Column(Modifier.width(if (compact || !state.admin) 137.dp else 176.dp).fillMaxHeight().background(rail)
                                .padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                for (item in Page.entries.filter { !it.admin || (state.admin && !compact) }) {
                                    val selected = item == page || page.admin && compact && item == Page.Air
                                    val label = if (item == Page.Members && state.requests.isNotEmpty()) "${item.label}  ${state.requests.size}" else item.label
                                    Text(label, Modifier.fillMaxWidth().background(if (selected) border else Color.Transparent, block)
                                        .clickable(role = Role.Tab) { page = item }.padding(horizontal = 12.dp, vertical = 11.dp),
                                        color = if (selected) accent else ink, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                                }
                                Spacer(Modifier.weight(1f))
                                Small("${state.people.count { it.online }} из ${state.people.size} на связи")
                                TextButton(onClick = client::leaveProject, modifier = Modifier.fillMaxWidth()) { Text("К проектам") }
                            }
                            Column(Modifier.weight(1f).fillMaxHeight()) {
                                Box(Modifier.weight(1f).fillMaxWidth()) {
                                    when (if (page.admin && (!state.admin || compact)) Page.Air else page) {
                                        Page.Air -> Air(client, state, state.admin && !compact, { page = it })
                                        Page.Members -> Members(client, state)
                                        Page.Groups -> Groups(client, state)
                                        Page.Matrix -> Matrix(client, state)
                                        Page.Files -> Library(window, client, state)
                                        Page.Chat -> Messages(window, client, state)
                                        Page.Nodes -> Nodes(client, state)
                                        Page.Stats -> Stats(state)
                                        Page.Journal -> Journal(state)
                                        Page.Audio -> Settings(client, state)
                                    }
                                }
                                TalkBar(client, state)
                            }
                        }
                    }
                }
                if (state.showVpnNotice && state.notice.isEmpty()) {
                    AlertDialog(onDismissRequest=client::dismissVpn, title={Text("VPN и локальная связь")},
                        text={Text(vpnGuide)}, confirmButton={TextButton(onClick={client.dismissVpn();openVpnSettings()}){Text("Настройки VPN")}},
                        dismissButton={TextButton(onClick=client::dismissVpn){Text("Понятно")}})
                }
                if (state.notice.isNotEmpty()) {
                    Surface(Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = if (state.active.isEmpty()) 20.dp else 97.dp),
                        color = border, shape = block, elevation = 8.dp) {
                        Row(Modifier.widthIn(max = 455.dp).padding(start = 15.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(state.notice, Modifier.weight(1f).padding(vertical = 12.dp))
                            TextButton(onClick = client::dismiss) { Text("Закрыть") }
                        }
                    }
                }
            }
            if (state.invite.isNotEmpty()) Invite(state.invite) { client.invite(false) }
        }
    }
}

@Composable
private fun Brand() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Image(painterResource("govorun.svg"), contentDescription = null, Modifier.size(32.dp))
        Text("Говорун", color = ink, fontSize = 19.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ProjectBar(client: DesktopSession, state: DeskState, compact: Boolean, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(rail).padding(horizontal = 22.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
        Brand()
        Text(state.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
        Status(if (state.network.isEmpty()) "Локальной сети нет" else "Локальная сеть", state.network.isNotEmpty())
        Status(if (state.relay?.online == true) "Сервер онлайн" else "Сервер недоступен", state.relay?.online == true)
        if (state.admin) OutlinedButton(onClick = toggle) { Text(if (compact) "Управление" else "Режим терминала") }
        if (state.admin && !compact) Button(onClick = { client.invite(true) }) { Text("Пригласить") }
    }
}

@Composable
private fun Terms(accept: () -> Unit) {
    var selected by remember { mutableStateOf("terms") }
    val text = remember(selected) { document(selected) }
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Brand()
        Title("Условия использования")
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            for ((id, label) in listOf("terms" to "Условия", "privacy" to "Конфиденциальность", "consent" to "Согласие", "limits" to "Ограничения")) {
                OutlinedButton(onClick = { selected = id }, border = if (selected == id) androidx.compose.foundation.BorderStroke(1.dp, accent) else ButtonDefaults.outlinedBorder) { Text(label) }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(field, block).padding(20.dp)) {
            SelectionContainer { Text(text, Modifier.verticalScroll(rememberScrollState()), lineHeight = 22.sp) }
        }
        Button(onClick = accept, enabled = text.isNotBlank()) { Text("Принимаю и продолжаю") }
    }
}

@Composable
private fun Projects(client: DesktopSession, state: DeskState) {
    var dialog by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Brand()
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) { Title("Проекты") }
            OutlinedButton(onClick = { dialog = "join" }) { Text("Присоединиться") }
            Button(onClick = { dialog = "new" }) { Text("Создать проект") }
        }
        state.waiting?.let { name ->
            Panel {
                Text("Заявка отправлена от имени $name")
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(onClick = client::refresh) { Text("Проверить статус") }
                    TextButton(onClick = client::cancelJoin) { Text("Отменить заявку") }
                }
            }
        }
        if (state.projects.isEmpty() && state.waiting == null) Panel { Text("Создайте свою смену или вставьте приглашение администратора.") }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.projects, key = { it.id }) { project ->
                Panel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(project.title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Small("${project.online} из ${project.total} на связи")
                        }
                        Button(onClick = { client.selectProject(project.id) }) { Text("Войти") }
                    }
                }
            }
        }
        TextButton(onClick = { dialog = "server" }) { Text("Сервер и адрес подключения") }
    }
    if (dialog == "new" || dialog == "join") {
        var name by remember(dialog) { mutableStateOf("") }
        var value by remember(dialog) { mutableStateOf("") }
        var kind by remember(dialog) { mutableStateOf("film") }
        val creating = dialog == "new"
        AlertDialog(onDismissRequest = { dialog = "" }, title = { Text(if (creating) "Новый проект" else "Вход по приглашению") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value, { value = it }, label = { Text(if (creating) "Название проекта" else "Ссылка из приглашения") }, singleLine = true)
                    OutlinedTextField(name, { name = it }, label = { Text("Ваше имя") }, singleLine = true)
                    if (creating) Choice("Шаблон", kind, listOf("film" to "Киногруппа", "event" to "Съёмка мероприятия", "empty" to "Своя группа")) { kind = it }
                }
            }, confirmButton = {
                Button(enabled = name.isNotBlank() && value.isNotBlank(), onClick = {
                    if (creating) client.create(value, name, kind) else client.join(value, name)
                    dialog = ""
                }) { Text(if (creating) "Создать" else "Отправить заявку") }
            }, dismissButton = { TextButton(onClick = { dialog = "" }) { Text("Отмена") } })
    }
    if (dialog == "server") EditText("Адрес сервера", state.preferences.server, "HTTPS-адрес API", { dialog = "" }, client::saveServer)
}

@Composable
private fun Air(client: DesktopSession, state: DeskState, admin: Boolean, navigate: (Page) -> Unit) {
    var query by remember { mutableStateOf("") }
    val found = state.targets.filter { it.allowed && (query.isBlank() || it.name.contains(query.trim(), ignoreCase = true)) }
    val favorites = found.filter { "${state.active}/${it.key}" in state.preferences.favorite }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = if (maxWidth > 950.dp) 3 else 2
        Row(Modifier.fillMaxSize().padding(22.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Title("Эфир")
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("Поиск группы или абонента") }, singleLine = true)
                LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (found.isEmpty()) item { Small("Адресаты не найдены") }
                    for ((label, entries) in listOf("Избранное" to favorites, "Группы" to found.filter { it.key == "all" || it.key.startsWith("g:") },
                        "Абоненты" to found.filter { it.key.startsWith("u:") })) {
                        if (entries.isNotEmpty()) item { Heading(label) }
                        items(entries.chunked(columns)) { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (destination in row) {
                                    val selected = state.target == destination.key
                                    Column(Modifier.weight(1f).background(if (selected) border else field, block)
                                        .border(1.dp, if (selected) accent else border, block)
                                        .clickable(role = Role.Button) { client.target(destination.key) }.padding(12.dp)) {
                                        Text(destination.name, color = ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Small(when {
                                            destination.talking -> "Говорит"
                                            destination.key.startsWith("u:") -> if (destination.online > 0) "На связи" else "Вне эфира"
                                            else -> "${destination.online} из ${destination.total} на связи"
                                        }, if (destination.talking) accent else quiet)
                                    }
                                }
                                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                    if (state.conferences.isNotEmpty()) {
                        item { Heading("Конференции") }
                        items(state.conferences.entries.toList()) { (group, count) ->
                            Panel {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(state.groups[group].orEmpty())
                                        Small("В комнате $count из 12")
                                    }
                                    TextButton(onClick = { client.conference(group) }, enabled = state.conversation.state.isEmpty() && count < 12) { Text("Войти") }
                                }
                            }
                        }
                    }
                }
            }
            if (admin) Column(Modifier.width(218.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Heading("Состояние смены")
                Panel {
                    Text("Говорят сейчас", fontWeight = FontWeight.SemiBold)
                    val speakers = state.people.filter { it.talking }
                    if (speakers.isEmpty()) Small("Эфир свободен") else speakers.forEach { Status(it.name, true) }
                }
                Panel(onClick = { navigate(Page.Members) }) {
                    Text("Заявки", fontWeight = FontWeight.SemiBold)
                    Small(if (state.requests.isEmpty()) "Ожидающих нет" else "Ожидают решения · ${state.requests.size}",
                        if (state.requests.isEmpty()) quiet else warning)
                }
                Panel(onClick = { navigate(Page.Members) }) {
                    Text("Вне эфира", fontWeight = FontWeight.SemiBold)
                    val offline = state.people.filter { !it.online }
                    Small(if (offline.isEmpty()) "Все в проекте" else offline.take(4).joinToString("\n") { it.name })
                    if (offline.size > 4) Small("Ещё ${offline.size - 4}")
                }
                Panel(onClick = { navigate(Page.Nodes) }) {
                    Text("Синхронизация", fontWeight = FontWeight.SemiBold)
                    Small(if (state.relay?.online == true) "Центральный сервер отвечает" else "Ожидаем сервер", if (state.relay?.online == true) accent else warning)
                }
            }
        }
    }
}

@Composable
private fun TalkBar(client: DesktopSession, state: DeskState) {
    val destination = state.targets.firstOrNull { it.key == state.target }
    val available = destination?.online?.let { it > 0 } == true && destination.allowed
    val selected = "${state.active}/${state.target}" in state.preferences.favorite
    Divider(color = border)
    val conversation = state.conversation
    if (conversation.state.isNotEmpty() || state.canCall) {
        Row(Modifier.fillMaxWidth().background(rail).padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val name = state.people.firstOrNull { it.key == conversation.peer }?.name.orEmpty()
            Text(when (conversation.state) {
                "ringing" -> "Входящий вызов · $name"
                "answering" -> "Подключение · $name"
                "dialing" -> "Вызов · $name"
                "active" -> "Разговор · $name"
                "conference" -> "Конференция · ${state.groups[conversation.group].orEmpty()}"
                else -> destination?.name.orEmpty()
            }, Modifier.weight(1f))
            when (conversation.state) {
                "" -> TextButton(onClick = client::call) { Text("Позвонить") }
                "ringing" -> Button(onClick = client::answer) { Text("Принять") }
                "active", "conference" -> OutlinedButton(onClick = { client.muteConversation(!conversation.muted) }) {
                    Text(if (conversation.muted) "Включить микрофон" else "Выключить микрофон")
                }
            }
            if (conversation.state.isNotEmpty()) TextButton(onClick = client::hangUp) { Text(if (conversation.state == "conference") "Выйти" else "Завершить", color = danger) }
        }
    }
    Row(Modifier.fillMaxWidth().background(rail).padding(horizontal = 18.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(destination?.name ?: "Выберите адресата", maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
            Small(when {
                state.live && state.listenerCount > 0 -> "Принимают звук · ${state.listenerCount}"
                state.live -> "Ждём подтверждения звука"
                available -> "Готов к передаче"
                else -> "Нет доступных адресатов"
            }, if (state.live) Color(0xFFFF7E87) else quiet)
        }
        TextButton(onClick = { client.favorite(state.target) }, enabled = destination != null) { Text(if (selected) "Из избранного" else "В избранное") }
        OutlinedButton(onClick = client::reply, enabled = state.lastSpeaker.isNotEmpty()) { Text("Ответить") }
        OutlinedButton(onClick = client::latch, enabled = available || state.locked) { Text(if (state.locked) "Остановить" else "Зафиксировать") }
        val handle = Modifier.height(44.dp).widthIn(min = 150.dp).background(if (state.live) onAirRed else if (available) accent else border, block)
            .semantics {
                role = Role.Button
                contentDescription = "Говорить, F${state.preferences.key}"
                if (available || state.locked) onClick { client.latch(); true }
            }
            .pointerInput(client, available) {
                if (!available) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown().consume()
                    client.start()
                    try { waitForUpOrCancellation()?.consume() } finally { client.release() }
                }
            }
        Box(handle, contentAlignment = Alignment.Center) {
            Text(if (state.live) "В эфире" else "Говорить  F${state.preferences.key}", color = if (state.live) Color.White else if (available) canvas else quiet,
                modifier = Modifier.padding(horizontal = 13.dp), fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun Members(client: DesktopSession, state: DeskState) {
    var request by remember { mutableStateOf<Join?>(null) }
    var remove by remember { mutableStateOf<Person?>(null) }
    var search by remember { mutableStateOf("") }
    Columns("Участники", {
        if (state.requests.isNotEmpty()) {
            Heading("Заявки")
            for (entry in state.requests) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(entry.name)
                    Small("Устройство ${entry.key.takeLast(8)}")
                }
                Button(onClick = { request = entry }) { Text("Рассмотреть") }
            }
        }
        OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("Найти участника") }, singleLine = true)
        for (person in state.people.filter { "${it.name} ${it.role}".contains(search, true) }) {
            Panel(onClick = { client.selectPerson(person.key) }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Status(person.name, person.online)
                    if (person.admin) Small("Администратор", accent)
                }
                Small(listOf(person.role, person.groups.mapNotNull { state.groups[it] }.joinToString(", ")).filter(String::isNotBlank).joinToString(" · "))
            }
        }
    }, {
        val person = state.editPerson
        if (person == null) Small("Выберите участника") else key(person.key) {
            Heading(person.name)
            Small("Устройство ${person.key.takeLast(8)}")
            Choice("Должность", person.role, listOf("" to "Без должности") + (state.roles + person.role).distinct().filter(String::isNotBlank).map { it to it }) {
                client.edit("role", person.key, it)
            }
            for ((id, name) in state.groups) Check(name, id in person.groups) { on ->
                val group = if (on) person.groups + id else person.groups - id
                client.edit("groups", person.key, group.joinToString(","))
            }
            Check("Администратор", person.admin) { client.edit("admin", person.key, if (it) "1" else "0") }
            Check("Приоритет объявления всем", person.priority) { client.edit("priority", person.key, if (it) "1" else "0") }
            val linked = state.people.filter { it.principal == it.key && it.key != person.key }
            if (linked.isNotEmpty()) Choice("Основной абонент", if (person.principal == person.key) "" else person.principal,
                listOf("" to "Самостоятельный абонент") + linked.map { it.key to it.name }) { client.edit("linkDevice", person.key, it) }
            if (!person.admin && person.name.startsWith("Узел · ")) TextButton(onClick = { client.edit("station", person.key, "0") }) {
                Text("Зарегистрировать узел")
            }
            if (person.key != state.me) TextButton(onClick = { remove = person }) { Text("Отозвать доступ", color = danger) }
        }
    })
    request?.let { entry ->
        var role by remember(entry) { mutableStateOf("") }
        var groups by remember(entry) { mutableStateOf(emptySet<String>()) }
        AlertDialog(onDismissRequest = { request = null }, title = { Text(entry.name) }, text = {
            Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                Small("Сверьте окончание идентификатора ${entry.key.takeLast(8)}")
                Choice("Должность", role, listOf("" to "Без должности") + state.roles.map { it to it }) { role = it }
                state.groups.forEach { (id, label) -> Check(label, id in groups) { groups = if (it) groups + id else groups - id } }
            }
        }, confirmButton = { Button(onClick = { client.approve(entry, role, groups); request = null }) { Text("Одобрить") } },
            dismissButton = { TextButton(onClick = { client.reject(entry); request = null }) { Text("Отклонить", color = danger) } })
    }
    remove?.let { person -> Confirm("Отозвать доступ?", "${person.name} потеряет доступ с этого устройства.", { remove = null }) {
        client.edit("remove", person.key); remove = null
    } }
}

@Composable
private fun Groups(client: DesktopSession, state: DeskState) {
    var operation by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf("") }
    Columns("Группы и роли", {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { operation = "new" }) { Text("Создать группу") }
            OutlinedButton(onClick = { operation = "title" }) { Text("Переименовать проект") }
        }
        for ((id, name) in state.groups) Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(name, fontWeight = FontWeight.SemiBold)
                    Small("${state.people.count { id in it.groups }} участников")
                }
                TextButton(onClick = { selected = id; operation = "group" }) { Text("Изменить") }
                TextButton(onClick = { selected = id; operation = "delGroup" }) { Text("Удалить", color = danger) }
            }
        }
    }, {
        Heading("Должности")
        for (role in state.roles) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(role, Modifier.weight(1f))
            if (state.people.none { it.role == role }) TextButton(onClick = { selected = role; operation = "delRole" }) { Text("Удалить", color = danger) }
        }
        OutlinedButton(onClick = { operation = "newRole" }) { Text("Добавить должность") }
    })
    val close = { operation = "" }
    when (operation) {
        "new" -> EditText("Новая группа", "", "Название группы", close, client::newGroup)
        "title" -> EditText("Название проекта", state.title, "Название проекта", close) { client.edit("title", "", it) }
        "group" -> EditText("Название группы", state.groups[selected].orEmpty(), "Название группы", close) { client.edit("group", selected, it) }
        "newRole" -> EditText("Новая должность", "", "Название должности", close) { client.edit("newRole", "", it) }
        "delGroup" -> Confirm("Удалить группу?", "${state.groups[selected]} исчезнет у участников проекта.", close) { client.edit("delGroup", selected); close() }
        "delRole" -> Confirm("Удалить должность?", selected, close) { client.edit("delRole", "", selected); close() }
    }
}

@Composable
private fun Matrix(client: DesktopSession, state: DeskState) {
    Columns("Права связи", {
        Heading("Отправитель")
        state.people.forEach { person ->
            Panel(onClick = { client.selectPerson(person.key) }) {
                Text(person.name, color = if (state.editPerson?.key == person.key) accent else ink)
                if (person.role.isNotBlank()) Small(person.role)
            }
        }
    }, {
        val source = state.editPerson
        if (source == null) Small("Выберите отправителя") else {
            Heading("Кому может говорить ${source.name}")
            val targets = state.targets.filter { it.key != "all" } + listOfNotNull(state.people.firstOrNull { it.key == state.me }?.let {
                Destination("u:${it.key}", it.name, 0, 1, false, false)
            })
            for (destination in targets.filter { it.key != "u:${source.key}" }) {
                val allowed = state.matrix[destination.key] == true
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Check(destination.name, allowed, Modifier.weight(1f)) { on -> client.edit(if (on) "allow" else "deny", source.key, destination.key) }
                    TextButton(onClick = { client.edit("default", source.key, destination.key) }) { Text("По правилам группы") }
                }
            }
        }
    })
}

@Composable
private fun Messages(window: ComposeWindow, client: DesktopSession, state: DeskState) {
    var draft by remember(state.target) { mutableStateOf("") }
    val messages = state.messages
    Column(Modifier.fillMaxSize().padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Title("Чат")
        val destinations = state.targets.filter { it.key != "all" && it.allowed }
        Choice("Адресат", state.target, listOf("all" to "Выберите человека или группу") + destinations.map { it.key to it.name }) { client.target(it) }
        if (messages.isEmpty()) Small(if (state.target == "all") "Выберите переписку" else "Здесь появятся сообщения")
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            items(messages, key = { it.id }) { message ->
                Panel {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Small("${if (message.mine) "Вы" else message.sender} · ${time(message.at)}")
                            SelectionContainer { Text(message.text) }
                            if (message.attachment) Small(fileSize(message.size))
                        }
                        if (message.attachment) TextButton(onClick = {
                            if (message.local) chooseFile(window, true, message.text)?.let { client.export(message.id, it) } else client.fetch(message.id)
                        }) { Text(if (message.local) "Сохранить" else "Загрузить") }
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { chooseFile(window, false)?.let(client::attach) }, enabled = state.target != "all") { Text("Прикрепить файл") }
            OutlinedTextField(draft, { draft = it.take(4096) }, Modifier.weight(1f), label = { Text("Сообщение") }, singleLine = true)
            Button(onClick = { client.text(draft); draft = "" }, enabled = draft.isNotBlank() && state.target != "all") { Text("Отправить") }
        }
    }
}

@Composable
private fun Library(window: ComposeWindow, client: DesktopSession, state: DeskState) {
    var tab by remember(state.active) { mutableStateOf(0) }
    var group by remember(state.active) { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    val files = (if (tab == 0) state.library else state.attachments).filter { it.text.contains(search.trim(), ignoreCase = true) }
    Column(Modifier.fillMaxSize().padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Title("Файлы проекта")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { tab = 0 }) { Text(if (tab == 0) "● Библиотека" else "Библиотека") }
            TextButton(onClick = { tab = 1 }) { Text(if (tab == 1) "● Вложения" else "Вложения") }
            Spacer(Modifier.weight(1f))
            if (tab == 0) {
                Choice("Доступ к новому файлу", group, listOf("" to "Весь проект") +
                    state.targets.filter { it.key.startsWith("g:") && it.allowed }.map { it.key.drop(2) to it.name }) { group = it }
                Button(onClick = { chooseFile(window, false)?.let { client.publishFile(it, group) } }) { Text("Добавить файл") }
            }
        }
        OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("Найти файл") }, singleLine = true)
        if (files.isEmpty()) Small(if (search.isBlank()) "Файлов пока нет" else "Файлы не найдены")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            items(files, key = { it.id }) { file -> Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        SelectionContainer { Text(file.text, fontWeight = FontWeight.SemiBold) }
                        Small("${fileSize(file.size)} · ${file.sender} · ${time(file.at)}")
                    }
                    TextButton(onClick = {
                        if (file.local) chooseFile(window, true, file.text)?.let { client.export(file.id, it) } else client.fetch(file.id)
                    }) { Text(if (file.local) "Сохранить" else "Загрузить") }
                }
            } }
        }
    }
}

@Composable
private fun Nodes(client: DesktopSession, state: DeskState) {
    Screen("Узлы и синхронизация") {
        Panel {
            Heading("Этот компьютер")
            Status(state.network.ifEmpty { "Локальная сеть недоступна" }, state.network.isNotEmpty())
            Small(if (state.multicast) "Адресный голос · сетевые объявления доступны" else "Адресная передача голоса")
            if (state.lastSaved > 0) Small("Последнее локальное сохранение · ${time(state.lastSaved)}")
        }
        Panel {
            Heading("Центральный сервер")
            Status(if (state.relay?.online == true) "Отвечает" else "Ожидаем соединение", state.relay?.online == true)
            state.relay?.takeIf { it.time >= 0 }?.let { Small("Время ответа · ${it.time} мс") }
            TextButton(onClick = client::refresh) { Text("Обновить сейчас") }
        }
        Heading("Узлы проекта")
        if (state.nodes.isEmpty()) Small("После установки службы одобрите её заявку и зарегистрируйте узел в карточке участника.")
        for (node in state.nodes) Panel {
            Heading(node.name)
            Status(if (node.healthy) "Служба отвечает" else "Служба недоступна", node.healthy)
            Small(if (node.storageAllowed) "На диске ${fileSize(node.used)} из ${fileSize(node.quota)}" else "Диск пока не разрешён на этом ПК")
            Check("Хранить копию проекта", node.enabled) { client.edit("station", node.id, if (it) "1" else "0") }
        }
    }
}

@Composable
private fun Stats(state: DeskState) {
    var windowMinutes by remember { mutableStateOf("15") }
    Screen("Статистика сеанса") {
        val current = state.people.count { it.online }
        val loss = if (state.missing + state.frames == 0L) "—" else
            "${"%.1f".format(java.util.Locale.forLanguageTag("ru"), 100.0 * state.missing / (state.missing + state.frames))} %"
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Value("На связи", "$current / ${state.people.size}", Modifier.weight(1f))
            Value("Пропуски при приёме", loss, Modifier.weight(1f))
            Value("Кадры вход / выход", "${state.frames} / ${state.outputFrames}", Modifier.weight(1f))
            Value("Потери локального маршрута", state.disconnects.toString(), Modifier.weight(1f))
        }
        Panel {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Heading("Устройства в эфире")
                    state.presence.lastOrNull()?.let { Small("${it.available} из ${it.devices} · ${time(it.at)}") }
                }
                Choice("Период", windowMinutes, listOf("5" to "5 минут", "15" to "15 минут", "60" to "Час")) { windowMinutes = it }
            }
            val samples = state.presence.takeLast(windowMinutes.toInt() * 6)
            if (samples.size < 2) Small("Следующая точка через 10 секунд") else {
                val maximum = samples.maxOf { it.devices }.coerceAtLeast(1)
                Canvas(Modifier.fillMaxWidth().height(100.dp).semantics {
                    contentDescription = "По времени. Минимум ${samples.minOf { it.available }}, максимум ${samples.maxOf { it.available }} устройств в эфире."
                }) {
                    repeat(4) { row ->
                        val y = size.height * row / 3
                        drawLine(border, Offset(0f, y), Offset(size.width, y), 1f)
                    }
                    fun point(index: Int) = Offset(size.width * index / (samples.size - 1),
                        size.height * (1f - samples[index].available.toFloat() / maximum))
                    for (index in 1 until samples.size) drawLine(accent, point(index - 1), point(index), 2.dp.toPx())
                }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    Small(time(samples.first().at)); Small(time(samples.last().at))
                }
            }
        }
        Heading("Устройства в проекте")
        for (person in state.people) Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
            Text(person.name, Modifier.weight(1f))
            Small(person.role, modifier = Modifier.weight(1f))
            Status(if (person.talking) "Говорит" else if (person.online) "На связи" else "Вне эфира", person.online)
        }
    }
}

@Composable
private fun Journal(state: DeskState) {
    val operations = mapOf("title" to "Название проекта", "add" to "Допуск", "remove" to "Отзыв доступа", "groups" to "Группы участника",
        "group" to "Название группы", "delGroup" to "Удаление группы", "role" to "Должность", "priority" to "Приоритет", "admin" to "Полномочия",
        "allow" to "Право связи", "deny" to "Право связи", "default" to "Право связи", "newRole" to "Новая должность", "delRole" to "Удаление должности")
    Column(Modifier.fillMaxSize().padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Title("Журнал изменений")
        if (state.audit.isEmpty()) Small("Изменений пока нет")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            items(state.audit) { entry -> Panel {
                Text(listOf(operations[entry.operation] ?: entry.operation, entry.target).filter(String::isNotBlank).joinToString(" · "), fontWeight = FontWeight.SemiBold)
                Small("${entry.actor.ifEmpty { "Участник" }} · ${entry.device.takeLast(8)}${if (entry.applied) "" else " · Операция отклонена"}")
                if (entry.previous != entry.value) Text("${entry.previous.ifEmpty { "—" }} → ${entry.value.ifEmpty { "—" }}")
            } }
        }
    }
}

private const val vpnGuide = "Обнаружен туннельный адаптер. Если включён VPN, разрешите в его настройках доступ к локальной сети (LAN) или добавьте Govorun.exe в исключения. Можно также отключить VPN на время связи."
private fun openVpnSettings() {
    runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI("ms-settings:network-vpn")) }
}

@Composable
private fun Settings(client: DesktopSession, state: DeskState) {
    var inputs by remember { mutableStateOf(AudioDevices.names(true)) }
    var outputs by remember { mutableStateOf(AudioDevices.names(false)) }
    var server by remember(state.preferences.server) { mutableStateOf(state.preferences.server) }
    Screen("Настройки терминала") {
        Panel {
            Heading("Гарнитура")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Choice("Микрофон", state.preferences.input, inputs.map { it to it }) { client.setAudio(it, state.preferences.output) }
                TextButton(onClick = client::testInput, enabled = !state.live) { Text("Проверить микрофон") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Choice("Выход звука", state.preferences.output, outputs.map { it to it }) { client.setAudio(state.preferences.input, it) }
                TextButton(onClick = client::testOutput) { Text("Тест наушников") }
            }
            TextButton(onClick = { inputs = AudioDevices.names(true); outputs = AudioDevices.names(false) }) { Text("Обновить список устройств") }
        }
        Panel {
            Heading("VPN и локальная сеть")
            Small(if(state.vpn) vpnGuide else "Голос использует доступный локальный адаптер. Параметры VPN можно проверить в Windows.")
            TextButton(onClick=::openVpnSettings) { Text("Настройки VPN") }
        }
        Panel {
            Heading("Клавиатура")
            Choice("Удерживать для передачи в окне", state.preferences.key.toString(), (6..12).map { "$it" to "F$it" }) { client.setKey(it.toInt()) }
            Small("Esc завершает зафиксированную передачу")
        }
        Panel {
            Heading("Сервер для новых проектов")
            OutlinedTextField(server, { server = it }, Modifier.fillMaxWidth(), label = { Text("HTTPS-адрес") }, singleLine = true)
            Button(onClick = { client.saveServer(server) }) { Text("Сохранить адрес") }
        }
    }
}

private enum class InviteHint(val text: String, val color: Color) {
    Ready("После входа участника одобрите его заявку.", quiet),
    Copied("Ссылка скопирована", accent),
    CopyFailed("Не удалось скопировать ссылку. Попробуйте ещё раз.", danger)
}

@Composable
internal fun Invite(
    link: String,
    clipboard: () -> Clipboard = { Toolkit.getDefaultToolkit().systemClipboard },
    close: () -> Unit
) {
    val matrix = remember(link) { runCatching { QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 1, 1) }.getOrNull() }
    var hint by remember(link) { mutableStateOf(InviteHint.Ready) }
    Dialog(onDismissRequest = close) {
        Surface(Modifier.widthIn(max = 440.dp).fillMaxWidth(), shape = block, color = field, contentColor = ink) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Приглашение в проект", Modifier.align(Alignment.Start), style = MaterialTheme.typography.h6)
                if (matrix != null) {
                    Canvas(Modifier.weight(1f, fill = false).sizeIn(maxWidth = 252.dp, maxHeight = 252.dp)
                        .aspectRatio(1f).background(Color.White).semantics { contentDescription = "QR-код проекта" }) {
                        val module = (size.minDimension / matrix.width).toInt()
                        val left = (size.width.toInt() - module * matrix.width) / 2
                        val top = (size.height.toInt() - module * matrix.height) / 2
                        val square = Size(module.toFloat(), module.toFloat())
                        for (y in 0 until matrix.height) for (x in 0 until matrix.width) if (matrix[x, y]) {
                            drawRect(Color.Black, Offset((left + x * module).toFloat(), (top + y * module).toFloat()), square)
                        }
                    }
                } else {
                    Small("Не удалось создать QR-код. Скопируйте ссылку для приглашения.")
                }
                Text(hint.text, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    color = hint.color, style = MaterialTheme.typography.body2, textAlign = TextAlign.Center)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(onClick = close) { Text("Закрыть") }
                    Button(onClick = {
                        hint = try {
                            clipboard().setContents(StringSelection(link), null)
                            InviteHint.Copied
                        } catch (_: RuntimeException) {
                            InviteHint.CopyFailed
                        }
                    }) { Text("Копировать ссылку") }
                }
            }
        }
    }
}

@Composable
private fun Columns(title: String, left: @Composable ColumnScope.() -> Unit, right: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Title(title)
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp), content = left)
            Column(Modifier.weight(1f).background(rail, block).border(1.dp, border, block).padding(14.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp), content = right)
        }
    }
}

@Composable
private fun Screen(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Title(title)
        content()
    }
}

@Composable
private fun Panel(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val decorated = modifier.fillMaxWidth().background(field, block).border(1.dp, border, block)
    Column((if (onClick == null) decorated else decorated.clickable(role = Role.Button, onClick = onClick)).padding(13.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp), content = content)
}

@Composable
private fun Value(label: String, value: String, modifier: Modifier = Modifier) {
    Panel(modifier) { Small(label); Text(value, fontSize = 25.sp, fontWeight = FontWeight.Bold) }
}

@Composable private fun Title(text: String) { Text(text, fontSize = 28.sp, fontWeight = FontWeight.Bold) }
@Composable private fun Heading(text: String) { Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
@Composable private fun Small(text: String, color: Color = quiet, modifier: Modifier = Modifier) { Text(text, modifier, color, fontSize = 12.sp, lineHeight = 17.sp) }

@Composable
private fun Status(text: String, active: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(7.dp).background(if (active) accent else quiet, CircleShape))
        Small(text, if (active) accent else quiet)
    }
}

@Composable
private fun Check(text: String, checked: Boolean, modifier: Modifier = Modifier, action: (Boolean) -> Unit) {
    Row(modifier.clickable(role = Role.Checkbox) { action(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null, Modifier.padding(end = 8.dp))
        Text(text, Modifier.padding(vertical = 6.dp))
    }
}

@Composable
private fun Choice(label: String, current: String, choices: List<Pair<String, String>>, chosen: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Small(label)
        OutlinedButton(onClick = { open = true }) {
            Text(choices.firstOrNull { it.first == current }?.second ?: current.ifEmpty { "Выберите" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.heightIn(max = 330.dp)) {
            for ((id, name) in choices) DropdownMenuItem(onClick = { chosen(id); open = false }) { Text(name) }
        }
    }
}

@Composable
private fun EditText(title: String, initial: String, label: String, close: () -> Unit, save: (String) -> Unit) {
    var value by remember(title, initial) { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = close, title = { Text(title) }, text = {
        OutlinedTextField(value, { value = it }, label = { Text(label) }, singleLine = true)
    }, confirmButton = { Button(onClick = { save(value); close() }, enabled = value.isNotBlank()) { Text("Сохранить") } },
        dismissButton = { TextButton(onClick = close) { Text("Отмена") } })
}

@Composable
private fun Confirm(title: String, detail: String, cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, title = { Text(title) }, text = { Text(detail) },
        confirmButton = { Button(onClick = confirm) { Text("Подтвердить") } }, dismissButton = { TextButton(onClick = cancel) { Text("Отмена") } })
}

private fun chooseFile(parent: ComposeWindow, save: Boolean, name: String = ""): Path? {
    val dialog = FileDialog(parent, if (save) "Сохранить файл" else "Выбрать файл", if (save) FileDialog.SAVE else FileDialog.LOAD)
    return try {
        if (name.isNotBlank()) dialog.file = Path.of(name.replace(Regex("[\\\\/:*?\"<>|]"), "_")).fileName.toString()
        dialog.isVisible = true
        val file = dialog.file ?: return null
        Path.of(dialog.directory, file)
    } finally { dialog.dispose() }
}

private fun document(name: String): String = object {}.javaClass.getResourceAsStream("/$name.txt")?.bufferedReader()?.use { it.readText() }.orEmpty()
private fun time(at: Long): String = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(at))
private fun fileSize(bytes: Long): String = if (bytes < 1024) "$bytes байт" else if (bytes < 1_048_576) "${bytes / 1024} КиБ" else "${bytes / 1_048_576} МиБ"
