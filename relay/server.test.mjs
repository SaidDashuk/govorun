import { createHmac, generateKeyPairSync, sign } from 'node:crypto';
import assert from 'node:assert/strict';
import { once } from 'node:events';
import test from 'node:test';
import { createRelay } from './server.mjs';

function device() {
  const keys = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const publicKey = keys.publicKey.export({ type: 'spki', format: 'der' }).subarray(-65).toString('base64url');
  return {
    id: publicKey + '.' + publicKey,
    prove: nonce => sign('sha256', Buffer.from('govorun-relay/1:' + nonce), keys.privateKey).toString('base64url'),
  };
}

test('authenticates devices and delivers a frame to its selected mailbox once', async t => {
  const turnSecret = 'test-secret';
  const turnUrls = ['turns:turn.example.invalid:5349?transport=tcp'];
  const server = createRelay({ turnUrls, turnSecret });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(() => server.close());

  async function post(path, body, token = '') {
    const headers = { 'Content-Type': 'application/json' };
    if (token) headers.Authorization = 'Bearer ' + token;
    const result = await fetch('http://127.0.0.1:' + server.address().port + '/v1/relay/' + path,
      { method: 'POST', headers, body: JSON.stringify(body) });
    return { status: result.status, body: await result.json() };
  }

  async function connect(peer) {
    const { body: { nonce } } = await post('open', { id: peer.id });
    const proof = peer.prove(nonce);
    const login = await post('open', { id: peer.id, nonce, proof });
    assert.equal(login.status, 200);
    assert.equal((await post('open', { id: peer.id, nonce, proof })).status, 401);
    return login.body.token;
  }

  const admin = device();
  const guest = device();
  const other = device();
  const ticket = await post('open', { id: admin.id });
  assert.equal((await post('open', { id: admin.id, nonce: ticket.body.nonce,
    proof: guest.prove(ticket.body.nonce) })).status, 401);
  const adminToken = await connect(admin);
  const guestToken = await connect(guest);
  const otherToken = await connect(other);
  const frame = { id: 'message-1', to: admin.id, body: 'ciphertextFixture'.repeat(5) };

  const sent = await post('exchange', { contacts: [admin.id], send: [frame, frame] }, guestToken);
  assert.deepEqual(sent.body.online, [admin.id]);
  assert.deepEqual(sent.body.accepted, ['message-1', 'message-1']);
  assert.deepEqual(sent.body.ice.urls, turnUrls);
  assert.equal(sent.body.ice.credential,
    createHmac('sha1', turnSecret).update(sent.body.ice.user).digest('base64'));

  const scan = { contacts: [], send: [] };
  assert.equal((await post('exchange', scan)).status, 401);
  assert.deepEqual((await post('exchange', scan, otherToken)).body.receive, []);
  assert.deepEqual((await post('exchange', scan, adminToken)).body.receive,
    [{ id: 'message-1', from: guest.id, body: frame.body }]);
  assert.deepEqual((await post('exchange', scan, adminToken)).body.receive, []);
});
