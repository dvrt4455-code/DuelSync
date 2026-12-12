// DuelSync backend: keeps track of who has the mod, passes challenges between players,
// and decides when two challenged players actually landed in the same duel.
//
// Protocol: one JSON object per line over TCP.
// No npm packages needed. Run with:  node server.js   (Node 18+)

'use strict';
const net = require('net');
const crypto = require('crypto');

const cfg = {
  port: int('PORT', 25600),
  host: process.env.HOST || '0.0.0.0',
  // Accept accounts without checking them with Mojang. Only for local testing!
  allowOffline: /^(1|true|yes)$/i.test(process.env.ALLOW_OFFLINE || ''),
  maxAttempts: int('MAX_ATTEMPTS', 15),
  requeueDelayMs: int('REQUEUE_DELAY_MS', 2500),      // wait before requeueing (players not in a match yet)
  reportWindowMs: int('REPORT_WINDOW_MS', 10000),     // after one player lands, how long to wait for the other
  attemptTimeoutMs: int('ATTEMPT_TIMEOUT_MS', 60000), // nobody reported a server at all
  verifyTimeoutMs: int('VERIFY_TIMEOUT_MS', 20000),   // same server, waiting for countdown ticks
  syncToleranceMs: int('SYNC_TOLERANCE_MS', 400),     // max gap between the two players seeing the same countdown number
  inviteTimeoutMs: int('INVITE_TIMEOUT_MS', 60000),
};

function int(name, def) {
  const v = parseInt(process.env[name], 10);
  return Number.isFinite(v) ? v : def;
}

function log(...a) {
  console.log(new Date().toISOString(), ...a);
}

/** lowercase name -> client */
const online = new Map();
/** id -> duel */
const duels = new Map();

// ------------------------------------------------------------------ connections

const server = net.createServer((socket) => {
  const client = {
    socket,
    name: null,
    uuid: null,
    serverId: crypto.randomBytes(16).toString('hex'),
    buf: '',
    lastSeen: Date.now(),
  };
  socket.setNoDelay(true);
  socket.setEncoding('utf8');

  send(client, { t: 'auth', serverId: client.serverId });

  socket.on('data', (chunk) => {
    client.lastSeen = Date.now();
    client.buf += chunk;
    if (client.buf.length > 64 * 1024) return socket.destroy();
    let i;
    while ((i = client.buf.indexOf('\n')) >= 0) {
      const line = client.buf.slice(0, i).trim();
      client.buf = client.buf.slice(i + 1);
      if (!line) continue;
      let msg;
      try {
        msg = JSON.parse(line);
      } catch {
        continue;
      }
      if (!msg || typeof msg !== 'object') continue;
      Promise.resolve(onMessage(client, msg)).catch((e) => log('handler error', e));
    }
  });

  socket.on('error', () => {});
  socket.on('close', () => onClose(client));
});

// Drop connections that went silent (the mod pings every 20s).
setInterval(() => {
  const now = Date.now();
  for (const c of online.values()) {
    if (now - c.lastSeen > 70000) c.socket.destroy();
  }
}, 15000).unref();

function send(client, obj) {
  if (client && !client.socket.destroyed) client.socket.write(JSON.stringify(obj) + '\n');
}

function onClose(client) {
  if (!client.name) return;
  const key = client.name.toLowerCase();
  if (online.get(key) === client) online.delete(key);
  for (const d of [...duels.values()]) {
    if (d.a === key || d.b === key) endDuel(d, `${client.name} disconnected from DuelSync.`);
  }
  log(`- ${client.name} offline (${online.size} online)`);
}

// ------------------------------------------------------------------ messages

