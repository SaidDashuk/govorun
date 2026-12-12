import Foundation
import SwiftUI
import CryptoKit
import GovorunCore
import AVFAudio
import UserNotifications
import UIKit

final class Session: NSObject, ObservableObject, GovorunCore.Port, UNUserNotificationCenterDelegate {
    let identity:Identity
    let vault:Vault
    let lan:LocalNet
    let talk = Talk()
    let relay: RelayLink
    private var secondary=[String:RelayLink]()
    let projectCall=ProjectCall()
    private let notices = UNUserNotificationCenter.current()
    private var notified = Set<String>()
    private var dismissed = Set<String>()
    private var localPeers = Set<String>()
    private var nextSync=Date.distantPast
    private var heartbeat: Timer?
    private var netStarted = Date()
    private var waitStarted = Date()
    private var joinAttempt = ""
    private var probeAt = Date.distantPast
    private var nextStatus=Date.distantPast
    private var refreshID=0
    private var finishManual:(()->Void)?
    @Published var backgroundVoice = (UserDefaults.standard.object(forKey:"projectBackgroundVoice") as? Bool) ?? true
    private var foreground = false
    private var shownProject: String?
    @Published private(set) var relaySetting = UserDefaults.standard.string(forKey: "relayAddress").flatMap { $0.isEmpty ? nil : $0 } ?? RelayAddressKt.defaultServer()
    @Published var requestID = ""
    @Published var voiceMessage = ""
    private let disk=DispatchQueue(label:"govorun.disk")
    private var receiving=[String:Data]()
    private var snapshot:String
    lazy var mesh=Mesh(me:identity.id,port:self,saved:snapshot)
    var me:String{identity.id}
    @Published var update=0
    @Published var screen=""
    @Published var target=""
    @Published var alert=""
    @Published var invite=""
    @Published var focusID=""
    @Published var fileURL:URL?
    init(identity k: Identity) throws {
        identity = k
        let v = try Vault(k.master)
        vault = v
        snapshot = try v.load()
        lan = LocalNet(k)
        relay = RelayLink(k,v)
        super.init()
        reportContext()
        reports.event("app.start")
        shownProject = mesh.current()?.id
        if mesh.deviceTheme().isEmpty, let light=UserDefaults.standard.object(forKey:"light") as? Bool {
            mesh.setTheme(light:light)
        }
        projectCall.audioMode={ [weak self] managed,active in self?.talk.projectAudio(managed:managed,active:active) }
        projectCall.ended={ [weak self] in self?.leaveProject() }
        projectCall.muteChanged={ [weak self] in self?.mesh.stop() }
        projectCall.changed={ [weak self] in
            guard let self else{return}
            self.update &+= 1
            if !self.foreground {self.mesh.setVoiceAvailable(value:self.projectCall.active || self.mesh.latched())}
        }
        notices.delegate = self
        lan.joined = { [weak self] peer, up in self?.localPresence(peer, up) }
        lan.ready = { [weak self] in self?.changed() }
        lan.update = { [weak self] peer, value in self?.incoming(peer,value) }
        configureCallbacks(relay)
        lan.problem={[weak self] error in self?.reports.event("network.open.failed",0,0,"io");self?.alert=error}
        talk.radio=lan.radio
        lan.radio.announcement={ [weak self] peer,address in self?.lan.beacon(peer,address) }
        lan.radio.audio={ [weak self] in self?.talk.packet($0) }
        talk.interrupted={[weak self] in self?.disable()}
        talk.failed={[weak self] call in
            self?.mesh.failTransmission(id:call)
            self?.voiceMessage="Передача остановлена. Проверьте Wi-Fi и микрофон"
        }
        talk.heard={[weak self] peer,call,multi in self?.mesh.audioArrived(peer:peer,id:call,multicast:multi)}
        if mesh.accepted() {mesh.setVoiceAvailable(value:UIApplication.shared.applicationState == .active);startNetwork()}
    }
    private func configureCallbacks(_ link:RelayLink){
        link.directory = { [weak self] address,data,ids in
            guard let self else{return}
            if address==self.reportServer {self.finishRefresh()}
            self.mesh.cloudInput(server:address,defaultAddress:self.relaySetting,response:data)
            self.mesh.archived(ids:ids)
            let theme=self.mesh.deviceTheme()
            if !theme.isEmpty && UserDefaults.standard.bool(forKey:"light") != (theme=="light") {
                UserDefaults.standard.set(theme=="light",forKey:"light")
            }
        }
        link.changed={ [weak self] in self?.changed() }
        link.notify={ [weak self] text in self?.alert=text }
        link.message={ [weak self] server,peer,text,done in
            guard let self, self.mesh.archiveInput(server:server,defaultAddress:self.relaySetting,peer:peer,payload:text) else{return}
            self.reports.event("message.received",sample:true)
            self.disk.async{ if !self.writeFailed {DispatchQueue.main.async{done()}} }
        }
    }
    func token()->String{randomToken()}
    func now()->Int64{Int64(Date().timeIntervalSince1970*1000)}
    func sign(text:String)->String{identity.sign(text)}
    func verify(who:String,text:String,signature:String)->Bool{identity.verify(who,text,signature)}
    func output(peer: String, payload: String) {
        lan.send(peer,payload,fallback:{})
    }
    private var writeFailed=false
    func persist(value:String){
        nextSync = .distantPast
        disk.async{[weak self] in
            do{try self?.vault.save(value);self?.writeFailed=false}
            catch{self?.writeFailed=true;DispatchQueue.main.async{ self?.alert="Не удалось сохранить проект" }}
        }
    }
    func voice(peer:String,action:String,data:String){
        switch action {case "timeout":reports.event("ptt.timeout");case "rx":reports.event("ptt.received");case "stop":reports.event("ptt.stop");default:break}
        if action=="timeout" {voiceMessage="Нет подтверждения звука. Проверьте Wi-Fi";return}
        talk.use(peer,action,data)
        if action=="rx" && !lan.radio.multicast, let id=data.components(separatedBy:"|").first {
            mesh.needDirect(peer:peer,id:id)
        }
    }
    var ownerName: String { mesh.current()?.member(id: me)?.name ?? mesh.display() }

