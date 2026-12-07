import AVFoundation
import WebRTC

final class Talk {
    var signal:((String,String,String,String)->Void)?
    var failed:((String,String)->Void)?
    var refresh:(()->Void)?
    var interrupted:(()->Void)?
    var iceFor: (String) -> [RTCIceServer] = { _ in [] }
    var active=false
    private var calls=[String:Call]()
    private var volumes=[String:Double]()
    lazy var factory:RTCPeerConnectionFactory={
        RTCInitializeSSL()
        return RTCPeerConnectionFactory()
    }()
    var connected:Int {calls.values.filter{$0.out && $0.live}.count}
    private var observers=[NSObjectProtocol]()
    init(){
        let nc=NotificationCenter.default
        observers.append(nc.addObserver(forName:AVAudioSession.interruptionNotification,object:nil,queue:.main){[weak self] _ in self?.interrupted?()})
        observers.append(nc.addObserver(forName:AVAudioSession.routeChangeNotification,object:nil,queue:.main){[weak self] n in
            if let reason=n.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,reason==AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue{self?.interrupted?()}
        })
    }
    func enable() throws{
        if active { return }
        let av=AVAudioSession.sharedInstance()
        try av.setCategory(.playAndRecord,mode:.voiceChat,options:[.allowBluetooth, .defaultToSpeaker])
        try av.setActive(true);active=true;refresh?()
    }
    func incomingStats(_ callback:@escaping(Int64,Int64)->Void) {
        let pcs=calls.values.filter{!$0.out}.compactMap{$0.pc}
        if pcs.isEmpty {callback(0,0);return}
        var remaining=pcs.count,got:Int64=0,lost:Int64=0
        for pc in pcs {
            pc.statistics { report in
                DispatchQueue.main.async {
                    for track in report.statistics.values where track.type=="inbound-rtp" {
                        got += (track.values["packetsReceived"] as? NSNumber)?.int64Value ?? 0
                        lost += max(0,(track.values["packetsLost"] as? NSNumber)?.int64Value ?? 0)
                    }
                    remaining -= 1
                    if remaining==0 {callback(got,lost)}
                }
            }
        }
    }
    func disable(){
        active=false
        let all=Array(calls.values);calls.removeAll()
        all.forEach{$0.close()}
        try? AVAudioSession.sharedInstance().setActive(false,options:.notifyOthersOnDeactivation)
        refresh?()
    }
    func level(_ id:String)->Double{volumes[id] ?? 1}
    func setLevel(_ id:String,_ v:Double){volumes[id]=v;calls["i"+id]?.volume=v;refresh?()}
    func use(_ peer:String,_ action:String,_ data:String){
        let parts=data.split(separator:"|",maxSplits:1,omittingEmptySubsequences:false)
        guard let first=parts.first else{return}
        let id=String(first),out=["dial","close-out","answer","talk","mute"].contains(action)
        let key=(out ? "o" : "i")+peer
        let sdp=String(parts.last ?? "")
        if action.hasPrefix("close"){
            if calls[key]?.id==id{calls.removeValue(forKey:key)?.close()};refresh?();return
        }
        if action == "talk" || action == "mute" {
            guard let call = calls[key], call.id == id else { return }
            if action == "talk", active { call.transmit() } else { call.detachMicrophone() }
            return
        }
        if action == "listen" { try? enable(); return }
        if action == "quiet-in" { return }
        if action=="answer" {if calls[key]?.id==id{calls[key]?.remote(sdp)};return}
        calls.removeValue(forKey:key)?.close()
        let call=Call(id,peer,out,self)
        calls[key]=call;call.volume=level(peer);call.begin(sdp)
    }
    func terminate(_ call:Call){
        let k=(call.out ? "o" : "i")+call.peer
        guard calls[k] === call else{return}
        calls.removeValue(forKey:k)?.close()
        failed?(call.peer,call.id)
    }
    deinit{observers.forEach{NotificationCenter.default.removeObserver($0)}}
}
final class Call:NSObject,RTCPeerConnectionDelegate {
    let id:String,peer:String,out:Bool
    weak var owner:Talk?
    var pc:RTCPeerConnection?
    private var mic: RTCAudioTrack?
    private var sender: RTCRtpSender?
    private var answered = false
    var sound:RTCAudioTrack?
    var sent=false,live=false,closed=false
    var volume:Double=1 {didSet{sound?.source.volume=volume}}
    let opts=RTCMediaConstraints(mandatoryConstraints:nil,optionalConstraints:nil)
    init(_ id:String,_ peer:String,_ out:Bool,_ owner:Talk){self.id=id;self.peer=peer;self.out=out;self.owner=owner}
    func begin(_ sdp:String){
        let config=RTCConfiguration()
        config.sdpSemantics = .unifiedPlan
        config.iceServers = owner?.iceFor(peer) ?? []
        guard let factory=owner?.factory,let conn=factory.peerConnection(with:config,constraints:opts,delegate:self) else{fail();return}
        pc=conn
        if out{
            let options = RTCRtpTransceiverInit()
            options.direction = .sendOnly
            options.streamIds = ["gov"]
            guard let transceiver = conn.addTransceiver(of: .audio, init: options) else { fail(); return }
            sender = transceiver.sender
            conn.offer(for: opts, completionHandler: local)
        }else{remote(sdp)}
        DispatchQueue.main.asyncAfter(deadline:.now()+12){[weak self] in if self?.live==false{self?.fail()}}
    }
    func transmit() {
        guard !closed, mic == nil, let sender, let factory = owner?.factory else { return }
        let track = factory.audioTrack(with: factory.audioSource(with: opts), trackId: "mic-" + id)
        sender.track = track
        mic = track
    }

