package ru.govorun.desktop

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import ru.govorun.core.AuditEntry
import ru.govorun.core.Conversation
import ru.govorun.core.Join
import ru.govorun.core.Mesh
import ru.govorun.core.Note
import ru.govorun.core.Port
import ru.govorun.core.defaultServer
import ru.govorun.core.relayOrigin
import ru.govorun.intercom.Identity
import ru.govorun.intercom.randomId
import ru.govorun.intercom.url

internal data class ProjectSummary(val id: String, val title: String, val online: Int, val total: Int)
internal data class Person(val key: String, val name: String, val role: String, val admin: Boolean,
    val groups: Set<String>, val online: Boolean, val talking: Boolean, val priority: Boolean, val principal: String)
internal data class Destination(val key: String, val name: String, val online: Int, val total: Int, val talking: Boolean, val allowed: Boolean)
internal data class Message(val id: String, val sender: String, val text: String, val at: Long, val mine: Boolean,
    val size: Long, val attachment: Boolean, val local: Boolean)
internal data class RelayStatus(val online: Boolean, val time: Long, val queue: Int)
internal data class PresenceSample(val at: Long, val available: Int, val devices: Int)

@Serializable
internal data class Preferences(val server: String = defaultServer(), val input: String = AudioDevices.DEFAULT,
    val output: String = AudioDevices.DEFAULT, val key: Int = 9, val favorite: Set<String> = emptySet())

internal data class DeskState(
    val accepted: Boolean = false, val active: String = "", val title: String = "",
    val projects: List<ProjectSummary> = emptyList(), val waiting: String? = null, val requests: List<Join> = emptyList(),
    val people: List<Person> = emptyList(), val groups: Map<String, String> = emptyMap(), val roles: List<String> = emptyList(),
    val targets: List<Destination> = emptyList(), val messages: List<Message> = emptyList(), val audit: List<AuditEntry> = emptyList(),
    val library: List<Message> = emptyList(), val attachments: List<Message> = emptyList(), val conferences: Map<String, Int> = emptyMap(),
    val conversation: Conversation = Conversation(), val canCall: Boolean = false,
    val me: String = "", val admin: Boolean = false, val owner: Boolean = false, val target: String = "all",
    val live: Boolean = false, val locked: Boolean = false, val listenerCount: Int = 0, val lastSpeaker: String = "",
    val editPerson: Person? = null, val matrix: Map<String, Boolean> = emptyMap(),
    val network: String = "", val vpn: Boolean = false, val showVpnNotice: Boolean = false, val multicast: Boolean = false, val relay: RelayStatus? = null, val lastSaved: Long = 0,
    val frames: Long = 0, val outputFrames: Long = 0, val missing: Long = 0, val disconnects: Int = 0,
    val invite: String = "", val notice: String = "", val preferences: Preferences = Preferences(),
    val nodes: List<NodeStatus> = emptyList(),
    val presence: List<PresenceSample> = emptyList(),
)

