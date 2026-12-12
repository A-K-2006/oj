'use strict';
(function () {
  const J = window.Judge;
  const id = J.qs().get('id');
  const err = J.$('contest-error');
  const bannerBox = J.$('c-banner');
  let detail = null;
  let stream = null;
  let joined = false;
  let ended = false;
  const names = new Map(); // userId -> username (only SSE rows carry usernames)
  let pindex = new Map();

  function frozenNow() {
    if (!detail || !detail.freezeMinutes) return false;
    const now = Date.now();
    const end = Date.parse(detail.endTime);
    return now >= end - detail.freezeMinutes * 60000 && now < end;
  }
  function setFrozen(f) { J.$('freeze-badge').hidden = !f; }

  function renderGrid(snap) {
    setFrozen(!!snap.frozen || frozenNow());
    (snap.rows || []).forEach((r) => { if (r.username) names.set(r.userId, r.username); });
    const labels = (detail.problems || []).slice().sort((a, b) => a.ordinal - b.ordinal);
    const thead = document.querySelector('#standings thead');
    thead.textContent = '';
    thead.appendChild(J.el('tr', {},
      J.el('th', {}, '#'), J.el('th', {}, 'user'), J.el('th', {}, 'solved'), J.el('th', {}, 'penalty'),
      ...labels.map((l) => J.el('th', {}, l.label))));
    const tbody = document.querySelector('#standings tbody');
    tbody.textContent = '';
    (snap.rows || []).forEach((r) => {
      const tr = J.el('tr', { class: r.userId === (J.cachedUser() || {}).id ? 'me' : '' },
        J.el('td', {}, String(r.rank)),
        J.el('td', {}, names.get(r.userId) || J.shortId(r.userId)),
        J.el('td', {}, String(r.solved)),
        J.el('td', {}, String(r.penaltyMinutes)));
      labels.forEach((l) => {
        const st = l.problemId ? (r.perProblem || {})[l.problemId] : null;
        let cls = 'cell-empty', txt = '·';
        if (st && st.solved) { cls = 'cell-solved'; txt = '+' + (st.attempts > 0 ? String(st.attempts) : '') + ' ' + st.solveMinute + "'"; }
        else if (st && st.attempts > 0) { cls = 'cell-failed'; txt = '−' + st.attempts; }
        tr.appendChild(J.el('td', { class: cls }, txt));
      });
      tbody.appendChild(tr);
    });
    if (!(snap.rows || []).length) {
      tbody.appendChild(J.el('tr', {}, J.el('td', { colspan: 4 + labels.length, class: 'muted' }, 'no scores yet — join and submit')));
    }
  }

  function renderDetail() {
    J.$('c-title').textContent = detail.name;
    J.$('c-meta').textContent = J.fmtWhen(detail.startTime) + ' → ' + J.fmtWhen(detail.endTime) + ' · freeze last ' + detail.freezeMinutes + ' min · ' + detail.status;
    const tbody = document.querySelector('#c-problems tbody');
    tbody.textContent = '';
    (detail.problems || []).slice().sort((a, b) => a.ordinal - b.ordinal).forEach((p) => {
      const known = p.problemId && pindex.get(p.problemId);
      tbody.appendChild(J.el('tr', {},
        J.el('td', {}, p.label),
        J.el('td', {}, p.problemId
          ? (known
            ? J.el('a', { href: 'problem.html?slug=' + encodeURIComponent(known.slug) }, known.title)
            : J.el('span', { class: 'muted' }, J.shortId(p.problemId)))
          : J.el('span', { class: 'muted' }, 'hidden until start / registration'))));
    });
    const joinBtn = J.$('join-btn');
    joinBtn.hidden = !J.isLoggedIn() || detail.status === 'FINISHED' || joined;
    setFrozen(frozenNow());
  }

  function tick() {
    if (!detail) return;
    const now = Date.now();
    const start = Date.parse(detail.startTime), end = Date.parse(detail.endTime);
    const node = J.$('c-countdown');
    if (now < start) node.textContent = 'starts in ' + J.fmtClock((start - now) / 1000);
    else if (now < end) node.textContent = 'ends in ' + J.fmtClock((end - now) / 1000);
    else node.textContent = 'finished';
    setFrozen(frozenNow());
  }

  function openStream() {
    if (stream) stream.close();
    stream = J.sse.connect('/api/contests/' + id + '/standings/stream', {
      onEvent: (name, snap) => { if (name === 'standings') renderGrid(snap); },
      onBye: async (data) => {
        const reason = (data && data.reason) || '';
        if (reason.indexOf('ended') >= 0) {
          ended = true;
          bannerBox.textContent = '';
          bannerBox.appendChild(J.banner('info', 'Contest ended — final standings below.'));
          try { renderGrid(await J.api('/api/contests/' + id + '/standings/live')); } catch (e) { /* keep last snap */ }
        } else {
          bannerBox.textContent = '';
          bannerBox.appendChild(J.banner('warn', 'Live updates paused (' + reason + ').', () => { bannerBox.textContent = ''; openStream(); }));
        }
      },
    });
  }

  (async function init() {
    J.header('contests.html');
    if (!id) { J.showError(err, 'no contest id'); return; }
    try {
      detail = await J.api('/api/contests/' + id);
      try { pindex = await J.problemIndex(); } catch (e) { /* links degrade */ }
      renderDetail();
      tick();
      setInterval(tick, 1000);
      J.$('join-btn').addEventListener('click', async () => {
        try {
          await J.api('/api/contests/' + id + '/register', { method: 'POST' });
          joined = true;
          detail = await J.api('/api/contests/' + id);
          renderDetail();
          bannerBox.textContent = '';
          bannerBox.appendChild(J.banner('info', 'Registered — submit with the contest toggle on the problem page.'));
        } catch (e) { J.showError(err, e.message); }
      });
      try { renderGrid(await J.api('/api/contests/' + id + '/standings/live')); } catch (e) { /* SSE snapshot fills */ }
      if (!ended) openStream();
    } catch (e) {
      J.showError(err, e.status === 404 ? 'contest not found' : e.message);
    }
  })();
  window.addEventListener('pagehide', () => { if (stream) stream.close(); });
})();
