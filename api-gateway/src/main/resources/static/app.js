// Online Judge demo UI — vanilla JS, no dependencies. All real traffic goes through the
// gateway: JWT for REST, single-use stream tokens for SSE (EventSource cannot send headers).
'use strict';

const $ = (id) => document.getElementById(id);
const state = {
  token: sessionStorage.getItem('jwt') || null,
  userId: null,
  problems: [],
  problem: null,
  contest: null,
  joined: false,
  subEs: null,
  standEs: null,
  standRetry: null,
};

const TEMPLATES = {
  'demo-sum': {
    PYTHON3: 'a,b=map(int,input().split())\nprint(a+b)\n',
    JAVA17: 'import java.util.Scanner;\npublic class Main {\n  public static void main(String[] args) {\n    Scanner s = new Scanner(System.in);\n    System.out.println(s.nextInt() + s.nextInt());\n  }\n}\n',
    CPP17: '#include <iostream>\nint main(){ long long a,b; std::cin>>a>>b; std::cout<<a+b<<"\\n"; }\n',
  },
  'demo-triple': {
    PYTHON3: 'print(sum(map(int,input().split())))\n',
    JAVA17: 'import java.util.Scanner;\npublic class Main {\n  public static void main(String[] args) {\n    Scanner s = new Scanner(System.in);\n    System.out.println(s.nextInt() + s.nextInt() + s.nextInt());\n  }\n}\n',
    CPP17: '#include <iostream>\nint main(){ long long a,b,c; std::cin>>a>>b>>c; std::cout<<a+b+c<<"\\n"; }\n',
  },
};
const FINAL = ['AC', 'WA', 'TLE', 'MLE', 'RE', 'CE', 'PE', 'SYSTEM_ERROR'];

async function api(path, opts = {}) {
  const headers = Object.assign({ 'Content-Type': 'application/json' }, opts.headers || {});
  if (state.token) headers['Authorization'] = 'Bearer ' + state.token;
  const res = await fetch(path, Object.assign({}, opts, { headers }));
  let body = null;
  try { body = await res.json(); } catch (e) { /* non-JSON error page */ }
  if (!res.ok || (body && body.success === false)) {
    const msg = (body && body.error && (body.error.message || body.error.code)) || ('HTTP ' + res.status);
    const err = new Error(msg);
    err.status = res.status;
    throw err;
  }
  return body ? body.data : null;
}

function logEvent(kind, data) {
  const log = $('event-log');
  const line = document.createElement('div');
  line.textContent = new Date().toLocaleTimeString() + '  ' + kind + '  ' + JSON.stringify(data);
  log.appendChild(line);
  while (log.childNodes.length > 100) log.removeChild(log.firstChild);
  log.scrollTop = log.scrollHeight;
}

function setWhoami() {
  const form = $('auth-form');
  const who = $('whoami');
  if (state.token && state.userId) {
    form.hidden = true;
    who.hidden = false;
    who.textContent = 'logged in · ' + state.userId.slice(0, 8) + '  ';
    const out = document.createElement('button');
    out.textContent = 'log out';
    out.onclick = () => { sessionStorage.clear(); location.reload(); };
    who.appendChild(out);
    $('submit-btn').disabled = !state.problem;
  } else {
    form.hidden = false;
    who.hidden = true;
  }
}

async function login(email, password) {
  const data = await api('/api/auth/login', { method: 'POST', body: JSON.stringify({ email, password }) });
  state.token = data.accessToken;
  sessionStorage.setItem('jwt', state.token);
  const me = await api('/api/users/me');
  state.userId = me.id;
  setWhoami();
  await Promise.all([loadHistory(), loadContest()]);
}

async function register() {
  const email = $('email').value, username = $('username').value, password = $('password').value;
  try {
    await api('/api/users/register', { method: 'POST', body: JSON.stringify({ email, username, password }) });
    await login(email, password);
  } catch (e) { showError(e.message); }
}

function showError(msg) {
  const el = $('submit-error');
  el.textContent = msg;
  el.hidden = !msg;
}

async function loadProblems() {
  const page = await api('/api/problems?size=100');
  state.problems = (page.content || []).slice().sort((a, b) =>
    (b.slug.startsWith('demo-') ? 1 : 0) - (a.slug.startsWith('demo-') ? 1 : 0));
  const list = $('problem-list');
  list.textContent = '';
  state.problems.forEach((p) => {
    const b = document.createElement('button');
    b.textContent = p.title + ' · ' + p.difficulty;
    b.onclick = () => selectProblem(p.slug, b);
    list.appendChild(b);
  });
}

