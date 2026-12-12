'use strict';
(function () {
  const J = window.Judge;
  (async function init() {
    J.header('index.html');
    try {
      const all = await J.api('/api/contests');
      const box = J.$('home-contests');
      const pick = all.filter((c) => c.status === 'RUNNING').slice(0, 3)
        .concat(all.filter((c) => c.status === 'SCHEDULED').slice(0, 2));
      pick.forEach((c) => box.appendChild(J.el('div', { class: 'card' },
        J.el('h3', {}, J.el('a', { href: 'contest.html?id=' + c.id }, c.name)),
        J.el('span', { class: 'muted' }, c.status + ' · ' + J.fmtWhen(c.startTime) + ' → ' + J.fmtWhen(c.endTime)))));
      if (!pick.length) box.appendChild(J.el('span', { class: 'muted' }, 'no running or upcoming contests — run scripts/demo-setup.sh'));
    } catch (e) { /* home degrades gracefully */ }
    if (J.isLoggedIn()) {
      try {
        const res = await J.api('/api/submissions?page=0&size=5');
        if ((res.content || []).length) {
          J.$('recent-section').hidden = false;
          const tbody = document.querySelector('#recent tbody');
          res.content.forEach((s) => tbody.appendChild(J.el('tr', {},
            J.el('td', {}, J.el('a', { href: 'submission.html?id=' + s.id }, J.shortId(s.id))),
            J.el('td', {}, J.chip(s.status)),
            J.el('td', {}, s.language),
            J.el('td', {}, J.fmtWhen(s.createdAt)))));
        }
      } catch (e) { /* optional */ }
    }
  })();
})();
