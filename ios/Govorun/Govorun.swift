import SwiftUI
import GovorunCore
import AVFoundation
import CoreImage.CIFilterBuiltins
import UniformTypeIdentifiers

private let sea=Color(red:0.36,green:0.94,blue:0.77)
private let coal=Color(red:0.043,green:0.063,blue:0.09)
private let docs=[("terms","Условия использования"),("license","Лицензионное соглашение"),("privacy","Политика конфиденциальности"),("consent","Согласия и разрешения"),("rules","Общение и файлы"),("admin","Администрирование"),("limits","Ограничения"),("notices","Сторонние компоненты"),("guide","Как пользоваться")]
private let kinds=[("film","Киногруппа","8 групп и 5 ролей"),("event","Съёмка мероприятия","Режиссерская и Операторская группы · Режиссер и Оператор-постановщик"),("empty","Своя группа","Без ролей и групп. Начните с приглашения по QR-коду.")]
private func label(_ role:String)->String{role.isEmpty ? "Без роли" : role}

@main struct GovorunApp:App {
    @UIApplicationDelegateAdaptor(StatusBackground.self) private var background
    private let start:Result<Session,Error>
    init(){
        let result=Result {try Session(identity:Identity())}
        start=result
        StatusBackground.refresh={
            guard case .success(let session)=result else{return false}
            return await session.backgroundStatuses()
        }
    }
    var body:some Scene{WindowGroup{
        switch start{
        case .success(let model): Root(s:model)
        case .failure: Text("Не удалось открыть защищённое хранилище. Разблокируйте iPhone и повторите запуск.").padding()
        }
    }}
}

private struct Panel:View {
    let name:String
    var detail:String=""
    var selected:Bool=false
    let action:()->Void
    var body:some View{
        Button(action:action){
            HStack{
                VStack(alignment:.leading,spacing:5){
                    Text(name).font(.headline).foregroundStyle(.primary).multilineTextAlignment(.leading)
                    if !detail.isEmpty{Text(detail).font(.caption).foregroundStyle(.secondary).multilineTextAlignment(.leading)}
                }
                Spacer()
                Image(systemName:selected ? "checkmark.circle.fill" : "chevron.right").foregroundStyle(.tint)
            }.padding(15).frame(minHeight:54)
                .background(selected ? Color.accentColor.opacity(0.12) : Color.secondary.opacity(0.09),in:RoundedRectangle(cornerRadius:16))
                .overlay(RoundedRectangle(cornerRadius:16).stroke(selected ? Color.accentColor : .clear))
        }.buttonStyle(.plain)
    }
}
private struct MainButton:View {
    let title:String;let action:()->Void
    var body:some View{Button(action:action){
        Text(title).font(.headline).frame(maxWidth:.infinity,minHeight:55).background(sea,in:RoundedRectangle(cornerRadius:17)).foregroundColor(coal)
    }.buttonStyle(.plain)}
}
private struct Stack<Content:View>:View{
    let title:String;@ViewBuilder var content:Content
    var body:some View{ScrollView{
        VStack(alignment:.leading,spacing:14){
            if !title.isEmpty{Text(title).font(.title.bold())}
            content
        }.frame(maxWidth:.infinity,alignment:.leading).padding(18)
    }}
}