    func startNetwork() {
        guard heartbeat == nil else { return }
        netStarted = Date()
        lan.start()
        let timer = Timer(timeInterval: 0.4, repeats: true) { [weak self] _ in self?.refreshRoutes() }
        RunLoop.main.add(timer, forMode: .common)
        heartbeat = timer
        refreshRoutes()
    }

    func setForeground(_ visible: Bool) {
        foreground = visible
        reports.event(visible ? "screen.foreground" : "screen.background")
        guard mesh.accepted() else{return}
        if !visible {mesh.releaseVoice();if mesh.hasWork(){StatusBackground.schedule()}}
        mesh.setVoiceAvailable(value:visible || projectCall.active || mesh.latched())
        if visible {lan.retryDiscovery();probeAt = .distantPast;nextStatus = .distantPast;relay.sync();refreshRoutes()}
        updateCall()
        update &+= 1
    }

    private func localPresence(_ peer: String, _ up: Bool) {
        reports.event(up ? "peer.online" : "peer.offline",sample:true)
        if up {localPeers.insert(peer);mesh.online(id:peer)}
        else {localPeers.remove(peer);mesh.offline(id:peer)}
    }

    private func refreshRoutes() {
        guard mesh.accepted() else { return }
        let now = Date()
        let wait = mesh.waitingForJoin()
        if let wait, wait.ticket != joinAttempt {
            joinAttempt = wait.ticket
            waitStarted = now
            nextStatus = .distantPast
            probeAt = .distantPast
        }
        if let wait, !wait.lan.isEmpty, now>=probeAt, let admin = wait.admins.first, !lan.hasRoute(admin) {
            probeAt = now.addingTimeInterval(wait.delivered ? 60 : 10)
            lan.rememberInvite(admin, wait.lan)
        }
        if wait == nil { _ = mesh.bindServer(fallback:relaySetting) }
        let address = mesh.pendingServer(defaultAddress:relaySetting)
        let started = wait == nil ? netStarted : waitStarted
        mesh.voiceTick()
        if now>=nextSync {
            reportContext()
            nextSync=now.addingTimeInterval(1.8)
            lan.networkChanged(lan.inviteAddress(),mesh.contactIds())
            let use=now.timeIntervalSince(started)>=1 && (mesh.hasWork() || reports.enabled(address)) && RelayAddressKt.currentProtocol(server:address)
            let other=use ? Set(mesh.statusServers(defaultAddress:relaySetting)).subtracting([address]) : Set<String>()
            for old in Set(secondary.keys).subtracting(other){
                secondary.removeValue(forKey:old)?.tick(origin:"",state:"{}",jobs:[],files:[])
            }
            if use{
                tick(relay,address)
                for origin in other{
                    let link=secondary[origin] ?? RelayLink(identity,vault)
                    if secondary[origin]==nil{secondary[origin]=link;configureCallbacks(link)}
                    tick(link,origin)
                }
            }else{relay.tick(origin:"",state:"{}",jobs:[],files:[])}
        }
        if now>=nextStatus{
            nextStatus=now.addingTimeInterval(60)
            if !lan.permissionDenied {lan.retryDiscovery()}
            for route in mesh.adminRoutes(){lan.probeAdmin(route.admin,route.address)}
            mesh.refreshStatus()
            changed()
        }
    }

