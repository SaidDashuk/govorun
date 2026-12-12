import Foundation
import Network
import CryptoKit
import Darwin
import GovorunCore

// DNS-SD resolution is shared with Android NsdManager. No WAN STUN servers.
final class LocalNet:NSObject,NetServiceDelegate {
    let radio:RadioSocket
    private let live=PresenceBook()
    private var ips=[String:String]()
    private var now:Int64 {Int64(ProcessInfo.processInfo.systemUptime*1000)}
    let crypto:Identity
    let io=DispatchQueue(label:"govorun.net")
    private var browser:NWBrowser?
    private var wifiMonitor:NWPathMonitor?
    private var defaultMonitor:NWPathMonitor?
    private(set) var tunnelHint=false
    // iOS does not expose the status of another provider's VPN to this app.
    private func observeDefaultRoute(){
        guard defaultMonitor==nil else{return}
        let monitor=NWPathMonitor()
        defaultMonitor=monitor
        monitor.pathUpdateHandler={ [weak self] path in
            guard let self else{return}
            let tunnel=path.availableInterfaces.contains { interface in
                interface.type == .other && ["utun","ipsec","ppp","tun"].contains {interface.name.hasPrefix($0)}
            }
            self.tunnelHint=path.status == .satisfied && tunnel && path.usesInterfaceType(.other)
            self.ready?()
        }
        monitor.start(queue:.main)
    }
    private var contacts=Set<String>()
    private var nextCachedProbe:Int64=0
    private(set) var wifiAvailable=false
    private(set) var searchReady=false
    private(set) var permissionDenied=false
    private var searchFailed=false
    private var unresolved=Set<String>()
    private let cache=UserDefaults.standard
    private var services=[String:NetService]()
    private var ids=[String:String]()
    private var peers=[String:NWEndpoint]()
    private var confirmed=Set<String>()
    private var address:String?
    private var listener:NWListener?
    private var ad:NetService?
    private struct Envelope {
        let payload: String
        let failure: () -> Void
    }
    private var waiting = [String: [Envelope]]()
    private var port: UInt16 = 0
    var ready: (() -> Void)?
    private var busy=Set<String>()
    var joined:((String,Bool)->Void)?
    var update:((String,String)->Void)?
    var problem:((String)->Void)?
    init(_ key:Identity){
        crypto=key
        radio=RadioSocket()
        super.init()
    }
    private var discoveryError=0
    func retryDiscovery(){
        guard wifiAvailable else{return}
        if listener==nil {start()}
        if port != 0 && (searchFailed || permissionDenied){
            browser?.cancel(); browser=nil
            ad?.stop()
            publish(Int32(port))
        }
        for name in unresolved {services[name]?.resolve(withTimeout:8)}
        unresolved.removeAll()
        nextCachedProbe=0
    }
    private func browse(){
        browser?.cancel()
        let params=NWParameters();params.requiredInterfaceType = .wifi
        let scan=NWBrowser(for:.bonjour(type:"_govorun._tcp",domain:"local."),using:params)
        browser=scan;searchFailed=false;searchReady=false
        scan.stateUpdateHandler={ [weak self,weak scan] state in
            guard let self, self.browser===scan else{return}
            switch state {
            case .ready:
                self.permissionDenied=false; self.searchReady=true;self.discoveryError=0;self.searchFailed=false
                DeviceReports.shared.event("nsd.discovery.ok")
            case .failed(let error), .waiting(let error):
                self.searchReady=false;self.searchFailed=true
                if case .dns(let code)=error {self.discoveryError=Int(code);self.permissionDenied=(code == -65570)}
                else {self.discoveryError = -1}
                DeviceReports.shared.event("nsd.discovery.failed",self.discoveryError,0,self.permissionDenied ? "permission":"io",sample:true)
            default:break
            }
            self.ready?()
        }
        scan.browseResultsChangedHandler={ [weak self,weak scan] results,_ in
            guard let self,self.browser===scan else{return}
            var visible=Set<String>()
            for result in results{
                guard case let .service(name,type,domain,_)=result.endpoint else{continue}
                visible.insert(name)
                if self.services[name]==nil {
                    let service=NetService(domain:domain,type:type.hasSuffix(".") ? type : type+".",name:name)
                    self.services[name]=service;service.delegate=self;service.resolve(withTimeout:8)
                    DeviceReports.shared.event("nsd.service.found",sample:true)
                }
            }
            for name in Set(self.services.keys).subtracting(visible){
                self.services.removeValue(forKey:name)?.stop()
                if let key=self.ids.removeValue(forKey:name),!self.ids.values.contains(key),!self.confirmed.contains(key){self.forget(key)}
            }
        }
        scan.start(queue:.main)
    }
    func netService(_ sender:NetService,didNotResolve errorDict:[String:NSNumber]){
        unresolved.insert(sender.name)
        DeviceReports.shared.event("nsd.resolve.failed",errorDict["NSNetServicesErrorCode"]?.intValue ?? -1,sample:true)
    }
    func snapshot(){
        DeviceReports.shared.event("network.state",wifiAddress()==nil ? 0 : 1,0)
        DeviceReports.shared.event("tcp.listen",port>0 ? 1 : 0)
        if discoveryError != 0 {DeviceReports.shared.event("nsd.discovery.failed",discoveryError)}
    }
    func start(reusePort:Bool=true){
        observeDefaultRoute()
        if wifiMonitor==nil{
            let watch=NWPathMonitor(requiredInterfaceType:.wifi)
            wifiMonitor=watch
            watch.pathUpdateHandler={ [weak self] path in
                guard let self else{return}
                self.wifiAvailable=path.status == .satisfied
                if path.unsatisfiedReason == .localNetworkDenied {self.permissionDenied=true}
                if self.wifiAvailable {self.retryDiscovery()}
                self.ready?()
            }
            watch.start(queue:.main)
        }
        guard listener==nil else{return}
        do{
            let params=NWParameters.tcp;params.requiredInterfaceType = .wifi
            let saved=UInt16(clamping:cache.integer(forKey:"verifiedListenerPort"))
            let preferred=reusePort && saved>=1024 ? NWEndpoint.Port(rawValue:saved) : nil
            let server=try NWListener(using:params,on:preferred ?? .any);listener=server
            server.newConnectionHandler={ [weak self] c in self?.accept(c) }
            server.stateUpdateHandler={ [weak self,weak server] state in
                if case .ready=state,let port=server?.port {
                    DispatchQueue.main.async{ guard let self,self.listener===server else{return};self.cache.set(Int(port.rawValue),forKey:"verifiedListenerPort");self.publish(Int32(port.rawValue)) }
                }
                if case .failed=state{DispatchQueue.main.async{
                    guard let self,self.listener===server else{return}
                    self.listener=nil;self.port=0
                    if preferred != nil {self.start(reusePort:false)}
                    else {DeviceReports.shared.event("network.open.failed",0,0,"io",sample:true);self.ready?()}
                }}
            }
            server.start(queue:io)
        }catch{problem?("Не удалось открыть локальную сеть")}
    }
    private func publish(_ port:Int32){
        self.port = UInt16(port)
        DeviceReports.shared.event("tcp.listen",1)
        DeviceReports.shared.event("nsd.discovery.start")
        let s=NetService(domain:"local.",type:"_govorun._tcp.",name:"Gov-"+String(randomToken().prefix(12)),port:port)
        s.delegate=self;s.setTXTRecord(NetService.data(fromTXTRecord:["k":Data(crypto.id.utf8)]));s.publish();ad=s
        browse()
        ready?()
    }
    func netServiceDidPublish(_ sender:NetService){DeviceReports.shared.event("nsd.publish.ok")}
    func netService(_ sender:NetService,didNotPublish errorDict:[String:NSNumber]){
        let code=errorDict["NSNetServicesErrorCode"]?.intValue ?? -1
        searchFailed=true
        if code == -65570 {permissionDenied=true}
        DeviceReports.shared.event("nsd.publish.failed",code,sample:true);ready?()
    }
    func netServiceDidResolveAddress(_ service:NetService){
        guard let data=service.txtRecordData(),let record=NetService.dictionary(fromTXTRecord:data)["k"],
              let key=String(data:record,encoding:.utf8),key.count==175,key != crypto.id,
              let host=service.hostName,service.port>0,service.port<65536,let p=NWEndpoint.Port(rawValue:UInt16(service.port)) else{return}
        DeviceReports.shared.event("nsd.resolve.ok",sample:true)
        ids[service.name]=key
        for addr in service.addresses ?? [] {
            let v=addr.withUnsafeBytes { bytes -> sockaddr_in? in
                guard bytes.count>=MemoryLayout<sockaddr_in>.size,bytes[1]==UInt8(AF_INET) else{return nil}
                return bytes.loadUnaligned(as:sockaddr_in.self)
            }
            if var ipv4=v?.sin_addr {
                var buf=[CChar](repeating:0,count:Int(INET_ADDRSTRLEN))
                if inet_ntop(AF_INET,&ipv4,&buf,socklen_t(INET_ADDRSTRLEN)) != nil {
                    rememberInvite(key,String(cString:buf)+":"+String(p.rawValue));return
                }
            }
        }
        candidate(key,.hostPort(host:.init(host),port:p))
    }
    private func receive(_ c:NWConnection,_ count:Int,_ done:@escaping(Data?)->Void){
        c.receive(minimumIncompleteLength:count,maximumLength:count){data,_,_,_ in
            guard let bytes=data, bytes.count==count else{done(nil);return}
            done(bytes)
        }
    }
    private func accept(_ c:NWConnection){
        c.start(queue:io)
        io.asyncAfter(deadline:.now()+12){c.cancel()}
        let token=Data((0..<16).map{_ in UInt8.random(in:0...255)})
        c.send(content:token,completion:.contentProcessed{[weak self] error in
            guard let self=self,error==nil else{c.cancel();return}
            self.receive(c,4){size in
                guard let size=size else{c.cancel();return}
                let n=size.reduce(0){$0*256+Int($1)}
                guard (204...8388608).contains(n)else{c.cancel();return}
                self.receive(c,n){body in
                    guard let body=body,let peer=String(data:body.prefix(175),encoding:.utf8),
                          let raw=try? self.crypto.decrypt(peer,Data(body.dropFirst(175))),raw.hasPrefix(token.url+"|")else{c.cancel();return}
                    let value=String(raw.dropFirst(token.url.count+1))
                    let returnPort = (try? JSONSerialization.jsonObject(with: Data(value.utf8)) as? [String: Any])?["returnPort"] as? Int
                    DispatchQueue.main.async {
                        if let number = returnPort, (1...65535).contains(number),
                           case let .hostPort(host, _) = c.endpoint, let remotePort = NWEndpoint.Port(rawValue: UInt16(number)) {
                            self.peers[peer] = .hostPort(host: host, port: remotePort)
                            let source=self.ipv4(host)
                            if let source {self.ips[peer]=source}
                            if self.contacts.contains(peer),let ip=source {
                                let hint=ip+":"+String(number)
                                let key="verifiedRoute."+peer
                                if self.cache.string(forKey:key) != hint {self.cache.set(hint,forKey:key)}
                            }
                            self.radio.setIP(peer,self.ips[peer])
                            DeviceReports.shared.event("tcp.verified",sample:true)
                            self.live.seen(peer:peer,now:self.now)
                            if self.confirmed.insert(peer).inserted {self.joined?(peer, true)}
                            if let fields = try? JSONSerialization.jsonObject(with:Data(value.utf8)) as? [String:Any],
                               fields["type"] as? String == "probe" {
                                self.send(peer,#"{"type":"pong","room":""}"#) {}
                                return
                            }
                        }
                        self.update?(peer, value)
                    }
                    c.send(content:Data([1]),completion:.contentProcessed{_ in c.cancel()})
                }
            }
        })
    }
    private func forget(_ key:String) {
        live.forget(peer:key);ips.removeValue(forKey:key)
        peers.removeValue(forKey:key)
        if confirmed.remove(key) != nil {joined?(key,false)}
    }
    func networkChanged(_ newAddress:String,_ contacts:[String]) {
        if address != nil && address != newAddress {Array(peers.keys).forEach{forget($0)}}
        if address != newAddress {DeviceReports.shared.event("network.changed",newAddress.isEmpty ? 0 : 1)}
        if address != newAddress{nextCachedProbe=0}
        address=newAddress
        self.contacts=Set(contacts)
        if !newAddress.isEmpty && now>=nextCachedProbe {
            nextCachedProbe=now+60_000
            for peer in contacts where !confirmed.contains(peer) && peers[peer]==nil {
                if let hint=cache.string(forKey:"verifiedRoute."+peer){rememberInvite(peer,hint)}
            }
        }
        for peer in live.expired(now:now){forget(peer)}
        for peer in live.probes(now:now){send(peer,#"{"type":"probe","room":""}"#){}}
        radio.update(newAddress,ips)
    }
    private func candidate(_ peer:String,_ endpoint:NWEndpoint) {
        if confirmed.contains(peer),peers[peer]==endpoint {return}
        if peers[peer] != endpoint {forget(peer)}
        DeviceReports.shared.event("tcp.probe",sample:true)
        peers[peer]=endpoint
        send(peer,#"{"type":"probe","room":""}"#) {}
    }
    func hasRoute(_ peer: String) -> Bool { confirmed.contains(peer) }

    private func wifiAddress() -> (address: in_addr, mask: in_addr)? {
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0 else { return nil }
        defer { freeifaddrs(list) }
        var entry = list
        while let pointer = entry {
            let interface = pointer.pointee
            entry = interface.ifa_next
            guard String(cString: interface.ifa_name) == "en0",
                  let address = interface.ifa_addr, let mask = interface.ifa_netmask,
                  Int32(address.pointee.sa_family) == AF_INET else { continue }
            return (
                address.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr },
                mask.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr }
            )
        }
        return nil
    }

    func inviteAddress() -> String {
        guard port != 0, var address = wifiAddress()?.address else { return "" }
        var buffer = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
        guard inet_ntop(AF_INET, &address, &buffer, socklen_t(INET_ADDRSTRLEN)) != nil else { return "" }
        return String(cString: buffer) + ":" + String(port)
    }

    private func ipv4(_ host:NWEndpoint.Host)->String? {
        switch host {
        case .ipv4(let address): return address.rawValue.map{String($0)}.joined(separator:".")
        case .ipv6(let address):
            let bytes=Array(address.rawValue)
            guard bytes.count==16,bytes.prefix(10).allSatisfy({$0==0}),bytes[10]==255,bytes[11]==255 else{return nil}
            return bytes.suffix(4).map{String($0)}.joined(separator:".")
        default:return nil
        }
    }
    func probeAdmin(_ peer:String,_ hint:String){if peers[peer]==nil{rememberInvite(peer,hint)}}
    func rememberInvite(_ peer: String, _ hint: String) {
        guard let wifi = wifiAddress() else { return }
        let parts = hint.split(separator: ":")
        guard parts.count == 2, let number = UInt16(parts[1]), number > 0,
              let endpointPort = NWEndpoint.Port(rawValue: number) else { return }
        var address = in_addr()
        let host = String(parts[0])
        guard inet_pton(AF_INET, host, &address) == 1, let ipv4 = IPv4Address(host),
              (address.s_addr & wifi.mask.s_addr) == (wifi.address.s_addr & wifi.mask.s_addr) else { return }
        let ip = UInt32(bigEndian: address.s_addr)
        let privateAddress = ip >> 24 == 10 || ip >> 20 == 0xac1 || ip >> 16 == 0xc0a8 || ip >> 16 == 0xa9fe
        guard privateAddress else { return }
        candidate(peer,.hostPort(host:.ipv4(ipv4),port:endpointPort))
        ips[peer]=host
    }

    @discardableResult
    func send(_ peer: String, _ text: String, fallback: @escaping () -> Void) -> Bool {
        guard let endpoint = peers[peer] else { return false }
        var fields = (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any] ?? [:]
        fields["returnPort"] = Int(port)
        guard let data = try? JSONSerialization.data(withJSONObject: fields),
              let payload = String(data: data, encoding: .utf8) else { return false }
        io.async {
            self.waiting[peer, default: []].append(Envelope(payload: payload, failure: fallback))
            self.next(peer, endpoint)
        }
        return true
    }
    private func next(_ peer:String,_ endpoint:NWEndpoint){
        guard !busy.contains(peer),waiting[peer]?.isEmpty==false,let frame=waiting[peer]?.removeFirst() else{return}
        busy.insert(peer)
        let params=NWParameters.tcp;params.requiredInterfaceType = .wifi
        let c=NWConnection(to:endpoint,using:params)
        var finished=false
        func done(_ ok:Bool){
            if finished{return};finished=true;c.cancel()
            self.busy.remove(peer)
            if !ok {
                let remaining = self.waiting.removeValue(forKey: peer) ?? []
                DispatchQueue.main.async {
                    DeviceReports.shared.event("tcp.connect.failed",0,0,"unreachable",sample:true)
                    if self.peers[peer] == endpoint && !self.confirmed.contains(peer) {
                        self.forget(peer)
                    }
                    frame.failure()
                    remaining.forEach { $0.failure() }
                }
            } else { self.next(peer,endpoint) }
        }
        c.start(queue:io)
        io.asyncAfter(deadline:.now()+4){done(false)}
        receive(c,16){token in
            guard let token=token,let encrypted=try? self.crypto.encrypt(peer,token.url+"|"+frame.payload) else{done(false);return}
            let body=Data(self.crypto.id.utf8)+encrypted
            var n=UInt32(body.count).bigEndian
            let packet=withUnsafeBytes(of:&n){Data($0)}+body
            c.send(content:packet,completion:.contentProcessed{error in
                if error != nil {done(false);return}
                self.receive(c,1){ack in done(ack==Data([1]))}
            })
        }
    }
}
