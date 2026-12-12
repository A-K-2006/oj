// Shared frontend core: session + rotated-refresh transport, fetch-based SSE (single-use
// stream tokens + header-only Last-Event-ID make EventSource unusable), DOM helpers.
// Classic script, zero dependencies. All DOM built with text nodes — never innerHTML.
'use strict';
(function () {
  const FINAL = ['AC', 'WA', 'TLE', 'MLE', 'RE', 'CE', 'PE', 'SYSTEM_ERROR', 'REJECTED'];

  // ---------- session (sessionStorage = per-tab, avoids cross-tab refresh-rotation races)
  const access = () => sessionStorage.getItem('judge.access');
  const refreshTok = () => sessionStorage.getItem('judge.refresh');
  function saveSession(t) {
    sessionStorage.setItem('judge.access', t.accessToken);
    sessionStorage.setItem('judge.refresh', t.refreshToken);
  }
  function clearSession() {
    sessionStorage.removeItem('judge.access');
    sessionStorage.removeItem('judge.refresh');
    sessionStorage.removeItem('judge.user');
  }
  function cachedUser() {
    try { return JSON.parse(sessionStorage.getItem('judge.user')); } catch (e) { return null; }
  }
  const isLoggedIn = () => !!access();
  const isAdmin = () => { const u = cachedUser(); return !!u && u.role === 'ADMIN'; };
  function authRedirect() {
    const here = location.pathname.split('/').pop() + location.search;
    location.href = 'auth.html?mode=login&next=' + encodeURIComponent(here);
  }
  function requireAuth() { if (!isLoggedIn()) { authRedirect(); return false; } return true; }

  // ---------- transport with single-flight rotated refresh
  let refreshing = null;
  async function doRefresh() {
    const rt = refreshTok();
    if (!rt) { const e = new Error('no session'); e.status = 401; throw e; }
    // raw fetch, NO Authorization: the gateway 401s stale Bearers even on public routes
    const res = await fetch('/api/auth/refresh', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ refreshToken: rt }),
    });
    const body = await res.json().catch(() => null);
    if (!res.ok || !body || body.success === false) {
      clearSession();
      const e = new Error((body && body.error && body.error.message) || 'refresh failed');
      e.status = 401;
      throw e;
    }
    saveSession(body.data);
    return body.data;
  }
  function refreshOnce() {
    if (!refreshing) refreshing = doRefresh().finally(() => { refreshing = null; });
    return refreshing;
  }

  async function api(path, opts = {}) {
    const headers = Object.assign({}, opts.headers || {});
    const isForm = typeof FormData !== 'undefined' && opts.body instanceof FormData;
    if (!isForm && opts.body !== undefined && !headers['Content-Type']) headers['Content-Type'] = 'application/json';
    const tok = access();
    if (tok && !opts.anon) headers['Authorization'] = 'Bearer ' + tok;
    const res = await fetch(path, {
      method: opts.method || (opts.body !== undefined ? 'POST' : 'GET'),
      headers,
      body: isForm ? opts.body : (opts.body !== undefined ? JSON.stringify(opts.body) : undefined),
    });
    if (res.status === 401 && !opts._retried && refreshTok()) {
      // retry only when there is a session to refresh; anon 401s are final
      try { await refreshOnce(); } catch (e) { /* session cleared */ }
      return api(path, Object.assign({}, opts, { _retried: true }));
    }
    let body = null;
    try { body = await res.json(); } catch (e) { /* non-JSON error page */ }
    if (!res.ok || (body && body.success === false)) {
      const err = new Error((body && body.error && (body.error.message || body.error.code)) || ('HTTP ' + res.status));
      err.status = res.status;
      err.code = body && body.error && body.error.code;
      throw err;
    }
    return body ? body.data : null;
  }

  async function login(email, password) {
    const t = await api('/api/auth/login', { method: 'POST', body: { email, password }, anon: true });
    saveSession(t);
    sessionStorage.removeItem('judge.user');
    return me(true);
  }
  async function register(email, username, password) {
    return api('/api/users/register', { method: 'POST', body: { email, username, password }, anon: true });
  }
  async function logout() {
    const rt = refreshTok();
    if (rt) { try { await api('/api/auth/logout', { method: 'POST', body: { refreshToken: rt }, anon: true }); } catch (e) { /* best-effort */ } }
    clearSession();
    localStorage.removeItem('judge.unread');
    location.href = 'index.html';
  }
  async function me(force) {
    if (!force && cachedUser()) return cachedUser();
    const u = await api('/api/users/me');
    sessionStorage.setItem('judge.user', JSON.stringify(u));
    return u;
  }
  async function streamToken() {
    const d = await api('/api/auth/stream-token', { method: 'POST', body: {} });
    return d.streamToken;
  }
  async function submit(payload, idempotencyKey) {
    return api('/api/submissions', {
      method: 'POST',
      headers: { 'Idempotency-Key': idempotencyKey || crypto.randomUUID() },
      body: payload,
    });
  }
  async function devToken(email, purpose) {
    try {
      const d = await api('/api/dev/tokens?email=' + encodeURIComponent(email) + '&purpose=' + purpose, { anon: true });
      return d && d.token;
    } catch (e) { return null; }
  }

  // ---------- SSE over fetch: manual reconnect with fresh single-use tokens,
  // Last-Event-ID as a header (EventSource cannot send headers), backoff capped 15s.
  const sse = {
    connect(path, opts = {}) {
      const handle = {
        closed: false,
        lastEventId: opts.lastEventId != null ? String(opts.lastEventId) : null,
        close() { this.closed = true; if (this._ctl) this._ctl.abort(); if (this._timer) clearTimeout(this._timer); },
      };
      let retries = 0;
      let delay = opts.retryMs || 3000;
      function schedule() {
        if (handle.closed) return;
        retries++;
        if (opts.maxRetries != null && retries > opts.maxRetries) { if (opts.onGiveUp) opts.onGiveUp(); return; }
        handle._timer = setTimeout(open, delay);
        delay = Math.min(delay * 2, 15000);
      }
      function dispatch(frame) {
        let name = 'message';
        const dataLines = [];
        let id = null;
        for (const line of frame.split('\n')) {
          if (line.startsWith(':')) continue;
          if (line.startsWith('event:')) name = line.slice(6).trim();
          else if (line.startsWith('data:')) dataLines.push(line.slice(5).replace(/^ /, ''));
          else if (line.startsWith('id:')) id = line.slice(3).trim();
        }
        if (id != null) handle.lastEventId = id;
        if (!dataLines.length) return;
        let data;
        try { data = JSON.parse(dataLines.join('\n')); } catch (e) { data = dataLines.join('\n'); }
        if (name === 'bye') { if (opts.onBye) opts.onBye(data); handle.close(); return; }
        if (opts.onEvent) opts.onEvent(name, data, id);
      }
      async function open() {
        if (handle.closed) return;
        let token;
        try { token = await streamToken(); } catch (e) { schedule(); return; }
        const ctl = new AbortController();
        handle._ctl = ctl;
        const headers = {};
        if (handle.lastEventId != null) headers['Last-Event-ID'] = handle.lastEventId;
        let res;
        try {
          res = await fetch(path + (path.includes('?') ? '&' : '?') + 'token=' + encodeURIComponent(token), { headers, signal: ctl.signal });
        } catch (e) { schedule(); return; }
        if (!res.ok || !res.body) { if (opts.onOpen) opts.onOpen(false, res.status); schedule(); return; }
        retries = 0;
        delay = opts.retryMs || 3000;
        if (opts.onOpen) opts.onOpen(true, res.status);
        const reader = res.body.getReader();
        const dec = new TextDecoder();
        let buf = '';
        try {
          for (;;) {
            const chunk = await reader.read();
            if (chunk.done) break;
            buf += dec.decode(chunk.value, { stream: true });
            let idx;
            while ((idx = buf.indexOf('\n\n')) >= 0) {
              const frame = buf.slice(0, idx);
              buf = buf.slice(idx + 2);
              dispatch(frame);
              if (handle.closed) return;
            }
          }
        } catch (e) { /* abort or network drop */ }
        if (!handle.closed) schedule();
      }
      open();
      return handle;
    },
  };

  // ---------- DOM helpers (textContent-only)
  const $ = (id) => document.getElementById(id);
  function el(tag, attrs, ...children) {
    const n = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs || {})) {
      if (v == null) continue;
      if (k === 'class') n.className = v;
      else if (k.startsWith('on') && typeof v === 'function') n.addEventListener(k.slice(2), v);
      else n.setAttribute(k, v);
    }
    for (const c of children) {
      if (c == null) continue;
      n.appendChild(typeof c === 'object' ? c : document.createTextNode(String(c)));
    }
    return n;
  }
  const chip = (status) => el('span', { class: 'chip ' + status }, status);
  const isFinal = (s) => FINAL.includes(s);
  function timeline(container, seen, current) {
    container.textContent = '';
    seen.forEach((s, i) => {
      if (i) container.appendChild(el('span', { class: 'arrow' }, '→'));
      const c = chip(s);
      if (s === current) c.className += ' active';
      container.appendChild(c);
    });
  }
  const shortId = (u) => (u ? String(u).slice(0, 8) : '—');
  const fmtMs = (ms) => (ms != null ? ms + ' ms' : '—');
  const fmtMem = (kb) => (kb != null ? Math.round(kb / 1024) + ' MiB' : '—');
  const fmtWhen = (iso) => (iso ? new Date(iso).toLocaleString() : '—');
  function fmtClock(sec) {
    sec = Math.max(0, Math.floor(sec));
    const h = Math.floor(sec / 3600), m = Math.floor((sec % 3600) / 60), s = sec % 60;
    return (h ? h + ':' : '') + String(m).padStart(2, '0') + ':' + String(s).padStart(2, '0');
  }
  function showError(node, msg) { node.textContent = msg || ''; node.hidden = !msg; }
  function banner(kind, msg, retryFn) {
    const b = el('div', { class: 'banner ' + kind }, msg);
    if (retryFn) b.appendChild(el('button', { onclick: retryFn }, 'Retry'));
    return b;
  }
  function pager(container, page, totalPages, totalElements, onPage) {
    container.textContent = '';
    container.appendChild(el('button', { disabled: page <= 0 ? '' : null, onclick: () => onPage(page - 1) }, '← prev'));
    container.appendChild(el('span', { class: 'muted' }, ' page ' + (page + 1) + '/' + Math.max(1, totalPages) + ' · ' + totalElements + ' items '));
    container.appendChild(el('button', { disabled: page + 1 >= totalPages ? '' : null, onclick: () => onPage(page + 1) }, 'next →'));
  }
  const qs = () => new URLSearchParams(location.search);
  function setParams(obj) {
    const p = qs();
    for (const [k, v] of Object.entries(obj)) { if (v == null || v === '') p.delete(k); else p.set(k, v); }
    history.replaceState(null, '', location.pathname + (p.toString() ? '?' + p.toString() : ''));
  }

  // ---------- header / nav / unread badge (REST-only: one SSE per page max)
  async function refreshBadge() {
    try {
      const page = await api('/api/users/me/notifications?afterSeq=0&limit=200');
      const n = (page.notifications || []).filter((x) => !x.readAt).length;
      localStorage.setItem('judge.unread', String(n));
      const b = $('unread-badge');
      if (b) { b.textContent = String(n); b.hidden = n === 0; }
    } catch (e) { /* badge is best-effort */ }
  }
  async function header(active) {
    const h = $('site-header');
    if (!h) return;
    h.textContent = '';
    h.appendChild(el('div', { class: 'brand' }, 'Online Judge'));
    const nav = el('nav', { class: 'site-nav' });
    const links = [
      ['index.html', 'Home'], ['problems.html', 'Problems'], ['contests.html', 'Contests'],
      ['submissions.html', 'Submissions'], ['notifications.html', 'Notifications'], ['profile.html', 'Profile'],
    ];
    if (isAdmin()) links.push(['admin.html', 'Admin']);
    for (const [href, label] of links) {
      const a = el('a', { href, class: href === active ? 'active' : '' }, label);
      if (label === 'Notifications') {
        const n = Number(localStorage.getItem('judge.unread') || 0);
        a.appendChild(el('span', { class: 'badge', id: 'unread-badge', hidden: n === 0 ? '' : null }, String(n)));
      }
      nav.appendChild(a);
    }
    h.appendChild(nav);
    const right = el('div', { class: 'session-box' });
    if (isLoggedIn()) {
      const u = cachedUser();
      const name = el('span', { class: 'muted' }, u ? u.username : '');
      right.appendChild(name);
      right.appendChild(el('button', { onclick: () => logout() }, 'log out'));
      me(true).then((user) => {
        name.textContent = user.username;
        if (user.role === 'ADMIN' && !nav.querySelector('a[href="admin.html"]')) {
          nav.appendChild(el('a', { href: 'admin.html', class: active === 'admin.html' ? 'active' : '' }, 'Admin'));
        }
      }).catch(() => {});
      refreshBadge();
    } else {
      right.appendChild(el('a', { href: 'auth.html?mode=login&next=' + encodeURIComponent(active || 'index.html') }, 'log in'));
    }
    h.appendChild(right);
  }

  // ---------- misc shared data
  const templates = {
    'demo-sum': {
      PYTHON3: 'a,b=map(int,input().split())\nprint(a+b)\n',
      JAVA17: 'import java.util.Scanner;\npublic class Main {\n  public static void main(String[] args) {\n    Scanner s = new Scanner(System.in);\n    System.out.println(s.nextInt() + s.nextInt());\n  }\n}\n',
      CPP17: '#include <iostream>\nint main(){ long long a,b; std::cin>>a>>b; std::cout<<a+b<<"\\n"; }\n',
    },
    'demo-triple': {
      PYTHON3: 'print(sum(map(int,input().split())))\n',
      JAVA17: 'import java.util.Scanner;\npublic class Main {\n  public static void main(String[] args) {\n    Scanner s = new Scanner(System.in);\n    System.out.println(s.nextInt() + s.nextInt() + s.nextInt());\n  }\n}\n',
      CPP17: '#include <iostream>\nint main(){ long long a,b,c; std::cin>>a>>b>>c; std::cout<<a+b+c<<"\\n"; }\n',
    },
  };
  function starter(slug, lang) {
    const t = templates[slug];
    if (t && t[lang]) return t[lang];
    if (lang === 'PYTHON3') return 'print(input())\n';
    if (lang === 'JAVA17') return 'public class Main {\n  public static void main(String[] args) {\n    System.out.println("hello");\n  }\n}\n';
    return '#include <iostream>\nint main(){ std::cout << "hello\\n"; }\n';
  }
  let _pindex = null;
  async function problemIndex() {
    if (!_pindex) {
      const page = await api('/api/problems?size=100');
      _pindex = new Map((page.content || []).map((p) => [p.id, p]));
    }
    return _pindex;
  }

  window.Judge = {
    FINAL, isFinal,
    access, isLoggedIn, isAdmin, cachedUser, saveSession, clearSession, requireAuth, authRedirect,
    login, register, logout, me, refreshOnce,
    api, submit, streamToken, devToken,
    sse,
    $, el, chip, timeline, shortId, fmtMs, fmtMem, fmtWhen, fmtClock, showError, banner, pager, qs, setParams,
    header, refreshBadge,
    templates, starter, problemIndex,
  };
})();
