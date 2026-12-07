import http from 'node:http';
import { createHash, createHmac, createPublicKey, randomBytes, verify } from 'node:crypto';
import { pathToFileURL } from 'node:url';

const maxBodyBytes = 12_000_000;
const maxEnvelopeBytes = 11_500_000;
const mailboxLifetime = 45_000;
const envelopeLifetime = 30_000;
const challengeLifetime = 30_000;
const maxSessions = 2048;
const maxQueuedBytes = 64_000_000;
const devicePattern = /^[A-Za-z0-9_-]{87}\.[A-Za-z0-9_-]{87}$/;
const tokenPattern = /^[A-Za-z0-9_-]+$/;
// SubjectPublicKeyInfo prefix for an uncompressed P-256 public key.
const spkiPrefix = Buffer.from('3059301306072a8648ce3d020106082a8648ce3d030107034200', 'hex');

function validDevice(id) {
  return typeof id === 'string' && devicePattern.test(id);
}

function verifyProof(id, nonce, proof) {
  if (typeof proof !== 'string' || proof.length > 112 || !tokenPattern.test(proof)) return false;
  try {
    const pub = Buffer.from(id.split('.')[0], 'base64url');
    const key = createPublicKey({ key: Buffer.concat([spkiPrefix, pub]), format: 'der', type: 'spki' });
    return verify('sha256', Buffer.from('govorun-relay/1:' + nonce), key, Buffer.from(proof, 'base64url'));
  } catch {
    return false;
  }
}

function result(res, status, body) {
  res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
  res.end(JSON.stringify(body));
}

async function readJson(req) {
  let count = 0;
  const chunks = [];
  for await (const chunk of req) {
    count += chunk.length;
    if (count > maxBodyBytes) throw new Error('oversized body');
    chunks.push(chunk);
  }
  const parsed = JSON.parse(Buffer.concat(chunks).toString('utf8'));
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('invalid body');
  return parsed;
}