async function selectProblem(slug, btn) {
  document.querySelectorAll('#problem-list button').forEach((b) => b.classList.remove('selected'));
  if (btn) btn.classList.add('selected');
  const p = await api('/api/problems/' + encodeURIComponent(slug));
  state.problem = p;
  $('p-title').textContent = p.title;
  $('p-limits').textContent = p.timeLimitMs + ' ms · ' + Math.round(p.memoryLimitKb / 1024) + ' MiB · ' + p.comparisonMode;
  $('p-statement').textContent = p.statementMd;
  const tbody = document.querySelector('#p-samples tbody');
  tbody.textContent = '';
  (p.samples || []).forEach((s) => {
    const tr = document.createElement('tr');
    [s.input, s.output].forEach((v) => {
      const td = document.createElement('td');
      td.textContent = v;
      tr.appendChild(td);
    });
    tbody.appendChild(tr);
  });
  $('p-samples').hidden = !(p.samples || []).length;
  fillTemplate();
  $('submit-btn').disabled = !state.token;
}

function fillTemplate() {
  if (!state.problem) return;
  const byLang = TEMPLATES[state.problem.slug];
  const lang = $('language').value;
  $('code').value = (byLang && byLang[lang]) || (lang === 'PYTHON3' ? 'print(input())\n' : '');
}

async function loadContest() {
  const contests = await api('/api/contests');
  const now = Date.now();
  state.contest = contests.find((c) => Date.parse(c.startTime) <= now && now < Date.parse(c.endTime)) || null;
  const info = $('contest-info');
  if (!state.contest) { info.textContent = 'no running contest — run scripts/demo-setup.sh'; return; }
  info.textContent = state.contest.name + ' · ends ' + new Date(state.contest.endTime).toLocaleTimeString();
  $('join-btn').hidden = false;
  try {
    const live = await api('/api/contests/' + state.contest.id + '/standings/live');
    renderStandings(live);
  } catch (e) { /* leaderboard may lag; SSE will fill it */ }
  openStandingsStream();
}

async function joinContest() {
  try {
    await api('/api/contests/' + state.contest.id + '/register', { method: 'POST' });
    state.joined = true;
    $('join-btn').hidden = true;
    $('as-contest').disabled = false;
    $('as-contest').checked = true;
    $('contest-info').textContent += ' · joined';
  } catch (e) { showError(e.message); }
}

async function streamToken() {
  const data = await api('/api/auth/stream-token', { method: 'POST', body: '{}' });
  return data.streamToken;
}

function renderStandings(snap) {
  const tbody = document.querySelector('#standings tbody');
  tbody.textContent = '';
  (snap.rows || []).forEach((r) => {
    const tr = document.createElement('tr');
    if (r.userId === state.userId) tr.className = 'me';
    [r.rank, r.userId.slice(0, 8), r.solved, r.penaltyMinutes].forEach((v) => {
      const td = document.createElement('td');
      td.textContent = v;
      tr.appendChild(td);
    });
    tbody.appendChild(tr);
  });
  if (!(snap.rows || []).length) {
    const tr = document.createElement('tr');
    const td = document.createElement('td');
    td.colSpan = 4;
    td.className = 'muted';
    td.textContent = 'no scores yet — join and submit';
    tr.appendChild(td);
    tbody.appendChild(tr);
  }
}

async function openStandingsStream() {
  if (!state.contest || !state.token) return;
  if (state.standEs) { state.standEs.close(); state.standEs = null; }
  let token;
  try { token = await streamToken(); } catch (e) { scheduleStandingsRetry(); return; }
  const es = new EventSource('/api/contests/' + state.contest.id + '/standings/stream?token=' + encodeURIComponent(token));
  state.standEs = es;
  es.addEventListener('standings', (ev) => {
    const snap = JSON.parse(ev.data);
    logEvent('standings v' + snap.version, { rows: (snap.rows || []).length, frozen: snap.frozen });
    renderStandings(snap);
  });
  es.onerror = () => {
    // stream tokens are single-use: a reconnect needs a fresh token, not EventSource's retry
    es.close();
    if (state.standEs === es) state.standEs = null;
    scheduleStandingsRetry();
  };
}

