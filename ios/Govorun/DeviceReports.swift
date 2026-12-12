import Foundation
import GovorunCore
import UIKit

var govorunVersion:String { Bundle.main.object(forInfoDictionaryKey:"GovorunVersion") as? String ?? "" }

// Accessed on the main queue, including networking delegate callbacks forwarded by LocalNet.
final class DeviceReports {
    static let shared=DeviceReports()
    private let file:URL
    private let queue:DiagnosticQueue
    private var origin=""
    private var recent=[String:Date]()
    private var after=Date.distantPast
    private var retry:TimeInterval=15
    private(set) var failure=0
    init(){
        let fm=FileManager.default
        var folder=fm.urls(for:.applicationSupportDirectory,in:.userDomainMask)[0].appendingPathComponent("DeviceReports",isDirectory:true)
        try? fm.createDirectory(at:folder,withIntermediateDirectories:true)
        var flags=URLResourceValues();flags.isExcludedFromBackup=true
        try? folder.setResourceValues(flags)
        file=folder.appendingPathComponent("queue.json")
        queue=DiagnosticQueue(saved:(try? String(contentsOf:file,encoding:.utf8)) ?? "")
    }
    private func save(){
        try? Data(queue.saved().utf8).write(to:file,options:[.atomic,.completeFileProtectionUntilFirstUserAuthentication])
    }
    func context(_ server:String,_ room:String){
        if server != origin {origin=server;recent.removeAll();after = .distantPast;retry=15;failure=0}
        queue.context(server:server,room:room)
    }
    func enabled(_ server:String)->Bool{queue.enabled(server:server)}
    func toggle(_ server:String,_ on:Bool){
        recent.removeAll();after = .distantPast;retry=15;failure=0
        if on {queue.enable(server:server);event("test.enabled")} else {queue.disable()}
        save()
    }
    func event(_ code:String,_ value:Int=0,_ count:Int=0,_ error:String="",sample:Bool=false){
        guard queue.enabled(server:origin) else{return}
        let date=Date(),key=code+"|"+String(value)+"|"+String(count)+"|"+error
        if sample {
            if let last=recent[key],date.timeIntervalSince(last)<30{return}
            recent[key]=date
        }
        if queue.record(id:UUID().uuidString,at:Int64(date.timeIntervalSince1970*1000),code:code,
                        value:Int32(clamping:value),count:Int32(clamping:count),error:error){save()}
    }
    func batch(_ server:String)->DiagnosticBatch?{
        guard origin==server,Date()>=after else{return nil}
        return queue.batch(server:server)
    }
    func result(_ batch:DiagnosticBatch,_ ok:Bool,_ status:Int){
        guard origin==batch.server,queue.enabled(server:origin) else{return}
        if ok {
            queue.delivered(batch:batch,at:Int64(Date().timeIntervalSince1970*1000));retry=15;failure=0
        } else {
            if status==403 {queue.postpone(batch:batch)}
            retry=min(retry*2,300);failure=status
        }
        after=Date().addingTimeInterval(retry);save()
    }
    func body(_ batch:DiagnosticBatch)->String {
        batch.request(platform:"ios",version:govorunVersion,system:"iOS "+UIDevice.current.systemVersion,model:UIDevice.current.model)
    }
    static func sharedOnMain(_ code:String){DispatchQueue.main.async{shared.event(code,sample:true)}}
    func retryNow(_ server:String){if queue.enabled(server:server){after = .distantPast}}
    var status:String{
        let at=queue.lastSent
        let sent=at>0 ? Date(timeIntervalSince1970:Double(at)/1000).formatted(date:.numeric,time:.standard) : "ещё не отправлялось"
        let error=failure>0 ? " · Ответ сервера "+String(failure) : (failure<0 ? " · Ожидание соединения" : "")
        return "В очереди · "+String(queue.pending)+"   Последняя отправка · "+sent+error
    }
}