    private func tick(_ link:RelayLink,_ origin:String){
        link.tick(origin:origin,state:mesh.cloudState(server:origin,defaultAddress:relaySetting),
            jobs:mesh.outbox(server:origin,defaultAddress:relaySetting),files:mesh.attachments(server:origin,defaultAddress:relaySetting))
    }
    func refreshStatuses(){
        nextStatus = .distantPast;nextSync = .distantPast;probeAt = .distantPast
        lan.retryDiscovery();relay.sync();secondary.values.forEach{$0.sync()};refreshRoutes()
    }
    @MainActor func pullStatuses() async {
        await withCheckedContinuation { continuation in
            finishRefresh()
            refreshID &+= 1
            let id=refreshID
            finishManual={continuation.resume()}
            refreshStatuses()
            DispatchQueue.main.asyncAfter(deadline:.now()+7){[weak self] in
                if self?.refreshID==id {self?.finishRefresh()}
            }
        }
    }
    @MainActor func backgroundStatuses() async -> Bool {
        guard mesh.accepted(),mesh.hasWork(),!Task.isCancelled else{return false}
        StatusBackground.schedule()
        startNetwork()
        await pullStatuses()
        return !Task.isCancelled && (relay.connected || !localPeers.isEmpty)
    }
    private func finishRefresh(){let done=finishManual;finishManual=nil;done?()}
    func sendReportsNow(){
        guard reports.enabled(reportServer) else{return}
        lan.snapshot();reports.retryNow(reportServer);refreshStatuses()
    }
    private func updateCall(){
        let room=mesh.current()
        let members=room?.members() ?? []
        let peer=members.contains { $0.id != me && mesh.isOnline(peer:$0.id) }
        projectCall.update(room:backgroundVoice ? room?.id : nil,title:room?.title ?? "Говорун",hasPeer:peer,visible:foreground)
    }
    func setBackgroundVoice(_ value:Bool){
        backgroundVoice=value;UserDefaults.standard.set(value,forKey:"projectBackgroundVoice")
        projectCall.retry();updateCall()
    }
    func leaveProject(){disable();projectCall.leaveLocally();selectTarget("");mesh.home();screen=""}

    func setRelay(_ value: String) -> Bool {
        let address = value.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty ? RelayAddressKt.defaultServer() : RelayAddressKt.serverInvite(value:value)
        if !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && address.isEmpty { return false }
        relaySetting = address
        UserDefaults.standard.set(address, forKey: "relayAddress")
        refreshRoutes()
        return true
    }

