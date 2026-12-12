'use strict';
(function () {
  const J = window.Judge;
  const clocks = [];
  function card(c) {
    const target = c.status === 'SCHEDULED' ? Date.parse(c.startTime) : Date.parse(c.endTime);
    const clock = J.el('span', { class: 'countdown' }, '');
    clocks.push([clock, target, c.status === 'SCHEDULED' ? 'starts in ' : 'ends in ']);
    return J.el('div', { class: 'card' },
      J.el('h3', {}, J.el('a', { href: 'contest.html?id=' + c.id }, c.name)),
      J.el('span', { class: 'muted' }, J.fmtWhen(c.startTime) + ' → ' + J.fmtWhen(c.endTime)),
      J.el('span', { class: 'muted' }, 'freeze: last ' + c.freezeMinutes + ' min'),
      clock);
  }
  function tick() {
    const now = Date.now();
    clocks.forEach(([node, target, prefix]) => {
      node.textContent = prefix + J.fmtClock((target - now) / 1000);
    });
  }
  (async function init() {
    J.header('contests.html');
    try {
      const all = await J.api('/api/contests');
      const groups = { RUNNING: J.$('running'), SCHEDULED: J.$('scheduled'), FINISHED: J.$('finished') };
      all.forEach((c) => {
        const g = groups[c.status] || groups.FINISHED;
        g.appendChild(card(c));
      });
      Object.values(groups).forEach((g) => {
        if (!g.childNodes.length) g.appendChild(J.el('span', { class: 'muted' }, 'none'));
      });
      tick();
      setInterval(tick, 1000);
    } catch (e) { J.showError(J.$('contests-error'), e.message); }
  })();
})();