internal class DesktopSession(root: Path, private val station: StationOptions? = null) : AutoCloseable, Port {
    private val store = DesktopStore(root)
    private val processFile = FileChannel.open(root.resolve("running.lock"), CREATE, WRITE)
    private val processLock = try { checkNotNull(processFile.tryLock()) { "Говорун уже открыт в этом профиле Windows" } }
        catch (error: Exception) { processFile.close(); throw error }
    private val actor = Executors.newSingleThreadScheduledExecutor { daemon(it, "govorun-project") }
    private val disk = Executors.newSingleThreadExecutor { daemon(it, "govorun-files") }
    private val sharing = Executors.newSingleThreadExecutor { daemon(it, "govorun-share") }
    private val identity = Identity(store.secret("identity")?.decodeToString()).also {
        store.protect("identity", it.export().encodeToByteArray())
    }
    private val mutable = MutableStateFlow(DeskState())
    val state = mutable.asStateFlow()
    private val mesh = Mesh(identity.id, this, store.secret("project")?.decodeToString().orEmpty())
    private var preferences = station?.let { Preferences(server = it.server) }
        ?: store.secret("settings")?.let { Json.decodeFromString<Preferences>(it.decodeToString()) } ?: Preferences()
    @Volatile private var lan: DesktopLan? = null
    @Volatile private var audio: DesktopAudio? = null
    private val closing = AtomicBoolean()
    private val closed get() = closing.get()
    private val relays = mutableMapOf<String, DesktopRelay>()
    private val status = mutableMapOf<String, RelayStatus>()
    private val vpnNotice = ru.govorun.core.VpnNotice()
    private var showVpnNotice = false
    private var target = "all"
    private var editing = ""
    private var lastSpeaker = ""
    private var invite = ""
    private var notice = ""
    private var disconnects = 0
    private var nextRing = 0L
    private var nextSample = 0L
    private val presence = ArrayDeque<PresenceSample>()
    private var lastSaved = 0L
    private var current = mesh.current()?.id.orEmpty()
    private var lastProbe = 0L
    private var lastRepair = 0L
    private var lastCloud = 0L
    private var auditCache = emptyList<AuditEntry>()
    private var auditDirty = true
    private val stations = Stations(mesh, identity, store, station, root, { peer, payload -> lan?.send(peer, payload) == true },
        ::execute, ::publish, ::voiceBusy, { preferences.server })

    init {
        execute {
            if (station != null) { mesh.setVoiceAvailable(false); if (!mesh.accepted()) mesh.accept() }
            pulse()
        }
        actor.scheduleWithFixedDelay({ if (!closed) guarded(::pulse) }, 400, 400, TimeUnit.MILLISECONDS)
    }

    private fun guarded(action: () -> Unit) {
        try { action() } catch (error: Exception) {
            if (!closed) { notice = error.message.orEmpty().take(160).ifEmpty { "Операция не выполнена" }; publish() }
        }
    }

    private fun execute(action: () -> Unit) {
        if (!closed) try { actor.execute { if (!closed) guarded(action) } } catch (_: RejectedExecutionException) { }
    }

    private fun connect() {
        if (!mesh.accepted() || lan != null) return
        val preferred = store.secret("port")?.decodeToString()?.toIntOrNull() ?: 0
        val transport = DesktopLan(identity, preferred, station != null,
            onRoute = { peer, online -> execute {
                if (online) mesh.online(peer) else { if (mesh.isOnline(peer)) disconnects++; mesh.offline(peer); audio?.cancelReception(peer); stations.dropped(peer) }
                publish()
            } },
            onMessage = { peer, payload -> execute { if (!stations.receive(peer, payload)) mesh.receive(peer, payload) } },
            onAudio = { id, bytes, address -> audio?.packet(id, bytes, address) },
            onStatus = { execute { lastProbe = 0; publish() } },
        )
        lan = transport
        if (station == null) audio = DesktopAudio(transport::matches, transport::transmit,
            heard = { peer, id, multicast -> execute { lastSpeaker = peer; mesh.audioArrived(peer, id, multicast) } },
            captureFailed = { id, message -> execute { mesh.failTransmission(id); show(message) } },
            outputFailed = { message -> execute { show(message) } },
        ).also { it.select(preferences.input, preferences.output) }
        store.protect("port", transport.port.toString().encodeToByteArray())
    }

    private fun pulse() {
        val time = now()
        connect()
        val transport = lan
        if (transport != null) {
            transport.contacts(mesh.contactIds())
            val room=mesh.current()
            val wait=mesh.waitingForJoin()
            val relevant=wait?.admins ?: room?.people?.keys.orEmpty()
            showVpnNotice=vpnNotice.update(transport.tunnelDetected, station==null && (room!=null || wait!=null),
                relevant.any(transport::hasRoute), System.nanoTime()/1_000_000)
            if (time - lastProbe >= 5_000) {
                lastProbe = time
                mesh.waitingForJoin()?.let { wait -> wait.admins.forEach { transport.remember(it, wait.lan) } }
                mesh.adminRoutes().forEach { route -> transport.remember(route.admin, route.address) }
                mesh.retryJoin()
            }
        }
        if (mesh.accepted() && time - lastRepair >= 30_000) { lastRepair = time; mesh.refreshStatus() }
        mesh.voiceTick()
        if (time >= nextRing && mesh.conversation().state == "ringing" && !voiceBusy()) {
            nextRing = time + 2_500
            audio?.outputTest { }
        }
        val project = mesh.current()
        if (project != null && time >= nextSample) {
            presence.addLast(PresenceSample(time, project.people.keys.count { it !in project.stations && mesh.isOnline(it) },
                project.people.size - project.stations.size))
            if (presence.size > 360) presence.removeFirst()
            nextSample = time + 10_000
        }
        if (station != null && !mesh.awaiting()) enrollStation(station)
        stations.tick(time)
        if (time - lastCloud >= 750) { lastCloud = time; configureRelays() }
        publish()
    }

