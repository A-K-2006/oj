'use strict';
(function () {
  const J = window.Judge;
  const slug = J.qs().get('slug');
  const err = J.$('problem-error');
  const subErr = J.$('submit-error');
  let problem = null;
  let editor = null;
  let subStream = null;
  let pollTimer = null;
  const joined = new Set();
  let contests = null;

  async function loadContests() {
    if (contests) return contests;
    const all = await J.api('/api/contests');
    contests = all.filter((c) => c.status === 'RUNNING');
    const sel = J.$('contest-select');
    sel.textContent = '';
    sel.appendChild(J.el('option', { value: '' }, 'practice (no contest)'));
    contests.forEach((c) => sel.appendChild(J.el('option', { value: c.id }, c.name)));
    sel.hidden = contests.length === 0;
    J.$('join-btn').hidden = contests.length === 0;
    return contests;
  }

  function contestState() {
    const id = J.$('contest-select').value;
    const cb = J.$('as-contest');
    if (!id) { cb.disabled = true; cb.checked = false; J.$('join-btn').hidden = true; return; }
    J.$('join-btn').hidden = joined.has(id);
    cb.disabled = !joined.has(id);
    if (!joined.has(id)) cb.checked = false;
  }

  async function loadMine() {
    if (!J.isLoggedIn() || !problem) return;
    try {
      const res = await J.api('/api/submissions?problemId=' + problem.id + '&size=10');
      const tbody = document.querySelector('#my-subs tbody');
      tbody.textContent = '';
      (res.content || []).forEach((s) => {
        const tr = J.el('tr', {},
          J.el('td', {}, J.el('a', { href: 'submission.html?id=' + s.id }, J.shortId(s.id))),
          J.el('td', {}, s.language), J.el('td', {}, J.chip(s.status)),
          J.el('td', {}, s.executionTimeMs != null ? String(s.executionTimeMs) : '—'),
          J.el('td', {}, J.fmtWhen(s.createdAt)));
        tbody.appendChild(tr);
      });
    } catch (e) { /* best-effort */ }
  }

  function verdictDetail(p) {
    const bits = [];
    if (p.executionTimeMs != null) bits.push(J.fmtMs(p.executionTimeMs));
    if (p.memoryUsedKb != null) bits.push(J.fmtMem(p.memoryUsedKb));
    if (p.errorMessage) bits.push(p.errorMessage);
    J.$('verdict-detail').textContent = bits.join(' · ') || 'final';
  }

  function watch(id) {
    if (subStream) subStream.close();
    clearInterval(pollTimer);
    const seen = ['PENDING'];
    J.timeline(J.$('timeline'), seen, 'PENDING');
    J.$('verdict-detail').textContent = 'submission ' + J.shortId(id) + ' …';
    const finish = (p) => {
      verdictDetail(p);
      if (subStream) { subStream.close(); subStream = null; }
      clearInterval(pollTimer);
      loadMine();
    };
    const onEvent = (name, p) => {
      if (!seen.includes(p.status)) seen.push(p.status);
      J.timeline(J.$('timeline'), seen, p.status);
      if (name === 'verdict' || J.isFinal(p.status)) finish(p);
    };
    subStream = J.sse.connect('/api/submissions/' + id + '/events', {
      onEvent,
      maxRetries: 5,
      onGiveUp: () => {
        // bounded REST fallback until the verdict lands
        pollTimer = setInterval(async () => {
          try {
            const s = await J.api('/api/submissions/' + id);
            if (!seen.includes(s.status)) seen.push(s.status);
            J.timeline(J.$('timeline'), seen, s.status);
            if (J.isFinal(s.status)) finish(s);
          } catch (e) { /* keep polling */ }
        }, 3000);
      },
    });
  }

  let cooldown = null;
  async function doSubmit() {
    J.showError(subErr, '');
    if (!J.isLoggedIn()) { J.authRedirect(); return; }
    const contestId = (J.$('as-contest').checked && J.$('contest-select').value) || null;
    const btn = J.$('submit-btn');
    try {
      const sub = await J.submit({
        problemId: problem.id,
        language: J.$('language').value,
        code: editor.getValue(),
        contestId,
      });
      watch(sub.id);
      btn.disabled = true;
      let left = 5;
      btn.textContent = 'Submit (' + left + 's)';
      cooldown = setInterval(() => {
        left--;
        if (left <= 0) { clearInterval(cooldown); btn.disabled = false; btn.textContent = 'Submit'; }
        else btn.textContent = 'Submit (' + left + 's)';
      }, 1000);
    } catch (e) {
      J.showError(subErr, e.message);
      if (e.status === 401) J.authRedirect();
    }
  }

  async function init() {
    J.header('problem.html');
    if (!slug) { J.showError(err, 'no problem selected — browse problems.html'); return; }
    try {
      problem = await J.api('/api/problems/' + encodeURIComponent(slug));
    } catch (e) {
      J.showError(err, e.status === 404 ? 'problem not found (or unpublished)' : e.message);
      return;
    }
    J.$('p-title').textContent = problem.title;
    J.$('p-limits').textContent = problem.timeLimitMs + ' ms · ' + Math.round(problem.memoryLimitKb / 1024) + ' MiB · ' + problem.comparisonMode + ' · test set v' + (problem.testSetVersion || '—');
    J.$('p-tags').textContent = '';
    (problem.tags || []).forEach((t) => J.$('p-tags').appendChild(J.el('span', { class: 'tag' }, t)));
    J.$('p-statement').textContent = problem.statementMd;
    const tbody = document.querySelector('#p-samples tbody');
    tbody.textContent = '';
    (problem.samples || []).forEach((s) => tbody.appendChild(J.el('tr', {}, J.el('td', {}, s.input), J.el('td', {}, s.output))));
    J.$('p-samples').hidden = !(problem.samples || []).length;

    editor = J.editor.create(J.$('editor-box'), { value: J.starter(problem.slug, J.$('language').value) });
    J.$('language').addEventListener('change', () => editor.setValue(J.starter(problem.slug, J.$('language').value)));
    J.$('submit-btn').addEventListener('click', doSubmit);
    J.$('submit-btn').disabled = !J.isLoggedIn();
    if (!J.isLoggedIn()) J.$('verdict-detail').textContent = 'log in to submit';

    if (J.isLoggedIn()) {
      loadMine();
      try {
        await loadContests();
        J.$('contest-select').addEventListener('change', contestState);
        J.$('join-btn').addEventListener('click', async () => {
          const id = J.$('contest-select').value;
          if (!id) return;
          try {
            await J.api('/api/contests/' + id + '/register', { method: 'POST' });
            joined.add(id);
            contestState();
            J.$('as-contest').checked = true;
          } catch (e) { J.showError(subErr, e.message); }
        });
        contestState();
      } catch (e) { /* contests optional */ }
    }
  }
  window.addEventListener('pagehide', () => { if (subStream) subStream.close(); clearInterval(pollTimer); clearInterval(cooldown); });
  init();
})();
