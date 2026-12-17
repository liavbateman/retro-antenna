// Retro Antenna's own on-screen keyboard. The TV's keyboard (Gboard) is the system's — an app can't switch its language —
// so text boxes open this one instead (Settings → Display → Keyboard). It types in any of the app's languages: it
// starts in the app language (= the TV's language unless chosen), 🌐 opens the list of languages, ?123 numbers and
// symbols, ⇧ capitals. Remote: arrows move, OK types (held = repeats), Back closes. "TV keyboard" hands over to Gboard.
// Uses the page's globals at run time: t(), LANG, settings, esc().
(function () {
  const L = {
    en: { name: 'English', rows: ['qwertyuiop', 'asdfghjkl', 'zxcvbnm'] },
    he: { name: 'עברית', rows: ['קראטוןםפ', 'שדגכעיחלךף', 'זסבהנמצתץ'] },
    es: { name: 'Español', rows: ['qwertyuiop', 'asdfghjklñ', 'zxcvbnm', 'áéíóúü¿¡'] },
    pl: { name: 'Polski', rows: ['qwertyuiop', 'asdfghjkl', 'zxcvbnm', 'ąćęłńóśźż'] },
    ru: { name: 'Русский', rows: ['йцукенгшщзхъ', 'фывапролджэ', 'ячсмитьбюё'] },
    sv: { name: 'Svenska', rows: ['qwertyuiopå', 'asdfghjklöä', 'zxcvbnm'] },
    fr: { name: 'Français', rows: ['azertyuiop', 'qsdfghjklm', 'wxcvbn', 'éèêàçùëïôœ'] },
    el: { name: 'Ελληνικά', rows: ['ςερτυθιοπ', 'ασδφγηξκλ', 'ζχψωβνμ', 'άέήίόύώϊϋ'] },
  };
  const SYM = ['1234567890', '@#&_-/:.?=', '!\'",;()+%*', '~<>[]{}$€₪'];
  const TOP = '1234567890/:';   // the row above the letters in every language
  const ORDER = ['he', 'en', 'es', 'pl', 'ru', 'sv', 'fr', 'el'];
  let box = null, input = null, lang = 'en', mode = 'abc', shift = false, rows = [], r = 0, c = 0;

  const tr = (s) => (typeof t === 'function' ? t(s) : s);
  const keyLabel = (k) => (k.length === 1 && shift ? k.toUpperCase() : k);
  /** the keys on screen: [[{k, label, w, act}]] — w in key widths. Laid out like a phone keyboard: letters, then
   *  ⇧ … ⌫ around the last letter row, then ?123 · 🌐 · space (with the language name) · . · ✓ */
  function layout() {
    if (mode === 'lang') return ORDER.map((l) => [{ k: l, label: L[l].name, w: 6, act: 'pick', on: l === lang }])
      .concat([[{ k: 'tv', label: '⌨  ' + tr('The TV’s keyboard'), w: 6, act: 'tv' }]]);
    const src = mode === 'sym' ? SYM : L[lang].rows;
    const rs = src.map((row) => [...row].map((ch) => ({ k: ch, label: keyLabel(ch), w: 1 })));
    const hasCase = mode !== 'sym' && L[lang].rows.join('').toUpperCase() !== L[lang].rows.join('');
    const main = Math.min(2, rs.length - 1);   // the row ⇧ and ⌫ sit around (the third; an accents row stays below it)
    if (hasCase) rs[main].unshift({ k: 'shift', label: '⇧', w: 1.5, act: 'shift', on: shift });
    rs[main].push({ k: 'bs', label: '⌫', w: 1.5, act: 'bs' });
    // letters: digits and / : on top too, for links and server addresses without switching to ?123
    if (mode !== 'sym') rs.unshift([...TOP].map((ch) => ({ k: ch, label: ch, w: 1 })));
    return rs.concat([[
      { k: 'mode', label: mode === 'sym' ? (lang === 'he' ? 'אבג' : lang === 'ru' ? 'абв' : lang === 'el' ? 'αβγ' : 'abc') : '?123', w: 1.5, act: 'mode' },
      { k: 'lang', label: '🌐', w: 1, act: 'lang' },
      { k: ' ', label: L[lang].name, w: 5, act: 'space' },
      { k: '.', label: '.', w: 1 },
      { k: 'done', label: '✓', w: 1.5, act: 'done' },
    ]]);
  }
  let U = 10;   // the widest row, in key widths — every key is 1/U of the width (rows centred, so they stagger like a keyboard)
  const tot = (row) => row.reduce((a, k) => a + k.w, 0);
  function draw() {
    rows = layout();
    U = Math.max(10, ...rows.map(tot));
    r = Math.min(r, rows.length - 1); c = Math.min(c, rows[r].length - 1);
    const v = input.value;
    const width = (w) => `calc(${w} * (100% - ${(U - 1) * 6}px) / ${U} + ${(w - 1) * 6}px)`;
    box.innerHTML = `<div class="kb-text" dir="auto">${esc(v)}<i class="kb-caret"></i>${v ? '' : `<span class="kb-ph">${esc(input.placeholder || '')}</span>`}</div>`
      + (mode === 'lang' ? `<div class="kb-title">${esc(tr('Keyboard language'))}</div>` : '')
      + rows.map((row, ri) => `<div class="kb-row">${row.map((k, ci) => `<span class="kb-k${ri === r && ci === c ? ' sel' : ''}${k.on ? ' on' : ''}${k.act ? ' fn' : ''}" style="flex:0 0 ${width(k.w)}" data-r="${ri}" data-c="${ci}">${esc(k.label)}</span>`).join('')}</div>`).join('');
  }
  function type(s) {
    input.value += s;
    input.dispatchEvent(new Event('input', { bubbles: true }));
    if (shift && mode === 'abc') shift = false;
    draw();
  }
  function press(k) {
    if (!k.act) return type(keyLabel(k.k));
    switch (k.act) {
      case 'space': return type(' ');
      case 'bs': input.value = input.value.slice(0, -1); input.dispatchEvent(new Event('input', { bubbles: true })); return draw();
      case 'shift': shift = !shift; return draw();
      case 'mode': mode = mode === 'sym' ? 'abc' : 'sym'; return draw();
      case 'lang': mode = 'lang'; r = Math.max(0, ORDER.indexOf(lang)); c = 0; return draw();
      case 'pick': lang = k.k; try { localStorage.setItem('z.kbLang', lang); } catch (e) {} mode = 'abc'; shift = false; r = 1; c = 0; return draw();
      case 'tv': { const el = input; close(); el.focus(); return; }
      case 'done': return close();
    }
  }
  /** ▲▼ keep the column roughly where it was (rows have different widths) */
  function moveV(d) {
    const nr = r + d;
    if (nr < 0 || nr >= rows.length) return;
    // where a key's centre is on screen, in key widths (rows are centred)
    const pos = (row, i) => (U - tot(row)) / 2 + row.slice(0, i).reduce((a, k) => a + k.w, 0) + row[i].w / 2;
    const x = pos(rows[r], c);
    let best = 0, bd = 1e9;
    rows[nr].forEach((k, i) => { const d2 = Math.abs(pos(rows[nr], i) - x); if (d2 < bd) { bd = d2; best = i; } });
    r = nr; c = best; draw();
  }
  function onKey(e) {
    if (!box) return;
    const k = e.key;
    if (['ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight', 'Enter', ' ', 'Escape', 'Backspace', 'BrowserBack', 'GoBack'].indexOf(k) < 0) return;
    e.preventDefault(); e.stopImmediatePropagation();
    if (k === 'ArrowUp') moveV(-1);
    else if (k === 'ArrowDown') moveV(1);
    else if (k === 'ArrowLeft') { c = (c - 1 + rows[r].length) % rows[r].length; draw(); }   // keys are laid out like a real keyboard (left→right) in every language
    else if (k === 'ArrowRight') { c = (c + 1) % rows[r].length; draw(); }
    else if (k === 'Enter' || k === ' ') press(rows[r][c]);
    else if (mode === 'lang') { mode = 'abc'; draw(); }
    else close();
  }
  function open(el) {
    input = el;
    let saved = null; try { saved = localStorage.getItem('z.kbLang'); } catch (e) {}
    const url = el.dir === 'ltr' || /url|email/.test(el.getAttribute('inputmode') || '');
    lang = url ? 'en' : L[saved] ? saved : typeof LANG !== 'undefined' && L[LANG] ? LANG : 'en';
    mode = (el.getAttribute('inputmode') || '') === 'numeric' ? 'sym' : 'abc';
    shift = false; r = mode === 'abc' ? 1 : 0; c = 0;   // letters: start on the first letter row, under the digits
    if (!box) { box = document.createElement('div'); box.id = 'kb'; document.getElementById('modal').parentNode.appendChild(box); }
    box.style.display = 'block';
    box.dir = 'ltr';
    draw();
  }
  function close() {
    if (!box) return;
    box.style.display = 'none';
    const el = input;
    input = null; box.remove(); box = null;
    if (el && window.focus) window.focus(el);
  }
  document.addEventListener('keydown', onKey, true);
  // a phone remote / a mouse can still click a key
  document.addEventListener('click', (e) => { const k = box && e.target.closest('.kb-k'); if (k) { r = +k.dataset.r; c = +k.dataset.c; press(rows[r][c]); } }, true);
  window.KB = { open, close, get open_() { return !!box; }, langs: L };
})();