private struct Root:View{
    @ObservedObject var s:Session
    @Environment(\.scenePhase) private var phase
    @AppStorage("light") var light=false
    @State private var doc=""
    @State private var showDoc=false
    @State private var terms=false
    @State private var license=false
    @State private var editingRelay = false
    @State private var relayDraft = ""
    @State private var scanningServer = false
    @State private var serverCheck = ""
    @State private var diagnosticReport = ""
    var mesh:Mesh{s.mesh}
    var body:some View{
        VStack(spacing:0){
            HStack(spacing:11){
                if !s.screen.isEmpty && mesh.accepted(){
                    Button(action:{
                        switch s.screen {
                        case "matrix": s.go("member")
                        case "member", "requests","deviceLogs": s.go("admin")
                        case "mix", "access": s.go("help")
                        default: s.go("")
                        }
                    }){
                        Image(systemName:"chevron.left").frame(width:34,height:44)
                    }
                }else{
                    Image("Brand").resizable().frame(width:43,height:43).clipShape(RoundedRectangle(cornerRadius:12))
                }
                VStack(alignment:.leading,spacing:3){
                    Text("ГОВОРУН").font(.headline.weight(.black)).tracking(2)
                    if !s.ownerName.isEmpty {
                        Text(s.ownerName).font(.subheadline).foregroundStyle(.secondary).lineLimit(2)
                    }
                }
                Spacer()
                if mesh.accepted(){Button(action:{s.go("help")}){Image(systemName:"gearshape").frame(width:44,height:44)}}
            }.padding(.horizontal,16).padding(.vertical,7)
            Divider()
            if mesh.awaiting(){HStack{Text(s.joinStatus).font(.caption);Spacer();Button("Отмена"){mesh.cancelJoin()}}.padding(12)}
            if mesh.accepted() && s.screen.isEmpty && (!s.lan.wifiAvailable || s.lan.permissionDenied || (mesh.current() != nil && AVAudioSession.sharedInstance().recordPermission != .granted)){
                Button("Проверить разрешения и связь"){s.go("access")}.font(.footnote)
            }
            if !mesh.accepted(){welcome}
            else if s.screen=="new" || s.screen=="join"{ProjectEntry(s:s,joining:s.screen=="join").id(s.screen)}
            else if s.screen=="help"{settings}
            else if s.screen=="access"{DeviceAccessView(s:s)}
            else if let r=mesh.current(){
                switch s.screen{
                case "invite": invitation(r)
                case "admin","member","matrix": AdminPanel(s:s,r:r)
                case "deviceLogs": DeviceLogsView(s:s,room:r).id(r.id)
                case "chat": ChatPanel(s:s,r:r).id(s.target)
                case "files": ChatPanel(s:s,r:r,library:true)
                case "mix": mix(r)
                case "requests": requestJournal(r)
                default: Console(s:s,r:r).id(r.id)
                }
            }else{projects}
        }.frame(maxWidth:.infinity,maxHeight:.infinity,alignment:.top)
        .background(light ? Color.white : coal)
        .preferredColorScheme(light ? .light:.dark)
        .tint(light ? Color(red:0.0,green:0.4,blue:0.31):sea)
        .onOpenURL{url in if url.absoluteString.hasPrefix("govorun://join/"){s.invite=url.absoluteString;s.go("join")}}
        .onAppear { s.setForeground(phase == .active) }
        .onChange(of: phase) { if $0 != .inactive {s.setForeground($0 == .active)} }
        .onChange(of: s.requestModal.map(s.notificationKey)) { if $0 != nil { s.stop() } }
        .alert("Говорун",isPresented:Binding(get:{!s.alert.isEmpty && s.requestModal == nil},set:{if !$0{s.alert="";mesh.dismiss()}})){
            Button("Хорошо"){s.alert="";mesh.dismiss()}
        } message:{Text(s.alert)}
        .alert("Проверить VPN",isPresented:Binding(get:{s.showVpnNotice && s.alert.isEmpty && s.requestModal == nil},set:{if !$0{s.dismissVpnNotice()}})){
            Button("Как настроить"){s.dismissVpnNotice();s.go("access")}
            Button("Понятно",role:.cancel){s.dismissVpnNotice()}
        } message:{Text("iPhone использует туннельный маршрут. Если включён VPN, разрешите локальную сеть в его приложении или временно отключите VPN.")}
        .alert("Новая заявка", isPresented: Binding(
            get: { s.requestModal != nil }, set: { _ in }
        ), presenting: s.requestModal) { request in
            Button("Одобрить") {
                if mesh.approveRequest(request: request, role: "", groups: "") { s.dismissRequest(request) }
            }
            Button("Отклонить", role: .destructive) {
                mesh.rejectRequest(request: request)
                s.dismissRequest(request)
            }
            Button("Позже", role: .cancel) { s.dismissRequest(request) }
        } message: { request in
            Text(request.name + " хочет вступить в проект «" + mesh.projectTitle(id: request.room) + "».")
        }
        .sheet(isPresented:$editingRelay) {
            NavigationStack {
                Form {
                    Section("Сервер новых проектов") {
                        TextField("HTTPS-адрес",text:$relayDraft,axis:.vertical).textInputAutocapitalization(.never).autocorrectionDisabled()
                        Button("Сканировать QR сервера"){scanningServer=true}
                        Button("Вернуть caid.ru"){relayDraft=RelayAddressKt.defaultServer()}
                        Button("Проверить соединение") {
                            let draft=relayDraft
                            serverCheck="Проверяем…"
                            Task { @MainActor in
                                let result=await s.relay.test(RelayAddressKt.serverInvite(value:draft))
                                if draft==relayDraft {serverCheck=result}
                            }
                        }
                        if !serverCheck.isEmpty {Text(serverCheck)}
                    }
                    if !mesh.linkedRelay().isEmpty {Section("Текущий проект"){Text(mesh.linkedRelay())}}
                }.navigationTitle("Сервер синхронизации")
                .onChange(of:relayDraft){_ in serverCheck=""}
                .toolbar {
                    ToolbarItem(placement:.cancellationAction){Button("Отмена"){editingRelay=false}}
                    ToolbarItem(placement:.confirmationAction){Button("Сохранить"){
                        if s.setRelay(relayDraft) {editingRelay=false} else {serverCheck="Проверьте HTTPS-адрес сервера"}
                    }}
                }
                .sheet(isPresented:$scanningServer){VStack{
                    Button("Закрыть"){scanningServer=false}.padding()
                    Scanner{ value in
                        scanningServer=false
                        if let value {
                            let url=RelayAddressKt.serverInvite(value:value)
                            if url.isEmpty {serverCheck="Нужен QR-код сервера"} else {relayDraft=url}
                        }
                    }
                }}
            }
        }
        .sheet(isPresented:$showDoc){
            NavigationStack{
                ScrollView{Text(document(doc)).textSelection(.enabled).padding()}
                    .navigationTitle(docs.first{$0.0==doc}?.1 ?? "Говорун").navigationBarTitleDisplayMode(.inline)
                    .toolbar{Button("Закрыть"){showDoc=false}}
            }
        }
    }
    func document(_ key:String)->String{
        if let url=Bundle.main.url(forResource:key,withExtension:"txt"),let value=try? String(contentsOf:url,encoding:.utf8){return value}
        return "Документ отсутствует. Переустановите сборку."
    }
    func open(_ key:String){doc=key;showDoc=true}
    var welcome:some View{
        Stack(title:"Вся съёмочная группа на связи"){
            Text("Голос работает только в общей Wi-Fi сети. При наличии интернета сервер получает ФИО, состав проекта и зашифрованный архив сообщений и файлов до удаления проекта. Отправку технической диагностики можно отдельно включить в настройках.").foregroundStyle(.secondary)
            ForEach(docs.prefix(5),id:\.0){k,v in Button(v){open(k)}.frame(minHeight:36)}
            Toggle("Принимаю лицензионное соглашение",isOn:$license)
            Toggle("Принимаю условия и правила общения",isOn:$terms)
            MainButton(title:"Продолжить"){mesh.accept();s.startNetwork()}.disabled(!terms || !license).opacity(terms && license ? 1:0.38)
            Text("Для отказа закройте приложение. До принятия поиск устройств не запускается.").font(.caption)
        }
    }
    var settings: some View {
        Stack(title: "Помощь и настройки") {
            Text("Говорун · "+govorunVersion).font(.headline)
            Text("Разработка Саида Нигматулина").foregroundStyle(.secondary)
            Panel(name:"Разрешения и связь",detail:"Wi-Fi, микрофон и работа при блокировке"){s.go("access")}
            Toggle("Светлая тема", isOn: Binding(get:{light},set:{light=$0;mesh.setTheme(light:$0)}))
            if mesh.current() != nil { Panel(name: "Громкость участников") { s.go("mix") } }
            Panel(name: "Сервер синхронизации",detail: String(s.relaySetting.prefix { $0 != "#" })+"\n"+s.serverStatus) {
                serverCheck=""
                relayDraft = s.relaySetting
                editingRelay = true
            }
            if mesh.projects().contains(where: { $0.isAdmin(key: s.me) }) {
                Button("Уведомления о заявках") { s.requestNotifications() }
            }
            Button("Синхронизировать файлы сейчас, включая мобильную сеть") { s.relay.filesNow() }
            Button("Синхронизировать проекты") { s.refreshStatuses() }
            Toggle("Отправка диагностики на сервер",isOn:Binding(get:{s.reports.enabled(s.reportServer)},set:{s.reportToggle($0)}))
            Text("События связи, коды ошибок и модель телефона. До 7 дней. Доступ у администратора проекта и оператора сервера.\n"+String(s.reportServer.prefix{$0 != "#"})).font(.caption)
            if s.reports.enabled(s.reportServer){Panel(name:"Отправить диагностику сейчас",detail:s.reports.status){s.sendReportsNow()}}
            Button("Диагностика связи"){s.diagnostics { diagnosticReport=$0 }}
            if !diagnosticReport.isEmpty {
                Text(diagnosticReport).font(.footnote).foregroundStyle(.secondary)
                ShareLink(item:diagnosticReport){Label("Поделиться без личных данных",systemImage:"square.and.arrow.up")}
            }
            ForEach(docs, id: \.0) { key, title in Panel(name: title) { open(key) } }
            Link("Связаться с разработчиком", destination: URL(string: "https://max-telega.ru/1")!)
        }
    }

