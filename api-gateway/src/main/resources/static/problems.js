'use strict';
(function () {
  const J = window.Judge;
  const params = J.qs();
  const difficulty = J.$('difficulty');
  const tag = J.$('tag');
  difficulty.value = params.get('difficulty') || '';
  tag.value = params.get('tag') || '';
  let page = Number(params.get('page') || 0);

  async function load() {
    try {
      const q = new URLSearchParams({ page: String(page), size: '20' });
      if (difficulty.value) q.set('difficulty', difficulty.value);
      if (tag.value.trim()) q.set('tag', tag.value.trim());
      const res = await J.api('/api/problems?' + q.toString());
      const tbody = document.querySelector('#problem-table tbody');
      tbody.textContent = '';
      (res.content || []).forEach((p) => {
        tbody.appendChild(J.el('tr', {},
          J.el('td', {}, J.el('a', { href: 'problem.html?slug=' + encodeURIComponent(p.slug) }, p.title)),
          J.el('td', {}, p.difficulty),
          J.el('td', {}, ...(p.tags || []).map((t) => J.el('span', { class: 'tag' }, t)))));
      });
      if (!(res.content || []).length) {
        tbody.appendChild(J.el('tr', {}, J.el('td', { colspan: 3, class: 'muted' }, 'no problems match')));
      }
      J.pager(J.$('pager'), res.page, res.totalPages, res.totalElements, (p) => { page = p; sync(); load(); });
      J.showError(J.$('problems-error'), '');
    } catch (e) {
      J.showError(J.$('problems-error'), e.message);
    }
  }
  function sync() {
    J.setParams({ difficulty: difficulty.value, tag: tag.value.trim(), page: page ? String(page) : '' });
  }
  let debounce = null;
  difficulty.addEventListener('change', () => { page = 0; sync(); load(); });
  tag.addEventListener('input', () => {
    clearTimeout(debounce);
    debounce = setTimeout(() => { page = 0; sync(); load(); }, 300);
  });
  J.header('problems.html');
  load();
})();
