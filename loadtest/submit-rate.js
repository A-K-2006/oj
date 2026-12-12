// Phase 9 sustained-rate submission load. Open-loop offer via ramping VUs (one registered
// user per VU, paced above the 5s per-user cooldown), plus a 2-VU closed-loop probe that
// measures submit->final-verdict e2e latency. Business outcomes are counted explicitly —
// green HTTP thresholds alone are not proof (every verdict must be AC for this fixture).
import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const GW = __ENV.GW || 'http://localhost:8080';
const USER_SVC = __ENV.USER_SVC || 'http://localhost:8081';
const AUTH_SVC = __ENV.AUTH_SVC || 'http://localhost:8082';
const SUB_SVC = __ENV.SUB_SVC || 'http://localhost:8084';
const PROBLEM_ID = __ENV.PROBLEM_ID;
const STAMP = __ENV.STAMP || String(Date.now());
const FINAL = ['AC', 'WA', 'TLE', 'MLE', 'RE', 'CE', 'PE', 'SYSTEM_ERROR'];

const accepted = new Counter('lt_accepted');
const cooldown429 = new Counter('lt_cooldown_429');
const gateway429 = new Counter('lt_gateway_429');
const errors = new Counter('lt_errors');
const probeAC = new Counter('lt_probe_ac');
const probeOther = new Counter('lt_probe_other');
const e2e = new Trend('lt_verdict_e2e_ms', true);

const CODE = 'a,b=map(int,input().split())\nprint(a+b)';

export const options = {
  scenarios: {
    submitters: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '30s', target: 5 },
        { duration: '60s', target: 10 },
        { duration: '60s', target: 20 },
        { duration: '60s', target: 40 },
        { duration: '60s', target: 60 },
        { duration: '20s', target: 0 },
      ],
      gracefulRampDown: '10s',
      exec: 'submitLoop',
    },
    probes: {
      executor: 'constant-vus',
      vus: 2,
      duration: '290s',
      startTime: '0s',
      exec: 'probeLoop',
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.10'],
    lt_probe_ac: ['count>0'],
  },
};

http.setResponseCallback(http.expectedStatuses(200, 201, 202, 429));

function registerLogin(tag) {
  const email = 'lt-' + STAMP + '-' + tag + '@example.com';
  const username = ('lt' + STAMP + tag).substring(0, 60);
  const reg = http.post(USER_SVC + '/api/users/register',
    JSON.stringify({ email: email, username: username, password: 'password123' }),
    { headers: { 'Content-Type': 'application/json' } });
  if (reg.status !== 200 && reg.status !== 201) return null;
  const login = http.post(AUTH_SVC + '/api/auth/login',
    JSON.stringify({ email: email, password: 'password123' }),
    { headers: { 'Content-Type': 'application/json' } });
  return login.json('data.accessToken');
}

function submit(token, key) {
  return http.post(GW + '/api/submissions',
    JSON.stringify({ problemId: PROBLEM_ID, language: 'PYTHON3', code: CODE }),
    { headers: {
      'Content-Type': 'application/json',
      Authorization: 'Bearer ' + token,
      'Idempotency-Key': key,
    } });
}

function classify(res) {
  if (res.status === 202) { accepted.add(1); return true; }
  if (res.status === 429) {
    const msg = String(res.json('error.message') || '');
    if (msg.indexOf('submission per') >= 0) cooldown429.add(1); else gateway429.add(1);
    return false;
  }
  errors.add(1);
  return false;
}

let token = null;
export function submitLoop() {
  if (!token) token = registerLogin('v' + __VU);
  if (!token) { errors.add(1); sleep(5); return; }
  classify(submit(token, 'lt-' + STAMP + '-v' + __VU + '-' + __ITER));
  sleep(5.5); // per-user cooldown is 5s; stay under it so offers are real, not 429s
}

let ptoken = null;
export function probeLoop() {
  if (!ptoken) ptoken = registerLogin('p' + __VU);
  if (!ptoken) { errors.add(1); sleep(5); return; }
  const t0 = Date.now();
  const res = submit(ptoken, 'lt-' + STAMP + '-p' + __VU + '-' + __ITER);
  if (!classify(res)) { sleep(5); return; }
  const id = res.json('data.id');
  let status = 'PENDING';
  for (let i = 0; i < 120; i++) {
    sleep(1);
    const g = http.get(SUB_SVC + '/api/submissions/' + id,
      { headers: { Authorization: 'Bearer ' + ptoken } });
    status = String(g.json('data.status') || '');
    if (FINAL.indexOf(status) >= 0) break;
  }
  e2e.add(Date.now() - t0);
  if (status === 'AC') probeAC.add(1); else probeOther.add(1, { status: status });
  sleep(5);
}
