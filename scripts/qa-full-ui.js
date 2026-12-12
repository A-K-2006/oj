// Full-UI headless QA (~70 checks) for the multi-page judge frontend.
// QA-only tooling: npm i --prefix /tmp/demo-qa puppeteer-core
//   NODE_PATH=/tmp/demo-qa/node_modules node scripts/qa-full-ui.js
// Requires: stack up + scripts/demo-setup.sh run (fixture ids read from /tmp/demo-env.sh).
// UI_BASE=http://localhost runs the suite against the nginx frontend container.
'use strict';
const puppeteer = require('puppeteer-core');
const fs = require('fs');

const BASE = process.env.UI_BASE || 'http://localhost:8080';

const env = {};
fs.readFileSync('/tmp/demo-env.sh', 'utf8').split('\n').forEach((l) => {
  const m = l.match(/^export (\w+)=(.*)$/);
  if (m) env[m[1]] = m[2];
});
const STAMP = Date.now();
const results = [];
const check = (name, ok, extra) => {
  results.push({ name, ok });
  console.log((ok ? 'PASS' : 'FAIL') + '  ' + name + (extra ? '  (' + extra + ')' : ''));
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const COOLDOWN = 6000;

let browser = null;
const consoleErrors = [];
const dialogs = [];
let expecting401 = false;
let expecting403 = false;
let PHASE = 'setup';

async function newPage() {
  const page = await browser.newPage();
  page.on('console', (m) => { if (m.type() === 'error' && !((expecting401 || expecting403) && m.text().includes('Failed to load resource'))) consoleErrors.push(m.text()); });
  page.on('pageerror', (e) => consoleErrors.push('pageerror: ' + e.message));
  page.on('dialog', async (d) => { dialogs.push(d.message()); await d.dismiss(); });
  page.on('response', (r) => {
    if (r.status() >= 400) {
      const url = r.url();
      const expected = (expecting401 && r.status() === 401 && (url.includes('/api/users/me') || url.includes('/api/auth/refresh')))
        || (expecting403 && r.status() === 403 && url.includes('/api/problems'));
      if (!expected) consoleErrors.push('HTTP ' + r.status() + ' ' + url);
    }
  });
  return page;
}
async function loginAs(page, email, password) {
  await page.evaluate(async (e, p) => { await window.Judge.login(e, p); }, email, password);
}
async function authedGoto(page, url, email, password) {
  await page.goto(BASE + '/index.html', { waitUntil: 'networkidle2', timeout: 30000 });
  await loginAs(page, email, password);
  await page.goto(url, { waitUntil: 'networkidle2', timeout: 30000 });
}
const USER_EMAIL = 'qa-full-' + STAMP + '@example.com';
const USER_NAME = 'qafull' + STAMP;
const PASS = 'password123';

async function phase1() {
  PHASE = 'p1'; console.log('-- phase 1: smoke --');
  const publicPages = ['index.html', 'demo.html', 'problems.html', 'problem.html', 'contests.html', 'contest.html', 'auth.html'];
  for (const p of publicPages) {
    const page = await newPage();
    await page.goto(BASE + '/' + p, { waitUntil: 'networkidle2', timeout: 30000 });
    const title = await page.title();
    check('smoke ' + p, title.length > 0, title);
    await page.close();
  }
  const gated = ['submissions.html', 'submission.html', 'notifications.html', 'profile.html', 'admin.html'];
  expecting401 = true; // anon gate probes legitimately 401 before redirecting
  for (const p of gated) {
    const page = await newPage();
    await page.goto(BASE + '/' + p, { waitUntil: 'networkidle2', timeout: 30000 });
    await sleep(1500);
    const url = page.url();
    check('anon redirect ' + p, url.includes('auth.html'), url.split('/').pop());
    await page.close();
  }
  expecting401 = false;
  for (const a of ['core.js', 'editor.js', 'style.css']) {
    const page = await newPage();
    await page.goto(BASE + '/index.html', { waitUntil: 'domcontentloaded', timeout: 20000 });
    const status = await page.evaluate(async (u) => (await fetch(u)).status, '/' + a);
    check('asset ' + a, status === 200, String(status));
    await page.close();
  }
}

async function phase2() {
  PHASE = 'p2'; console.log('-- phase 2: auth lifecycle --');
  const page = await newPage();
  await page.goto(BASE + '/auth.html?mode=register&next=problems.html', { waitUntil: 'networkidle2' });
  await page.evaluate((s) => {
    document.getElementById('email').value = 'qa-full-' + s + '@example.com';
    document.getElementById('username').value = 'qafull' + s;
    document.getElementById('password').value = 'password123';
    document.querySelector('#auth-box button').click();
  }, STAMP);
  await page.waitForFunction(() => location.pathname.endsWith('problems.html'), { timeout: 20000 });
  check('register honors next redirect', true);
  const loggedIn = await page.evaluate(() => window.Judge.isLoggedIn());
  check('session established after register', loggedIn);

  await page.goto(BASE + '/profile.html', { waitUntil: 'networkidle2' });
  await page.waitForFunction(() => !document.getElementById('verify-section').hidden, { timeout: 15000 });
  check('unverified profile shows verify section', true);
  await page.evaluate(() => document.getElementById('verify-dev').click());
  await page.waitForFunction(() => document.getElementById('verify-token').value.length > 10, { timeout: 15000 });
  check('dev token fetched for EMAIL_VERIFY', true);
  await page.evaluate(() => document.getElementById('verify-btn').click());
  await page.waitForFunction(() => document.getElementById('verify-section').hidden, { timeout: 15000 });
  check('email verified flips profile', true);

  const rotated = await page.evaluate(async () => {
    const before = window.Judge.access();
    const oldRefresh = sessionStorage.getItem('judge.refresh');
    await window.Judge.refreshOnce();
    const after = window.Judge.access();
    return { changed: before !== after, oldRefresh };
  });
  check('refresh rotates access token', rotated.changed);
  expecting401 = true;
  const reuse = await page.evaluate(async (old) => {
    const res = await fetch('/api/auth/refresh', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ refreshToken: old }) });
    return res.status;
  }, rotated.oldRefresh);
  check('reusing rotated refresh token is 401 (family revoked)', reuse === 401, String(reuse));
  const cleared = await page.evaluate(async () => {
    try { await window.Judge.refreshOnce(); return false; } catch (e) { return !window.Judge.isLoggedIn(); }
  });
  expecting401 = false;
  check('dead family clears client session', cleared);

  await page.goto(BASE + '/auth.html?mode=login', { waitUntil: 'networkidle2' });
  await page.evaluate((e, p) => {
    document.getElementById('email').value = e;
    document.getElementById('password').value = p;
    document.querySelector('#auth-box button').click();
  }, USER_EMAIL, PASS);
  await page.waitForFunction(() => window.Judge.isLoggedIn(), { timeout: 15000 });
  check('re-login after revocation works', true);
  // let the post-login redirect settle: a navigation mid-logout would kill clearSession
  await page.waitForFunction(() => location.pathname.endsWith('index.html'), { timeout: 15000 });
  await page.evaluate(() => { window.Judge.logout(); });
  await page.waitForFunction(() => !sessionStorage.getItem('judge.access'), { timeout: 15000 });
  await page.waitForFunction(() => location.pathname.endsWith('index.html'), { timeout: 15000 });
  const gone = await page.evaluate(() => !sessionStorage.getItem('judge.access'));
  check('logout clears session and lands home', gone);
  await page.close();
}