async function onMessage(client, msg) {
  if (msg.t === 'ping') return;

  if (msg.t === 'hello') {
    if (client.name) return;
    const name = String(msg.name || '');
    if (!/^[A-Za-z0-9_]{1,16}$/.test(name)) return send(client, { t: 'error', msg: 'Invalid username.' });

    const verified = await verifyWithMojang(name, client.serverId);
    if (!verified && !cfg.allowOffline) {
      send(client, { t: 'error', msg: 'Could not verify your Minecraft account with Mojang.' });
      return client.socket.end();
    }
    client.name = verified ? verified.name : name;
    client.uuid = verified ? verified.id : String(msg.uuid || '');
    const key = client.name.toLowerCase();
    const old = online.get(key);
    if (old && old !== client) old.socket.destroy(); // logged in again somewhere else
    online.set(key, client);
    send(client, { t: 'welcome', name: client.name });
    log(`+ ${client.name} online (${online.size} online)${verified ? '' : ' [unverified]'}`);
    return;
  }

  if (!client.name) return; // must say hello first
  const me = client.name.toLowerCase();

  switch (msg.t) {
    case 'challenge': {
      const target = String(msg.target || '').toLowerCase();
      const other = online.get(target);
      if (!other) return send(client, { t: 'error', msg: `${msg.target} isn't online with DuelSync.` });
      if (target === me) return send(client, { t: 'error', msg: "You can't challenge yourself." });
      if (busy(me)) return send(client, { t: 'error', msg: 'You already have a duel in progress.' });
      if (busy(target)) return send(client, { t: 'error', msg: `${other.name} is already in a duel.` });
      if ([...duels.values()].some((d) => d.a === me && d.b === target && d.state === 'pending')) {
        return send(client, { t: 'error', msg: `You already challenged ${other.name}.` });
      }

      const d = {
        id: crypto.randomBytes(6).toString('hex'),
        a: me,
        b: target,
        state: 'pending',
        attempt: 0,
        phase: null,
        reports: {},
        ticks: {},
        timer: null,
      };
      duels.set(d.id, d);
      d.timer = setTimeout(() => endDuel(d, `Challenge to ${other.name} expired.`), cfg.inviteTimeoutMs);
      send(client, { t: 'challenge_sent', id: d.id, to: other.name });
      send(other, { t: 'challenge', id: d.id, from: client.name });
      log(`challenge ${d.id}: ${client.name} -> ${other.name}`);
      return;
    }

    case 'accept': {
      const d = duels.get(String(msg.id));
      if (!d || d.b !== me || d.state !== 'pending') return send(client, { t: 'error', msg: 'That challenge is no longer valid.' });
      if (busy(me)) return send(client, { t: 'error', msg: 'You already have a duel in progress.' });
      if (!online.get(d.a)) return endDuel(d, 'The challenger went offline.');
      d.state = 'active';
      // Any other invites to/from these two players are dropped.
      for (const o of [...duels.values()]) {
        if (o !== d && o.state === 'pending' && [o.a, o.b].some((p) => p === d.a || p === d.b)) {
          endDuel(o, 'That challenge was cancelled because a player started another duel.');
        }
      }
      log(`duel ${d.id}: accepted`);
      startAttempt(d, 1, 0, '');
      return;
    }

    case 'decline': {
      const d = duels.get(String(msg.id));
      if (!d || d.b !== me || d.state !== 'pending') return;
      endDuel(d, `${client.name} declined your challenge.`, [d.a]);
      return;
    }

    case 'cancel': {
      const d = duels.get(String(msg.id));
      if (!d || (d.a !== me && d.b !== me)) {
        return send(client, { t: 'ended', id: String(msg.id || ''), reason: 'Duel cancelled.' });
      }
      endDuel(d, `${client.name} cancelled the duel.`);
      return;
    }

    case 'report': {
      const d = activeDuelFor(msg.id, me, msg.attempt);
      if (!d || d.phase !== 'queue') return;
      d.reports[me] = String(msg.server || '');
      log(`duel ${d.id} #${d.attempt}: ${client.name} -> ${d.reports[me]}`);

      const ra = d.reports[d.a];
      const rb = d.reports[d.b];
      if (ra && rb) {
        if (ra === rb) {
          startVerify(d, ra);
        } else {
          nextAttempt(d, 'Different servers.');
        }
      } else {
        // First one in: give the other player a few seconds to land.
        setTimer(d, cfg.reportWindowMs, () => nextAttempt(d, 'Opponent did not get the same server.'));
      }
      return;
    }

    case 'tick': {
      const d = activeDuelFor(msg.id, me, msg.attempt);
      if (!d || d.phase !== 'verify') return;
      const sec = parseInt(msg.sec, 10);
      if (!Number.isFinite(sec)) return;
      const mine = (d.ticks[me] = d.ticks[me] || {});
      if (mine[sec] !== undefined) return;
      mine[sec] = Date.now();

      const other = d.ticks[me === d.a ? d.b : d.a] || {};
      if (other[sec] !== undefined) {
        const gap = Math.abs(mine[sec] - other[sec]);
        log(`duel ${d.id} #${d.attempt}: countdown ${sec} gap ${gap}ms`);
        if (gap <= cfg.syncToleranceMs) {
          matched(d);
        } else {
          nextAttempt(d, 'Same server but a different match (countdowns out of sync).');
        }
      }
      return;
    }

    case 'left': {
      // A player hit the 2s mark without confirmation and already left + requeued.
      const d = activeDuelFor(msg.id, me, msg.attempt);
      if (!d) return;
      nextAttempt(d, `${client.name} couldn't confirm the match in time.`);
      return;
    }
  }
}

