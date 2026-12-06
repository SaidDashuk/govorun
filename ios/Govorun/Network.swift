import Foundation
import Network
import CryptoKit

// DNS-SD resolution is shared with Android NsdManager. No WAN STUN servers.
final class LocalNet:NSObject,NetServiceBrowserDelegate,NetServiceDelegate {
    let crypto:Identity
    let io=DispatchQueue(label:"govorun.net")
    private let browser=NetServiceBrowser()
    private var services=[String:NetService]()
    private var ids=[String:String]()
    private var peers=[String:NWEndpoint]()
    private var listener:NWListener?
    private var ad:NetService?
    private var waiting=[String:[String]]()
    private var busy=Set<String>()
    var joined:((String,Bool)->Void)?
    var update:((String,String)->Void)?
    var problem:((String)->Void)?
    init(_ key:Identity){crypto=key;super.init()}
    func start(){
        guard listener==nil else{return}
        do{
            let server=try NWListener(using:.tcp,on:.any);listener=server
            server.newConnectionHandler={ [weak self] c in self?.accept(c) }
            server.stateUpdateHandler={ [weak self,weak server] state in
                if case .ready=state,let port=server?.port {
                    DispatchQueue.main.async{ self?.publish(Int32(port.rawValue)) }
                }
                if case .failed=state{DispatchQueue.main.async{self?.problem?("Проверьте разрешение локальной сети")}}
            }
            server.start(queue:io)
        }catch{problem?("Не удалось открыть локальную сеть")}
    }
    private func publish(_ port:Int32){
        let s=NetService(domain:"local.",type:"_govorun._tcp.",name:"Gov-"+String(randomToken().prefix(12)),port:port)
        s.setTXTRecord(NetService.data(fromTXTRecord:["k":Data(crypto.id.utf8)]));s.publish();ad=s
        browser.delegate=self;browser.searchForServices(ofType:"_govorun._tcp.",inDomain:"local.")
    }
    func netServiceBrowser(_ browser:NetServiceBrowser,didFind service:NetService,moreComing:Bool){
        services[service.name]=service;service.delegate=self;service.resolve(withTimeout:8)
    }
    func netServiceBrowser(_ browser:NetServiceBrowser,didRemove service:NetService,moreComing:Bool){
        services.removeValue(forKey:service.name)?.stop()
        if let key=ids.removeValue(forKey:service.name),!ids.values.contains(key){peers.removeValue(forKey:key);joined?(key,false)}
    }
    func netServiceDidResolveAddress(_ service:NetService){
        guard let data=service.txtRecordData(),let record=NetService.dictionary(fromTXTRecord:data)["k"],
              let key=String(data:record,encoding:.utf8),key.count==175,key != crypto.id,
              let host=service.hostName,service.port>0,service.port<65536,let p=NWEndpoint.Port(rawValue:UInt16(service.port)) else{return}
        ids[service.name]=key;peers[key] = .hostPort(host:.init(host),port:p);joined?(key,true)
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
                    DispatchQueue.main.async{self.update?(peer,value)}
                    c.send(content:Data([1]),completion:.contentProcessed{_ in c.cancel()})
                }
            }
        })
    }
    func send(_ peer:String,_ text:String){
        guard let ep=peers[peer] else{return}
        io.async{self.waiting[peer,default:[]].append(text);self.next(peer,ep)}
    }
    private func next(_ peer:String,_ endpoint:NWEndpoint){
        guard !busy.contains(peer),waiting[peer]?.isEmpty==false,let text=waiting[peer]?.removeFirst() else{return}
        busy.insert(peer)
        let c=NWConnection(to:endpoint,using:.tcp)
        var finished=false
        func done(_ ok:Bool){
            if finished{return};finished=true;c.cancel()
            self.busy.remove(peer)
            if !ok {DispatchQueue.main.async{self.problem?("Нет подтверждения от участника. Проверьте сеть.")}}
            self.next(peer,endpoint)
        }
        c.start(queue:io)
        io.asyncAfter(deadline:.now()+12){done(false)}
        receive(c,16){token in
            guard let token=token,let encrypted=try? self.crypto.encrypt(peer,token.url+"|"+text) else{done(false);return}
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