    var reports:DeviceReports{DeviceReports.shared}
    var reportServer:String{mesh.pendingServer(defaultAddress:relaySetting)}
    func reportContext(){
        let linked=mesh.linkedRelay()
        let room=(mesh.waitingForJoin()==nil && (linked.isEmpty ? relaySetting : linked)==reportServer) ? mesh.current()?.id : nil
        reports.context(reportServer,room ?? "")
    }
    func reportToggle(_ on:Bool){
        relay.cancelReports();reportContext();reports.toggle(reportServer,on)
        if on {
            lan.snapshot()
            reports.event("peer.count",mesh.contactIds().count,localPeers.intersection(mesh.contactIds()).count)
            reports.event(relay.connected ? "relay.connected" : "relay.failed")
        }
        nextSync = .distantPast;refreshRoutes();changed()
    }
    func lockPtt(){guard !mesh.latched() else{return};mesh.lockVoice();if mesh.latched(){reports.event("ptt.lock")}}
    private func incoming(_ peer:String,_ payload:String) {
        if reports.enabled(reportServer),let object=(try? JSONSerialization.jsonObject(with:Data(payload.utf8))) as? [String:Any] {
            if object["type"] as? String=="note"{reports.event("message.received",sample:true)}
        }
        mesh.receive(peer:peer,payload:payload)
    }
    func diagnostics(_ result:@escaping (String)->Void) {
        let local=mesh.contactIds().filter{localPeers.contains($0)}.count
        let mode=lan.radio.multicast ? "групповая и адресная" : "адресная"
        result("Говорун 0.3.0-alpha04 · iOS\nЛокально · "+String(local)+"\nРассылка · "+mode+"\nСинхронизация · "+serverStatus)
    }
    var serverStatus: String {
        relay.connected ? "HTTPS · "+String(relay.latency)+" мс" : "Нет соединения с сервером"
    }
    func inviteUri() -> String {
        let inherited = mesh.linkedRelay()
        return mesh.inviteWithRoutes(lan: lan.inviteAddress(), relay: inherited.isEmpty ? relaySetting : inherited)
    }

    var connectionLabel:String { "Wi-Fi" }

    var joinStatus: String {
        guard let wait = mesh.waitingForJoin() else { return "" }
        if wait.delivered { return "Ждём подтверждения администратора" }
        if wait.stored { return "Заявка на сервере. Ждём решения администратора" }
        if Date().timeIntervalSince(waitStarted) < 1 { return "Ищем администратора в Wi-Fi…" }
        if mesh.linkedRelay().isEmpty && relaySetting.isEmpty {
            return "Администратор пока недоступен. Проверьте Wi-Fi на обоих телефонах."
        }
        return "Ищем администратора через интернет…"
    }

    func notificationKey(_ request: Join) -> String { request.room + ":" + request.key + ":" + request.ticket }

    var requestModal: Join? {
        let requests = mesh.joinRequests()
        return requests.first { notificationKey($0) == requestID } ??
            requests.first { !dismissed.contains(notificationKey($0)) }
    }

    func dismissRequest(_ request: Join) {
        dismissed.insert(notificationKey(request))
        requestID = ""
        changed()
    }

    func requestNotifications() {
        guard !UserDefaults.standard.bool(forKey: "noticesRequested") else { return }
        UserDefaults.standard.set(true, forKey: "noticesRequested")
        notices.requestAuthorization(options: [.alert, .sound]) { [weak self] allowed, _ in
            if allowed { DispatchQueue.main.async { self?.updateNotifications() } }
        }
    }

    private func updateNotifications() {
        let requests = mesh.joinRequests()
        let pending = Set(requests.map(notificationKey))
        let reviewed = Array(notified.subtracting(pending))
        notices.removeDeliveredNotifications(withIdentifiers: reviewed)
        notices.removePendingNotificationRequests(withIdentifiers: reviewed)
        notified.subtract(reviewed)
        for request in requests {
            let key = notificationKey(request)
            guard notified.insert(key).inserted else { continue }
            let content = UNMutableNotificationContent()
            content.title = "Новая заявка в «Говоруне»"
            content.body = request.name + " · " + mesh.projectTitle(id: request.room)
            content.sound = .default
            notices.add(UNNotificationRequest(identifier: key, content: content, trigger: nil)) { [weak self] error in
                if error != nil { DispatchQueue.main.async { self?.notified.remove(key) } }
            }
        }
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler([.banner, .list, .sound])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        DispatchQueue.main.async {
            self.requestID = response.notification.request.identifier
            completionHandler()
        }
    }

    func changed() {
        let project = mesh.current()?.id
        if shownProject != project {
            shownProject = project
            reportContext()
            target = "";nextStatus = .distantPast;nextSync = .distantPast
        }
        updateCall()
        if !mesh.error().isEmpty { alert = mesh.error() }
        update &+= 1
        updateNotifications()
    }