async function phase3() {
  PHASE = 'p3'; console.log('-- phase 3: problems browse --');
  const page = await newPage();
  await page.goto(BASE + '/problems.html', { waitUntil: 'networkidle2' });
  await page.waitForFunction(() => document.querySelectorAll('#problem-table tbody tr').length >= 4, { timeout: 15000 });
  check('problem list renders >=4', true);
  await page.evaluate(() => {
    const s = document.getElementById('difficulty');
    s.value = 'MEDIUM';
    s.dispatchEvent(new Event('change'));
  });
  await page.waitForFunction(() => {
    const rows = [...document.querySelectorAll('#problem-table tbody tr')];
    return rows.length >= 1 && rows.every((r) => r.textContent.includes('MEDIUM'));
  }, { timeout: 15000 });
  check('difficulty filter applied', true);
  await page.evaluate(() => {
    const s = document.getElementById('difficulty');
    s.value = '';
    s.dispatchEvent(new Event('change'));
    const t = document.getElementById('tag');
    t.value = 'math';
    t.dispatchEvent(new Event('input'));
  });
  await page.waitForFunction(() => document.querySelector('#problem-table tbody').textContent.includes('GCD of Many'), { timeout: 15000 });
  check('tag filter finds math problem', true);
  await page.evaluate(() => {
    const t = document.getElementById('tag');
    t.value = '';
    t.dispatchEvent(new Event('input'));
  });
  await sleep(600);
  const hasNext = await page.evaluate(() => {
    const btns = [...document.querySelectorAll('#pager button')];
    const next = btns.find((b) => b.textContent.includes('next'));
    if (next && !next.disabled) { next.click(); return true; }
    return false;
  });
  if (hasNext) {
    await page.waitForFunction(() => new URLSearchParams(location.search).get('page') === '1', { timeout: 10000 });
    check('pager advances and syncs URL', true);
  } else check('pager advances and syncs URL', false, 'next disabled (needs >20 problems)');
  await page.goto(BASE + '/problem.html?slug=demo-sum', { waitUntil: 'networkidle2' });
  await page.waitForFunction(() => document.getElementById('p-statement').textContent.includes('Sum of Two'), { timeout: 15000 });
  check('problem deep link renders statement', true);
  const samples = await page.evaluate(() => document.querySelectorAll('#p-samples tbody tr').length);
  check('samples table rendered', samples === 2, String(samples));
  const limits = await page.evaluate(() => document.getElementById('p-limits').textContent);
  check('limits line rendered', limits.includes('1000 ms') && limits.includes('MiB'), limits);
  await page.close();
}

