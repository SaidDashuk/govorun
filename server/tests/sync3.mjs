// Public availability probe. Creates a temporary login, without a project or user content.
import { generateKeyPairSync, sign } from "node:crypto";
import { strict as assert } from "node:assert";
const api = process.argv[2];
if (!api || !/^https:\/\//.test(api)) throw Error("Provide an HTTPS test endpoint");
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
  const data=await post({method:"sync3",state:{rooms:[]},send:[],ack:[]},token);
  for (const field of ["hints","ice","gateway","ticket","wake","scope"]) assert(!(field in data));
  assert.deepEqual(data.online,[]);
  assert.deepEqual(data.receive,[]);
  assert.deepEqual(data.accepted,[]);
  assert.equal(data.themeAt,0);
}
await phone();
console.log("OK · signed HTTPS sync3, no media credentials or LAN directory");
