// Editor interface with a zero-dependency enhanced-textarea adapter.
// Swap point for a future syntax-highlighting adapter: only this file changes.
'use strict';
(function () {
  function create(container, opts = {}) {
    const ta = document.createElement('textarea');
    ta.className = 'code-editor';
    ta.spellcheck = false;
    ta.value = opts.value || '';
    function autoGrow() {
      ta.style.height = 'auto';
      ta.style.height = Math.min(480, Math.max(220, ta.scrollHeight)) + 'px';
    }
    ta.addEventListener('keydown', (e) => {
      if (e.key === 'Tab') {
        e.preventDefault();
        const s = ta.selectionStart, end = ta.selectionEnd;
        ta.value = ta.value.slice(0, s) + '  ' + ta.value.slice(end);
        ta.selectionStart = ta.selectionEnd = s + 2;
        if (opts.onChange) opts.onChange(ta.value);
      }
    });
    ta.addEventListener('input', () => {
      autoGrow();
      if (opts.onChange) opts.onChange(ta.value);
    });
    container.textContent = '';
    container.appendChild(ta);
    autoGrow();
    return {
      getValue: () => ta.value,
      setValue: (v) => { ta.value = v; autoGrow(); },
      setLanguage: () => {},
      focus: () => ta.focus(),
      destroy: () => { container.textContent = ''; },
    };
  }
  window.Judge = window.Judge || {};
  window.Judge.editor = { create };
})();