async function phase4() {
  PHASE = 'p4'; console.log('-- phase 4: submit + verdicts --');
  const page = await newPage();
  await authedGoto(page, BASE + '/problem.html?slug=demo-sum', USER_EMAIL, PASS);
  await page.waitForFunction(() => !document.getElementById('submit-btn').disabled, { timeout: 15000 });
  const prefilled = await page.evaluate(() => document.querySelector('#editor-box textarea').value.includes('print(a+b)'));
  check('editor prefilled with starter', prefilled);
  await page.evaluate(() => document.getElementById('submit-btn').click());
  await page.waitForFunction(() => document.querySelector('#timeline .chip.AC'), { timeout: 90000 });
  check('AC arrives over SSE timeline', true);
  const detail = await page.evaluate(() => document.getElementById('verdict-detail').textContent);
  check('verdict metrics shown', /\d+ ms/.test(detail), detail);
  await page.waitForFunction(() => document.querySelectorAll('#my-subs tbody tr').length >= 1, { timeout: 15000 });
  check('my-submissions table populated', true);
  const subUrl = await page.evaluate(() => document.querySelector('#my-subs tbody a').href);
  await page.goto(subUrl, { waitUntil: 'networkidle2' });
  await page.waitForFunction(() => document.getElementById('s-code').textContent.includes('print(a+b)'), { timeout: 15000 });
  const chipAc = await page.evaluate(() => !!document.querySelector('#timeline .chip.AC'));
  check('submission detail shows code + AC', chipAc);

  await page.goto(BASE + '/problem.html?slug=demo-sum', { waitUntil: 'networkidle2' });
  await sleep(COOLDOWN);
  await page.evaluate(() => {
    document.querySelector('#editor-box textarea').value = 'a,b=map(int,input().split())\nprint(a-b)\n';
    document.getElementById('submit-btn').click();
  });
  await page.waitForFunction(() => document.querySelector('#timeline .chip.WA'), { timeout: 90000 });
  check('WA path renders WA chip', true);
  await sleep(COOLDOWN);
  await page.evaluate(() => {
    document.getElementById('language').value = 'JAVA17';
    document.getElementById('language').dispatchEvent(new Event('change'));
    document.querySelector('#editor-box textarea').value = 'class Broken {';
    document.getElementById('submit-btn').click();
  });
  await page.waitForFunction(() => document.querySelector('#timeline .chip.CE'), { timeout: 90000 });
  check('CE path renders CE chip', true);
  const rej = await page.evaluate(() => window.Judge.FINAL.includes('REJECTED'));
  check('REJECTED in FINAL set', rej);
  await page.close();
}

