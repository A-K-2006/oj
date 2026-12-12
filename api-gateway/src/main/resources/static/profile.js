'use strict';
(function () {
  const J = window.Judge;
  if (!J.requireAuth()) return;
  const err = J.$('profile-error');
  let user = null;

  function render() {
    const box = J.$('me-box');
    box.textContent = '';
    box.append(
      J.el('label', {}, 'email'), J.el('span', {}, user.email),
      J.el('label', {}, 'role'), J.el('span', {}, user.role),
      J.el('label', {}, 'email verified'),
      J.el('span', { class: user.emailVerified ? 'cell-solved' : 'cell-failed' }, user.emailVerified ? 'yes' : 'no'),
      J.el('label', {}, 'member since'), J.el('span', {}, J.fmtWhen(user.createdAt)),
      J.el('label', {}, 'username'),
      J.el('span', {}, J.el('input', { id: 'username-input', value: user.username }),
        J.el('button', { onclick: rename }, 'save')),
    );
    J.$('verify-section').hidden = !!user.emailVerified;
  }

  async function rename() {
    try {
      const updated = await J.api('/api/users/me', { method: 'PATCH', body: { username: J.$('username-input').value } });
      sessionStorage.setItem('judge.user', JSON.stringify(updated));
      user = updated;
      render();
      J.header('profile.html');
      J.showError(err, '');
    } catch (e) { J.showError(err, e.message); }
  }

  J.$('verify-dev').addEventListener('click', async () => {
    const t = await J.devToken(user.email, 'EMAIL_VERIFY');
    if (t) J.$('verify-token').value = t;
    else J.showError(err, 'no dev token — register first or check the dev profile');
  });
  J.$('verify-btn').addEventListener('click', async () => {
    try {
      await J.api('/api/users/verify-email', { method: 'POST', body: { token: J.$('verify-token').value } });
      user = await J.me(true);
      render();
      J.showError(err, '');
    } catch (e) { J.showError(err, e.message); }
  });

  J.$('reset-request').addEventListener('click', async () => {
    try {
      await J.api('/api/users/password-reset/request', { method: 'POST', body: { email: user.email } });
      J.$('reset-confirm').disabled = false;
      J.showError(err, '');
    } catch (e) { J.showError(err, e.message); }
  });
  J.$('reset-dev').addEventListener('click', async () => {
    const t = await J.devToken(user.email, 'PASSWORD_RESET');
    if (t) { J.$('reset-token').value = t; J.$('reset-confirm').disabled = false; }
    else J.showError(err, 'no dev token — request a reset first');
  });
  J.$('reset-confirm').addEventListener('click', async () => {
    try {
      await J.api('/api/users/password-reset/confirm', {
        method: 'POST',
        body: { token: J.$('reset-token').value, newPassword: J.$('reset-pass').value },
      });
      J.clearSession();
      location.href = 'auth.html?mode=login&next=profile.html';
    } catch (e) { J.showError(err, e.message); }
  });
  J.$('logout-btn').addEventListener('click', () => J.logout());

  (async function init() {
    J.header('profile.html');
    try {
      user = await J.me(true);
      render();
    } catch (e) {
      if (e.status === 401) J.authRedirect();
      else J.showError(err, e.message);
    }
  })();
})();
