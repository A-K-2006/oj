'use strict';
(function () {
  const J = window.Judge;
  if (!J.requireAuth()) return;
  const err = J.$('notif-error');
  const tbody = document.querySelector('#notif-table tbody');
  const seen = new Set();
  let cursor = Number(localStorage.getItem('judge.notifCursor') || 0);
  let stream = null;
  let pindex = new Map();

  function row(n) {
    const p = n.payload || {};
    const tr = J.el('tr', { class: n.readAt ? '' : 'notif-unread', 'data-id': n.id },
      J.el('td', {}, J.fmtWhen(n.occurredAt)),
      J.el('td', {}, n.type),
      J.el('td', {},
        p.status ? J.chip(p.status) : null,
        p.submissionId ? J.el('a', { href: 'submission.html?id=' + p.submissionId }, 'submission ' + J.shortId(p.submissionId)) : null,
        p.executionTimeMs != null ? J.el('span', { class: 'muted' }, ' ' + J.fmtMs(p.executionTimeMs) + ' · ' + J.fmtMem(p.memoryUsedKb)) : null,
        p.errorMessage ? J.el('span', { class: 'muted' }, ' ' + p.errorMessage) : null),
      J.el('td', {}, n.readAt ? J.el('span', { class: 'muted' }, 'read') : J.el('button', { onclick: () => markRead(n, tr) }, 'mark read')));
    return tr;
  }
  async function markRead(n, tr) {
    try {
      await J.api('/api/users/me/notifications/' + n.id + '/read', { method: 'POST' });
      n.readAt = new Date().toISOString();
      const fresh = row(n);
      tr.replaceWith(fresh);
      J.refreshBadge();
    } catch (e) { J.showError(err, e.message); }
  }
  function prepend(n) {
    if (seen.has(n.id)) return;
    seen.add(n.id);
    tbody.prepend(row(n));
    if (n.seq > cursor) { cursor = n.seq; localStorage.setItem('judge.notifCursor', String(cursor)); }
  }
  function renderList(list) {
    list.slice().reverse().forEach((n) => {
      if (seen.has(n.id)) return;
      seen.add(n.id);
      tbody.appendChild(row(n));
      if (n.seq > cursor) cursor = n.seq;
    });
    localStorage.setItem('judge.notifCursor', String(cursor));
  }

  J.$('mark-all').addEventListener('click', async () => {
    const unread = Array.from(tbody.querySelectorAll('tr.notif-unread'));
    for (const tr of unread) {
      const id = tr.getAttribute('data-id');
      try {
        await J.api('/api/users/me/notifications/' + id + '/read', { method: 'POST' });
        tr.classList.remove('notif-unread');
        tr.lastChild.textContent = '';
        tr.lastChild.appendChild(J.el('span', { class: 'muted' }, 'read'));
      } catch (e) { /* keep going */ }
    }
    J.refreshBadge();
  });

  (async function init() {
    J.header('notifications.html');
    try { pindex = await J.problemIndex(); } catch (e) { /* optional */ }
    try {
      let page = await J.api('/api/users/me/notifications?afterSeq=0&limit=200');
      if ((page.notifications || []).length === 200 && page.total > 200) {
        page = await J.api('/api/users/me/notifications?afterSeq=' + (page.total - 200) + '&limit=200');
      }
      renderList(page.notifications || []);
      if (!tbody.childNodes.length) tbody.appendChild(J.el('tr', {}, J.el('td', { colspan: 4, class: 'muted' }, 'no notifications yet — submit something')));
    } catch (e) {
      if (e.status === 401) { J.authRedirect(); return; }
      J.showError(err, e.message);
    }
    stream = J.sse.connect('/api/users/me/events', {
      lastEventId: cursor || null,
      onEvent: (name, n) => {
        if (name !== 'notification') return;
        prepend(n);
        J.refreshBadge();
      },
      onOpen: (ok) => { J.$('live-state').textContent = ok ? 'live' : 'reconnecting…'; },
    });
  })();
  window.addEventListener('pagehide', () => { if (stream) stream.close(); });
})();