    private fun configureRelays() {
        val server = preferences.server
        val wanted = if (mesh.accepted() && mesh.hasWork()) mesh.statusServers(server).filter { it.isNotBlank() }.toSet() else emptySet()
        for (address in relays.keys - wanted) { relays.remove(address)?.close(); status.remove(address) }
        for (address in wanted) {
            val relay = relays.getOrPut(address) {
                DesktopRelay(address, identity, store,
                    onStatus = { ok, time, queue -> execute { status[address] = RelayStatus(ok, time, queue) } },
                    onDirectory = { data, accepted -> execute { mesh.cloudInput(address, preferences.server, data); mesh.archived(accepted) } },
                    onFrame = { peer, payload, done -> execute { if (mesh.archiveInput(address, preferences.server, peer, payload)) done() } },
                    onFiles = { execute { show("Файл загружен") } },
                    voiceBusy = ::voiceBusy,
                )
            }
            val project = mesh.current()
            relay.update(RelayWork(mesh.cloudState(address, server), mesh.outbox(address, server), mesh.attachments(address, server),
                project?.isAdmin(identity.id) == true && mesh.linkedRelay().ifEmpty { server } == address))
        }
    }

    private fun person(seat: ru.govorun.core.Seat, principal: String) = Person(seat.id, seat.name, seat.role, seat.admin,
        seat.memberships.toSet(), mesh.isOnline(seat.id), mesh.isTalking(seat.id), mesh.canPrioritize(seat.id), principal)

    private fun publish() {
        val room = mesh.current()
        val users = room?.members()?.filter { it.id !in room.stations }?.map { person(it, room.principal(it.id)) }.orEmpty()
        val me = identity.id
        val admin = room?.isAdmin(me) == true
        val adminEdit = users.firstOrNull { it.key == editing }?.takeIf { admin }
        val destinations = if (room == null) emptyList() else buildList {
            val all = room.voiceAudience(me, "all")
            add(Destination("all", "Все", mesh.audience("all").size, all.size, false, all.isNotEmpty()))
            for ((id, name) in room.groups) {
                val members = users.filter { id in it.groups && it.key != me }
                add(Destination("g:$id", name, members.count { it.online }, members.size, members.any { it.talking }, mesh.allowed("g:$id")))
            }
            for (user in users) if (user.principal == user.key && user.principal != room.principal(me)) {
                val devices = users.filter { it.principal == user.key }
                add(Destination("u:${user.key}", user.name, devices.count { it.online }, devices.size, devices.any { it.talking },
                    devices.any { mesh.allowed("u:${it.key}") }))
            }
        }
        if (auditDirty) { auditCache = if (admin) mesh.audit(150) else emptyList(); auditDirty = false }
        mutable.value = DeskState(
            accepted = mesh.accepted(), active = room?.id.orEmpty(), title = room?.title.orEmpty(),
            projects = mesh.projects().map { ProjectSummary(it.id, it.title, mesh.availableIn(it.id), it.total()) },
            waiting = mesh.waitingForJoin()?.name, requests = mesh.joinRequests(),
            people = users, groups = room?.groups?.toMap().orEmpty(), roles = room?.roleNames().orEmpty(), targets = destinations,
            messages = if (target == "all") emptyList() else mesh.notes(target).map(::message), audit = if (admin) auditCache else emptyList(),
            library = mesh.library().map(::message), attachments = mesh.projectAttachments().filter { !it.library }.map(::message),
            conferences = room?.groupKeys()?.filter { room.belongs(me, it) && room.can(me, "g:$it") }?.associateWith(mesh::conferenceSize).orEmpty(),
            conversation = mesh.conversation(), canCall = target.startsWith("u:") && mesh.canCall(target.drop(2)),
            me = me, admin = admin, owner = room?.id?.substringAfter('~') == me, target = target,
            live = mesh.speaking(), locked = mesh.latched(), listenerCount = mesh.liveListeners, lastSpeaker = lastSpeaker,
            editPerson = adminEdit, matrix = if (adminEdit == null) emptyMap() else destinations.filter { it.key != "all" }.associate {
                it.key to (room?.can(adminEdit.key, it.key) == true)
            } + ("u:$me" to (room?.can(adminEdit.key, "u:$me") == true)),
            network = lan?.address().orEmpty(), vpn = lan?.tunnelDetected == true, showVpnNotice = showVpnNotice, multicast = lan?.multicast == true, relay = status[mesh.linkedRelay().ifEmpty { preferences.server }],
            lastSaved = lastSaved, frames = audio?.frames ?: 0, outputFrames = audio?.outputFrames ?: 0, missing = audio?.missingFrames ?: 0, disconnects = disconnects,
            invite = invite, notice = notice.ifEmpty { mesh.error() }, preferences = preferences,
            nodes = room?.let { stations.view(it.id) }.orEmpty(),
            presence = presence.toList(),
        )
    }