    @ViewBuilder func requestJournal(_ room: Room) -> some View {
        if room.isAdmin(key: s.me) {
            Stack(title: "Журнал заявок") {
                let entries = mesh.joinHistory(room: room.id)
                if entries.isEmpty { Text("Заявок пока нет").foregroundStyle(.secondary) }
                ForEach(entries, id: \.self) { request in
                    let status: String = {
                        switch request.status {
                        case "pending": return "Ожидает решения"
                        case "approved": return "Одобрена"
                        case "rejected": return "Отклонена"
                        default: return "Отозвана"
                        }
                    }()
                    if request.status == "pending" {
                        Panel(name: request.name, detail: status) { s.requestID = s.notificationKey(request) }
                    } else {
                        VStack(alignment: .leading, spacing: 5) {
                            Text(request.name).font(.headline)
                            Text(status).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    if request.at > 0 {
                        Text(Date(timeIntervalSince1970: Double(request.at) / 1000).formatted(date: .numeric, time: .shortened))
                            .font(.caption2).foregroundStyle(.secondary)
                    }
                }
            }
        }
    }
    var projects:some View{
        Stack(title:"Мои проекты"){
            MainButton(title:"Создать новый проект"){s.go("new")}
            Panel(name:"Присоединиться",detail:"QR-код или ссылка"){s.invite="";s.go("join")}
            ForEach(mesh.joinRequests(),id:\.ticket){request in
                Panel(name:request.name,detail:"Заявка · "+mesh.projectTitle(id:request.room)){s.requestID=s.notificationKey(request)}
            }
            ForEach(mesh.projects(),id:\.id){r in
                Panel(name:r.title,detail:(kinds.first{$0.0==r.kind}?.1 ?? "")+" · В проекте "+String(mesh.availableIn(room:r.id))+" / "+String(r.total())){s.target="";mesh.select(id:r.id);s.go("")}
            }
            Button("Обновить статусы"){s.refreshStatuses()}
        }.refreshable { await s.pullStatuses() }
    }
    func invitation(_ r:Room)->some View{
        Stack(title:r.title){
            if let image=qr(s.inviteUri()){
                Image(uiImage:image).interpolation(.none).resizable().scaledToFit().frame(maxWidth:320).frame(maxWidth:.infinity)
            }
            Text("Покажите код участнику. Заявку подтверждает администратор проекта.").font(.subheadline)
            ShareLink(item:s.inviteUri()){Label("Поделиться ссылкой",systemImage:"square.and.arrow.up").frame(minHeight:44)}
            Button("Копировать ссылку"){UIPasteboard.general.string=s.inviteUri();s.alert="Ссылка скопирована"}
            if r.isAdmin(key:s.me){Panel(name:"Управление проектом",detail:"Заявок · "+String(mesh.pending().count)){s.go("admin")}}
            MainButton(title:"К пульту"){s.go("")}
        }
    }
    func mix(_ r:Room)->some View{
        Stack(title:"Что я слышу"){
            ForEach(r.members().filter{$0.id != s.me},id:\.id){p in
                Text(label(p.role)+" · "+p.name)
                Slider(value:Binding(get:{s.talk.level(p.id)},set:{s.talk.setLevel(p.id,$0)}))
                Button(mesh.blocked(id:p.id) ? "Разблокировать":"Пожаловаться и заблокировать"){
                    if mesh.blocked(id:p.id){mesh.block(key:p.id,on:false)}else{mesh.report(key:p.id,text:"Из проекта")}
                }
            }
        }
    }
    func qr(_ value:String)->UIImage?{
        let filter=CIFilter.qrCodeGenerator()
        filter.message=Data(value.utf8);filter.correctionLevel="M"
        guard let result=filter.outputImage?.transformed(by:CGAffineTransform(scaleX:7,y:7)),
            let img=CIContext().createCGImage(result,from:result.extent)else{return nil}
        return UIImage(cgImage:img)
    }
}

private struct ProjectEntry:View{
    @ObservedObject var s:Session
    let joining:Bool
    @State var title=""
    @State var name=""
    @State var kind="film"
    @State var scan=false
    var body:some View{
        Stack(title:joining ? "Вступить в проект":"Создать новый проект"){
            if !joining{TextField("Название проекта",text:$title)}
            TextField("Ваши ФИО",text:$name)
            if joining{
                Panel(name:"Сканировать QR-код",detail:"Камеру можно не включать, если есть ссылка"){scan=true}
                if !s.invite.isEmpty {
                    let value=s.invite.components(separatedBy:"&relay=").dropFirst().first?.components(separatedBy:"&").first ?? ""
                    Text("Сервер проекта · "+(value.isEmpty ? s.relaySetting : RelayAddressKt.serverInvite(value:value))).font(.caption)
                }
                TextField("Ссылка проекта",text:$s.invite).textInputAutocapitalization(.never).autocorrectionDisabled()
                Text("Ваши ФИО увидят администраторы и участники проекта.").font(.caption)
            }else{
                ForEach(kinds,id:\.0){k,v,d in Panel(name:v,detail:d,selected:kind==k){kind=k}}
                Text("Вы станете администратором проекта.").font(.footnote)
            }
            MainButton(title:joining ? "Отправить заявку":"Создать и показать QR-код"){
                if joining{
                    if s.mesh.requestMembership(link:s.invite,name:name){s.go("")}else{s.alert="Проверьте ссылку и ФИО"}
                }else if s.mesh.create(title:title,name:name,kind:kind){s.target="";s.go("invite")}
                else{s.alert="Проверьте название и ФИО"}
            }
        }.textFieldStyle(.roundedBorder).onAppear{if name.isEmpty{name=s.mesh.display()}}
        .sheet(isPresented:$scan){VStack{Button("Закрыть"){scan=false}.padding();Scanner{v in scan=false;if let url=v{s.invite=url}else{s.alert="Камера недоступна. Вставьте ссылку."}}}}
    }
}

private struct Scanner:UIViewControllerRepresentable{
    var result:(String?)->Void
    func makeUIViewController(context:Context)->Camera{let c=Camera();c.callback=result;return c}
    func updateUIViewController(_ vc:Camera,context:Context){}
}
private final class Camera:UIViewController,AVCaptureMetadataOutputObjectsDelegate{
    let session=AVCaptureSession()
    var callback:((String?)->Void)?
    var preview:AVCaptureVideoPreviewLayer?
    override func viewDidLoad(){
        super.viewDidLoad()
        AVCaptureDevice.requestAccess(for:.video){ok in DispatchQueue.main.async{
            guard ok,let cam=AVCaptureDevice.default(for:.video),let input=try? AVCaptureDeviceInput(device:cam),self.session.canAddInput(input) else{self.callback?(nil);return}
            self.session.addInput(input)
            let out=AVCaptureMetadataOutput()
            guard self.session.canAddOutput(out)else{self.callback?(nil);return}
            self.session.addOutput(out);out.setMetadataObjectsDelegate(self,queue:.main);out.metadataObjectTypes=[.qr]
            let layer=AVCaptureVideoPreviewLayer(session:self.session);layer.videoGravity = .resizeAspectFill
            self.preview=layer;self.view.layer.addSublayer(layer);layer.frame=self.view.bounds
            DispatchQueue.global(qos:.userInitiated).async{self.session.startRunning()}
        }}
    }
    override func viewDidLayoutSubviews(){super.viewDidLayoutSubviews();preview?.frame=view.bounds}
    override func viewWillDisappear(_ animated:Bool){super.viewWillDisappear(animated);session.stopRunning()}
    func metadataOutput(_ output:AVCaptureMetadataOutput,didOutput objects:[AVMetadataObject],from connection:AVCaptureConnection){
        if let v=(objects.first as? AVMetadataMachineReadableCodeObject)?.stringValue {callback?(v);callback=nil}
    }
}

private struct Console: View {
    @ObservedObject var s: Session
    let r: Room
    @State private var tab = 0
    @State private var search = ""
    @State private var lastGroup = ""
    @State private var lastSubscriber = ""
    @State private var tracking = false
    @State private var pressed = false
    @GestureState private var gestureActive = false
    var m: Mesh { s.mesh }
    var to: String { s.target }
    var count: Int { m.audience(t: to).count }
    var ready: Bool { count > 0 }

    var items: [String] {
        let all = tab == 0 ? r.groupKeys().map { "g:" + $0 } :
            r.members().filter { $0.id != s.me && r.stations[$0.id] == nil && r.principal(device:$0.id) == $0.id }.map { "u:" + $0.id }
        return all.filter {
            search.isEmpty || (r.label(t: $0) + " " + (r.member(id: String($0.dropFirst(2)))?.name ?? ""))
                .localizedCaseInsensitiveContains(search)
        }
    }

    var hint: String {
        if m.speaking() { return m.liveListeners == 0 ? "Соединение…" : "Передача · " + String(m.liveListeners) }
        if ready { return s.voiceMessage.isEmpty ? "Удерживайте или свайпните вверх" : s.voiceMessage }
        if to.isEmpty { return "Выберите адресата" }
        if to != "all" && !m.allowed(t: to) { return "Нет прав на передачу" }
        return "Нет доступных получателей"
    }

    var recipient: String {
        if to == "all" { return "Все доступные · " + String(count) }
        if to.isEmpty { return "Выберите адресата" }
        let person = r.member(id: String(to.dropFirst(2)))
        return label(r.label(t: to)) + " · " + (person?.name ?? String(count))
    }

    var body: some View {
        VStack(spacing: 10) {
            HStack {
                Button {
                    s.leaveProject()
                } label: {
                    VStack(alignment: .leading) {
                        Text(r.title + "  ⌄").font(.title3.bold()).lineLimit(1)
                        Text("● " + s.connectionLabel + " · " +
                             String(r.members().filter { m.isOnline(peer: $0.id) }.count) + " / " + String(r.total()))
                            .font(.caption.monospaced())
                    }
                }
                Spacer()
                Button(action: { s.go("invite") }) { Image(systemName: "qrcode").frame(width: 42, height: 44) }
                    .accessibilityLabel("Пригласить по QR-коду")
                if r.isAdmin(key: s.me) {
                    Button(m.pending().isEmpty ? "Админ" : "Заявки " + String(m.pending().count)) {
                        s.go(m.pending().isEmpty ? "admin" : "requests")
                    }
                }
            }
            Picker("Адресаты", selection: $tab) {
                Text("Группы").tag(0)
                Text("Абоненты").tag(1)
                Text("Все").tag(2)
            }.pickerStyle(.segmented)
            .onChange(of: tab) { selected in
                search = ""
                s.selectTarget(selected == 2 ? "all" : selected == 0 ? lastGroup : lastSubscriber)
            }
            if tab != 2 && (r.total() > 8 || r.groupKeys().count > 8) {
                TextField("Поиск",text:$search).textFieldStyle(.roundedBorder)
            }
            ScrollView {
                LazyVStack(spacing: 8) {
                    if tab == 2 {
                        Panel(name: "Все доступные", detail: "Получателей в сети · " + String(count), selected: true) {
                            s.selectTarget("all")
                        }
                    } else {
                        if items.isEmpty {
                            Panel(name: "Пригласить участника", detail: "Показать QR-код проекта") { s.go("invite") }
                        }
                        ForEach(items, id: \.self) { item in
                            let person = r.member(id: String(item.dropFirst(2)))
                            let status = person.map {
                                r.subscriberName(key:$0.id) + " · " + (m.isTalking(peer: $0.id) ? "Говорит" :
                                    m.isOnline(peer: $0.id) ? "В сети" : "Не в сети")
                            }
                            Panel(name: label(r.label(t: item)),
                                  detail: status ?? (m.allowed(t: item) ? "В сети · " + String(m.audience(t: item).count)
                                                     : "Нет прав на передачу"), selected: item == to) {
                                if item.hasPrefix("u:") { lastSubscriber = item } else { lastGroup = item }
                                s.selectTarget(item)
                            }
                        }
                    }
                }
            }
            conversationBar
            Text(recipient).font(.footnote.bold()).frame(maxWidth: .infinity, alignment: .leading)
            HStack(spacing: 8) {
                intercom
                Button(action: { s.go("chat") }) {
                    Image(systemName: "message").font(.title2).frame(width: 50, height: 58)
                        .background(Color.secondary.opacity(0.13), in: RoundedRectangle(cornerRadius: 16))
                }.disabled(!r.known(t: to) || (!m.allowed(t: to) && !m.readable(t: to)))
                    .accessibilityLabel("Чат и файлы")
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 10)
        .onAppear {
            if to == "all" { tab = 2 }
            else if to.hasPrefix("u:") { lastSubscriber = to; tab = 1 }
            else if to.hasPrefix("g:") { lastGroup = to; tab = 0 }
            else if r.groupKeys().isEmpty { tab = 1 }
        }
        .onDisappear { s.stop() }
    }

    private var conversationBar: some View {
        let call = m.conversation()
        let group = String(to.dropFirst(2))
        return HStack {
            if call.state == "ringing" {
                Text("Звонит " + (r.member(id:call.peer)?.name ?? "")).lineLimit(1)
                Button("Принять") { s.callWithMicrophone { m.answerCall() } }
            } else if call.state == "active" || call.state == "conference" {
                let title = call.group.isEmpty ? (r.member(id:call.peer)?.name ?? "") : r.label(t:"g:"+call.group)
                Text(title.isEmpty ? "Разговор" : title).lineLimit(1)
                Button(call.muted ? "Включить микрофон" : "Выключить микрофон") {
                    if call.muted { s.callWithMicrophone { m.conversationMute(value:false) } }
                    else { m.conversationMute(value:true) }
                }
            } else if call.state.isEmpty {
                if to.hasPrefix("u:") && m.canCall(person:group) {
                    Button("Позвонить") { s.callWithMicrophone { if !m.call(person:group) { s.alert="Звонок недоступен" } } }
                } else if to.hasPrefix("g:") && r.belongs(id:s.me,group:group) && m.allowed(t:to) {
                    Button("Конференция · \(m.conferenceSize(group:group))/12") {
                        if !m.enterConference(group:group) { s.alert="Не удалось войти в конференцию" }
                    }
                }
                Spacer()
                Button("Файлы") { s.go("files") }
            } else { Text("Подключение…") }
            if !call.state.isEmpty { Button(call.state == "conference" ? "Выйти" : "Завершить") { m.endConversation() } }
        }.font(.caption)
    }

    private var intercom: some View {
        VStack(spacing: 4) {
            Text(m.latched() ? "ОСТАНОВИТЬ" : "ИНТЕРКОМ").font(.title3.weight(.black)).tracking(1)
            Text(hint).font(.caption).multilineTextAlignment(.center)
        }.padding(.horizontal, 7)
            .frame(maxWidth: .infinity, minHeight: 82)
            .foregroundColor(m.speaking() ? .white : ready ? coal : .secondary)
            .background(m.speaking() ? Color(red:0.84,green:0.13,blue:0.21) : ready ? sea : Color.secondary.opacity(0.14),
                        in: RoundedRectangle(cornerRadius: 18))
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0, coordinateSpace: .global)
                .updating($gestureActive) { _, state, _ in state = true }
                .onChanged { value in
                    if !tracking {
                        tracking = true
                        pressed = s.pressIntercom()
                    }
                    if pressed && value.translation.height <= -52 { s.lockPtt() }
                }.onEnded { _ in
                    if pressed { m.releaseVoice() }
                    tracking = false
                    pressed = false
                })
            .onChange(of: gestureActive) { active in
                if !active {
                    if pressed && !m.latched() { m.releaseVoice() }
                    tracking = false
                    pressed = false
                }
            }
            .accessibilityAddTraits(.isButton)
            .accessibilityAction {
                if m.speaking() { s.stop() }
                else if s.pressIntercom() { s.lockPtt() }
            }
    }
}

private struct AdminPanel:View{
    @ObservedObject var s:Session
    let r:Room
    @State var group=""
    @State var title=""
    @State var role=""
    @State var selected=Set<String>()
    @State var newRole=""
    var m:Mesh{s.mesh}
    var who:String{s.focusID}
    func pick(_ id:String){
        s.focusID=id;role=r.member(id:id)?.role ?? ""
        selected=Set(r.groupKeys().filter{r.belongs(id:id,group:$0)})
        s.go("member")
    }
    @ViewBuilder func permission(_ t:String,_ desc:String)->some View{
        Toggle(isOn:Binding(get:{r.can(key:who,t:t)},set:{s.edit($0 ? "allow":"deny",who,t)})){
            VStack(alignment:.leading){Text(label(r.label(t:t)));Text(desc).font(.caption).foregroundStyle(.secondary)}
        }
    }
    var body:some View{
        Group {
            if !r.isAdmin(key:s.me){Text("Недостаточно прав")}
            else if s.screen=="matrix"{
                Stack(title:"Кому может писать"){
                    Text((r.member(id:who)?.name ?? "")+" · Права на голос, текст и файлы").font(.subheadline)
                    ForEach(r.groupKeys(),id:\.self){g in permission("g:"+g,r.belongs(id:who,group:g) ? "Участник группы":"Только отправка")}
                    ForEach(r.members().filter{$0.id != who},id:\.id){p in permission("u:"+p.id,p.name)}
                }
            }else if s.screen=="member"{member}
            else{overview}
        }.textFieldStyle(.roundedBorder)
    }
    var overview:some View{
        Stack(title:"Управление проектом"){
            Panel(name:"QR-код и приглашение"){s.go("invite")}
            Panel(name:"Диагностика устройств",detail:"Журналы телефонов этого проекта"){s.go("deviceLogs")}
            Panel(name: "Журнал заявок", detail: "Ожидают решения · " + String(m.pending().count)) {
                s.go("requests")
            }
            ForEach(m.pending(), id: \.key) { p in Panel(name: p.name, detail: "Назначить роль и группы") { pick(p.key) } }
            Text("Роли и полномочия").font(.headline)
            ForEach(r.members(),id:\.id){p in Panel(name:label(p.role)+(p.admin ? " · Админ":""),detail:p.name){pick(p.id)}}
            Text("Группы").font(.headline)
            ForEach(r.groupKeys(),id:\.self){k in Panel(name:r.label(t:"g:"+k),selected:group==k){group=k;title=r.label(t:"g:"+k)}}
            TextField("Название группы",text:$title)
            Button(group.isEmpty ? "Создать группу":"Переименовать"){
                if group.isEmpty{_ = m.edit(op: "group", key: s.token(), value: title)}else{s.edit("group",group,title)}
                group="";title=""
            }.disabled(title.isEmpty)
            if !group.isEmpty{
                Button("Отмена"){group="";title=""}
                Button("Удалить группу",role:.destructive){s.edit("delGroup",group,"");group="";title=""}
            }
            Text("Список должностей").font(.headline)
            TextField("Название роли",text:$newRole)
            Button("Добавить роль"){s.edit("newRole","",newRole);newRole=""}.disabled(newRole.isEmpty)
            ForEach(r.roleNames(),id:\.self){v in
                HStack{Text(v);Spacer()
                    if !r.members().contains(where:{$0.role==v}){Button("Удалить"){s.edit("delRole","",v)}}
                }
            }
        }
    }
    var member:some View{
        let p=r.member(id:who)
        return Stack(title:p?.name ?? m.pending().first{$0.key==who}?.name ?? "Заявка"){
            Text("Ключ устройства · "+String(who.suffix(12))).font(.caption)
            TextField("Должность",text:$role)
            Menu("Выбрать из списка"){ForEach(r.roleNames(),id:\.self){v in Button(v){role=v}}}
            ForEach(r.groupKeys(),id:\.self){id in
                Toggle(r.label(t:"g:"+id),isOn:Binding(get:{selected.contains(id)},set:{b in
                    if b{selected.insert(id)}else{selected.remove(id)}
                }))
            }
            if let p=p{
                MainButton(title:"Сохранить"){
                    if role != p.role{s.edit("role",who,role)}
                    s.edit("groups",who,selected.sorted().joined(separator:","));s.go("admin")
                }
                Panel(name:"Кому может писать",detail:"Голос, текст и файлы"){s.go("matrix")}
                Toggle("Приоритет режиссёра",isOn:Binding(get:{r.priority(key:who)},set:{s.edit("priority",who,$0 ? "1":"0")}))
                Toggle("Администратор",isOn:Binding(get:{p.admin},set:{s.edit("admin",who,$0 ? "1":"0")}))
                if who != s.me{Button("Исключить из проекта",role:.destructive){s.edit("remove",who,"");s.go("admin")}}
            }else{
                MainButton(title:"Одобрить вступление"){
                    if m.approve(key:who,role:role,groups:selected.sorted().joined(separator:",")){s.go("admin")}
                }
                Button("Отклонить заявку"){m.reject(key:who);s.go("admin")}
            }
        }
    }
}

private struct Attachment:FileDocument{
    static var readableContentTypes:[UTType]{[.data]}
    var data:Data
    init(_ raw:Data){data=raw}
    init(configuration:ReadConfiguration)throws{data=configuration.file.regularFileContents ?? Data()}
    func fileWrapper(configuration:WriteConfiguration)throws->FileWrapper{FileWrapper(regularFileWithContents:data)}
}
private struct ChatPanel:View {
    @ObservedObject var s:Session
    let r:Room
    var library=false
    @State var draft=""
    @State var choosing=false
    @State var exporting=false
    @State var filename="Вложение"
    @State var doc=Attachment(Data())
    @State var group=""
    var m:Mesh{s.mesh}
    var t:String{s.target}
    var body:some View{
        VStack(alignment:.leading,spacing:9){
            Text(library ? "Файлы проекта" : label(r.label(t:t))).font(.title2.bold())
            if library {
                HStack {
                    Picker("Доступ к новому файлу",selection:$group) {
                        Text("Весь проект").tag("")
                        ForEach(r.groupKeys().filter { m.allowed(t:"g:"+$0) },id:\.self) { key in
                            Text(r.label(t:"g:"+key)).tag(key)
                        }
                    }.pickerStyle(.menu)
                    Button("Добавить файл") { choosing=true }
                }
            } else {
                Text(r.member(id:String(t.dropFirst(2)))?.name ?? (m.readable(t:t) ? "История доступна будущим участникам":"Только отправка")).font(.caption)
            }
            ScrollView{
                LazyVStack(alignment:.leading){
                    ForEach(library ? m.library() : m.notes(t:t),id:\.id){n in
                        VStack(alignment:.leading,spacing:5){
                            Text(n.authorName).font(.caption).foregroundStyle(.secondary)
                            Text(n.text).textSelection(.enabled)
                            if !n.fileHash.isEmpty{Button(s.vault.has(n.fileHash) ? "Сохранить файл":"Скачать у участников"){file(n)}}
                        }.padding().frame(maxWidth:.infinity,alignment:.leading).background(Color.secondary.opacity(0.12),in:RoundedRectangle(cornerRadius:14))
                    }
                }
            }
            if !library, let p=r.member(id:String(t.dropFirst(2))){
                Button(m.blocked(id:p.id) ? "Разблокировать":"Пожаловаться и заблокировать"){
                    if m.blocked(id:p.id){m.block(key:p.id,on:false)}else{m.report(key:p.id,text:"Личный чат")}
                }.font(.footnote)
            }
            if !library && m.allowed(t:t){
                HStack{
                    Button(action:{choosing=true}){Image(systemName:"paperclip").frame(width:36,height:46)}
                    TextField("Сообщение",text:$draft,axis:.vertical).lineLimit(1...5).textFieldStyle(.roundedBorder)
                    Button(action:{if m.chat(t:t,text:draft,hash:"",size:0){s.reports.event("message.sent");draft=""}}){Image(systemName:"paperplane.fill").frame(width:36,height:46)}
                }
            }
        }.padding(16)
        .fileImporter(isPresented:$choosing,allowedContentTypes:[.item]){res in if let url=try? res.get(){s.attach(url,group:library ? group : nil)}}
        .fileExporter(isPresented:$exporting,document:doc,contentType:.data,defaultFilename:filename){_ in doc=Attachment(Data())}
    }
    func file(_ n:Note){
        if let data=try? s.vault.get(n.fileHash){
            doc=Attachment(data);filename=(n.text as NSString).lastPathComponent;exporting=true
        }else{s.requestFile(n)}
    }
}