async function phase5() {
  PHASE = 'p5'; console.log('-- phase 5: contests --');
  const page = await newPage();
  await page.goto(BASE + '/contests.html', { waitUntil: 'networkidle2' });
  await page.waitForFunction(() => document.getElementById('running').textContent.includes('Demo Contest'), { timeout: 15000 });
  check('running contest card listed', true);
  await loginAs(page, USER_EMAIL, PASS);
  await page.goto(BASE + '/contest.html?id=' + env.CONTEST_ID, { waitUntil: 'networkidle2' });
  await page.waitForFunction(() => !document.getElementById('join-btn').hidden, { timeout: 15000 });
  await page.evaluate(() => document.getElementById('join-btn').click());
  await page.waitForFunction(() => document.getElementById('c-banner').textContent.includes('Registered'), { timeout: 15000 });
  check('contest join works', true);
  const labels = await page.evaluate(() => [...document.querySelectorAll('#c-problems tbody tr')].map((r) => r.textContent));
  check('problem labels A/B with links', labels.length === 2 && labels[0].includes('A') && labels[0].includes('Sum of Two'), labels.join('|'));
  await page.waitForFunction(() => {
    const ths = [...document.querySelectorAll('#standings thead th')].map((t) => t.textContent);
    return ths.includes('A') && ths.includes('B');
  }, { timeout: 15000 });
  check('standings grid headers from contest labels', true);

  // contest AC via problem page toggle
  await page.goto(BASE + '/problem.html?slug=demo-sum', { waitUntil: 'networkidle2' });
  await sleep(COOLDOWN);
  await page.evaluate((cid) => {
    const sel = document.getElementById('contest-select');
    sel.value = cid;
    sel.dispatchEvent(new Event('change'));
  }, env.CONTEST_ID);
  await page.waitForFunction(() => !document.getElementById('join-btn').hidden, { timeout: 15000 });
  await page.evaluate(() => document.getElementById('join-btn').click());
  await page.waitForFunction(() => document.getElementById('as-contest').checked, { timeout: 15000 });
  await page.evaluate(() => document.getElementById('submit-btn').click());
  await page.waitForFunction(() => document.querySelector('#timeline .chip.AC'), { timeout: 90000 });
  await page.goto(BASE + '/contest.html?id=' + env.CONTEST_ID, { waitUntil: 'networkidle2' });
  await page.waitForFunction(() => {
    const me = document.querySelector('#standings tr.me');
    return me && me.querySelector('.cell-solved');
  }, { timeout: 30000 });
  check('contest AC lands in grid cell via SSE', true);
  const uname = await page.evaluate(() => document.querySelector('#standings tr.me').children[1].textContent);
  check('standings show username (SSE-only field)', uname.startsWith('qafull'), uname);

  await page.goto(BASE + '/contest.html?id=' + env.FREEZE_CONTEST_ID, { waitUntil: 'networkidle2' });
  await page.waitForFunction(() => !document.getElementById('freeze-badge').hidden, { timeout: 15000 });
  check('freeze badge visible on frozen contest', true);
  await page.close();

  // bye: admin creates a contest ending in 20s
  const page2 = await newPage();
  await page2.goto(BASE + '/index.html', { waitUntil: 'networkidle2' });
  await loginAs(page2, 'demo-admin@judge.local', 'password123');
  const shortId = await page2.evaluate(async (pid) => {
    const now = Date.now();
    const c = await window.Judge.api('/api/contests', { method: 'POST', body: {
      name: 'QA Bye ' + now,
      startTime: new Date(now - 5000).toISOString(),
      endTime: new Date(now + 20000).toISOString(),
      freezeMinutes: 0,
      problemIds: [pid],
    } });
    return c.id;
  }, env.SUM_ID);
  await page2.goto(BASE + '/contest.html?id=' + shortId, { waitUntil: 'networkidle2' });
  await page2.waitForFunction(() => document.getElementById('c-banner').textContent.includes('Contest ended'), { timeout: 120000 });
  check('bye event ends stream with banner', true);
  await sleep(6000);
  const stillEnded = await page2.evaluate(() => document.getElementById('c-banner').textContent.includes('Contest ended'));
  check('no auto-reconnect after contest-ended bye', stillEnded);
  await page2.close();
}

