// Simulates two mod clients against the backend. Run: node test.js
'use strict';
process.env.ALLOW_OFFLINE = '1';
process.env.PORT = '25699';
process.env.REQUEUE_DELAY_MS = '10';
process.env.REPORT_WINDOW_MS = '300';
process.env.VERIFY_TIMEOUT_MS = '1200';

const net = require('net');
const assert = require('assert');
const { server, cfg } = require('./server');

function client(name) {
  return new Promise((resolve) => {
    const s = net.connect(cfg.port, '127.0.0.1');
    const c = { name, inbox: [], waiters: [], buf: '' };
    c.send = (o) => s.write(JSON.stringify(o) + '\n');
    c.close = () => s.destroy();
    c.next = (type, ms = 2000) =>
      new Promise((res, rej) => {
        const i = c.inbox.findIndex((m) => m.t === type);
        if (i >= 0) return res(c.inbox.splice(i, 1)[0]);
        const timer = setTimeout(() => rej(new Error(`${name}: timed out waiting for ${type}; inbox=${JSON.stringify(c.inbox)}`)), ms);
        c.waiters.push({ type, res: (m) => { clearTimeout(timer); res(m); } });
      });
    s.setEncoding('utf8');
    s.on('data', (d) => {
      c.buf += d;
      let i;
      while ((i = c.buf.indexOf('\n')) >= 0) {
        const m = JSON.parse(c.buf.slice(0, i));
        c.buf = c.buf.slice(i + 1);
        if (m.t === 'auth') c.send({ t: 'hello', name, uuid: '0' });
        if (m.t === 'welcome') resolve(c);
        const w = c.waiters.findIndex((x) => x.type === m.t);
        if (w >= 0) c.waiters.splice(w, 1)[0].res(m);
        else c.inbox.push(m);
      }
    });
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function startDuel(a, b) {
  a.send({ t: 'challenge', target: b.name });
  const sent = await a.next('challenge_sent');
  const inv = await b.next('challenge');
  assert.strictEqual(inv.from, a.name);
  assert.strictEqual(inv.id, sent.id);
  b.send({ t: 'accept', id: inv.id });
  const qa = await a.next('queue');
  const qb = await b.next('queue');
  assert.strictEqual(qa.attempt, 1);
  assert.strictEqual(qb.opponent, a.name);
  return inv.id;
}

async function run() {
  await new Promise((r) => server.listen(cfg.port, '127.0.0.1', r));
  const alice = await client('Alice');
  const bob = await client('Bob');

  // errors
  alice.send({ t: 'challenge', target: 'Nobody' });
  assert.match((await alice.next('error')).msg, /isn't online/);
  alice.send({ t: 'challenge', target: 'alice' });
  assert.match((await alice.next('error')).msg, /yourself/);
  console.log('ok  errors for offline player / self-challenge');

  // decline
  alice.send({ t: 'challenge', target: 'Bob' });
  await alice.next('challenge_sent');
  const inv = await bob.next('challenge');
  bob.send({ t: 'decline', id: inv.id });
  assert.match((await alice.next('ended')).reason, /declined/);
  console.log('ok  decline');

  // 1) different servers -> requeue, 2) same server + synced countdown -> matched
  let id = await startDuel(alice, bob);
  alice.send({ t: 'report', id, attempt: 1, server: 'mini183AK' });
  bob.send({ t: 'report', id, attempt: 1, server: 'mini99B' });
  let q = await alice.next('queue');
  await bob.next('queue');
  assert.strictEqual(q.attempt, 2);
  assert.match(q.reason, /Different servers/);
  console.log('ok  different servers -> both requeue (attempt 2)');

  // stale report from attempt 1 is ignored
  alice.send({ t: 'report', id, attempt: 1, server: 'mini1' });
  alice.send({ t: 'report', id, attempt: 2, server: 'mini50C' });
  bob.send({ t: 'report', id, attempt: 2, server: 'mini50C' });
  await alice.next('same_server');
  await bob.next('same_server');
  alice.send({ t: 'tick', id, attempt: 2, sec: 5 });
  await sleep(50);
  bob.send({ t: 'tick', id, attempt: 2, sec: 5 });
  const m = await alice.next('matched');
  await bob.next('matched');
  assert.strictEqual(m.server, 'mini50C');
  console.log('ok  same server + countdowns in sync -> matched');

  // 3) same server, countdown out of sync -> requeue
  id = await startDuel(bob, alice);
  alice.send({ t: 'report', id, attempt: 1, server: 'mini7' });
  bob.send({ t: 'report', id, attempt: 1, server: 'mini7' });
  await alice.next('same_server');
  await bob.next('same_server');
  alice.send({ t: 'tick', id, attempt: 1, sec: 5 });
  await sleep(700);
  bob.send({ t: 'tick', id, attempt: 1, sec: 5 });
  q = await bob.next('queue');
  await alice.next('queue');
  assert.strictEqual(q.attempt, 2);
  assert.match(q.reason, /out of sync/);
  console.log('ok  same server but countdowns out of sync -> requeue');

  // 4) one player lands, the other never does -> requeue after window
  alice.send({ t: 'report', id, attempt: 2, server: 'mini8' });
  q = await bob.next('queue');
  await alice.next('queue');
  assert.strictEqual(q.attempt, 3);
  console.log('ok  only one player landed -> requeue after the report window');

  // 5) player hit the 2s mark unconfirmed -> "left" -> next attempt
  alice.send({ t: 'report', id, attempt: 3, server: 'mini9' });
  bob.send({ t: 'report', id, attempt: 3, server: 'mini9' });
  await alice.next('same_server');
  await bob.next('same_server');
  alice.send({ t: 'left', id, attempt: 3 });
  q = await bob.next('queue');
  await alice.next('queue');
  assert.strictEqual(q.attempt, 4);
  console.log('ok  left at the 2s mark -> both move to the next attempt');

  // 6) same server, no countdown seen by anyone -> accepted on server name
  alice.send({ t: 'report', id, attempt: 4, server: 'mini10' });
  bob.send({ t: 'report', id, attempt: 4, server: 'mini10' });
  await alice.next('matched', 2500);
  await bob.next('matched', 2500);
  console.log('ok  no countdown detected -> matched on server name only');

  // 7) disconnect ends the duel
  id = await startDuel(alice, bob);
  bob.close();
  assert.match((await alice.next('ended')).reason, /disconnected/);
  console.log('ok  opponent disconnect ends the duel');

  alice.close();
  server.close();
  console.log('\nALL TESTS PASSED');
}

run().catch((e) => {
  console.error('FAILED:', e);
  process.exit(1);
});
