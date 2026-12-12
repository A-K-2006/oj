'use strict';
(function () {
  const J = window.Judge;
  const params = J.qs();
  const mode = params.get('mode') || 'login';
  const next = params.get('next') || 'index.html';
  const box = J.$('auth-box');
  const err = J.$('auth-error');
  const note = J.$('auth-note');

  J.header('auth.html');
  const titles = { login: 'Log in', register: 'Create account', verify: 'Verify email', reset: 'Reset password' };
  J.$('auth-title').textContent = titles[mode] || titles.login;

  function field(label, input) {
    return J.el('div', { class: 'form-grid' }, J.el('label', {}, label), input);
  }
  function input(id, type, placeholder, value) {
    return J.el('input', { id, type: type || 'text', placeholder: placeholder || '', value: value || '' });
  }
  function go() { location.href = next; }
  function fail(e) { J.showError(err, e.message); }

  function devHelper(emailInput, tokenInput, purpose) {
    return J.el('button', {
      type: 'button',
      onclick: async () => {
        const t = await J.devToken(emailInput.value, purpose);
        if (t) { tokenInput.value = t; J.showError(err, ''); }
        else J.showError(err, 'no dev token for that email (dev profile only, request one first)');
      },
    }, 'fetch dev token');
  }

  if (mode === 'login') {
    const email = input('email', 'email', 'email');
    const pass = input('password', 'password', 'password');
    box.append(
      field('email', email), field('password', pass),
      J.el('div', { class: 'form-actions' },
        J.el('button', { onclick: async () => { try { await J.login(email.value, pass.value); go(); } catch (e) { fail(e); } } }, 'Log in'),
        J.el('a', { href: 'auth.html?mode=register&next=' + encodeURIComponent(next) }, 'create account'),
        J.el('a', { href: 'auth.html?mode=reset&next=' + encodeURIComponent(next) }, 'forgot password?')),
    );
    note.textContent = 'Access tokens last 15 minutes; the session refreshes itself silently.';
  } else if (mode === 'register') {
    const email = input('email', 'email', 'email');
    const user = input('username', 'text', 'username (3-64 chars)');
    const pass = input('password', 'password', 'password (8-72 chars)');
    box.append(
      field('email', email), field('username', user), field('password', pass),
      J.el('div', { class: 'form-actions' },
        J.el('button', { onclick: async () => {
          try {
            await J.register(email.value, user.value, pass.value);
            await J.login(email.value, pass.value);
            go();
          } catch (e) { fail(e); }
        } }, 'Register'),
        J.el('a', { href: 'auth.html?mode=login&next=' + encodeURIComponent(next) }, 'have an account? log in')),
    );
    note.textContent = 'You can log in immediately; verify your email from Profile when ready.';
  } else if (mode === 'verify') {
    const email = input('email', 'email', 'email the token was sent to');
    const token = input('token', 'text', 'verification token', params.get('token') || '');
    box.append(
      field('email', email), field('token', token),
      J.el('div', { class: 'form-actions' },
        devHelper(email, token, 'EMAIL_VERIFY'),
        J.el('button', { onclick: async () => {
          try {
            await J.api('/api/users/verify-email', { method: 'POST', body: { token: token.value }, anon: true });
            box.textContent = '';
            box.appendChild(J.banner('info', 'Email verified. You can log in now.'));
            box.appendChild(J.el('a', { href: 'auth.html?mode=login&next=' + encodeURIComponent(next) }, 'go to login'));
          } catch (e) { fail(e); }
        } }, 'Verify')),
    );
    note.textContent = 'Dev mode: tokens are delivered by the dev mailbox endpoint, not SMTP (ADR-14).';
  } else if (mode === 'reset') {
    const email = input('email', 'email', 'account email');
    const token = input('token', 'text', 'reset token (after requesting)');
    const pass = input('newPassword', 'password', 'new password (8-72 chars)');
    const devBtn = devHelper(email, token, 'PASSWORD_RESET');
    const confirmBtn = J.el('button', { onclick: async () => {
      try {
        await J.api('/api/users/password-reset/confirm', { method: 'POST', body: { token: token.value, newPassword: pass.value }, anon: true });
        box.textContent = '';
        box.appendChild(J.banner('info', 'Password changed. All sessions were revoked — log in again.'));
        box.appendChild(J.el('a', { href: 'auth.html?mode=login&next=' + encodeURIComponent(next) }, 'go to login'));
      } catch (e) { fail(e); }
    } }, 'Set new password');
    box.append(
      field('email', email),
      J.el('div', { class: 'form-actions' },
        J.el('button', { onclick: async () => {
          try {
            await J.api('/api/users/password-reset/request', { method: 'POST', body: { email: email.value }, anon: true });
            J.showError(err, '');
            note.textContent = 'If the account exists a reset token was issued (1 h TTL). Fetch it below in dev mode.';
            confirmBtn.disabled = false;
            devBtn.disabled = false;
          } catch (e) { fail(e); }
        } }, 'Request reset')),
      field('token', token), field('new password', pass),
      J.el('div', { class: 'form-actions' }, devBtn, confirmBtn),
    );
    confirmBtn.disabled = true;
    devBtn.disabled = true;
    note.textContent = 'Reset revokes every refresh token; access tokens expire within 15 minutes.';
  }
})();
