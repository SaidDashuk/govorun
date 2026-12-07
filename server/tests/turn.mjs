import {createSocket} from "node:dgram";
import {createHash,createHmac,randomBytes} from "node:crypto";
import {strict as assert} from "node:assert";
function attr(type,bytes) {
  const part=Buffer.alloc(4+Math.ceil(bytes.length/4)*4);
  part.writeUInt16BE(type);part.writeUInt16BE(bytes.length,2);bytes.copy(part,4);
  return part;
}
// RFC 8489 MESSAGE-INTEGRITY covers the header with its adjusted length and all previous attributes.
function packet(type,items,key) {
  const head=Buffer.alloc(20);
  head.writeUInt16BE(type); head.writeUInt32BE(0x2112a442,4);
  randomBytes(12).copy(head,8);
  const body=Buffer.concat(items);
  head.writeUInt16BE(body.length+(key?24:0),2);
  const msg=Buffer.concat([head,body]);
  return key ? Buffer.concat([msg,attr(8,createHmac("sha1",key).update(msg).digest())]) : msg;
}
function field(msg,type) {
  for(let p=20;p+4<=msg.length;) {
    const size=msg.readUInt16BE(p+2);
    if(msg.readUInt16BE(p)===type) return msg.subarray(p+4,p+4+size);
    p+=4+Math.ceil(size/4)*4;
  }
  throw Error("TURN response attribute missing: "+type);
}
export async function checkTurn(ice) {
  const [scheme,host,port]=ice.urls.find(x=>x.startsWith("turn:")&&x.endsWith("?transport=udp")).split(/[?:]/);
  assert.equal(scheme,"turn");
  const socket=createSocket("udp4");
  const call=(msg)=>new Promise((resolve,reject)=>{
    const t=setTimeout(()=>reject(Error("TURN timeout")),4500);
    socket.once("message",reply=>{
      clearTimeout(t);
      if(!reply.subarray(8,20).equals(msg.subarray(8,20))) return reject(Error("transaction mismatch"));
      resolve(reply);
    });
    socket.send(msg,Number(port),host);
  });
  try {
    const binding=await call(packet(1,[]));
    assert.equal(binding.readUInt16BE(),0x101);
    const udp=attr(0x19,Buffer.from([17,0,0,0]));
    const challenge=await call(packet(3,[udp]));
    assert.equal(challenge.readUInt16BE(),0x113);
    const realm=field(challenge,0x14), nonce=field(challenge,0x15);
    const auth=[attr(6,Buffer.from(ice.user)),attr(0x14,realm),attr(0x15,nonce)];
    const key=createHash("md5").update(ice.user+":"+realm.toString()+":"+ice.credential).digest();
    const allocated=await call(packet(3,[udp,...auth],key));
    assert.equal(allocated.readUInt16BE(),0x103);
    const relayPort=field(allocated,0x16).readUInt16BE(2)^0x2112;
    assert(relayPort>0);
    const released=await call(packet(4,[attr(0x0d,Buffer.alloc(4)),...auth],key));
    assert.equal(released.readUInt16BE(),0x104);
    console.log("STUN Binding, authenticated TURN Allocate, and release OK");
  } finally {socket.close()}
}
