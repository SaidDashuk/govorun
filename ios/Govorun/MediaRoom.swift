import Foundation
import CryptoKit
import LiveKit
import class GovorunCore.MediaConfig

// Only participant hashes are sent to the SFU. The session supplies per-sender E2EE keys.
final class MediaRoom {
    private var room: LiveKit.Room?
    private var provider: BaseKeyProvider?
    private var id = ""
    private var retry = Date.distantPast
    private var connecting = false
    private var permissions = [ParticipantTrackPermission]()
    private var keys = [String:String]()
    private var identities = [String:String]()
    private var serial = 0
    private var capture = false
    private var operation: Task<Void,Never>?
    var failed: (() -> Void)?
    private func handle(_ key:String) -> String {
        if let found=identities[key] {return found}
        let hash=Data(SHA256.hash(data:Data(key.utf8))).hex
        identities[key]=hash
        return hash
    }
    func configure(_ grant:MediaConfig?,_ active:String,_ needed:Bool) {
        guard needed,let grant,!active.isEmpty,grant.room==handle(active),grant.url.hasPrefix("wss://") else {
            if room != nil {leave()}
            return
        }
        if room != nil && id != grant.room {leave()}
        if connecting || room?.connectionState == .connected || room?.connectionState == .reconnecting {return}
        guard Date()>=retry else {return}
        if room != nil {leave()}
        retry=Date().addingTimeInterval(15)
        let options=KeyProviderOptions(sharedKey:false,discardFrameWhenCryptorNotReady:true)
        let key=BaseKeyProvider(options:options)
        let current=LiveKit.Room(roomOptions:RoomOptions(encryptionOptions:EncryptionOptions(keyProvider:key),reportRemoteTrackStatistics:true))
        room=current
        provider=key
        id=grant.room
        connecting=true
        Task { @MainActor [weak self] in
            do {
                try await current.connect(url:grant.url,token:grant.token)
                guard let self,self.room === current else {await current.disconnect();return}
                try await current.localParticipant.setTrackSubscriptionPermissions(allParticipantsAllowed:false)
                guard self.room === current else {return}
                for (who,value) in self.keys {key.setKey(key:value,participantId:self.handle(who))}
                self.connecting=false
            } catch {
                if self?.room === current {self?.leave()}
            }
        }
    }
    func participants(_ peers:[String])->[String] {
        guard let room,!connecting,room.connectionState == .connected else {return []}
        let online=Set(room.remoteParticipants.keys.map { $0.stringValue })
        return peers.filter {online.contains(handle($0))}
    }
    func action(_ me:String,_ peer:String,_ action:String,_ data:String) {
        switch action {
        case "sfuKey":
            keys[peer]=data
            provider?.setKey(key:data,participantId:handle(peer))
        case "sfuReset":
            for key in keys.keys {provider?.setKey(key:randomToken(),participantId:handle(key))}
            keys.removeAll()
        case "sfuSet":
            permissions=[]
            let fields=data.split(separator:"|",maxSplits:1)
            guard let room,fields.count==2 else {return}
            let peers=fields[1].split(separator:",").map{handle(String($0))}
            let rights=room.remoteParticipants.compactMap { (key,value) -> ParticipantTrackPermission? in
                guard peers.contains(key.stringValue),let sid=value.sid else {return nil}
                return ParticipantTrackPermission(participantSid:sid.stringValue,allTracksAllowed:true)
            }
            guard peers.count==rights.count else {return}
            provider?.setKey(key:String(fields[0]),participantId:handle(me))
            permissions=rights
        case "sfuClear": permissions=[];microphone(false)
        case "sfuTalk": microphone(true)
        case "sfuMute": microphone(false)
        default: break
        }
    }
    private func microphone(_ enable:Bool) {
        guard let current=room else {return}
        serial += 1
        let n=serial, previous=operation, rights=permissions
        operation=Task { @MainActor [weak self] in
            await previous?.value
            guard let self,self.room === current,self.serial==n else {return}
            do {
                if enable {
                    guard !rights.isEmpty else {self.failed?();return}
                    try await current.localParticipant.setTrackSubscriptionPermissions(allParticipantsAllowed:false,trackPermissions:rights)
                    guard self.room === current,self.serial==n else {return}
                } else if !self.capture {return}
                _ = try await current.localParticipant.setMicrophone(enabled:enable)
                self.capture=enable
                if enable && (self.room !== current || self.serial != n) {
                    _ = try await current.localParticipant.setMicrophone(enabled:false)
                    self.capture=false
                }
            } catch {
                if self.room === current {self.leave();self.failed?()}
            }
        }
    }
    func incomingStats() -> (Int64,Int64) {
        var got:Int64=0, lost:Int64=0
        guard let room else {return (0,0)}
        for who in room.remoteParticipants.values {
            for publication in who.audioTracks {
                guard let statistics=publication.track?.statistics else {continue}
                for stream in statistics.inboundRtpStream {
                    got += Int64(clamping:stream.packetsReceived ?? 0)
                    lost += max(0,stream.packetsLost ?? 0)
                }
            }
        }
        return (got,lost)
    }
    func leave() {
        serial += 1
        let old=room
        room=nil
        id=""
        capture=false
        connecting=false
        provider=nil
        permissions=[]
        keys.removeAll()
        Task {await old?.disconnect()}
    }
}
