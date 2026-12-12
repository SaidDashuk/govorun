import Foundation
import Darwin

final class RadioSocket {
    private let queue=DispatchQueue(label:"govorun.udp",qos:.userInteractive)
    private var fd:Int32 = -1
    private var source:DispatchSourceRead?
    private var next=Date.distantPast
    private var address=""
    private var peers=[String:String]()
    func setIP(_ peer:String,_ ip:String?) {queue.async {self.peers[peer]=ip}}
    var audio:((Data)->Void)?
    func update(_ address:String,_ peers:[String:String]) {
        queue.async {
            self.peers=peers
            if address != self.address {
                self.address=address;self.next = .distantPast;self.shutdown()
            }
            let fields=address.components(separatedBy:":")
            guard fields.count==2,self.fd<0,Date()>=self.next else{return}
            self.next=Date().addingTimeInterval(1)
            let socket=gv_open_wifi(fields[0])
            guard socket>=0 else{
                DispatchQueue.main.async{DeviceReports.shared.event("network.open.failed",2,0,"socket",sample:true)}
                return
            }
            self.fd=socket
            DispatchQueue.main.async{DeviceReports.shared.event("udp.ready",0)}
            let reader=DispatchSource.makeReadSource(fileDescriptor:socket,queue:self.queue)
            reader.setEventHandler{[weak self] in self?.read(socket)}
            reader.setCancelHandler{Darwin.close(socket)}
            self.source=reader; reader.resume()
        }
    }
    private func read(_ socket:Int32){
        var raw=[UInt8](repeating:0,count:1500)
        var ip=[CChar](repeating:0,count:16)
        for _ in 0..<64 {
            guard fd==socket else{return}
            let n=gv_read_wifi(socket,&ip,&raw,1500)
            guard n>0 else{return}
            if raw[0]==3 || raw[0]==4 {audio?(Data(raw.prefix(Int(n))))}
        }
    }
    private func send(_ data:Data,_ address:String)->Bool {
        data.withUnsafeBytes { gv_send_wifi(fd,address,$0.baseAddress,Int32(data.count))==Int32(data.count) }
    }
    func transmit(_ bytes:Data,_ clients:Set<String>)->Bool {
        queue.sync {
            guard fd>=0 else{return false}
            var ok=false
            for id in clients {
                if let ip=peers[id],send(bytes,ip){ok=true}
            }
            return ok
        }
    }
    private func shutdown(){ source?.cancel();source=nil;fd = -1 }
    deinit { shutdown() }
}