// ------------------------------------------------------------------ duel flow

function busy(key) {
  return [...duels.values()].some((d) => d.state === 'active' && (d.a === key || d.b === key));
}

function activeDuelFor(id, me, attempt) {
  const d = duels.get(String(id));
  if (!d || d.state !== 'active' || (d.a !== me && d.b !== me)) return null;
  if (parseInt(attempt, 10) !== d.attempt) return null; // stale message from an older attempt
  return d;
}

function setTimer(d, ms, fn) {
  clearTimeout(d.timer);
  d.timer = setTimeout(fn, ms);
}

function startAttempt(d, attempt, delayMs, reason) {
  d.attempt = attempt;
  d.phase = 'queue';
  d.reports = {};
  d.ticks = {};
  const pa = online.get(d.a);
  const pb = online.get(d.b);
  const base = { t: 'queue', id: d.id, attempt, maxAttempts: cfg.maxAttempts, delayMs, reason };
  send(pa, { ...base, opponent: pb && pb.name });
  send(pb, { ...base, opponent: pa && pa.name });
  setTimer(d, cfg.attemptTimeoutMs + delayMs, () => nextAttempt(d, 'Nobody got into a match.'));
}

function nextAttempt(d, reason) {
  if (d.state !== 'active') return;
  log(`duel ${d.id} #${d.attempt}: no match (${reason})`);
  if (d.attempt >= cfg.maxAttempts) {
    return endDuel(d, `Couldn't get into the same match after ${cfg.maxAttempts} tries.`);
  }
  startAttempt(d, d.attempt + 1, cfg.requeueDelayMs, reason);
}

function startVerify(d, serverName) {
  d.phase = 'verify';
  d.server = serverName;
  const msg = { t: 'same_server', id: d.id, server: serverName };
  send(online.get(d.a), msg);
  send(online.get(d.b), msg);
  setTimer(d, cfg.verifyTimeoutMs, () => {
    const ta = Object.keys(d.ticks[d.a] || {}).length;
    const tb = Object.keys(d.ticks[d.b] || {}).length;
    if (ta === 0 && tb === 0) {
      // Neither mod saw a countdown at all; the server name check is all we have.
      log(`duel ${d.id}: no countdown seen by either player, accepting on server name only`);
      matched(d);
    } else {
      nextAttempt(d, 'Only one player saw a countdown.');
    }
  });
}

function matched(d) {
  log(`duel ${d.id}: MATCHED on ${d.server} after ${d.attempt} attempt(s)`);
  const msg = { t: 'matched', id: d.id, server: d.server };
  send(online.get(d.a), msg);
  send(online.get(d.b), msg);
  clearTimeout(d.timer);
  d.state = 'done';
  duels.delete(d.id);
}

function endDuel(d, reason, notify = [d.a, d.b]) {
  if (!duels.has(d.id)) return;
  clearTimeout(d.timer);
  d.state = 'done';
  duels.delete(d.id);
  for (const p of notify) send(online.get(p), { t: 'ended', id: d.id, reason });
  log(`duel ${d.id}: ended (${reason})`);
}

// ------------------------------------------------------------------ Mojang check

async function verifyWithMojang(name, serverId) {
  try {
    const url = `https://sessionserver.mojang.com/session/minecraft/hasJoined?username=${encodeURIComponent(name)}&serverId=${serverId}`;
    const res = await fetch(url, { signal: AbortSignal.timeout(5000) });
    if (res.status !== 200) return null;
    const body = await res.json();
    return body && body.id && body.name ? { id: body.id, name: body.name } : null;
  } catch {
    return null;
  }
}

// ------------------------------------------------------------------ start

if (require.main === module) {
  server.listen(cfg.port, cfg.host, () => {
    log(`DuelSync backend listening on ${cfg.host}:${cfg.port}${cfg.allowOffline ? ' (ALLOW_OFFLINE: accounts NOT verified)' : ''}`);
  });
}

module.exports = { server, cfg };
