import Foundation
import AVFAudio
import CryptoKit
import Copus
import GovorunCore

// Shared by foreground audio and CallKit so the route does not change at handoff.
func configureIntercomCategory(_ session:AVAudioSession, recording:Bool) throws {
    if recording {
        try session.setCategory(.playAndRecord,mode:.voiceChat,options:[.allowBluetooth,.allowBluetoothA2DP])
    } else {try session.setCategory(.playback,mode:.spokenAudio)}
}

private func speakerForBuiltInReceiver(_ session:AVAudioSession) throws {
    let outputs=session.currentRoute.outputs
    if session.category == .playAndRecord && !outputs.isEmpty && outputs.allSatisfy({$0.portType == .builtInReceiver}) {
        try session.overrideOutputAudioPort(.speaker)
    }
}

private func millis()->Int64 { Int64(ProcessInfo.processInfo.systemUptime*1000) }
private func streamKey(_ value:String)->SymmetricKey {SymmetricKey(data:SHA256.hash(data:Data(value.utf8)))}
private func nonce(_ index:UInt32)throws->AES.GCM.Nonce {
    var n=index.bigEndian
    return try AES.GCM.Nonce(data:Data(repeating:0,count:8)+withUnsafeBytes(of:&n){Data($0)})
}
private final class Reception {
    let peer:String
    let key:SymmetricKey
    let priority:Bool
    let jitter=VoiceBuffer()
    let decoder:OpaquePointer
    var last:Int64 = -10000
    var reported:Int64 = -10000
    init?(_ peer:String,_ secret:String,_ priority:Bool) {
        guard let d=opus_decoder_create(16000,1,nil) else{return nil}
        self.peer=peer;self.key=streamKey(secret);self.priority=priority;decoder=d
    }
    deinit {opus_decoder_destroy(decoder)}
}

