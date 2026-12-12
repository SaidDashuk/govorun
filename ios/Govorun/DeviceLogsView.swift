import Foundation
import GovorunCore
import SwiftUI

struct DeviceLogsView:View {
    @ObservedObject var s:Session
    let room:Room
    @State private var device=""
    @State private var rows=[[String:Any]]()
    @State private var refresh=0
    @State private var status="Загружаем журнал…"
    private func time(_ seconds:Double)->String {
        Date(timeIntervalSince1970:seconds).formatted(date:.numeric,time:.standard)
    }
    private func deviceName(_ id:String)->String {room.member(id:id)?.name ?? "Устройство"}
    var body:some View {
        if room.isAdmin(key:s.me) {
            List {
                Text(device.isEmpty ? "Диагностика устройств" : deviceName(device)).font(.title2.bold())
                if !device.isEmpty {Button("Все устройства"){device=""}}
                Button("Обновить"){refresh += 1}
                if !status.isEmpty {Text(status).foregroundStyle(.secondary)}
                ForEach(rows.indices,id:\.self){index in
                    rowView(rows[index])
                }
            }.task(id:device+"|"+String(refresh)){
                rows=[];status="Загружаем журнал…"
                while !Task.isCancelled {
                    do {
                        let data=try await s.relay.readReports(s.reportServer,room.id,device)
                        try Task.checkCancellation()
                        rows=data[device.isEmpty ? "devices" : "events"] as? [[String:Any]] ?? []
                        status=rows.isEmpty ? "Событий пока нет. Включите отправку диагностики на телефоне." : ""
                    } catch {
                        if Task.isCancelled{return}
                        status="Не удалось загрузить журнал. Проверьте сервер и права администратора."
                    }
                    do{try await Task.sleep(nanoseconds:15_000_000_000)} catch{return}
                }
            }
        }
    }
    @ViewBuilder private func rowView(_ row:[String:Any])->some View {
        if device.isEmpty,let id=row["device"] as? String {
            Button { device=id } label:{
                VStack(alignment:.leading){
                    Text(deviceName(id)).font(.headline)
                    Text(["model","system","version"].compactMap{row[$0] as? String}.joined(separator:" · ")).font(.caption)
                    Text(time(row["last"] as? Double ?? 0)).font(.caption)
                }
            }
        } else {
            let code=row["code"] as? String ?? ""
            let label=DiagnosticQueueKt.diagnosticTitle(code:code,value:Int32(row["value"] as? Int ?? 0),
                count:Int32(row["count"] as? Int ?? 0),error:row["error"] as? String ?? "")
            VStack(alignment:.leading){
                Text(label)
                if let frames=row["trace"] as? String,!frames.isEmpty{Text(frames.replacingOccurrences(of:"|",with:"\n")).font(.caption)}
                Text(time((row["at"] as? Double ?? 0)/1000)+"   "+code).font(.caption).foregroundStyle(.secondary)
            }
        }
    }
}