    private fun enrollStation(options: StationOptions) {
        for (link in options.invites) {
            val id = link.removePrefix("govorun://join/").substringBefore('?')
            if (id.length !in 10..260 || mesh.room(id) != null) continue
            val key = "enrolled-" + java.security.MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray()).take(12)
                .joinToString("") { "%02x".format(it) }
            if (store.secret(key) != null) continue
            if (mesh.requestMembership(link, "Узел · ${options.name}".take(100))) {
                store.protect(key, byteArrayOf(1))
                return
            }
        }
    }

    private fun voiceBusy(): Boolean = state.value.let { it.live || it.people.any(Person::talking) ||
        it.conversation.state in setOf("active", "conference") }

    private fun message(note: Note) = Message(note.id, note.authorName, note.text, note.at, note.author == identity.id,
        note.size, note.fileHash.isNotEmpty(), store.has(note.fileHash))

    fun accept() = execute { mesh.accept(); connect(); publish() }
    fun create(title: String, name: String, kind: String) = execute {
        if (mesh.create(title, name, kind)) mesh.bindServer(preferences.server) else show("Введите название проекта и имя")
    }
    fun selectProject(id: String) = execute { mesh.select(id) }
    fun leaveProject() = execute { mesh.home(); publish() }
    fun join(link: String, name: String) = execute {
        if (!mesh.join(link.trim(), name)) show("Проверьте приглашение и имя") else { lastProbe = 0; pulse() }
    }
    fun cancelJoin() = execute { mesh.cancelJoin(); publish() }
    fun refresh() = execute { lastProbe = 0; lastCloud = 0; mesh.refreshStatus(); pulse() }
    fun invite(show: Boolean) = execute {
        invite = if (show) mesh.inviteWithRoutes(lan?.address().orEmpty(), mesh.bindServer(preferences.server)) else ""
        publish()
    }
    fun dismissVpn() = execute { vpnNotice.dismiss(); showVpnNotice=false; publish() }
    fun dismiss() = execute { notice = ""; mesh.dismiss() }
    fun target(key: String) = execute { mesh.prepareVoice(key); target = key; publish() }
    fun reply() = execute { if (lastSpeaker.isNotEmpty()) { target = "u:$lastSpeaker"; publish() } }

    private fun voiceTarget(): String {
        if (!target.startsWith("u:") || mesh.isOnline(target.drop(2))) return target
        val candidate = mesh.current()?.devices(target.drop(2))?.firstOrNull { mesh.isOnline(it) && mesh.allowed("u:$it") }
        return candidate?.let { "u:$it" } ?: target
    }

    fun start() = execute {
        val wasLocked = mesh.latched()
        if (!mesh.pressVoice(voiceTarget()) && !wasLocked) show("Выберите доступного адресата")
    }
    fun release() = execute { mesh.releaseVoice() }
    fun stop() = execute { mesh.stop() }
    fun latch() = execute {
        if (mesh.latched()) mesh.stop()
        else if (mesh.speaking() || mesh.start(voiceTarget())) mesh.lockVoice()
        else show("Выберите доступного адресата")
    }
    fun call() = execute { if (!target.startsWith("u:") || !mesh.call(target.drop(2))) show("Звонок недоступен") }
    fun answer() = execute { mesh.answerCall() }
    fun hangUp() = execute { mesh.endConversation() }
    fun conference(group: String) = execute { if (!mesh.enterConference(group)) show("Не удалось войти в конференцию") }
    fun muteConversation(mute: Boolean) = execute { mesh.conversationMute(mute) }

    fun edit(operation: String, key: String, value: String = "") = execute {
        if (!mesh.edit(operation, key, value)) show("Изменение отклонено. Проверьте права и значение.")
    }
    fun newGroup(name: String) = execute { if (!mesh.newGroup(name)) show("Введите название группы") }
    fun selectPerson(key: String) = execute { editing = key; publish() }
    fun approve(join: Join, role: String, groups: Set<String>) = execute {
        if (!mesh.approveRequest(join, role, groups.joinToString(","))) show("Заявка уже обработана или доступ отозван")
    }
    fun reject(join: Join) = execute { mesh.rejectRequest(join); publish() }
    fun text(value: String) = execute { if (!mesh.chat(target, value, "", 0)) show("Сообщение не отправлено. Выберите адресата.") }

    fun attach(path: Path) = execute {
        val project = mesh.current()?.id ?: return@execute
        val destination = target
        if (!mesh.allowed(destination)) { show("Выберите человека или группу"); return@execute }
        disk.execute {
            val result = runCatching { store.import(path) }
            execute {
                result.onSuccess { (hash, size) ->
                    if (mesh.current()?.id != project || !mesh.chat(destination, path.fileName.toString().take(250), hash, size))
                        show("Файл не отправлен. Проверьте проект и права.")
                }.onFailure { show(it.message.orEmpty().ifEmpty { "Не удалось прочитать файл" }) }
            }
        }
    }

    fun publishFile(path: Path, group: String) = execute {
        val project = mesh.current()?.id ?: return@execute
        disk.execute {
            runCatching { store.import(path) }.onSuccess { (hash, size) -> execute {
                if (mesh.current()?.id != project || !mesh.publishFile(group, path.fileName.toString().take(250), hash, size))
                    show("Проверьте доступ к проекту или выбранной группе")
            } }.onFailure { execute { show(it.message.orEmpty().ifEmpty { "Не удалось прочитать файл" }) } }
        }
    }

    fun fetch(id: String) = execute {
        val note = mesh.projectAttachments().firstOrNull { it.id == id } ?: return@execute
        if (stations.fetch(note) { found ->
            if (found) show("Файл получен с узла площадки") else fetchFromPeerOrServer(id)
        }) { show("Ищем файл на компьютерах площадки"); return@execute }
        fetchFromPeerOrServer(id)
    }

    private fun fetchFromPeerOrServer(id: String) {
        if (mesh.projectAttachments().none { it.id == id }) return
        configureRelays()
        val local = mesh.request(id)
        relays.values.forEach { it.fetch(id) }
        show(if (local) "Запрос отправлен участникам в локальной сети" else "Ищем копию на центральном сервере")
    }

    fun export(id: String, path: Path) = execute {
        val note = mesh.projectAttachments().firstOrNull { it.id == id } ?: return@execute
        if (!store.has(note.fileHash)) return@execute
        disk.execute {
            val ok = runCatching { store.export(note.fileHash, path) }.isSuccess
            execute { show(if (ok) "Файл сохранён" else "Не удалось сохранить файл") }
        }
    }

    fun saveServer(value: String) = execute {
        val address = relayOrigin(value)
        if (address.isEmpty()) show("Введите HTTPS-адрес сервера Говоруна")
        else { saveSettings(preferences.copy(server = address)); configureRelays() }
    }
    fun setAudio(input: String, output: String) = execute {
        mesh.stopAll()
        audio?.select(input, output)
        saveSettings(preferences.copy(input = input, output = output))
    }
    fun setKey(key: Int) = execute { if (key in 6..12) saveSettings(preferences.copy(key = key)) }
    fun favorite(key: String) = execute {
        val id = mesh.current()?.id ?: return@execute
        val combined = "$id/$key"
        val entries = preferences.favorite
        saveSettings(preferences.copy(favorite = if (combined in entries) entries - combined else entries + combined))
    }
    fun testInput() = execute {
        audio?.inputTest { result -> execute {
            show(if (result != null) "Уровень микрофона: $result %" else "Проверьте доступ к микрофону и выбранное устройство")
        } }
    }
    fun testOutput() = execute { audio?.outputTest { ok -> execute { if (!ok) show("Проверьте устройство воспроизведения") } } }

    private fun saveSettings(next: Preferences) {
        store.protect("settings", Json.encodeToString(next).encodeToByteArray())
        preferences = next
        publish()
    }

    private fun show(message: String) { notice = message; publish() }
    override fun token() = randomId()
    override fun now() = System.currentTimeMillis()
    override fun sign(text: String) = identity.signature(text)
    override fun verify(who: String, text: String, signature: String) = identity.check(who, text, signature)
    override fun output(peer: String, payload: String) { lan?.send(peer, payload) }
    override fun persist(value: String) {
        store.protect("project", value.encodeToByteArray())
        lastSaved = now()
        auditDirty = true
        lastCloud = 0
    }

    override fun voice(peer: String, action: String, data: String) {
        if (action == "timeout") show("Нет подтверждения приёма звука")
        else audio?.action(peer, action, data)
    }

    override fun file(peer: String, id: String, action: String, data: String) {
        if (action == "send" && store.has(data)) {
            sharing.execute {
                runCatching {
                    store.stream(data) { index, part ->
                        for (start in part.indices step LEGACY_PART) {
                            while (!closed && (state.value.live || state.value.people.any { it.talking })) Thread.sleep(100)
                            if (closed) throw InterruptedException()
                            val offset = index * (ARCHIVE_PART / LEGACY_PART) + start / LEGACY_PART
                            val bytes = part.copyOfRange(start, minOf(part.size, start + LEGACY_PART))
                            actor.submit { mesh.respondFile(peer, id, "$offset:${bytes.url()}") }.get()
                            Thread.sleep(25)
                        }
                    }
                    execute { mesh.respondFile(peer, id, "end") }
                }
            }
        } else if (action == "receive") {
            val (hash, size, block) = data.split('|', limit = 3)
            val length = size.toLongOrNull() ?: return
            disk.execute {
                runCatching { store.receiveLegacy(id, hash, length, block) }
                    .onFailure { if (block == "end") execute { show("Файл не прошёл проверку. Повторите скачивание.") } }
                    .onSuccess { if (block == "end") execute { show("Файл загружен") } }
            }
        }
    }

    override fun changed() {
        val project = mesh.current()?.id.orEmpty()
        if (current != project) {
            audio?.cancelReception()
            current = project; target = "all"; editing = ""; lastSpeaker = ""; notice = ""; invite = ""; lastRepair = 0
            presence.clear(); nextSample = 0
        }
        publish()
    }

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        runCatching { actor.submit {
            mesh.stopAll()
            stations.close()
            relays.values.forEach { it.close() }
            audio?.close()
            lan?.close()
        }.get(4, TimeUnit.SECONDS) }
        actor.shutdownNow(); sharing.shutdownNow(); disk.shutdownNow()
        processLock.close(); processFile.close()
    }
}

internal fun profileDirectory(): Path = Path.of(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "Govorun")
