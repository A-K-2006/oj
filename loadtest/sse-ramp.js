// Phase 9 SSE progressive ramp — zero-dependency Node (k6 has no streaming SSE client).
// Stages hold N concurrent gateway SSE connections (1 per registered user, cap is 5/user),
// verify heartbeats + live verdict delivery on sample connections, then close and time
// emitter cleanup via Prometheus. Memory guard aborts between stages below 300 MiB.
// Usage: node sse-ramp.js [stages csv]   e.g. node sse-ramp.js 100,300,600,900,1200
const http = require('http');
const fs = require('fs');

const GW = process.env.GW || 'http://localhost:8080';
const USER_SVC = process.env.USER_SVC || 'http://localhost:8081';
const AUTH_SVC = process.env.AUTH_SVC || 'http://localhost:8082';
const SUB_SVC = process.env.SUB_SVC || 'http://localhost:8084';
const PROM = process.env.PROM || 'http://localhost:9090';
const PROBLEM_ID = process.env.PROBLEM_ID;
const STAMP = process.env.STAMP || String(Date.now());
const STAGES = (process.argv[2] || '100,300,600,900,1200').split(',').map(Number);
const HOLD_S = Number(process.env.HOLD_S || 45);
const CODE = 'a,b=map(int,input().split())\nprint(a+b)';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function req(base, method, path, body, headers) {
  return new Promise((resolve, reject) => {
    const u = new URL(base + path);
    const data = body ? JSON.stringify(body) : null;
    const r = http.request(u, {
      method,
      headers: Object.assign(
        { 'Content-Type': 'application/json' },
        data ? { 'Content-Length': Buffer.byteLength(data) } : {},
        headers || {}
      ),
    }, (res) => {
      let buf = '';
      res.on('data', (c) => { buf += c; });
      res.on('end', () => resolve({ status: res.statusCode, body: buf }));
    });
    r.on('error', reject);
    r.setTimeout(15000, () => r.destroy(new Error('request timeout')));
    if (data) r.write(data);
    r.end();
  });
}

async function registerLogin(tag) {
  const email = `sse-${STAMP}-${tag}@example.com`;
  const reg = await req(USER_SVC, 'POST', '/api/users/register',
    { email, username: `sse${STAMP}${tag}`.substring(0, 60), password: 'password123' });
  if (reg.status !== 200 && reg.status !== 201) throw new Error('register ' + reg.status);
  const login = await req(AUTH_SVC, 'POST', '/api/auth/login', { email, password: 'password123' });
  return JSON.parse(login.body).data.accessToken;
}

function openSse(streamToken, conn) {
  return new Promise((resolve, reject) => {
    const u = new URL(GW + '/api/users/me/events?token=' + encodeURIComponent(streamToken));
    const r = http.get(u, (res) => {
      if (res.statusCode !== 200) { reject(new Error('sse status ' + res.statusCode)); res.resume(); return; }
      conn.res = res;
      let pending = '';
      res.on('data', (chunk) => {
        pending += chunk.toString();
        let idx;
        while ((idx = pending.indexOf('\n')) >= 0) {
          const line = pending.slice(0, idx); pending = pending.slice(idx + 1);
          if (line.startsWith(':')) conn.heartbeats++;
          if (line.startsWith('event:notification')) {
            conn.events++;
            if (conn.waiting) { conn.waiting.resolve(Date.now() - conn.waiting.t0); conn.waiting = null; }
          }
        }
      });
      res.on('end', () => { conn.closed = true; });
      resolve(conn);
    });
    r.on('error', (e) => { conn.error = String(e); reject(e); });
    conn.req = r;
  });
}

async function promVal(query) {
  const r = await req(PROM, 'GET', '/api/v1/query?query=' + encodeURIComponent(query));
  const d = JSON.parse(r.body);
  const res = d.data.result;
  return res.length ? Number(res[0].value[1]) : null;
}

function memAvailableMiB() {
  const m = fs.readFileSync('/proc/meminfo', 'utf8').match(/MemAvailable:\s+(\d+)/);
  return Math.floor(Number(m[1]) / 1024);
}

async function main() {
  if (!PROBLEM_ID) throw new Error('PROBLEM_ID env required (source /tmp/lt-env.sh)');
  const users = [];   // {tag, token, conn}
  const summary = [];
  let registered = 0; // global across stages — per-stage tags would re-register and 409
  for (const target of STAGES) {
    const avail = memAvailableMiB();
    if (avail < 300) {
      console.log(`MEMORY GUARD: ${avail} MiB available < 300 — stopping before stage ${target}`);
      break;
    }
    const t0 = Date.now();
    // register new users + open connections at ~25/s
    while (users.length < target) {
      const tag = 'u' + registered++;
      const token = await registerLogin(tag);
      const st = await req(GW, 'POST', '/api/auth/stream-token', {}, { Authorization: 'Bearer ' + token });
      const streamToken = JSON.parse(st.body).data.streamToken;
      const conn = { tag, token, heartbeats: 0, events: 0, closed: false, error: null };
      await openSse(streamToken, conn);
      users.push(conn);
      await sleep(40);
    }
    const established = Date.now() - t0;
    await sleep(HOLD_S * 1000);

    // live delivery probe on 3 sample connections: submit for that user, expect notification
    const deliveries = [];
    for (const conn of [users[0], users[Math.floor(users.length / 2)], users[users.length - 1]]) {
      const wait = new Promise((resolve) => { conn.waiting = { t0: Date.now(), resolve }; });
      const sub = await req(GW, 'POST', '/api/submissions',
        { problemId: PROBLEM_ID, language: 'PYTHON3', code: CODE },
        { Authorization: 'Bearer ' + conn.token, 'Idempotency-Key': `sse-${STAMP}-${conn.tag}-${Date.now()}` });
      if (sub.status === 202) {
        const ms = await Promise.race([wait, sleep(20000).then(() => -1)]);
        deliveries.push(ms);
      } else deliveries.push(-sub.status);
      await sleep(5500); // per-user cooldown
    }

    const hb = users.map((u) => u.heartbeats);
    const stage = {
      stage: target,
      establishMs: established,
      holdS: HOLD_S,
      heartbeatsMin: Math.min(...hb),
      heartbeatsAvg: Math.round(hb.reduce((a, b) => a + b, 0) / hb.length),
      connErrors: users.filter((u) => u.error).length,
      deliveryMs: deliveries,
      memAvailableMiB: memAvailableMiB(),
    };
    // close all and time emitter cleanup (detection lags up to 2 heartbeat cycles)
    for (const u of users) { if (u.req) u.req.destroy(); }
    const closeT0 = Date.now();
    let cleanupS = null;
    for (let i = 0; i < 150; i++) {
      await sleep(2000);
      const active = await promVal('sum(sse_emitters_active)');
      if (active === 0) { cleanupS = (Date.now() - closeT0) / 1000; break; }
    }
    stage.cleanupS = cleanupS;
    summary.push(stage);
    console.log(JSON.stringify(stage));
    users.length = 0;
  }
  fs.writeFileSync('/tmp/sse-ramp-summary.json', JSON.stringify(summary, null, 2));
  console.log('SUMMARY written to /tmp/sse-ramp-summary.json');
}

main().catch((e) => { console.error('FATAL', e); process.exit(1); });