export function createRelay({ turnUrls = [], turnSecret = '' } = {}) {
  const sessions = new Map();
  const byId = new Map();
  const challenges = new Map();
  let queuedBytes = 0;

  function release(frame) { queuedBytes -= frame.body.length; }

  function cleanup(now) {
    for (const [nonce, challenge] of challenges) if (challenge.until < now) challenges.delete(nonce);
    for (const [auth, session] of sessions) {
      if (session.until < now) {
        for (const frame of session.inbox) release(frame);
        sessions.delete(auth);
        if (byId.get(session.id) === session) byId.delete(session.id);
      } else {
        session.inbox = session.inbox.filter(frame => {
          if (frame.until >= now) return true;
          release(frame);
          return false;
        });
        for (const [id, until] of session.sent) if (until < now) session.sent.delete(id);
      }
    }
  }

  function open(res, body, now) {
    if (!validDevice(body.id)) return result(res, 400, {});
    if (!body.nonce && !body.proof) {
      if (challenges.size >= 4096) return result(res, 429, {});
      const nonce = randomBytes(24).toString('base64url');
      challenges.set(nonce, { device: body.id, until: now + challengeLifetime });
      return result(res, 200, { nonce });
    }
    const challenge = challenges.get(body.nonce);
    if (!challenge || challenge.device !== body.id || challenge.until < now ||
        !verifyProof(body.id, body.nonce, body.proof)) return result(res, 401, {});
    challenges.delete(body.nonce);

    const previous = byId.get(body.id);
    if (!previous && sessions.size >= maxSessions) return result(res, 429, {});
    if (previous) sessions.delete(previous.auth);
    const auth = randomBytes(32).toString('base64url');
    const session = { id: body.id, auth, until: now + mailboxLifetime,
      inbox: previous?.inbox ?? [], sent: previous?.sent ?? new Map() };
    byId.set(session.id, session);
    sessions.set(auth, session);
    return result(res, 200, { token: auth });
  }

  function credentials(device, now) {
    if (!turnUrls.length) return { urls: [], user: '', credential: '' };
    if (!turnSecret) return { urls: turnUrls.filter(url => /^stuns?:/.test(url)), user: '', credential: '' };
    const hour = Math.floor(now / 3_600_000) * 3600;
    const label = createHash('sha256').update(device).digest('hex').slice(0, 16);
    const user = (hour + (8 * 3600)) + ':' + label;
    const credential = createHmac('sha1', turnSecret).update(user).digest('base64');
    return { urls: turnUrls, user, credential };
  }

  function exchange(req, res, body, now) {
    const header = req.headers.authorization ?? '';
    const session = header.startsWith('Bearer ') ? sessions.get(header.slice(7)) : undefined;
    if (!session || session.until < now) return result(res, 401, {});
    if (!Array.isArray(body.contacts) || body.contacts.length > 256 ||
        !Array.isArray(body.send) || body.send.length > 24) return result(res, 400, {});
    session.until = now + mailboxLifetime;
    const accepted = [];
    for (const frame of body.send) {
      if (!frame || !validDevice(frame.to) || frame.to === session.id ||
          typeof frame.id !== 'string' || frame.id.length < 8 || frame.id.length > 64 || !tokenPattern.test(frame.id) ||
          typeof frame.body !== 'string' || frame.body.length < 38 ||
          frame.body.length > maxEnvelopeBytes || !tokenPattern.test(frame.body)) continue;
      if (session.sent.has(frame.id)) { accepted.push(frame.id); continue; }
      const destination = byId.get(frame.to);
      if (!destination || destination.until < now || destination.inbox.length >= 128 ||
          queuedBytes + frame.body.length > maxQueuedBytes || session.sent.size >= 2048) continue;
      queuedBytes += frame.body.length;
      destination.inbox.push({ from: session.id, id: frame.id, body: frame.body, until: now + envelopeLifetime });
      session.sent.set(frame.id, now + envelopeLifetime);
      accepted.push(frame.id);
    }

    const receive = [];
    let bytes = 0;
    while (session.inbox.length && receive.length < 24) {
      const frame = session.inbox[0];
      if (bytes + frame.body.length + 290 > maxBodyBytes - 4096) break;
      session.inbox.shift();
      release(frame);
      if (frame.until < now) continue;
      bytes += frame.body.length + 290;
      receive.push({ from: frame.from, id: frame.id, body: frame.body });
    }
    const online = [...new Set(body.contacts.filter(id => id !== session.id && validDevice(id) && byId.has(id)))];
    return result(res, 200, { online, accepted, receive, ice: credentials(session.id, now) });
  }

  let lastCleanup = 0;
  const server = http.createServer({ requestTimeout: 12_000, headersTimeout: 8_000 }, async (req, res) => {
    if (req.method === 'GET' && req.url === '/healthz') return result(res, 200, { status: 'ok' });
    if (req.method !== 'POST' || !['/v1/relay/open', '/v1/relay/exchange'].includes(req.url))
      return result(res, 404, {});
    if (Number(req.headers['content-length']) > maxBodyBytes) return result(res, 413, {});
    try {
      const body = await readJson(req);
      const now = Date.now();
      if (now - lastCleanup > 5_000) { cleanup(now); lastCleanup = now; }
      if (req.url.endsWith('/open')) return open(res, body, now);
      return exchange(req, res, body, now);
    } catch {
      if (!res.headersSent && !res.destroyed) result(res, 400, {});
    }
  });
  server.maxConnections = 1024;
  return server;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const host = process.env.GOVORUN_HOST ?? '127.0.0.1';
  const port = Number(process.env.GOVORUN_PORT ?? 5078);
  const turnUrls = (process.env.GOVORUN_TURN_URLS ?? '').split(',').map(value => value.trim())
    .filter(value => /^(stun|stuns|turn|turns):[a-zA-Z0-9.[\]:?=\-]+$/.test(value));
  createRelay({ turnUrls, turnSecret: process.env.GOVORUN_TURN_SECRET ?? '' }).listen(port, host, () => {
    console.log('Govorun relay listening at ' + host + ':' + port);
  });
}
