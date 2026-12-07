import Foundation
import CryptoKit
import Security
import WebRTC
import GovorunCore

private final class TransportSecurity: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    let host: String?
    let pin: String
    init(_ address: String, _ pin: String) {
        host = URL(string: address)?.host
        self.pin = pin
    }
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        let space = challenge.protectionSpace
        guard space.authenticationMethod == NSURLAuthenticationMethodServerTrust,
              !pin.isEmpty, space.host == host else { return completionHandler(.performDefaultHandling, nil) }
        guard let trust = space.serverTrust,
              let certificates = SecTrustCopyCertificateChain(trust) as? [SecCertificate],
              let leaf = certificates.first,
              SHA256.hash(data: SecCertificateCopyData(leaf) as Data).map({String(format:"%02x",$0)}).joined() == pin,
              SecTrustSetAnchorCertificates(trust, [leaf] as CFArray) == errSecSuccess,
              SecTrustSetAnchorCertificatesOnly(trust, true) == errSecSuccess,
              SecTrustEvaluateWithError(trust, nil) else { return completionHandler(.cancelAuthenticationChallenge, nil) }
        completionHandler(.useCredential, URLCredential(trust: trust))
    }
}

final class RelayLink {
    private let identity: Identity
    private var http: URLSession?
    private var wire = RelayWire(address:"")
    private var busy = false
    private var token = ""
    private var socket: URLSessionWebSocketTask?
    private var gateway = ""
    private var pingAt = Date.distantPast
    private var lastPong = Date.distantPast
    private var reconnectAt = Date.distantPast
    private var failures = 0
    private(set) var pushed = false
    private(set) var latency = 0
    private(set) var online = Set<String>()
    var connected: Bool { wire.connected }
    private(set) var iceServers = [RTCIceServer]()
    var presence: ((Set<String>) -> Void)?
    var receive: ((String, String) -> Void)?
    var directory: ((String,String,[String:String]) -> Void)?
    var media: ((MediaConfig?) -> Void)?
    init(_ identity: Identity) { self.identity = identity }
    private var now: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    func send(_ peer: String, _ payload: String) {
        guard !wire.address.isEmpty else { return }
        let id = randomToken(), at = now
        guard let data = try? identity.encrypt(peer, "relay/1|" + id + "|" + String(at) + "|" + payload) else { return }
        _ = wire.enqueue(peer:peer,id:id,payload:payload,encrypted:data.url,at:at)
    }

