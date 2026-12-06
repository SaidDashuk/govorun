import Foundation
import SwiftUI
import CryptoKit
import GovorunCore
import AVFAudio

final class Session:ObservableObject,GovorunCore.Port {
    let identity:Identity
    let vault:Vault
    let lan:LocalNet
    let talk=Talk()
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
    @Published var latch=false
    @Published var focusID=""
    @Published var fileURL:URL?
    init()throws {
        let k=try Identity();identity=k;let v=try Vault(k.master);vault=v
        snapshot=try v.load();lan=LocalNet(k)
        lan.joined={[weak self] peer,up in
            if up{self?.mesh.online(id:peer)}else{self?.mesh.offline(id:peer)}
        }
        lan.update={[weak self] peer,value in self?.mesh.receive(peer:peer,payload:value)}
        lan.problem={[weak self] error in self?.alert=error}
        talk.interrupted={[weak self] in self?.disable()}
        talk.refresh={[weak self] in self?.changed()}
        talk.signal={[weak self] peer,call,action,sdp in self?.mesh.signal(peer:peer,call:call,action:action,sdp:sdp)}
        talk.failed={[weak self] peer,call in self?.mesh.failVoice(peer:peer,call:call)}
        if mesh.accepted(){lan.start()}
    }
    func token()->String{randomToken()}
    func now()->Int64{Int64(Date().timeIntervalSince1970*1000)}
    func sign(text:String)->String{identity.sign(text)}
    func verify(who:String,text:String,signature:String)->Bool{identity.verify(who,text,signature)}
    func output(peer:String,payload:String){lan.send(peer,payload)}
    func persist(value:String){
        disk.async{[weak self] in
            do{try self?.vault.save(value)}
            catch{DispatchQueue.main.async{ self?.alert="Не удалось сохранить проект" }}
        }
    }
    func voice(peer:String,action:String,data:String){talk.use(peer,action,data)}
    func changed(){
        if !mesh.speaking(){latch=false}
        if !mesh.error().isEmpty{alert=mesh.error()}
        update &+= 1
    }
    func go(_ next:String){stop();screen=next}
    func stop(){mesh.stop();latch=false}
    func disable(){stop();mesh.stopAll();talk.disable()}
    func enable(){
        AVAudioSession.sharedInstance().requestRecordPermission{allowed in DispatchQueue.main.async{
            guard allowed else{self.alert="Разрешите микрофон в настройках iPhone";return}
            do{try self.talk.enable()}catch{self.alert="Аудиосессия недоступна"}
        }}
    }
    func begin(_ locked:Bool){
        guard talk.active,mesh.start(t:target) else{alert="Нет доступных получателей";return}
        latch=locked
    }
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