// Audio sessions and codec state live on one serial queue. Only UI events return to main.
final class Talk {
    weak var radio:RadioSocket?
    var interrupted:(()->Void)?
    var headsetRemoved:(()->Void)?
    var failed:((String)->Void)?
    var heard:((String,String,Bool)->Void)?
    private let work=DispatchQueue(label:"govorun.voice",qos:.userInteractive)
    private var rx=[String:Reception]()
    private var levels=[String:Double]()
    private var mixerLevels=[String:Double]()
    private var tx=""
    private var key:SymmetricKey?
    private var encoder:OpaquePointer?
    private var clients=Set<String>()
    private var sequence:UInt32=0
    private var engine:AVAudioEngine?
    private var player:AVAudioPlayerNode?
    private var systemManaged=false
    private var systemActive=false
    private var tapping=false
    private var timer:DispatchSourceTimer?
    private var partial=[Int16]()
    private let playable=AVAudioFormat(standardFormatWithSampleRate:16000,channels:1)!
    private var observer:NSObjectProtocol?
    private var route:NSObjectProtocol?
    private(set) var received=0
    init(){
        observer=NotificationCenter.default.addObserver(forName:AVAudioSession.interruptionNotification,object:nil,queue:.main){ [weak self] note in
            if note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt == AVAudioSession.InterruptionType.began.rawValue {self?.interrupted?()}
        }
        route=NotificationCenter.default.addObserver(forName:AVAudioSession.routeChangeNotification,object:nil,queue:.main){ [weak self] note in
            guard let self,let value=note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
                  let reason=AVAudioSession.RouteChangeReason(rawValue:value) else{return}
            if reason == .oldDeviceUnavailable {self.headsetRemoved?()}
            guard reason == .newDeviceAvailable || reason == .oldDeviceUnavailable || reason == .routeConfigurationChange else{return}
            self.work.async {
                guard self.systemActive || !self.rx.isEmpty || !self.tx.isEmpty else{return}
                let session=AVAudioSession.sharedInstance()
                try? speakerForBuiltInReceiver(session)
                if self.tx.isEmpty && (self.systemActive || !self.rx.isEmpty) {try? self.startEngine(false)}
            }
        }
    }
    func level(_ peer:String)->Double {levels[peer] ?? 1}
    func setLevel(_ peer:String,_ value:Double){
        levels[peer]=value
        work.async{self.mixerLevels[peer]=value}
    }
    func use(_ peer:String,_ action:String,_ data:String) {
        work.async {
            let f=data.components(separatedBy:"|")
            switch action {
            case "tx":
                guard f.count==3 else{return}
                self.endInput()
                self.tx=f[0]
                self.key=streamKey(f[1])
                self.clients=Set(f[2].components(separatedBy:","))
                self.sequence=0
                do {try self.startInput(f[0])} catch {self.fail(f[0])}
            case "stop": if self.tx==data {self.endInput()}
            case "left": if self.tx==data { self.clients.remove(peer) }
            case "rx":
                if f.count==3 {self.rx[f[0]]=Reception(peer,f[1],f[2]=="1")}
            case "finish", "end":
                self.rx.removeValue(forKey:data)
                if self.rx.isEmpty {self.timer?.cancel();self.timer=nil;self.releaseIfIdle()}
            default:break
            }
        }
    }
    func packet(_ raw:Data){
        work.async { [weak self] in self?.decode(raw) }
    }
    private func decode(_ raw:Data) {
        guard raw.count>23,raw.count<=1400 else{return}
        let n=Int(raw[1]),pos=2+n
        guard n>0,n<=64,raw.count>pos+20,let id=String(data:raw[2..<pos],encoding:.utf8),let s=rx[id] else{return}
        let seq=raw[pos..<(pos+4)].reduce(UInt32(0)) {($0<<8)|UInt32($1)}
        guard seq<UInt32(Int32.max),
            let box=try? AES.GCM.SealedBox(nonce:nonce(seq),ciphertext:raw[(pos+4)..<(raw.count-16)],tag:raw.suffix(16)),
            let plain=try? AES.GCM.open(box,using:s.key,authenticating:raw[1..<(pos+4)]) else{return}
        let frame=KotlinByteArray(size:Int32(plain.count))
        for (i,b) in plain.enumerated(){frame.set(index:Int32(i),value:Int8(bitPattern:b))}
        let time=millis()
        guard s.jitter.add(seq:Int32(seq),frame:frame,now:time) else{return}
        s.last=time
        if timer==nil {
            do {try startEngine(false)}catch{return}
            let t=DispatchSource.makeTimerSource(queue:work)
            t.schedule(deadline:.now(),repeating:.milliseconds(20),leeway:.milliseconds(1))
            t.setEventHandler{[weak self] in self?.mix()}
            timer=t;t.resume()
        }
        if time-s.reported>=180 {
            s.reported=time
            DispatchQueue.main.async{ [weak self] in self?.received += 1;self?.heard?(s.peer,id,raw[0]==3) }
        }
    }
    func projectAudio(managed:Bool,active:Bool) {
        work.async {
            let wasManaged=self.systemManaged
            self.systemManaged=managed || wasManaged;self.systemActive=active
            if managed && active {
                do {try self.startEngine(false)}catch {DeviceReports.sharedOnMain("playback.failed")}
            } else if wasManaged && !active {
                self.timer?.cancel();self.timer=nil;self.rx.removeAll()
                self.endInput()
                self.player?.stop();self.engine?.stop();self.player=nil;self.engine=nil
            }
            self.systemManaged=managed
        }
    }
    private func startEngine(_ mic:Bool)throws {
        if systemManaged && !systemActive {throw Fault.unavailable}
        if let engine,engine.isRunning && (!mic || tapping){return}
        let session=AVAudioSession.sharedInstance()
        try configureIntercomCategory(session,recording:mic || session.recordPermission == .granted)
        try session.setPreferredIOBufferDuration(0.02)
        if !systemManaged {try session.setActive(true)}
        try speakerForBuiltInReceiver(session)
        engine?.stop()
        let e=AVAudioEngine(), p=AVAudioPlayerNode()
        if mic {try? e.inputNode.setVoiceProcessingEnabled(true)}
        e.attach(p);e.connect(p,to:e.mainMixerNode,format:playable)
        try e.start()
        p.play()
        engine=e;player=p
    }
    private func startInput(_ id:String)throws {
        guard let enc=opus_encoder_create(16000,1,2048,nil) else{throw Fault.invalid}
        encoder=enc
        gv_opus_setup(UnsafeMutableRawPointer(enc))
        try startEngine(true)
        guard let input=engine?.inputNode else{throw Fault.unavailable}
        let source=input.outputFormat(forBus:0)
        guard source.sampleRate>0,source.channelCount>0,
            let fmt=AVAudioFormat(commonFormat:.pcmFormatInt16,sampleRate:16000,channels:1,interleaved:false),
            let converter=AVAudioConverter(from:source,to:fmt) else{throw Fault.invalid}
        input.installTap(onBus:0,bufferSize:AVAudioFrameCount(source.sampleRate*0.02),format:source){ [weak self] buf,_ in
            guard let pcm=AVAudioPCMBuffer(pcmFormat:fmt,frameCapacity:AVAudioFrameCount(Double(buf.frameLength)*16000/source.sampleRate+128)) else{return}
            var used=false
            let result=converter.convert(to:pcm,error:nil){ _,status in
                if used{status.pointee = .noDataNow;return nil}
                used=true;status.pointee = .haveData;return buf
            }
            guard result != .error, let ptr=pcm.int16ChannelData?[0] else {
                self?.work.async{ [weak self] in self?.fail(id) };return
            }
            let samples=Array(UnsafeBufferPointer(start:ptr,count:Int(pcm.frameLength)))
            self?.work.async { [weak self] in self?.encode(id,samples) }
        }
        tapping=true
    }
    private func encode(_ id:String,_ samples:[Int16]) {
        guard tx==id,let key,let encoder else{return}
        partial.append(contentsOf:samples)
        while partial.count>=320 {
            var buf=[UInt8](repeating:0,count:1200)
            let count=opus_encode(encoder,partial,320,&buf,1200)
            partial.removeFirst(320)
            guard count>0 else {fail(id);return}
            var counter=sequence.bigEndian
            let header=Data([UInt8(id.utf8.count)])+Data(id.utf8)+withUnsafeBytes(of:&counter){Data($0)}
            guard let encrypted=try? AES.GCM.seal(Data(buf.prefix(Int(count))),using:key,nonce:nonce(sequence),authenticating:header) else{fail(id);return}
            sequence += 1
            let frame=Data([4])+header+encrypted.ciphertext+encrypted.tag
            if radio?.transmit(frame,clients) != true {fail(id);return}
        }
    }
    private func mix(){
        let now=millis()
        let duck=rx.values.contains{$0.priority && now-$0.last<250}
        guard let player,let buf=AVAudioPCMBuffer(pcmFormat:playable,frameCapacity:320),let ptr=buf.floatChannelData?[0] else{return}
        buf.frameLength=320
        var mix=[Float](repeating:0,count:320),ready=false
        for s in rx.values {
            guard let frame=s.jitter.pull(now:now) else{continue}
            let packet=(0..<frame.size).map{UInt8(bitPattern:frame.get(index:$0))}
            var pcm=[Int16](repeating:0,count:320)
            let count=packet.isEmpty ? opus_decode(s.decoder,nil,0,&pcm,320,0) : opus_decode(s.decoder,packet,Int32(packet.count),&pcm,320,0)
            guard count>0 else{continue}
            ready=true
            let scale=Float(mixerLevels[s.peer] ?? 1)*(duck && !s.priority ? 0.15 : 1)/32768
            for i in 0..<Int(count){mix[i]+=Float(pcm[i])*scale}
        }
        if ready {
            for i in 0..<320 {ptr[i]=max(-1,min(1,mix[i]))}
            player.scheduleBuffer(buf,completionHandler:nil)
        }
    }
    private func fail(_ id:String){
        guard tx==id else{return}
        endInput()
        DispatchQueue.main.async{[weak self] in self?.failed?(id)}
    }
    private func endInput(){
        if tapping{engine?.inputNode.removeTap(onBus:0);tapping=false}
        if let encoder{opus_encoder_destroy(encoder)}
        encoder=nil;key=nil;tx="";partial.removeAll()
        if !rx.isEmpty {engine?.stop();engine=nil;player=nil;try? startEngine(false)}
        releaseIfIdle()
    }
    private func releaseIfIdle(){
        guard tx.isEmpty && rx.isEmpty && !systemActive else{return}
        player?.stop();engine?.stop();player=nil;engine=nil
        if !systemManaged {try? AVAudioSession.sharedInstance().setActive(false,options:.notifyOthersOnDeactivation)}
    }
    func disable(){work.async{self.rx.removeAll();self.timer?.cancel();self.timer=nil;self.endInput()}}
    deinit{
        if let observer{NotificationCenter.default.removeObserver(observer)}
        if let route{NotificationCenter.default.removeObserver(route)}
        if let encoder{opus_encoder_destroy(encoder)}
        timer?.cancel();engine?.stop()
    }
}
