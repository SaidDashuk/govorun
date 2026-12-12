import Foundation
import CryptoKit
import Darwin

final class RadioSocket {
    private let queue=DispatchQueue(label:"govorun.udp",qos:.userInteractive)
    private let identity:Identity
    private let group="239.255.71.83"
    private var fd:Int32 = -1
    private var source:DispatchSourceRead?
    private var next=Date.distantPast
    private var address=""
    private var peers=[String:String]()
    private var contacts=Set<String>()
    private var last=[String:String]()
    private var joinedGroup=false
    var multicast:Bool {queue.sync{joinedGroup}}
    func setIP(_ peer:String,_ ip:String?) {queue.async {self.peers[peer]=ip}}
    var announcement:((String,String)->Void)?
    var audio:((Data)->Void)?
    init(_ identity:Identity){self.identity=identity}
    func update(_ address:String,_ peers:[String:String],_ contacts:Set<String>) {
        queue.async {
            self.peers=peers;self.contacts=contacts
            if address != self.address {
                self.address=address;self.next = .distantPast;self.shutdown()
            }
            let fields=address.components(separatedBy:":")
            guard fields.count==2,Date()>=self.next else{return}
            self.next=Date().addingTimeInterval(Double.random(in:9...11))
            if self.fd<0 {
                var joined:Int32=0
                let socket=gv_open_wifi(fields[0],&joined)
                guard socket>=0 else{DispatchQueue.main.async{DeviceReports.shared.event("udp.join.failed",0,0,"socket",sample:true)};return}
                self.fd=socket;self.joinedGroup=joined != 0
                let mode=Int(joined)
                DispatchQueue.main.async{DeviceReports.shared.event("udp.ready",mode)}
                let reader=DispatchSource.makeReadSource(fileDescriptor:socket,queue:self.queue)
                reader.setEventHandler{[weak self] in self?.read(socket)}
                reader.setCancelHandler{Darwin.close(socket)}
                self.source=reader; reader.resume()
            }
            if self.joinedGroup {
                let msg="GV3|"+self.identity.id+"|"+fields[1]+"|"+randomToken()
                _=self.send(Data((msg+"|"+self.identity.sign(msg)).utf8),self.group)
            }
        }
    }
    private func read(_ socket:Int32){
        var raw=[UInt8](repeating:0,count:1500)
        var ip=[CChar](repeating:0,count:16)
        for _ in 0..<64 {
            guard fd==socket else{return}
            let n=gv_read_wifi(socket,&ip,&raw,1500)
            guard n>0 else{return}
            let data=Data(raw.prefix(Int(n)))
            if raw[0]==71 && n<550 {
                guard let text=String(data:data,encoding:.utf8) else{continue}
                let a=text.components(separatedBy:"|")
                guard a.count==5,a[0]=="GV3",contacts.contains(a[1]),last[a[1]] != a[3],
                      UInt16(a[2]) != nil,identity.verify(a[1],a.prefix(4).joined(separator:"|"),a[4]) else{continue}
                last[a[1]]=a[3]
                let addr=String(cString:ip)+":"+a[2]
                DispatchQueue.main.async{[weak self] in self?.announcement?(a[1],addr)}
            } else if raw[0]==3 || raw[0]==4 {audio?(data)}
        }
    }
    private func send(_ data:Data,_ address:String)->Bool {
        data.withUnsafeBytes { gv_send_wifi(fd,address,$0.baseAddress,Int32(data.count))==Int32(data.count) }
    }
    func transmit(_ bytes:Data,_ clients:Set<String>,_ fallback:Set<String>)->Bool {
        queue.sync {
            guard fd>=0 else{return false}
            let multi=clients.count>1 && joinedGroup && send(bytes,group)
            var ok=multi
            var single=bytes;single[0]=4
            for id in (multi ? fallback : clients) {
                if let ip=peers[id],send(single,ip){ok=true}
            }
            return ok
        }
    }
    private func shutdown(){ source?.cancel();source=nil;fd = -1;joinedGroup=false }
    deinit { shutdown() }
}
