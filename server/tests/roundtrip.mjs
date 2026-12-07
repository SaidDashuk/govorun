// Explicit integration test. Use a disposable server, creates one random test project.
import { generateKeyPairSync, sign, randomBytes } from "node:crypto";
import { strict as assert } from "node:assert";
const api = process.argv[2];
if (!api || !/^https:\/\//.test(api)) throw Error("Provide an HTTPS test endpoint");
const random = () => randomBytes(18).toString("base64url");
function key() {
  const {privateKey,publicKey} = generateKeyPairSync("ec",{namedCurve:"prime256v1"});
  const {x,y} = publicKey.export({format:"jwk"});
  const point = Buffer.concat([Buffer.of(4), Buffer.from(x,"base64url"), Buffer.from(y,"base64url")]);
  return { point:point.toString("base64url"), sign:text => sign("sha256",Buffer.from(text),privateKey).toString("base64url") };
}
async function post(body, token) {
  const res = await fetch(api, {method:"POST",redirect:"error",signal:AbortSignal.timeout(12000),
    headers:{"content-type":"application/json", ...(token?{authorization:"Bearer "+token}:{})},body:JSON.stringify(body)});
  assert.equal(res.status,200,"status "+res.status+" in "+body.method);
  const {success,data}=await res.json();
  assert(success && data.version===2 && data.service==="govorun");
  return data;
}
async function phone() {
  const signing = key(), id=signing.point+"."+key().point;
  const {nonce}=await post({method:"open",id});
  const {token}=await post({method:"open",id,nonce,proof:signing.sign("govorun/2:"+nonce)});
  const call=(state,extra={})=>post({method:"exchange",state,...extra},token);
  return {id,call,change:entry=>({...entry,sig:signing.sign(JSON.stringify(entry))})};
}
const a=await phone(), b=await phone(), stranger=await phone();
const room=random()+"~"+a.id;
const log=[a.change({room,seq:0,key:random(),actor:a.id,op:"create",target:"empty",value:"Govorun smoke",name:"Test A"})];
const base={rooms:[room],active:room}, admin={...base,books:{[room]:log}};
const first=await a.call(admin);
console.log("Authenticated project created. Gateway configured",!!first.gateway && !!first.ticket);
let ws;
const event=async socket=>new Promise((resolve,reject)=>{
  const t=setTimeout(()=>reject(Error("no event")),8000);
  socket.addEventListener("message",m=>{clearTimeout(t);resolve(m.data)},{once:true});
  socket.addEventListener("error",()=>{clearTimeout(t);reject(Error("socket error"))},{once:true});
});
if (process.argv.includes("--events")) {
  ws=new WebSocket(first.gateway);
  ws.addEventListener("open",()=>ws.send(first.ticket));
  const auth=JSON.parse(await event(ws));
  assert(auth.ready && auth.ice?.urls.length>0 && auth.media?.token);
  if (process.argv.includes("--turn")) await (await import("./turn.mjs")).checkTurn(auth.ice);
}
const waiting={waiting:{room,ticket:random(),admins:[a.id],name:"Test B"}};
const wake=ws && event(ws);
const before=await b.call(waiting);
assert(!before.online.length && !Object.keys(before.hints).length);
if(ws) {
  const notify=new WebSocket(before.gateway);
  notify.addEventListener("open",()=>notify.send(before.ticket));
  assert(JSON.parse(await event(notify)).ready);
  assert.equal(await wake,"sync");
  notify.close(); ws.close();
  console.log("Authenticated event, temporary TURN / SFU grant and project wake OK");
}
assert.equal((await a.call(base)).requests[0].key,b.id);
log.push(a.change({room,seq:1,key:random(),actor:a.id,op:"add",target:b.id,value:"",name:"Test B"}));
await a.call(admin,{lan:"192.168.55.7:43003"});
assert.equal((await b.call(waiting)).books[room].length,2);
const frame={id:random(),to:b.id,room,body:random()};
const hidden=await stranger.call(base,{send:[frame]});
assert(!hidden.accepted.length && !hidden.online.length && !Object.keys(hidden.books).length);
assert.equal((await a.call(base,{lan:"192.168.55.8:43004",send:[frame]})).accepted.length,1);
const received=await b.call(base);
assert.equal(received.hints[a.id],"192.168.55.8:43004");
assert.equal(received.receive[0].id,frame.id);
assert.equal((await b.call(base,{ack:[frame.id]})).receive.length,0);
console.log("OK. Join, approval, address change, access isolation, delivery and ACK.");
if (process.argv.includes("--media")) {
  const {spawn}=await import("node:child_process");
  const total=Number(process.argv.at(-1));
  assert(Number.isInteger(total)&&total>0&&total<=30);
  const clients=[a,b];
  while(clients.length<total+1) {
    const p=await phone();
    log.push(a.change({room,seq:log.length,key:random(),actor:a.id,op:"add",target:p.id,value:"",name:"Test "+clients.length}));
    clients.push(p);
  }
  await a.call(admin);
  const grants=[];
  for(const p of clients) {
    const grant=await p.call(base);
    const conn=new WebSocket(grant.gateway);
    conn.addEventListener("open",()=>conn.send(grant.ticket));
    const msg=JSON.parse(await event(conn));
    conn.close();
    assert(msg.ready && msg.media && msg.media.url.startsWith("wss://"));
    grants.push(msg.media);
  }
  const client=spawn(process.env.GOVORUN_PYTHON||"python3",["server/tests/sfu.py"],{stdio:["pipe","inherit","inherit"]});
  const result=new Promise((ok,fail)=>{client.on("exit",ok);client.on("error",fail)});
  client.stdin.end(JSON.stringify(grants));
  assert.equal(await result,0,"SFU test");
}
