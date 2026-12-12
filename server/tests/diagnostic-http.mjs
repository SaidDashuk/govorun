// Creates and deletes one disposable project using fresh device keys.
import { generateKeyPairSync, randomUUID, sign } from "node:crypto";
import assert from "node:assert/strict";

const api=new URL(process.argv[2]);
assert(api.protocol==="https:" || ["127.0.0.1","localhost"].includes(api.hostname));
function phone(){
  const {privateKey,publicKey}=generateKeyPairSync("ec",{namedCurve:"prime256v1"});
  const {x,y}=publicKey.export({format:"jwk"});
  const point=Buffer.concat([Buffer.of(4),Buffer.from(x,"base64url"),Buffer.from(y,"base64url")]).toString("base64url");
  return {id:point+"."+point,sign:text=>sign("sha256",Buffer.from(text),privateKey).toString("base64url")};
}
async function post(body,token="",status=200){
  const res=await fetch(api,{method:"POST",redirect:"error",signal:AbortSignal.timeout(15000),
    headers:{"content-type":"application/json",...(token?{authorization:"Bearer "+token}:{})},body:JSON.stringify(body)});
  assert.equal(res.status,status,body.method+" status "+res.status);
  if(status===200){const reply=await res.json();assert(reply.success);return reply.data}
}
async function login(device){
  const {nonce}=await post({method:"open",id:device.id});
  return (await post({method:"open",id:device.id,nonce,proof:device.sign("govorun/2:"+nonce)})).token;
}
const owner=phone(),member=phone(),outsider=phone();
const a=await login(owner),b=await login(member),c=await login(outsider);
const room=randomUUID()+"~"+owner.id;
const book=[{op:"create",target:"empty",value:"Diagnostics test",name:"Owner"},
            {op:"add",target:member.id,value:"",name:"Member"}].map((change,seq)=>{
  const event={room,seq,key:randomUUID(),actor:owner.id,...change};
  return {...event,sig:owner.sign(JSON.stringify(event))};
});
const read={method:"diagRead",room};
const write={method:"diagWrite",room,platform:"android",model:"Integration test",version:"0.3.0-alpha02",system:"API 36",
  events:[{id:randomUUID(),at:Date.now(),code:"nsd.discovery.failed",value:7,count:0,error:"permission"}]};
try{
  await post({method:"sync3",state:{active:room,rooms:[room],books:{[room]:book}},ack:[],send:[]},a);
  assert.deepEqual((await post(read,a)).devices,[]);
  await post(write,"",401);
  await post(write,c,403);
  assert.equal((await post(write,b)).ack,write.events[0].id);
  assert.equal((await post(write,b)).ack,write.events[0].id);
  const devices=(await post(read,a)).devices;
  assert.equal(devices.length,1);assert.equal(devices[0].device,member.id);
  const events=(await post({...read,device:member.id},a)).events;
  assert.equal(events.length,1);assert.equal(events[0].value,7);
  await post(read,b,403);await post({...read,device:member.id},c,403);
} finally {
  const reply=await post({method:"delete3",room,confirm:room},a);
  assert.equal(reply.deleted,true);
}
await post(read,a,403);
console.log("OK · authenticated upload, duplicate retry, admin read, access checks, disposable project removed");
