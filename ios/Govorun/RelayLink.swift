import Foundation
import WebRTC

private final class NoRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

final class RelayLink {
    private struct Open: Codable { let id: String; var nonce: String?; var proof: String? }
    private struct Session: Codable { var nonce: String?; var token: String? }
    private struct Send: Codable { let id: String; let to: String; let body: String }
    private struct Receive: Codable { let id: String; let from: String; let body: String }
    private struct Exchange: Codable { let contacts: [String]; let send: [Send] }
    private struct Ice: Codable { let urls: [String]; let user: String; let credential: String }
    private struct Reply: Codable {
        let accepted: [String]
        let receive: [Receive]
        let online: [String]
        let ice: Ice
    }
    private struct Pending { let wire: Send; let at: Int64 }
    private let identity: Identity
    private let http: URLSession
    private var pending = [Pending]()
    private var recent = [String]()
    private var seen = Set<String>()
    private var token = ""
    private var origin = ""
    private var waiting = false
    private var failures = 0
    private var nextAttempt = Date.distantPast
    private(set) var online = Set<String>()
    private(set) var connected = false
    private(set) var iceServers = [RTCIceServer]()
    var presence: ((Set<String>) -> Void)?
    var receive: ((String, String) -> Void)?

    init(_ identity: Identity) {
        self.identity = identity
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 4
        config.timeoutIntervalForResource = 7
        http = URLSession(configuration: config, delegate: NoRedirects(), delegateQueue: nil)
    }

    func send(_ peer: String, _ payload: String) {
        guard !origin.isEmpty, pending.count < 256 else { return }
        let id = randomToken()
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        guard let data = try? identity.encrypt(peer, "relay/1|" + id + "|" + String(now) + "|" + payload) else { return }
        pending.append(Pending(wire: Send(id: id, to: peer, body: data.url), at: now))
    }

    func tick(origin address: String, peers: [String]) {
        if address != origin {
            if !origin.isEmpty { pending.removeAll() }
            origin = address
            token = ""
            connected = false
            online = []
            iceServers = []
            nextAttempt = .distantPast
            failures = 0
            presence?(online)
        }
        guard !origin.isEmpty, !waiting, Date() >= nextAttempt else { return }
        waiting = true
        Task { @MainActor [weak self] in
            await self?.exchange(address, peers: Array(peers.prefix(256)))
        }
    }

    @MainActor private func exchange(_ address: String, peers: [String]) async {
        defer { waiting = false }
        do {
            guard origin == address else { return }
            if token.isEmpty {
                let open: Session = try await post(address, "open", Open(id: identity.id))
                guard let nonce = open.nonce else { throw Fault.invalid }
                let proof = identity.sign("govorun-relay/1:" + nonce)
                let session: Session = try await post(address, "open", Open(id: identity.id, nonce: nonce, proof: proof))
                guard let auth = session.token else { throw Fault.invalid }
                guard origin == address else { return }
                token = auth
            }
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            pending.removeAll { now - $0.at > 30000 }
            var send = [Send]()
            var size = 0
            for item in pending.prefix(24) {
                size += item.wire.body.utf8.count + 300
                if size > 11500000 { break }
                send.append(item.wire)
            }
            let reply: Reply = try await post(address, "exchange", Exchange(contacts: peers, send: send), token: token)
            guard origin == address else { return }
            let accepted = Set(reply.accepted)
            pending.removeAll { accepted.contains($0.wire.id) }
            iceServers = reply.ice.urls.map { RTCIceServer(urlStrings: [$0], username: reply.ice.user,
                                                         credential: reply.ice.credential) }
            let routes = Set(reply.online)
            let changed = !connected || routes != online
            online = routes
            connected = true
            for frame in reply.receive {
                guard !seen.contains(frame.id), let blob = Data(url: frame.body),
                      let decoded = try? identity.decrypt(frame.from, blob) else { continue }
                let fields = decoded.split(separator: "|", maxSplits: 3, omittingEmptySubsequences: false)
                guard fields.count == 4, fields[0] == "relay/1", fields[1] == frame.id,
                      let sent = Int64(fields[2]), (now - 90000 ... now + 90000).contains(sent) else { continue }
                seen.insert(frame.id)
                recent.append(frame.id)
                if recent.count > 4096 { seen.remove(recent.removeFirst()) }
                receive?(frame.from, String(fields[3]))
            }
            if changed { presence?(online) }
            failures = 0
        } catch {
            guard origin == address else { return }
            token = ""
            failures += 1
            nextAttempt = Date().addingTimeInterval(1.5 * Double(min(failures, 10)))
            if failures >= 2, connected {
                connected = false
                online = []
                presence?(online)
            }
        }
    }

    private func post<Body: Encodable, Reply: Decodable>(_ origin: String, _ method: String,
                                                        _ body: Body, token: String = "") async throws -> Reply {
        guard let url = URL(string: origin + "/v1/relay/" + method) else { throw Fault.invalid }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if !token.isEmpty { request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization") }
        request.httpBody = try JSONEncoder().encode(body)
        let (data, response) = try await http.data(for: request)
        guard (response as? HTTPURLResponse)?.statusCode == 200, data.count <= 12000000 else { throw Fault.unavailable }
        return try JSONDecoder().decode(Reply.self, from: data)
    }

    deinit { http.invalidateAndCancel() }
}
