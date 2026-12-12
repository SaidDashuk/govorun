import AVFAudio
import CallKit
import Foundation

// One live group audio session. The system owns audio activation while the call is active.
final class ProjectCall:NSObject,CXProviderDelegate {
    private let provider:CXProvider
    private let controller=CXCallController()
    private var uuid:UUID?
    private var project:String?
    private var failedProject:String?
    private(set) var active=false
    private(set) var muted=false
    private(set) var status="Ожидаем собеседника в проекте"
    var audioMode:((Bool,Bool)->Void)?
    var ended:(()->Void)?
    var muteChanged:(()->Void)?
    var changed:(()->Void)?

    override init(){
        let config=CXProviderConfiguration()
        config.supportsVideo=false
        config.maximumCallsPerCallGroup=1
        config.maximumCallGroups=1
        config.supportedHandleTypes=[.generic]
        config.includesCallsInRecents=false
        provider=CXProvider(configuration:config)
        super.init()
        provider.setDelegate(self,queue:.main)
    }
    func update(room:String?,title:String,hasPeer:Bool,visible:Bool){
        if project != room {
            project=room;failedProject=nil
            disconnect()
        }
        guard let room else{return}
        guard hasPeer else{if uuid != nil {disconnect()};return}
        guard visible,uuid==nil,failedProject != room else{return}
        let id=UUID()
        uuid=id;status="Подключаем звук проекта";audioMode?(true,false)
        let start=CXStartCallAction(call:id,handle:CXHandle(type:.generic,value:title))
        start.isVideo=false
        controller.request(CXTransaction(action:start)){[weak self] error in
            guard error != nil else{return}
            DispatchQueue.main.async {self?.fail(id)}
        }
        changed?()
    }
    func retry(){failedProject=nil}
    func leaveLocally(){
        guard let id=uuid else{return}
        clear()
        controller.request(CXTransaction(action:CXEndCallAction(call:id))){[weak self] error in
            if error != nil {self?.provider.reportCall(with:id,endedAt:Date(),reason:.failed)}
        }
    }
    private func clear(){
        uuid=nil;active=false;muted=false
        audioMode?(false,false)
    }
    private func disconnect(){
        if let id=uuid {provider.reportCall(with:id,endedAt:Date(),reason:.remoteEnded);clear()}
        status="Ожидаем собеседника в проекте"
        changed?()
    }
    private func fail(_ id:UUID){
        guard uuid==id else{return}
        failedProject=project;clear()
        status="Системный звонок недоступен. Можно повторить в настройках."
        changed?()
    }
    func providerDidReset(_ provider:CXProvider){
        guard let id=uuid else{return}
        fail(id)
    }
    func provider(_ provider:CXProvider,perform action:CXStartCallAction){
        guard action.callUUID==uuid else{action.fail();return}
        do{
            let audio=AVAudioSession.sharedInstance()
            if audio.recordPermission == .granted {
                try audio.setCategory(.playAndRecord,mode:.voiceChat,options:[.allowBluetooth,.defaultToSpeaker])
            } else {try audio.setCategory(.playback,mode:.spokenAudio)}
            action.fulfill()
            provider.reportOutgoingCall(with:action.callUUID,startedConnectingAt:Date())
            provider.reportOutgoingCall(with:action.callUUID,connectedAt:Date())
        } catch {action.fail();fail(action.callUUID)}
    }
    func provider(_ provider:CXProvider,didActivate audioSession:AVAudioSession){
        guard uuid != nil else{return}
        active=true;status="Системная голосовая связь активна"
        audioMode?(true,true);changed?()
    }
    func provider(_ provider:CXProvider,didDeactivate audioSession:AVAudioSession){
        guard uuid != nil else{return}
        active=false;audioMode?(true,false)
        status="iOS приостановила звук";changed?()
    }
    func provider(_ provider:CXProvider,perform action:CXEndCallAction){
        let matches=action.callUUID==uuid
        if matches{clear()}
        action.fulfill()
        if matches{ended?()}
    }
    func provider(_ provider:CXProvider,perform action:CXSetMutedCallAction){
        guard action.callUUID==uuid else{action.fail();return}
        muted=action.isMuted
        if muted{muteChanged?()}
        action.fulfill();changed?()
    }
}
