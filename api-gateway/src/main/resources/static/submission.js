'use strict';
(function () {
  const J = window.Judge;
  if (!J.requireAuth()) return;
  const id = J.qs().get('id');
  const err = J.$('s-error');
  let stream = null;
  let pollTimer = null;
  let problemTitle = null;

  function render(s) {
    J.$('s-title').textContent = 'Submission ' + J.shortId(s.id);
    J.$('s-meta').textContent = (problemTitle || J.shortId(s.problemId)) + ' · ' + s.language +
      (s.contestId ? ' · contest ' + J.shortId(s.contestId) : ' · practice') + ' · ' + J.fmtWhen(s.createdAt);
    J.$('s-code').textContent = s.code;
    const seen = ['PENDING'];
    if (s.status !== 'PENDING') seen.push(s.status);
    J.timeline(J.$('timeline'), seen, s.status);
    const bits = [];
    if (s.executionTimeMs != null) bits.push(J.fmtMs(s.executionTimeMs));
    if (s.memoryUsedKb != null) bits.push(J.fmtMem(s.memoryUsedKb));
    if (s.errorMessage) bits.push(s.errorMessage);
    J.$('verdict-detail').textContent = bits.join(' · ');
  }

  function watch(s) {
    const seen = ['PENDING'];
    if (s.status !== 'PENDING') seen.push(s.status);
    const finish = (p) => {
      render(Object.assign({}, s, p));
      if (stream) { stream.close(); stream = null; }
      clearInterval(pollTimer);
    };
    stream = J.sse.connect('/api/submissions/' + s.id + '/events', {
      lastEventId: null,
      onEvent: (name, p) => {
        if (!seen.includes(p.status)) seen.push(p.status);
        J.timeline(J.$('timeline'), seen, p.status);
        if (name === 'verdict' || J.isFinal(p.status)) finish(p);
      },
      maxRetries: 5,
      onGiveUp: () => {
        pollTimer = setInterval(async () => {
          try {
            const cur = await J.api('/api/submissions/' + s.id);
            if (J.isFinal(cur.status)) finish(cur);
            else { if (!seen.includes(cur.status)) seen.push(cur.status); J.timeline(J.$('timeline'), seen, cur.status); }
          } catch (e) { /* keep polling */ }
        }, 3000);
      },
    });
  }

  (async function init() {
    J.header('submissions.html');
    if (!id) { J.showError(err, 'no submission id'); return; }
    try {
      const s = await J.api('/api/submissions/' + id);
      try {
        const idx = await J.problemIndex();
        const p = idx.get(s.problemId);
        if (p) problemTitle = p.title;
      } catch (e) { /* title optional */ }
      render(s);
      if (!J.isFinal(s.status)) watch(s);
    } catch (e) {
      if (e.status === 401) J.authRedirect();
      else J.showError(err, e.status === 404 ? 'submission not found (or not yours)' : e.message);
    }
  })();
  window.addEventListener('pagehide', () => { if (stream) stream.close(); clearInterval(pollTimer); });
})();