    func go(_ next: String) {
        stop()
        reports.event("screen.open",["","help","journal","admin","deviceLogs","chat","invite","join","new","mix","member","matrix","requests"].firstIndex(of:next) ?? -1)
        screen = next
    }

    func selectTarget(_ value: String) {
        if value == target { return }
        stop()
        if !value.isEmpty {reports.event(value=="all" ? "selection.all" : (value.hasPrefix("g:") ? "selection.group" : "selection.person"),mesh.audience(t:value).count)}
        target = value
    }

    func stop() { mesh.stop() }
    func disable() { mesh.stopAll(); talk.disable() }

    func pressIntercom() -> Bool {
        if mesh.latched() { stop(); return false }
        reports.event("ptt.press",mesh.audience(t:target).count,localPeers.count)
        guard !mesh.audience(t: target).isEmpty else { return false }
        if projectCall.muted {voiceMessage="Микрофон выключен в системном звонке";return false}
        let audio = AVAudioSession.sharedInstance()
        if audio.recordPermission == .undetermined {
            audio.requestRecordPermission { [weak self] allowed in
                DispatchQueue.main.async {
                    self?.reports.event("mic.state",allowed ? 1 : 0)
                    self?.voiceMessage = allowed ? "" : "Разрешите микрофон в настройках iPhone"
                }
            }
            return false
        }
        guard audio.recordPermission == .granted else {
            voiceMessage = "Разрешите микрофон в настройках iPhone"
            return false
        }
        voiceMessage=""
        return mesh.pressVoice(target:target)
    }

    deinit { heartbeat?.invalidate();talk.disable() }

    func edit(_ op:String,_ key:String,_ value:String){
        if !mesh.edit(op:op,key:key,value:value){alert="Операция недоступна. Проверьте права и назначения."}
    }
    func attach(_ url:URL){
        let dest=target,room=mesh.current()?.id
        disk.async{
            let granted=url.startAccessingSecurityScopedResource()
            defer{if granted{url.stopAccessingSecurityScopedResource()}}
            do{
                let data=try Data(contentsOf:url,options:.mappedIfSafe)
                let hash=try self.vault.put(data)
                DispatchQueue.main.async{
                    guard self.target==dest,self.mesh.current()?.id==room else{return}
                    _ = self.mesh.chat(t:dest,text:url.lastPathComponent,hash:hash,size:Int64(data.count))
                }
            }catch{DispatchQueue.main.async{self.alert="Не удалось прочитать файл"}}
        }
    }
    func file(peer:String,id:String,action:String,data:String){
        if action=="send" {
            reports.event("file.transfer",sample:true)
            disk.async{
                guard let blob=try? self.vault.get(data) else{return}
                var index=0
                for i in stride(from:0,to:blob.count,by:49152){
                    let part=String(index)+":"+blob.subdata(in:i..<min(i+49152,blob.count)).url
                    index+=1
                    DispatchQueue.main.async{self.mesh.respondFile(peer:peer,id:id,data:part)}
                    Thread.sleep(forTimeInterval:0.016)
                }
                DispatchQueue.main.async{self.mesh.respondFile(peer:peer,id:id,data:"end")}
            }
        }else{
            let f=data.components(separatedBy:"|")
            guard f.count==3,vault.valid(f[0]),let size=Int(f[1]),size>=0 else{return}
            if f[2]=="end"{
                let blob=receiving.removeValue(forKey:id) ?? Data()
                guard blob.count==size,Data(SHA256.hash(data:blob)).hex==f[0],(try? vault.put(blob))==f[0] else{alert="Не удалось проверить файл";return}
                alert="Файл получен";changed();return
            }
            let parts=f[2].components(separatedBy:":")
            guard parts.count==2,let num=Int(parts[0]),num>=0,num<Int.max/49152,let b=Data(url:parts[1]),b.count<=49152 else{return}
            if num==0{receiving[id]=Data()}
            guard let length=receiving[id]?.count,length==num*49152,length+b.count<=size else{receiving.removeValue(forKey:id);return}
            receiving[id]?.append(b)
        }
    }
}
