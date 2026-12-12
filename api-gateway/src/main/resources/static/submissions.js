'use strict';
(function () {
  const J = window.Judge;
  if (!J.requireAuth()) return;
  const params = J.qs();
  const statusSel = J.$('status');
  const problemSel = J.$('problem');
  const contestSel = J.$('contest');
  J.FINAL.concat(['PENDING', 'RUNNING']).forEach((s) => statusSel.appendChild(J.el('option', {}, s)));
  statusSel.value = params.get('status') || '';
  let page = Number(params.get('page') || 0);
  let pindex = new Map();
  let contests = new Map();

  async function load() {
    try {
      const q = new URLSearchParams({ page: String(page), size: '20' });
      if (statusSel.value) q.set('status', statusSel.value);
      if (problemSel.value) q.set('problemId', problemSel.value);
      if (contestSel.value) q.set('contestId', contestSel.value);
      const res = await J.api('/api/submissions?' + q.toString());
      const tbody = document.querySelector('#sub-table tbody');
      tbody.textContent = '';
      (res.content || []).forEach((s) => {
        const p = pindex.get(s.problemId);
        const c = contests.get(s.contestId);
        tbody.appendChild(J.el('tr', {},
          J.el('td', {}, J.el('a', { href: 'submission.html?id=' + s.id }, J.shortId(s.id))),
          J.el('td', {}, p ? J.el('a', { href: 'problem.html?slug=' + encodeURIComponent(p.slug) }, p.title) : J.shortId(s.problemId)),
          J.el('td', {}, c ? c.name : (s.contestId ? J.shortId(s.contestId) : 'practice')),
          J.el('td', {}, s.language),
          J.el('td', {}, J.chip(s.status)),
          J.el('td', {}, s.executionTimeMs != null ? String(s.executionTimeMs) : '—'),
          J.el('td', {}, s.memoryUsedKb != null ? String(Math.round(s.memoryUsedKb / 1024)) : '—'),
          J.el('td', {}, J.fmtWhen(s.createdAt))));
      });
      if (!(res.content || []).length) tbody.appendChild(J.el('tr', {}, J.el('td', { colspan: 8, class: 'muted' }, 'no submissions yet')));
      J.pager(J.$('pager'), res.page, res.totalPages, res.totalElements, (p) => { page = p; sync(); load(); });
      J.showError(J.$('subs-error'), '');
    } catch (e) {
      if (e.status === 401) J.authRedirect();
      else J.showError(J.$('subs-error'), e.message);
    }
  }
  function sync() {
    J.setParams({ status: statusSel.value, problemId: problemSel.value, contestId: contestSel.value, page: page ? String(page) : '' });
  }
  [statusSel, problemSel, contestSel].forEach((s) => s.addEventListener('change', () => { page = 0; sync(); load(); }));

  (async function init() {
    J.header('submissions.html');
    try {
      const [pp, cc] = await Promise.all([J.api('/api/problems?size=100'), J.api('/api/contests')]);
      pindex = new Map((pp.content || []).map((p) => [p.id, p]));
      contests = new Map(cc.map((c) => [c.id, c]));
      pindex.forEach((p) => problemSel.appendChild(J.el('option', { value: p.id }, p.title)));
      cc.forEach((c) => contestSel.appendChild(J.el('option', { value: c.id }, c.name)));
      problemSel.value = params.get('problemId') || '';
      contestSel.value = params.get('contestId') || '';
    } catch (e) { /* filters degrade to ids */ }
    load();
  })();
})();
