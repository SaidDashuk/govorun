import SwiftUI
import AVFoundation
import UserNotifications
import UIKit

struct DeviceAccessView:View {
    @ObservedObject var s:Session
    @Environment(\.scenePhase) private var phase
    @State private var notifications=UNAuthorizationStatus.notDetermined
    @State private var revision=0
    private func settings(){
        if let url=URL(string:UIApplication.openSettingsURLString){UIApplication.shared.open(url)}
    }
    private func refresh(){
        revision &+= 1
        UNUserNotificationCenter.current().getNotificationSettings { result in
            DispatchQueue.main.async{notifications=result.authorizationStatus}
        }
    }
    private func row(_ name:String,_ detail:String,_ action:@escaping ()->Void) -> some View {
        Button(action:action){VStack(alignment:.leading,spacing:5){Text(name).bold();Text(detail).font(.caption).foregroundStyle(.secondary)}
            .frame(maxWidth:.infinity,alignment:.leading).padding(12)}.buttonStyle(.bordered)
    }
    var body:some View {
        let _=revision
        let audio=AVAudioSession.sharedInstance()
        let mic=audio.recordPermission
        let camera=AVCaptureDevice.authorizationStatus(for:.video)
        let wifi=s.lan.wifiAvailable
        let local=s.lan.permissionDenied ? "iOS ограничила доступ. Разрешите локальную сеть в настройках." :
            (s.lan.searchReady ? "Поиск Bonjour запущен" : "Статус уточняется при поиске устройства")
        ScrollView {VStack(alignment:.leading,spacing:12){
            Text("Разрешения и связь").font(.title.bold())
            row("Настройки приложения в iOS","Разрешения, уведомления и доступ к локальной сети",settings)
            row("Wi-Fi",wifi ? "Телефон подключён" : "Выберите Wi-Fi съёмочной группы в настройках iPhone",settings)
            Text(s.lan.tunnelHint ? "Обнаружен туннельный маршрут" : "VPN можно проверить в настройках iPhone").bold()
            Text("В приложении VPN разрешите доступ к локальной сети (LAN). Для отключения откройте Настройки iPhone → Основные → VPN и управление устройством → VPN. Затем вернитесь в проект.").font(.footnote)
            Text("Сервер синхронизации · "+s.serverStatus).font(.footnote)
            row("Локальная сеть",local){if s.lan.permissionDenied {settings()} else {s.lan.retryDiscovery();refresh()}}
            row("Микрофон",mic == .granted ? "Разрешён" : "Нужен для передачи голоса"){
                if mic == .undetermined {audio.requestRecordPermission{_ in DispatchQueue.main.async{refresh()}}} else {settings()}
            }
            row("Камера для QR",camera == .authorized ? "Разрешена" : "По желанию · можно вставить ссылку"){
                if camera == .notDetermined {AVCaptureDevice.requestAccess(for:.video){_ in DispatchQueue.main.async{refresh()}}} else {settings()}
            }
            row("Уведомления",notifications == .authorized || notifications == .provisional ? "Разрешены" : "Проверьте разрешение на показ заявок"){
                if notifications == .notDetermined {UNUserNotificationCenter.current().requestAuthorization(options:[.alert,.sound]){_,_ in DispatchQueue.main.async{refresh()}}} else {settings()}
            }
            Toggle("Связь при блокировке",isOn:Binding(get:{s.backgroundVoice},set:s.setBackgroundVoice))
            row("Голосовой сеанс",s.backgroundVoice ? s.projectCall.status : "Фоновая связь выключена"){s.setBackgroundVoice(s.backgroundVoice)}
            Text("При появлении собеседника в открытом проекте Говорун соединяет участников как системный голосовой звонок. Кнопка завершения звонка выводит вас из проекта.").font(.footnote)
            row("Фоновое обновление",UIApplication.shared.backgroundRefreshStatus == .available ? "iOS разрешает обновление по своему расписанию" : "Ограничено в настройках iOS",settings)
            Text("Без гарнитуры используется громкая связь.").font(.footnote)
            Text("Аудиовыход · "+(audio.currentRoute.outputs.first?.portName ?? "определит iOS")).font(.footnote)
            Text(ProcessInfo.processInfo.isLowPowerModeEnabled ? "Энергосбережение включено" : "Энергосбережение выключено").font(.footnote)
            Text("Проверьте вручную, что оба телефона в одной Wi-Fi сети и на точке доступа разрешён обмен между клиентами. После принудительного закрытия приложения откройте проект снова. Между звонками iOS может приостановить поиск и обновление статусов.").font(.footnote)
        }.padding(18)}
        .onAppear{refresh()}
        .onChange(of:phase){if $0 == .active {refresh()}}
    }
}