async function phase6() {
  PHASE = 'p6'; console.log('-- phase 6: notifications --');
  const page = await newPage();
  await authedGoto(page, BASE + '/notifications.html', USER_EMAIL, PASS);
  await page.waitForFunction(() => document.querySelectorAll('#notif-table tbody tr[data-id]').length >= 1, { timeout: 20000 });
  check('inbox lists stored notifications', true);
  const badgeBefore = await page.evaluate(() => Number(document.getElementById('unread-badge').textContent || 0));
  await page.evaluate(() => document.querySelector('#notif-table tbody tr.notif-unread button').click());
  await page.waitForFunction((before) => {
    const b = document.getElementById('unread-badge');
    return Number(b.textContent || 0) < before;
  }, { timeout: 15000 }, badgeBefore);
  check('mark-read decrements badge', true);
  const rowsBefore = await page.evaluate(() => document.querySelectorAll('#notif-table tbody tr[data-id]').length);
  await page.evaluate(async (pid) => {
    await window.Judge.submit({ problemId: pid, language: 'PYTHON3', code: 'a,b=map(int,input().split())\nprint(a+b)\n' });
  }, env.SUM_ID);
  await page.waitForFunction((n) => document.querySelectorAll('#notif-table tbody tr[data-id]').length > n, { timeout: 60000 }, rowsBefore);
  check('live verdict prepends via user SSE', true);
  await page.reload({ waitUntil: 'networkidle2' });
  await loginAs(page, USER_EMAIL, PASS);
  await page.waitForFunction(() => document.querySelectorAll('#notif-table tbody tr[data-id]').length >= 1, { timeout: 20000 });
  const dupes = await page.evaluate(() => {
    const ids = [...document.querySelectorAll('#notif-table tbody tr[data-id]')].map((r) => r.getAttribute('data-id'));
    return ids.length !== new Set(ids).size;
  });
  check('reload resumes cursor without duplicates', !dupes);
  await page.evaluate(() => document.getElementById('mark-all').click());
  await page.waitForFunction(() => document.querySelectorAll('#notif-table tbody tr.notif-unread').length === 0, { timeout: 30000 });
  check('mark-all reads everything', true);
  await page.close();
}

async function phase7() {
  PHASE = 'p7'; console.log('-- phase 7: profile --');
  const page = await newPage();
  await authedGoto(page, BASE + '/profile.html', USER_EMAIL, PASS);
  await page.waitForFunction(() => document.getElementById('username-input'), { timeout: 15000 });
  const newName = 'renamed' + STAMP;
  await page.evaluate((n) => {
    document.getElementById('username-input').value = n;
    [...document.querySelectorAll('#me-box button')].find((b) => b.textContent === 'save').click();
  }, newName);
  await page.waitForFunction((n) => document.querySelector('#site-header .session-box span').textContent === n, { timeout: 15000 }, newName);
  check('rename updates header', true);
  await page.evaluate(() => document.getElementById('reset-request').click());
  await sleep(1000);
  await page.evaluate(() => document.getElementById('reset-dev').click());
  await page.waitForFunction(() => document.getElementById('reset-token').value.length > 10, { timeout: 15000 });
  await page.evaluate(() => {
    document.getElementById('reset-pass').value = 'newpassword456';
    document.getElementById('reset-confirm').click();
  });
  await page.waitForFunction(() => location.pathname.endsWith('auth.html'), { timeout: 15000 });
  check('password reset logs out to login', true);
  await page.evaluate((e) => {
    document.getElementById('email').value = e;
    document.getElementById('password').value = 'newpassword456';
    document.querySelector('#auth-box button').click();
  }, USER_EMAIL);
  await page.waitForFunction(() => window.Judge.isLoggedIn(), { timeout: 15000 });
  check('login with new password works', true);
  await page.close();
}

