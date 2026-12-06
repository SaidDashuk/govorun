import Foundation
import Security
import CryptoKit
import SQLite3

extension Data {
    var url: String { base64EncodedString().replacingOccurrences(of:"+",with:"-").replacingOccurrences(of:"/",with:"_").replacingOccurrences(of:"=",with:"") }
    var hex: String { map { String(format:"%02x",$0) }.joined() }
    init?(url:String) {
        var s=url.replacingOccurrences(of:"-",with:"+").replacingOccurrences(of:"_",with:"/")
        while s.count % 4 != 0 { s += "=" }
        self.init(base64Encoded:s)
    }
}
enum Fault:Error { case invalid, unavailable }
func randomToken() -> String { UUID().uuidString.lowercased() }

final class Identity {
    private let signing:P256.Signing.PrivateKey
    private let agreement:P256.KeyAgreement.PrivateKey
    let master:SymmetricKey
    var id:String { signing.publicKey.x963Representation.url+"."+agreement.publicKey.x963Representation.url }
    init() throws {
        let query:[String:Any]=[kSecClass as String:kSecClassGenericPassword,kSecAttrService as String:"ru.govorun.keys",kSecAttrAccount as String:"device"]
        var item:CFTypeRef?
        var q=query;q[kSecReturnData as String]=true
        let result=SecItemCopyMatching(q as CFDictionary,&item)
        if result == errSecSuccess, let data=item as? Data, data.count==96 {
            signing=try P256.Signing.PrivateKey(rawRepresentation:data.prefix(32))
            agreement=try P256.KeyAgreement.PrivateKey(rawRepresentation:data.subdata(in:32..<64))
            master=SymmetricKey(data:data.suffix(32))
        } else if result == errSecItemNotFound {
            let sk=P256.Signing.PrivateKey(), ex=P256.KeyAgreement.PrivateKey(), local=SymmetricKey(size:.bits256)
            signing=sk;agreement=ex;master=local
            var put=query
            put[kSecValueData as String]=sk.rawRepresentation+ex.rawRepresentation+local.withUnsafeBytes{Data($0)}
            put[kSecAttrAccessible as String]=kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            guard SecItemAdd(put as CFDictionary,nil)==errSecSuccess else {throw Fault.unavailable}
        } else {throw Fault.unavailable}
    }
    func sign(_ s:String) -> String {
        (try? signing.signature(for:Data(s.utf8)).derRepresentation.url) ?? ""
    }
    func verify(_ who:String,_ text:String,_ signature:String)->Bool {
        guard let data=Data(url:String(who.prefix(87))),let pub=try? P256.Signing.PublicKey(x963Representation:data),
              let bytes=Data(url:signature),let sig=try? P256.Signing.ECDSASignature(derRepresentation:bytes) else {return false}
        return pub.isValidSignature(sig,for:Data(text.utf8))
    }
    private func key(_ peer:String)throws->SymmetricKey{
        guard peer.utf8.count==175,peer != id,let data=Data(url:String(peer.suffix(87))) else {throw Fault.invalid}
        let remote=try P256.KeyAgreement.PublicKey(x963Representation:data)
        let pair=[id,peer].sorted().joined(separator:"|")
        return try agreement.sharedSecretFromKeyAgreement(with:remote).hkdfDerivedSymmetricKey(using:SHA256.self,salt:Data("govorun/1".utf8),sharedInfo:Data(pair.utf8),outputByteCount:32)
    }
    func encrypt(_ peer:String,_ text:String)throws->Data{
        guard let value=try AES.GCM.seal(Data(text.utf8),using:key(peer),authenticating:Data((id+">"+peer).utf8)).combined else{throw Fault.invalid}
        return value
    }
    func decrypt(_ peer:String,_ bytes:Data)throws->String{
        let value=try AES.GCM.open(AES.GCM.SealedBox(combined:bytes),using:key(peer),authenticating:Data((peer+">"+id).utf8))
        guard let text=String(data:value,encoding:.utf8) else{throw Fault.invalid}
        return text
    }
}
final class Vault {
    private var db:OpaquePointer?
    private let master:SymmetricKey
    let folder:URL
    init(_ key:SymmetricKey)throws{
        master=key
        let fm=FileManager.default
        var dir=try fm.url(for:.applicationSupportDirectory,in:.userDomainMask,appropriateFor:nil,create:true)
            .appendingPathComponent("Govorun",isDirectory:true)
        try fm.createDirectory(at:dir,withIntermediateDirectories:true)
        var v=URLResourceValues();v.isExcludedFromBackup=true;try dir.setResourceValues(v)
        folder=dir
        guard sqlite3_open(dir.appendingPathComponent("project.sqlite").path,&db)==SQLITE_OK,
            sqlite3_exec(db,"CREATE TABLE IF NOT EXISTS local(id INT PRIMARY KEY, v BLOB NOT NULL)",nil,nil,nil)==SQLITE_OK else {throw Fault.unavailable}
    }
    func load()throws->String{
        var stmt:OpaquePointer?
        guard sqlite3_prepare_v2(db,"SELECT v FROM local WHERE id=1",-1,&stmt,nil)==SQLITE_OK else{throw Fault.unavailable}
        defer{sqlite3_finalize(stmt)}
        let status=sqlite3_step(stmt)
        if status==SQLITE_DONE{return ""}
        guard status==SQLITE_ROW,let blob=sqlite3_column_blob(stmt,0)else{throw Fault.invalid}
        let bytes=Data(bytes:blob,count:Int(sqlite3_column_bytes(stmt,0)))
        let value=try AES.GCM.open(AES.GCM.SealedBox(combined:bytes),using:master)
        guard let s=String(data:value,encoding:.utf8)else{throw Fault.invalid};return s
    }
    func save(_ s:String)throws{
        guard let value=try AES.GCM.seal(Data(s.utf8),using:master).combined else{throw Fault.invalid}
        var stmt:OpaquePointer?
        guard sqlite3_prepare_v2(db,"INSERT OR REPLACE INTO local VALUES(1,?)",-1,&stmt,nil)==SQLITE_OK else{throw Fault.unavailable}
        defer{sqlite3_finalize(stmt)}
        let ok=value.withUnsafeBytes { p in
            sqlite3_bind_blob(stmt,1,p.baseAddress,Int32(p.count),nil)==SQLITE_OK && sqlite3_step(stmt)==SQLITE_DONE
        }
        if !ok{throw Fault.unavailable}
    }
    func has(_ hash:String)->Bool{
        valid(hash) && FileManager.default.fileExists(atPath:folder.appendingPathComponent(hash).path)
    }
    func valid(_ hash:String)->Bool{hash.count==64 && hash.allSatisfy{$0.isHexDigit}}
    func put(_ data:Data)throws->String {
        let hash=Data(SHA256.hash(data:data)).hex
        guard let bytes=try AES.GCM.seal(data,using:master,authenticating:Data(hash.utf8)).combined else{throw Fault.invalid}
        try bytes.write(to:folder.appendingPathComponent(hash),options:[.atomic,.completeFileProtectionUntilFirstUserAuthentication])
        return hash
    }
    func get(_ hash:String)throws->Data {
        guard valid(hash)else{throw Fault.invalid}
        let data=try Data(contentsOf:folder.appendingPathComponent(hash))
        return try AES.GCM.open(AES.GCM.SealedBox(combined:data),using:master,authenticating:Data(hash.utf8))
    }
    deinit{sqlite3_close(db)}
}
