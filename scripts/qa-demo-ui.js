// Headless QA for the judge demo UI — drives the real page through the gateway.
// puppeteer-core is a QA-only tool, not a project dependency:
//   npm i --prefix /tmp/demo-qa puppeteer-core
//   NODE_PATH=/tmp/demo-qa/node_modules node scripts/qa-demo-ui.js   (stack + demo-setup.sh first)
const puppeteer = require('puppeteer-core');

const BASE = process.env.UI_BASE || 'http://localhost:8080';
const STAMP = Date.now();
const results = [];
const check = (name, ok, extra) => {
  results.push({ name, ok, extra });
  console.log((ok ? 'PASS' : 'FAIL') + '  ' + name + (extra ? '  (' + extra + ')' : ''));
};

(async () => {
  const browser = await puppeteer.launch({
    executablePath: '/usr/bin/google-chrome-stable',
    headless: 'new',
    args: ['--no-sandbox', '--disable-gpu', '--disable-dev-shm-usage'],
  });
  const page = await browser.newPage();
  const consoleErrors = [];
  const dialogs = [];
  page.on('console', (m) => { if (m.type() === 'error') consoleErrors.push(m.text()); });
  page.on('pageerror', (e) => consoleErrors.push('pageerror: ' + e.message));
  page.on('response', (r) => { if (r.status() >= 400) consoleErrors.push('HTTP ' + r.status() + ' ' + r.url()); });
  page.on('dialog', async (d) => { dialogs.push(d.message()); await d.dismiss(); });

  await page.goto(BASE + '/demo.html', { waitUntil: 'networkidle2', timeout: 30000 });
  check('page loads through gateway', (await page.title()).includes('Online Judge'));

  // register + auto-login
  await page.evaluate((stamp) => {
    document.getElementById('email').value = 'demo-qa-' + stamp + '@example.com';
    document.getElementById('username').value = 'demoqa' + stamp;
    document.getElementById('password').value = 'password123';
    document.getElementById('register-btn').click();
  }, STAMP);
  await page.waitForFunction(() => !document.getElementById('whoami').hidden, { timeout: 20000 });
  check('register + login shows session', true);

  await page.waitForFunction(() => document.querySelectorAll('#problem-list button').length >= 2, { timeout: 15000 });
  check('problem list renders (2 problems)', true);
  // list is slug-ordered; pick the sum problem explicitly so the template check is stable
  await page.evaluate(() => {
    const btn = [...document.querySelectorAll('#problem-list button')].find((b) => b.textContent.includes('Sum of Two'));
    btn.click();
  });
  await page.waitForFunction(() => document.getElementById('code').value.includes('print(a+b)'), { timeout: 10000 });
  const template = await page.evaluate(() => document.getElementById('code').value);
  check('starter template prefilled', template.includes('print(a+b)'));

  // join contest (wait for loadContest to reveal the button first — clicking while hidden races)
  await page.waitForFunction(() => !document.getElementById('join-btn').hidden, { timeout: 20000 });
  await page.evaluate(() => document.getElementById('join-btn').click());
  await page.waitForFunction(() => document.getElementById('join-btn').hidden && document.getElementById('as-contest').checked, { timeout: 15000 });
  const contestChecked = await page.evaluate(() => document.getElementById('as-contest').checked);
  check('joined contest, contest-submission checkbox armed', contestChecked);

  // submit AC (problem 1, contest submission)
  await page.evaluate(() => document.getElementById('submit-btn').click());
  await page.waitForFunction(() => document.querySelector('#timeline .chip.AC'), { timeout: 90000 });
  const detail = await page.evaluate(() => document.getElementById('verdict-detail').textContent);
  check('live verdict AC via per-submission SSE', /\d+ ms/.test(detail), detail);

  // standings row for me appears via SSE push
  await page.waitForFunction(() => document.querySelector('#standings tr.me'), { timeout: 30000 });
  const solved1 = await page.evaluate(() => document.querySelector('#standings tr.me').children[2].textContent);
  check('standings shows my row (solved=1)', solved1 === '1', 'solved=' + solved1);

  // second problem, second AC (select by title — list also contains old gate fixtures)
  await page.evaluate(() => {
    const btn = [...document.querySelectorAll('#problem-list button')].find((b) => b.textContent.includes('Triple Sum'));
    btn.click();
  });
  await page.waitForFunction(() => document.getElementById('code').value.includes('sum(map'), { timeout: 10000 });
  await new Promise((r) => setTimeout(r, 6000)); // per-user submit cooldown is 5s
  await page.evaluate(() => document.getElementById('submit-btn').click());
  await page.waitForFunction(() => {
    const me = document.querySelector('#standings tr.me');
    return me && me.children[2].textContent === '2';
  }, { timeout: 90000 });
  check('second problem AC -> standings solved=2 (live push)', true);

  // WA path: wrong code must show WA, not AC (back on the 2-integer problem)
  await page.evaluate(() => {
    const btn = [...document.querySelectorAll('#problem-list button')].find((b) => b.textContent.includes('Sum of Two'));
    btn.click();
  });
  await page.waitForFunction(() => document.getElementById('code').value.includes('print(a+b)'), { timeout: 10000 });
  await new Promise((r) => setTimeout(r, 6000));
  await page.evaluate(() => {
    document.getElementById('code').value = 'a,b=map(int,input().split())\nprint(a-b)\n';
    document.getElementById('submit-btn').click();
  });
  await page.waitForFunction(() => document.querySelector('#timeline .chip.WA'), { timeout: 90000 });
  check('wrong answer shows WA chip', true);

  // history table populated and clickable
  await page.waitForFunction(() => document.querySelectorAll('#history tbody tr').length >= 3, { timeout: 15000 });
  const histRows = await page.evaluate(() => document.querySelectorAll('#history tbody tr').length);
  check('history table populated', histRows >= 3, histRows + ' rows');

  // SSE event log saw status/verdict/standings frames
  const logText = await page.evaluate(() => document.getElementById('event-log').textContent);
  check('event log has verdict + standings frames', logText.includes('verdict') && logText.includes('standings'));

  // XSS probe: HTML/JS in code + event log must stay inert (textContent rendering)
  await new Promise((r) => setTimeout(r, 6000));
  await page.evaluate(() => {
    document.getElementById('code').value = '<img src=x onerror="window.__xss=1"><script>window.__xss=1<\/script>';
    document.getElementById('submit-btn').click();
  });
  await page.waitForFunction(() => {
    const chips = document.querySelectorAll('#timeline .chip');
    const last = chips[chips.length - 1];
    return last && ['RE', 'CE', 'WA', 'AC'].some((s) => last.classList.contains(s));
  }, { timeout: 90000 });
  const xss = await page.evaluate(() => window.__xss === 1);
  check('XSS payload in code stays inert', !xss && dialogs.length === 0);

  const realErrors = consoleErrors.filter((e) => !e.includes('favicon'));
  check('no console/page errors', realErrors.length === 0, realErrors.slice(0, 3).join(' | '));

  await page.screenshot({ path: '/tmp/demo-qa/ui-final.png', fullPage: true });
  await browser.close();
  const failed = results.filter((r) => !r.ok).length;
  console.log('== QA RESULT: ' + (results.length - failed) + ' passed, ' + failed + ' failed ==');
  process.exit(failed ? 1 : 0);
})().catch((e) => { console.error('QA FATAL', e); process.exit(2); });