    func tick(origin address: String, peers: [String], state: String, lan: String) {
        if address != wire.address {
            closeSocket(false)
            reconnectAt = .distantPast
            failures = 0
            http?.invalidateAndCancel()
            wire = RelayWire(address:address)
            let config = URLSessionConfiguration.ephemeral
            config.timeoutIntervalForRequest = 6
            config.timeoutIntervalForResource = 12
            config.httpShouldSetCookies = false
            http = URLSession(configuration:config, delegate:TransportSecurity(address,wire.pin),delegateQueue:nil)
            token = ""
            online = []
            iceServers = []
            presence?(online)
            media?(nil)
        }
        if let socket {
            if Date().timeIntervalSince(lastPong) > 45 { closeSocket(true) }
            else if Date() >= pingAt {
                pingAt = Date().addingTimeInterval(20)
                write(socket,"ping")
            }
        }
        guard !busy, wire.due(now:now,state:state,lan:lan) else { return }
        busy = true
        Task { @MainActor [weak self, wire] in
            await self?.exchange(wire,peers,state,lan)
        }
    }
    private func ice(_ info: IceConfig) {
        iceServers = info.urls.filter { $0.hasPrefix("stun:") || $0.hasPrefix("turn:") || $0.hasPrefix("turns:") }
            .prefix(8).map { RTCIceServer(urlStrings:[$0],username:info.user,credential:info.credential) }
    }
    private func closeSocket(_ failed: Bool) {
        socket?.cancel(with:.goingAway,reason:nil)
        socket = nil
        gateway = ""
        if failed {
            reconnectAt = Date().addingTimeInterval(Double(5 << min(failures,4)))
            failures += 1
            if pushed { wire.signal() }
        }
        pushed = false
    }
    private func write(_ current: URLSessionWebSocketTask, _ message: String) {
        current.send(.string(message)) { [weak self] error in
            if error != nil { DispatchQueue.main.async {
                if self?.socket === current { self?.closeSocket(true) }
            }}
        }
    }
    private func listen(_ current: URLSessionWebSocketTask) {
        current.receive { [weak self] result in
            DispatchQueue.main.async {
                guard let self, self.socket === current else { return }
                guard case .success(.string(let value)) = result else { self.closeSocket(true);return }
                self.lastPong = Date()
                if value == "sync" { self.wire.signal() }
                else if value != "pong", let info = self.wire.gateway(raw:value), info.ready {
                    self.pushed = true
                    self.failures = 0
                    self.ice(info.ice)
                    self.media?(info.media)
                }
                self.listen(current)
            }
        }
    }
    private func ticket(_ reply: RelayReply) {
        guard let url = URL(string:reply.gateway),url.scheme=="wss",!reply.ticket.isEmpty else {closeSocket(false);return}
        guard Date() >= reconnectAt else { return }
        if gateway != reply.gateway { closeSocket(false) }
        if socket == nil, let task = http?.webSocketTask(with:url) {
            gateway = reply.gateway
            socket = task
            lastPong = Date()
            pingAt = Date().addingTimeInterval(20)
            task.maximumMessageSize = 65536
            task.resume()
            listen(task)
        }
        if let socket { write(socket,reply.ticket) }
    }
    @MainActor private func exchange(_ link: RelayWire, _ peers:[String], _ state:String, _ lan:String) async {
        defer {busy=false}
        do {
            guard wire === link else {return}
            if token.isEmpty {
                let challenge = try await post(link,"open",link.open(id:identity.id,nonce:"",proof:""))
                guard let nonce = link.readField(raw:challenge,name:"nonce") else {throw Fault.invalid}
                let proof = identity.sign(link.challenge(nonce:nonce))
                let result = try await post(link,"open",link.open(id:identity.id,nonce:nonce,proof:proof))
                guard wire === link, let auth = link.readField(raw:result,name:"token") else {throw Fault.invalid}
                token = auth
            }
            let started = now
            let raw = try await post(link,"exchange",link.request(now:started,state:state,lan:lan,peers:peers),token)
            latency = Int(now - started)
            guard wire === link else {return}
            let up = connected
            guard let reply = link.complete(raw:raw,now:now,pushed:pushed) else {throw Fault.invalid}
            if link.modern {
                directory?(link.address,link.directoryReply(raw:raw),reply.hints)
                ticket(reply)
            } else { ice(reply.ice) }
            let routes = Set(reply.online)
            let changed = !up || routes != online
            online = routes
            if changed {presence?(online)}
            for frame in reply.receive {
                guard let blob = Data(url:frame.body),let decoded = try? identity.decrypt(frame.from,blob) else {continue}
                let fields = decoded.split(separator:"|",maxSplits:3,omittingEmptySubsequences:false)
                guard fields.count == 4,fields[0]=="relay/1",fields[1]==frame.id,
                      let sent = Int64(fields[2]), (now - 90000 ... now + 90000).contains(sent) else {continue}
                receive?(frame.from,String(fields[3]))
            }
        } catch {
            guard wire === link else {return}
            let up = connected
            link.failed(now:now)
            if up && !connected {online=[];presence?(online)}
        }
    }
    @MainActor private func post(_ link:RelayWire,_ method:String,_ body:String,_ token:String="") async throws -> String {
        guard link === wire,let http,let url = URL(string:link.url(method:method)) else {throw Fault.invalid}
        var request = URLRequest(url:url)
        request.httpMethod = "POST"
        request.setValue("application/json",forHTTPHeaderField:"Content-Type")
        if !token.isEmpty {request.setValue("Bearer "+token,forHTTPHeaderField:"Authorization")}
        request.httpBody = Data(body.utf8)
        let (data,response) = try await http.data(for:request)
        let status = (response as? HTTPURLResponse)?.statusCode
        if status==401 && link === wire {self.token=""}
        guard status==200,data.count<=12000000,let raw=String(data:data,encoding:.utf8) else {throw Fault.unavailable}
        return raw
    }
    func sync() {wire.signal()}
    @MainActor func test(_ address:String) async -> String {
        let test=RelayWire(address:address)
        guard test.modern,let url=URL(string:test.url(method:"")) else {return "Для проверки нужен полный адрес server.php"}
        let config=URLSessionConfiguration.ephemeral
        config.timeoutIntervalForResource=8
        let session=URLSession(configuration:config,delegate:TransportSecurity(address,test.pin),delegateQueue:nil)
        defer { session.invalidateAndCancel() }
        let start=now
        if let (data,response)=try? await session.data(from:url),data.count<=8192,
           (response as? HTTPURLResponse)?.statusCode==200,let raw=String(data:data,encoding:.utf8),
           test.readField(raw:raw,name:"status")=="ready" {
            return "Сервер доступен · "+String(now-start)+" мс"
        }
        return "Проверьте адрес, сеть и сертификат сервера"
    }
    deinit {socket?.cancel(with:.goingAway,reason:nil);http?.invalidateAndCancel()}
}
