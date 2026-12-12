import Foundation
import CryptoKit
import Security
import Network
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
    private var reportTask:Task<Void,Never>?
    private struct ResponseError:Error {let status:Int}
    private var token = ""
    private let vault:Vault
    private var queued=[String]()
    private var nextFiles=Date.distantPast
    private var manual=false
    private var fileTask:Task<Void,Never>?
    private(set) var latency=0
    var connected:Bool{wire.connected}
    var changed:(()->Void)?
    var directory:((String,String,[String])->Void)?
    var message:((String,String,String,@escaping ()->Void)->Void)?
    var notify:((String)->Void)?
    private var now:Int64{Int64(Date().timeIntervalSince1970*1000)}
    init(_ identity:Identity,_ vault:Vault){self.identity=identity;self.vault=vault}
    func filesNow(){manual=true;sync()}
    func tick(origin address:String,state:String,jobs:[ArchiveJob],files:[Note],fast:Bool=false){
        if address != wire.address {
            cancelReports()
            http?.invalidateAndCancel()
            fileTask?.cancel();fileTask=nil
            wire=RelayWire(address:address);token="";queued=[];nextFiles = .distantPast
            let config=URLSessionConfiguration.ephemeral
            config.timeoutIntervalForResource=14
            config.httpShouldSetCookies=false
            http=URLSession(configuration:config,delegate:TransportSecurity(address,wire.pin),delegateQueue:nil)
            changed?()
        }
        guard !busy,!address.isEmpty else{return}
        wire.idlePollMs = fast ? 1600 : 60000
        if jobs.map({$0.id}) != queued {
            wire.resetPending()
            queued=jobs.map{$0.id}
            for job in jobs {
                guard let data=try? identity.encrypt(job.peer,"archive/3|"+job.id+"|"+job.payload) else{continue}
                _=wire.enqueue(peer:job.peer,id:job.id,payload:job.payload,encrypted:data.url,at:now)
            }
        }
        guard wire.due(now:now,state:state,lan:"") else {
            if reportTask==nil,let batch=DeviceReports.shared.batch(address) {
                reportTask=Task { @MainActor [weak self,wire] in await self?.upload(wire,batch) }
            }
            return
        }
        busy=true
        Task { @MainActor [weak self,wire] in await self?.exchange(wire,state,files) }
    }
    @MainActor private func exchange(_ link:RelayWire,_ state:String,_ files:[Note]) async {
        defer {busy=false}
        do {
            guard wire === link else {return}
            try await authenticate(link)
            let started = now
            let raw = try await post(link,"exchange",link.request(now:started,state:state,lan:"",peers:[]),token)
            latency = Int(now - started)
            guard wire === link else {return}
            guard let reply=link.complete(raw:raw,now:now,pushed:false) else{throw Fault.invalid}
            if DeviceReports.shared.enabled(link.address){DeviceReports.shared.event("relay.exchange",sample:true)}
            directory?(link.address,link.directoryReply(raw:raw),reply.accepted)
            changed?()
            for frame in reply.receive {
                let prefix="archive/3|"+frame.id+"|"
                guard let data=Data(url:frame.body),let plain=try? identity.decrypt(frame.from,data),plain.hasPrefix(prefix)
                    else{link.acknowledge(id:frame.id);continue}
                message?(link.address,frame.from,String(plain.dropFirst(prefix.count))){link.acknowledge(id:frame.id)}
            }
            if fileTask==nil && (manual || Date()>=nextFiles) {
                let allow=manual
                manual=false;nextFiles=Date().addingTimeInterval(30)
                fileTask=Task { @MainActor [weak self] in
                    guard let self else{return}
                    var errors=0
                    for note in files {
                        if Task.isCancelled || self.wire !== link || errors>=3 {break}
                        let mine=note.author==self.identity.id
                        let marker=(mine ? "uploaded-" : "downloaded-")+note.id
                        if UserDefaults.standard.bool(forKey:marker) && (mine || !allow) { continue }
                        if mine != self.vault.has(note.fileHash){continue}
                        do {
                            try await self.transfer(link,note,mine,allow)
                            UserDefaults.standard.set(true,forKey:marker)
                            self.changed?()
                        } catch {errors+=1;DeviceReports.shared.event("relay.file.failed",sample:true)}
                    }
                    if self.wire===link {
                        self.fileTask=nil
                        if allow {self.notify?(errors==0 ? "Синхронизация файлов завершена" : "Часть файлов пока недоступна")}
                    }
                }
            }
        } catch {
            guard wire===link else{return}
            DeviceReports.shared.event("relay.failed",sample:true)
            link.failed(now:now);changed?()
        }
    }
    @MainActor private func authenticate(_ link:RelayWire) async throws {
        if token.isEmpty {
            let challenge = try await post(link,"open",link.open(id:identity.id,nonce:"",proof:""))
            guard let nonce = link.readField(raw:challenge,name:"nonce") else {throw Fault.invalid}
            let proof = identity.sign(link.challenge(nonce:nonce))
            let result = try await post(link,"open",link.open(id:identity.id,nonce:nonce,proof:proof))
            guard wire === link, let auth = link.readField(raw:result,name:"token") else {throw Fault.invalid}
            token = auth
        }
    }
    func cancelReports(){reportTask?.cancel();reportTask=nil}
    @MainActor private func upload(_ link:RelayWire,_ batch:DiagnosticBatch) async {
        let reports=DeviceReports.shared
        do {
            try Task.checkCancellation()
            try await authenticate(link)
            try Task.checkCancellation()
            guard link===wire,reports.enabled(link.address) else{throw Fault.invalid}
            let raw=try await post(link,"diagWrite",reports.body(batch),token)
            guard link.readField(raw:raw,name:"ack")==batch.receipt else{throw Fault.invalid}
            if !Task.isCancelled {reports.result(batch,true,200)}
        } catch {
            if !Task.isCancelled {reports.result(batch,false,(error as? ResponseError)?.status ?? -1)}
        }
        if !Task.isCancelled {reportTask=nil;changed?()}
    }
    @MainActor func readReports(_ origin:String,_ room:String,_ device:String) async throws -> [String:Any] {
        let link=wire
        guard origin==link.address else{throw Fault.invalid}
        try await authenticate(link)
        var req=["method":"diagRead","room":room]
        if !device.isEmpty {req["device"]=device}
        let raw=try await post(link,"diagRead",String(decoding:JSONSerialization.data(withJSONObject:req),as:UTF8.self),token)
        guard wire===link,let envelope=try JSONSerialization.jsonObject(with:Data(raw.utf8)) as? [String:Any],
              let data=envelope["data"] as? [String:Any] else{throw Fault.invalid}
        return data
    }
    @MainActor private func transfer(_ link:RelayWire,_ n:Note,_ mine:Bool,_ allow:Bool) async throws {
        guard n.size>=0,n.size<=128*1024*1024 else{throw Fault.invalid}
        let key=SymmetricKey(data:SHA256.hash(data:Data(n.fileSecret.utf8)))
        let step=196608,total=max(1,(Int(n.size)+196607)/196608)
        let store=vault
        let upload=try await Task.detached(priority:.utility){mine ? try store.get(n.fileHash) : Data()}.value
        var result=Data()
        let marker="offset-"+n.id
        for i in 0..<total {
            try Task.checkCancellation()
            if mine && i<UserDefaults.standard.integer(forKey:marker) {continue}
            var req:[String:Any]=["method":"part3","room":n.room,"sender":n.author,"file":n.id,"part":i,"total":total]
            let aad=Data((n.id+"|"+String(i)+"|"+String(total)).utf8)
            if mine {
                let chunk=upload.subdata(in:(i*step)..<min((i+1)*step,upload.count))
                guard let sealed=try AES.GCM.seal(chunk,using:key,authenticating:aad).combined else{throw Fault.invalid}
                req["body"]=sealed.url
            }
            let raw=try await post(link,"part3",String(decoding:JSONSerialization.data(withJSONObject:req),as:UTF8.self),token,allow)
            guard let body=try JSONSerialization.jsonObject(with:Data(raw.utf8)) as? [String:Any],
                let data=body["data"] as? [String:Any] else{throw Fault.invalid}
            if mine {
                guard data["stored"] as? Int==i else{throw Fault.invalid}
                UserDefaults.standard.set(i+1,forKey:marker)
            }else{
                guard data["total"] as? Int==total,let value=data["body"] as? String,let bytes=Data(url:value) else{throw Fault.invalid}
                let plain=try AES.GCM.open(AES.GCM.SealedBox(combined:bytes),using:key,authenticating:aad)
                guard plain.count==min(step,Int(n.size)-i*step) else{throw Fault.invalid}
                result.append(plain)
            }
        }
        if !mine {
            let blob=result
            try await Task.detached(priority:.utility) {
                guard Data(SHA256.hash(data:blob)).hex==n.fileHash else{throw Fault.invalid}
                _=try store.put(blob)
            }.value
        }
    }
    @MainActor private func post(_ link:RelayWire,_ method:String,_ body:String,_ token:String="",_ cellular:Bool=true) async throws -> String {
        guard link === wire,let http,let url = URL(string:link.url(method:method)) else {throw Fault.invalid}
        var request = URLRequest(url:url)
        request.allowsCellularAccess=cellular
        request.httpMethod = "POST"
        request.setValue("application/json",forHTTPHeaderField:"Content-Type")
        if !token.isEmpty {request.setValue("Bearer "+token,forHTTPHeaderField:"Authorization")}
        request.httpBody = Data(body.utf8)
        let (data,response) = try await http.data(for:request)
        let status = (response as? HTTPURLResponse)?.statusCode
        if status==401 && link === wire {self.token=""}
        guard status==200 else{throw ResponseError(status:status ?? -1)}
        guard data.count<=12000000,let raw=String(data:data,encoding:.utf8) else {throw Fault.unavailable}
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
    deinit {reportTask?.cancel();fileTask?.cancel();http?.invalidateAndCancel()}
}
