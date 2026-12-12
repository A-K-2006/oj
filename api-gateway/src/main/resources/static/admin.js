'use strict';
(function () {
  const J = window.Judge;
  let edited = null;

  function fail(node, e) {
    if (e.status === 401) { J.authRedirect(); return; }
    J.showError(node, (e.status === 403 ? 'forbidden: ADMIN role required — ' : '') + e.message);
  }

  async function loadVersions() {
    const list = await J.api('/api/problems/' + edited.id + '/test-sets');
    const tbody = document.querySelector('#ts-table tbody');
    tbody.textContent = '';
    list.forEach((t) => tbody.appendChild(J.el('tr', {},
      J.el('td', {}, 'v' + t.version), J.el('td', {}, String(t.numTests)),
      J.el('td', { class: 'muted' }, (t.checksum || '').slice(0, 16)),
      J.el('td', {}, t.active ? 'yes' : 'no'), J.el('td', {}, J.fmtWhen(t.createdAt)))));
    if (!list.length) tbody.appendChild(J.el('tr', {}, J.el('td', { colspan: 5, class: 'muted' }, 'no test sets yet')));
  }

  (async function init() {
    J.header('admin.html');
    let user;
    try { user = await J.me(true); } catch (e) { J.authRedirect(); return; }
    if (user.role !== 'ADMIN') {
      J.$('admin-gate').appendChild(J.banner('error', 'This console requires the ADMIN role (server enforces it on every write).'));
      return;
    }
    J.$('admin-body').hidden = false;

    J.$('np-create').addEventListener('click', async () => {
      const err = J.$('np-error');
      const slug = J.$('np-slug').value.trim();
      if (!/^[a-z0-9][a-z0-9-]{2,79}$/.test(slug)) { J.showError(err, 'slug must match ^[a-z0-9][a-z0-9-]{2,79}$'); return; }
      try {
        const p = await J.api('/api/problems', { method: 'POST', body: {
          slug,
          title: J.$('np-title').value,
          statementMd: J.$('np-stmt').value,
          difficulty: J.$('np-diff').value,
          timeLimitMs: Number(J.$('np-time').value),
          memoryLimitKb: Number(J.$('np-mem').value),
          comparisonMode: J.$('np-cmp').value,
          tags: J.$('np-tags').value.split(',').map((t) => t.trim()).filter(Boolean),
          published: J.$('np-pub').checked,
        } });
        J.showError(err, '');
        J.$('admin-gate').textContent = '';
        J.$('admin-gate').appendChild(J.banner('info', 'Created ' + p.slug + ' — upload a test set below.'));
        J.$('ep-slug').value = p.slug;
      } catch (e) { fail(err, e); }
    });

    J.$('ep-load').addEventListener('click', async () => {
      const err = J.$('ep-error');
      try {
        edited = await J.api('/api/problems/' + encodeURIComponent(J.$('ep-slug').value.trim()));
        J.$('ep-title').value = edited.title;
        J.$('ep-diff').value = edited.difficulty;
        J.$('ep-time').value = edited.timeLimitMs;
        J.$('ep-mem').value = edited.memoryLimitKb;
        J.$('ep-pub').checked = !!edited.published;
        J.$('ep-stmt').value = edited.statementMd;
        J.$('ep-form').hidden = false;
        J.showError(err, '');
        await loadVersions();
      } catch (e) { fail(err, e); }
    });

    J.$('ep-save').addEventListener('click', async () => {
      const err = J.$('ep-error');
      try {
        edited = await J.api('/api/problems/' + edited.id, { method: 'PUT', body: {
          title: J.$('ep-title').value,
          difficulty: J.$('ep-diff').value,
          timeLimitMs: Number(J.$('ep-time').value),
          memoryLimitKb: Number(J.$('ep-mem').value),
          published: J.$('ep-pub').checked,
          statementMd: J.$('ep-stmt').value,
        } });
        J.showError(err, '');
        J.$('admin-gate').textContent = '';
        J.$('admin-gate').appendChild(J.banner('info', 'Saved ' + edited.slug));
      } catch (e) { fail(err, e); }
    });

    J.$('ts-upload').addEventListener('click', async () => {
      const err = J.$('ep-error');
      const file = J.$('ts-file').files[0];
      if (!edited || !file) { J.showError(err, 'load a problem and pick a zip first'); return; }
      const fd = new FormData();
      fd.append('file', file);
      fd.append('sampleCount', J.$('ts-samples').value);
      try {
        await J.api('/api/problems/' + edited.id + '/test-sets?sampleCount=' + encodeURIComponent(J.$('ts-samples').value), { method: 'POST', body: fd });
        J.showError(err, '');
        await loadVersions();
      } catch (e) { fail(err, e); }
    });

    try {
      const idx = await J.problemIndex();
      const picker = J.$('nc-problems');
      idx.forEach((p) => picker.appendChild(J.el('label', { class: 'contest-toggle' },
        J.el('input', { type: 'checkbox', value: p.id, class: 'nc-pick' }), ' ' + p.title)));
    } catch (e) { /* picker empty */ }

    J.$('nc-create').addEventListener('click', async () => {
      const err = J.$('nc-error');
      const ids = Array.from(document.querySelectorAll('.nc-pick:checked')).map((i) => i.value);
      if (!ids.length) { J.showError(err, 'pick at least one problem'); return; }
      const start = J.$('nc-start').value, end = J.$('nc-end').value;
      if (!start || !end) { J.showError(err, 'start and end required'); return; }
      try {
        const c = await J.api('/api/contests', { method: 'POST', body: {
          name: J.$('nc-name').value,
          startTime: new Date(start).toISOString(),
          endTime: new Date(end).toISOString(),
          freezeMinutes: Number(J.$('nc-freeze').value),
          problemIds: ids,
        } });
        J.showError(err, '');
        J.$('admin-gate').textContent = '';
        J.$('admin-gate').appendChild(J.banner('info', 'Contest created: ' + c.name));
      } catch (e) { fail(err, e); }
    });
  })();
})();
