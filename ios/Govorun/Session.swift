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
    private let notices = UNUserNotificationCenter.current()
    private var notified = Set<String>()
    private var dismissed = Set<String>()
    private var localPeers = Set<String>()
    private var relayPeers = Set<String>()
    private var recentRelayPeers = [String: Date]()
    private var heartbeat: Timer?
    private var netStarted = Date()
    private var waitStarted = Date()
    private var joinAttempt = ""
    private var probeAt = Date.distantPast
    private let media = MediaRoom()
    private var mediaGrant: MediaConfig?
    private var retryAt = Date.distantPast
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
        relay = RelayLink(k)
        super.init()
        shownProject = mesh.current()?.id
        notices.delegate = self
        lan.joined = { [weak self] peer, up in self?.localPresence(peer, up) }
        lan.ready = { [weak self] in self?.changed() }
        lan.update = { [weak self] peer, value in self?.mesh.receive(peer: peer, payload: value) }
        relay.directory = { [weak self] address, data, hints in
            guard let self else {return}
            self.mesh.cloudInput(server:address,defaultAddress:self.relaySetting,response:data)
            for (peer,hint) in hints where self.mesh.contactIds().contains(peer) {self.lan.rememberInvite(peer,hint)}
        }
        relay.media = { [weak self] grant in self?.mediaGrant=grant; self?.changed() }
        media.failed = { [weak self] in self?.stop(); self?.voiceMessage="Связь прервалась. Повторите передачу" }
        relay.presence = { [weak self] peers in self?.updateRemote(peers) }
        relay.receive = { [weak self] peer, payload in
            guard let self else { return }
            if !self.localPeers.contains(peer) {
                self.recentRelayPeers[peer] = Date().addingTimeInterval(12)
                self.mesh.online(id: peer)
            }
            self.mesh.receive(peer: peer, payload: payload)
        }
        talk.iceFor = { [weak self] peer in
            guard let self, !self.lan.hasRoute(peer) else { return [] }
            return self.relay.iceServers
        }
        lan.problem={[weak self] error in self?.alert=error}
        talk.interrupted={[weak self] in self?.disable()}
        talk.refresh={[weak self] in self?.changed()}
        talk.signal={[weak self] peer,call,action,sdp in self?.mesh.signal(peer:peer,call:call,action:action,sdp:sdp)}
        talk.failed={[weak self] peer,call in self?.mesh.failVoice(peer:peer,call:call)}
        if mesh.accepted() { startNetwork() }
    }
    func token()->String{randomToken()}
    func now()->Int64{Int64(Date().timeIntervalSince1970*1000)}
    func sign(text:String)->String{identity.sign(text)}
    func verify(who:String,text:String,signature:String)->Bool{identity.verify(who,text,signature)}
    func output(peer: String, payload: String) {
        if !lan.send(peer, payload, fallback: { [weak self] in self?.relay.send(peer, payload) }) {
            relay.send(peer, payload)
        }
    }
    func persist(value:String){
        disk.async{[weak self] in
            do{try self?.vault.save(value)}
            catch{DispatchQueue.main.async{ self?.alert="Не удалось сохранить проект" }}
        }
    }
    func voice(peer:String,action:String,data:String){
        if action.hasPrefix("sfu") {media.action(me,peer,action,data)} else {talk.use(peer,action,data)}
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
        if !visible { stop() } else { refreshRoutes() }
    }

    private func localPresence(_ peer: String, _ up: Bool) {
        let wasLocal = localPeers.contains(peer)
        if up { localPeers.insert(peer) } else { localPeers.remove(peer) }
        let remote = relayPeers.contains(peer) || recentRelayPeers[peer] != nil
        if up || remote {
            mesh.online(id: peer)
            if wasLocal != up && remote { mesh.routeChanged(peer: peer) }
        } else { mesh.offline(id: peer) }
    }

    private func updateRemote(_ peers: Set<String>) {
        let previous = relayPeers
        relayPeers = peers
        for peer in peers.union(previous) where !localPeers.contains(peer) {
            if peers.contains(peer) || recentRelayPeers[peer] != nil {
                mesh.online(id: peer)
            } else { mesh.offline(id: peer) }
        }
        changed()
    }

    private func refreshRoutes() {
        guard mesh.accepted() else { return }
        let now = Date()
        let wait = mesh.waitingForJoin()
        if let wait, wait.ticket != joinAttempt {
            joinAttempt = wait.ticket
            waitStarted = now
            retryAt = .distantPast
            probeAt = .distantPast
        }
        if let wait, !wait.lan.isEmpty, now>=probeAt, !wait.delivered, let admin = wait.admins.first {
            probeAt = now.addingTimeInterval(3)
            lan.rememberInvite(admin, wait.lan)
        }
        if wait == nil { _ = mesh.bindServer(fallback:relaySetting) }
        let address = mesh.pendingServer(defaultAddress:relaySetting)
        let started = wait == nil ? netStarted : waitStarted
        let peers=mesh.contactIds()
        let contacts = peers.filter { !localPeers.contains($0) }
        let addr=lan.inviteAddress()
        lan.networkChanged(addr)
        let use = now.timeIntervalSince(started) >= 1 && mesh.hasWork() && (wait?.delivered != true || wait?.stored == true)
        let state = use && RelayAddressKt.currentProtocol(server:address) ? mesh.cloudState(server:address,defaultAddress:relaySetting) : "{}"
        relay.tick(origin:use ? address : "",peers:contacts,state:state,lan:addr)
        media.configure(mediaGrant,mesh.current()?.id ?? "",use && wait==nil && contacts.contains {relayPeers.contains($0)})
        mesh.mediaPeers(ready:media.participants(peers),remote:contacts)
        for peer in recentRelayPeers.filter({ $0.value <= now }).map(\.key) {
            recentRelayPeers.removeValue(forKey: peer)
            if !localPeers.contains(peer) && !relayPeers.contains(peer) { mesh.offline(id: peer) }
        }
        if let wait, now >= retryAt {
            retryAt = now.addingTimeInterval(wait.delivered ? 12 : 3)
            mesh.retryJoin()
            changed()
        }
        if foreground && screen.isEmpty { mesh.prepareVoice(target: target) }
    }

    func setRelay(_ value: String) -> Bool {
        let address = value.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty ? RelayAddressKt.defaultServer() : RelayAddressKt.serverInvite(value:value)
        if !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && address.isEmpty { return false }
        relaySetting = address
        UserDefaults.standard.set(address, forKey: "relayAddress")
        refreshRoutes()
        return true
    }

    func diagnostics(_ result:@escaping (String)->Void) {
        let peers=mesh.contactIds()
        let local=peers.filter{localPeers.contains($0)}.count
        let remote=peers.filter{relayPeers.contains($0) && !localPeers.contains($0)}.count
        let tracks=media.participants(peers).count
        let turn=relay.iceServers.isEmpty ? "нет параметров" : "получены параметры"
        let text="Говорун 0.2.0-alpha01 · iOS\n"+serverStatus+"\nWi-Fi · \(local)   Через сервер · \(remote)\nМедиасервер · \(tracks)   TURN · "+turn
        result(text+"\nНет статистики входящего звука")
        let (a,b)=media.incomingStats()
        talk.incomingStats { p,l in
            let total=a+b+p+l
            if total>0 {
                let pct=String(format:"%.2f",100.0*Double(b+l)/Double(total))
                result(text+"\nПринято · \(p+a)   Потеряно · \(b+l) (\(pct)%)")
            }
        }
    }
    var serverStatus: String {
        guard relay.connected else {return "Нет соединения с сервером"}
        return (relay.pushed ? "События онлайн" : "HTTPS")+" · "+String(relay.latency)+" мс"
    }
    func inviteUri() -> String {
        let inherited = mesh.linkedRelay()
        return mesh.inviteWithRoutes(lan: lan.inviteAddress(), relay: inherited.isEmpty ? relaySetting : inherited)
    }

    var connectionLabel: String { mesh.audience(t: target).contains { !localPeers.contains($0) } ? "Интернет" : "Wi-Fi" }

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
            target = ""
        }
        if !mesh.error().isEmpty { alert = mesh.error() }
        update &+= 1
        updateNotifications()
    }

    func go(_ next: String) {
        stop()
        screen = next
        mesh.prepareVoice(target: next.isEmpty && foreground ? target : "")
    }

    func selectTarget(_ value: String) {
        if value == target { return }
        stop()
        target = value
        mesh.prepareVoice(target: foreground && screen.isEmpty ? value : "")
    }

    func stop() { mesh.stop() }
    func disable() { mesh.stopAll(); talk.disable() }

    func pressIntercom() -> Bool {
        if mesh.latched() { stop(); return false }
        guard !mesh.audience(t: target).isEmpty else { return false }
        let audio = AVAudioSession.sharedInstance()
        if audio.recordPermission == .undetermined {
            audio.requestRecordPermission { [weak self] allowed in
                DispatchQueue.main.async {
                    self?.voiceMessage = allowed ? "" : "Разрешите микрофон в настройках iPhone"
                }
            }
            return false
        }
        guard audio.recordPermission == .granted else {
            voiceMessage = "Разрешите микрофон в настройках iPhone"
            return false
        }
        do {
            try talk.enable()
            voiceMessage = ""
            return mesh.pressVoice(target: target)
        } catch {
            voiceMessage = "Микрофон сейчас недоступен"
            return false
        }
    }

    deinit { heartbeat?.invalidate();media.leave() }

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