    func detachMicrophone() {
        mic?.isEnabled = false
        if mic != nil { sender?.track = nil }
        mic = nil
    }

    func remote(_ sdp:String){
        if out && answered { return }
        answered = out
        pc?.setRemoteDescription(RTCSessionDescription(type:out ? .answer : .offer,sdp:sdp)){[weak self] error in
            guard let self=self,!self.closed else{return}
            if error != nil {self.fail();return}
            if !self.out{ self.pc?.answer(for:self.opts,completionHandler:self.local) }
        }
    }
    private func local(_ sdp:RTCSessionDescription?,_ error:Error?){
        guard let sdp=sdp,error==nil,!closed else{fail();return}
        pc?.setLocalDescription(sdp){[weak self] e in
            if e != nil{self?.fail()}
            else if self?.pc?.iceGatheringState == .complete {self?.publish()}
        }
    }
    func close() {
        closed = true
        detachMicrophone()
        sound?.isEnabled = false
        pc?.close()
        pc = nil
        sender = nil
        sound = nil
    }
    private func fail(){DispatchQueue.main.async{[weak self] in if let self=self,!self.closed{self.owner?.terminate(self)}}}
    private func publish(){
        DispatchQueue.main.async{[weak self] in
            guard let self=self,!self.sent,!self.closed,let sdp=self.pc?.localDescription?.sdp else{return}
            self.sent=true;self.owner?.signal?(self.peer,self.id,self.out ? "offer" : "answer",sdp)
        }
    }
    func peerConnection(_ pc:RTCPeerConnection,didChange state:RTCIceGatheringState){if state == .complete{publish()}}
    func peerConnection(_ pc:RTCPeerConnection,didChange state:RTCIceConnectionState){
        if state == .failed || state == .disconnected {fail()}
        if state == .connected || state == .completed {
            DispatchQueue.main.async{self.live=true;self.owner?.refresh?()}
        }
    }
    func peerConnection(_ pc:RTCPeerConnection,didAdd r:RTCRtpReceiver,streams:[RTCMediaStream]){
        if let t=r.track as? RTCAudioTrack{
            DispatchQueue.main.async{if !self.closed{self.sound=t;t.isEnabled = !self.out;t.source.volume=self.volume}}
        }
    }
    func peerConnection(_ pc:RTCPeerConnection,didChange state:RTCSignalingState){}
    func peerConnection(_ pc:RTCPeerConnection,didAdd stream:RTCMediaStream){}
    func peerConnection(_ pc:RTCPeerConnection,didRemove stream:RTCMediaStream){}
    func peerConnectionShouldNegotiate(_ pc:RTCPeerConnection){}
    func peerConnection(_ pc:RTCPeerConnection,didGenerate candidate:RTCIceCandidate){}
    func peerConnection(_ pc:RTCPeerConnection,didRemove candidates:[RTCIceCandidate]){}
    func peerConnection(_ pc:RTCPeerConnection,didOpen dataChannel:RTCDataChannel){dataChannel.close()}
}