async function phase8() {
  PHASE = 'p8'; console.log('-- phase 8: admin --');
  const page = await newPage();
  await authedGoto(page, BASE + '/admin.html', USER_EMAIL, 'newpassword456');
  await page.waitForFunction(() => document.getElementById('admin-gate').textContent.includes('ADMIN'), { timeout: 15000 });
  check('non-admin sees gate panel', true);
  expecting403 = true; // intentional non-admin write probe
  const forbidden = await page.evaluate(async () => {
    try { await window.Judge.api('/api/problems', { method: 'POST', body: { slug: 'qa-nope-' + Date.now(), title: 'x', statementMd: 'x', difficulty: 'EASY' } }); return 0; }
    catch (e) { return e.status; }
  });
  check('server rejects non-admin write', forbidden === 403, String(forbidden));
  expecting403 = false;
  await loginAs(page, 'demo-admin@judge.local', 'password123');
  await page.reload({ waitUntil: 'networkidle2' });
  await page.waitForFunction(() => !document.getElementById('admin-body').hidden, { timeout: 15000 });
  check('admin console unlocks for ADMIN', true);
  const slug = 'qa-prob-' + STAMP;
  await page.evaluate((s) => {
    document.getElementById('np-slug').value = s;
    document.getElementById('np-title').value = 'QA Problem';
    document.getElementById('np-stmt').value = '# QA\nRead two ints, print sum.';
    document.getElementById('np-create').click();
  }, slug);
  await page.waitForFunction(() => document.getElementById('admin-gate').textContent.includes('Created'), { timeout: 15000 });
  check('admin creates problem', true);
  await page.evaluate((s) => {
    document.getElementById('ep-slug').value = s;
    document.getElementById('ep-load').click();
  }, slug);
  await page.waitForFunction(() => !document.getElementById('ep-form').hidden, { timeout: 15000 });
  const fileInput = await page.$('#ts-file');
  await fileInput.uploadFile('/tmp/demo-sum.zip');
  await page.evaluate(() => document.getElementById('ts-upload').click());
  await page.waitForFunction(() => document.querySelector('#ts-table tbody').textContent.includes('v1'), { timeout: 20000 });
  check('test-set zip upload + version list', true);
  await page.evaluate(() => {
    document.getElementById('ep-title').value = 'QA Problem Renamed';
    document.getElementById('ep-save').click();
  });
  await page.waitForFunction(() => document.getElementById('admin-gate').textContent.includes('Saved'), { timeout: 15000 });
  check('admin PUT edit saves', true);
  await page.evaluate(() => {
    document.getElementById('nc-name').value = 'QA Contest ' + Date.now();
    const now = new Date(Date.now() - 10000);
    const end = new Date(Date.now() + 3600000);
    const fmt = (d) => new Date(d.getTime() - d.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
    document.getElementById('nc-start').value = fmt(now);
    document.getElementById('nc-end').value = fmt(end);
    document.querySelector('.nc-pick').checked = true;
    document.getElementById('nc-create').click();
  });
  await page.waitForFunction(() => document.getElementById('admin-gate').textContent.includes('Contest created'), { timeout: 15000 });
  check('admin creates contest with picker', true);
  await page.goto(BASE + '/problem.html?slug=' + slug, { waitUntil: 'networkidle2' });
  await page.waitForFunction(() => !document.getElementById('submit-btn').disabled, { timeout: 15000 });
  await sleep(COOLDOWN);
  await page.evaluate(() => {
    document.querySelector('#editor-box textarea').value = 'a,b=map(int,input().split())\nprint(a+b)\n';
    document.getElementById('submit-btn').click();
  });
  await page.waitForFunction(() => document.querySelector('#timeline .chip.AC'), { timeout: 90000 });
  check('AC on admin-created problem', true);
  await page.close();
}

async function phase9() {
  PHASE = 'p9'; console.log('-- phase 9: XSS --');
  const page = await newPage();
  await page.goto(BASE + '/index.html', { waitUntil: 'networkidle2' });
  await loginAs(page, 'demo-admin@judge.local', 'password123');
  const slug = 'qa-xss-' + STAMP;
  await page.evaluate(async (s) => {
    await window.Judge.api('/api/problems', { method: 'POST', body: {
      slug: s, title: '<img src=x onerror="window.__xss=1">', statementMd: '<script>window.__xss=1<\/script> safe text',
      difficulty: 'EASY', tags: [], published: true,
    } });
  }, slug);
  const zipB64 = fs.readFileSync('/tmp/demo-sum.zip').toString('base64');
  await page.evaluate(async (s, b64) => {
    const idx = await window.Judge.problemIndex();
    let pid = null;
    idx.forEach((p) => { if (p.slug === s) pid = p.id; });
    const bytes = Uint8Array.from(atob(b64), (c) => c.charCodeAt(0));
    const fd = new FormData();
    fd.append('file', new File([bytes], 'tests.zip', { type: 'application/zip' }));
    fd.append('sampleCount', '1');
    await window.Judge.api('/api/problems/' + pid + '/test-sets?sampleCount=1', { method: 'POST', body: fd });
  }, slug, zipB64);
  await page.goto(BASE + '/problem.html?slug=' + slug, { waitUntil: 'networkidle2' });
  await page.waitForFunction(() => document.getElementById('p-statement').textContent.includes('safe text'), { timeout: 15000 });
  const xss1 = await page.evaluate(() => window.__xss === 1);
  check('admin-supplied title/statement inert', !xss1 && dialogs.length === 0);
  await sleep(COOLDOWN);
  await page.evaluate(() => {
    document.querySelector('#editor-box textarea').value = '<img src=x onerror="window.__xss=1">';
    document.getElementById('submit-btn').click();
  });
  await page.waitForFunction(() => document.querySelectorAll('#timeline .chip').length >= 2, { timeout: 90000 });
  const xss2 = await page.evaluate(() => window.__xss === 1);
  check('code payload inert in timeline/log', !xss2);
  await page.close();
  const page2 = await newPage();
  await page2.goto(BASE + '/auth.html?mode=register', { waitUntil: 'networkidle2' });
  await page2.evaluate((s) => {
    document.getElementById('email').value = 'xss' + s + '@example.com';
    document.getElementById('username').value = '<img src=x onerror="window.__xss=1">' + String(s).slice(-6);
    document.getElementById('password').value = 'password123';
    document.querySelector('#auth-box button').click();
  }, STAMP);
  await page2.waitForFunction(() => window.Judge.isLoggedIn(), { timeout: 15000 });
  await page2.goto(BASE + '/index.html', { waitUntil: 'networkidle2' });
  await sleep(1500);
  const xss3 = await page2.evaluate(() => window.__xss === 1);
  check('username payload inert in header', !xss3 && dialogs.length === 0);
  await page2.close();
}

(async () => {
  browser = await puppeteer.launch({
    executablePath: '/usr/bin/google-chrome-stable',
    headless: 'new',
    args: ['--no-sandbox', '--disable-gpu', '--disable-dev-shm-usage'],
  });
  await phase1();
  await phase2();
  await phase3();
  await phase4();
  await phase5();
  await phase6();
  await phase7();
  await phase8();
  await phase9();
  const realErrors = consoleErrors.filter((e) => !e.includes('favicon'));
  check('zero unexpected console/page errors', realErrors.length === 0, realErrors.slice(0, 4).join(' | '));
  check('no 429 during normal navigation', !consoleErrors.some((e) => e.includes('HTTP 429')));
  await browser.close();
  const failed = results.filter((r) => !r.ok).length;
  console.log('== FULL UI QA: ' + (results.length - failed) + ' passed, ' + failed + ' failed ==');
  process.exit(failed ? 1 : 0);
})().catch((e) => { console.error('QA FATAL', e); process.exit(2); });