function scheduleStandingsRetry() {
  if (state.standRetry) return;
  state.standRetry = setTimeout(() => { state.standRetry = null; openStandingsStream(); }, 3000);
}

function setTimeline(statuses, current) {
  const tl = $('timeline');
  tl.textContent = '';
  statuses.forEach((s, i) => {
    if (i) {
      const a = document.createElement('span');
      a.className = 'arrow';
      a.textContent = '→';
      tl.appendChild(a);
    }
    const chip = document.createElement('span');
    chip.className = 'chip' + (s === current ? ' active ' + s : '');
    chip.textContent = s;
    tl.appendChild(chip);
  });
}

async function submit() {
  showError('');
  if (!state.problem) return;
  const contestId = ($('as-contest').checked && state.joined && state.contest) ? state.contest.id : null;
  let sub;
  try {
    sub = await api('/api/submissions', {
      method: 'POST',
      headers: { 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({
        problemId: state.problem.id,
        language: $('language').value,
        code: $('code').value,
        contestId,
      }),
    });
  } catch (e) { showError(e.message); return; }
  watchSubmission(sub.id);
}

async function watchSubmission(id) {
  if (state.subEs) { state.subEs.close(); state.subEs = null; }
  $('verdict-detail').textContent = 'submission ' + id.slice(0, 8) + ' …';
  const seen = ['PENDING'];
  setTimeline(seen, 'PENDING');
  let token;
  try { token = await streamToken(); } catch (e) { showError('stream token: ' + e.message); return; }
  const es = new EventSource('/api/submissions/' + id + '/events?token=' + encodeURIComponent(token));
  state.subEs = es;
  const onStatus = (ev) => {
    const p = JSON.parse(ev.data);
    logEvent(ev.type, p);
    if (!seen.includes(p.status)) seen.push(p.status);
    setTimeline(seen, p.status);
    if (ev.type === 'verdict' || FINAL.includes(p.status)) {
      const bits = [];
      if (p.executionTimeMs != null) bits.push(p.executionTimeMs + ' ms');
      if (p.memoryUsedKb != null) bits.push(Math.round(p.memoryUsedKb / 1024) + ' MiB');
      if (p.errorMessage) bits.push(p.errorMessage);
      $('verdict-detail').textContent = bits.join(' · ') || 'final';
      es.close(); // server closes after the verdict; close client-side so the consumed token isn't retried
      state.subEs = null;
      loadHistory();
    }
  };
  es.addEventListener('status', onStatus);
  es.addEventListener('verdict', onStatus);
  es.onerror = () => {
    if (state.subEs === es) { es.close(); state.subEs = null; }
  };
}

async function loadHistory() {
  if (!state.token) return;
  try {
    const page = await api('/api/submissions?page=0&size=8');
    const tbody = document.querySelector('#history tbody');
    tbody.textContent = '';
    (page.items || page.content || []).forEach((s) => {
      const tr = document.createElement('tr');
      [s.id.slice(0, 8), s.language, s.status, s.executionTimeMs != null ? s.executionTimeMs : '—',
        new Date(s.createdAt).toLocaleTimeString()].forEach((v) => {
        const td = document.createElement('td');
        td.textContent = v;
        tr.appendChild(td);
      });
      tr.onclick = () => watchSubmission(s.id);
      tr.style.cursor = 'pointer';
      tbody.appendChild(tr);
    });
  } catch (e) { /* history is best-effort */ }
}

$('auth-form').addEventListener('submit', (ev) => {
  ev.preventDefault();
  login($('email').value, $('password').value).catch((e) => showError(e.message));
});
$('register-btn').addEventListener('click', register);
$('submit-btn').addEventListener('click', submit);
$('join-btn').addEventListener('click', joinContest);
$('language').addEventListener('change', fillTemplate);

(async function init() {
  await loadProblems().catch((e) => showError('problems: ' + e.message));
  if (state.problems.length) {
    const first = document.querySelector('#problem-list button');
    await selectProblem(state.problems[0].slug, first).catch(() => {});
  }
  if (state.token) {
    try {
      const me = await api('/api/users/me');
      state.userId = me.id;
      setWhoami();
      await Promise.all([loadHistory(), loadContest()]);
    } catch (e) {
      state.token = null;
      sessionStorage.removeItem('jwt');
      setWhoami();
    }
  }
})();
