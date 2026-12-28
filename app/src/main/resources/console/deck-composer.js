/* deck-composer.js: the Night Deck kit's one composer (the prototype kit's composer.js, ported on Nov 19, 2026).
   Always open; a round send that becomes Stop while a send is on its way; @ mentions and / commands; a context strip on
   the field. It sends words and nothing else, so it offers no control for anything a session would not receive.
   Deck.composer(root, config) wires the markup deck.js draws in the composer's slot.
   config: {
     commands: [[name, description]],
     mentions: () => [{ label, sub, state?, color?, insert, target? }],   // target: what a picked mention stands for
     context: () => ({ state, text }),        // the strip's resting line
     placeholder, hints,                       // the text box's placeholder; the strip's right side
     onSend: ({ text, picked }) => null | { state, said } | Promise of one   // null: acted on here, nothing was sent.
       said stands on the strip a moment; with state 'stalled' the send was refused and the words come back to the box.
       picked: [{ text, target }], the mentions with a target put in the box, the newest last
     onStop?: () => void                       // the round Stop while a send is on its way
   } */
Deck.composer = (root, config) => {
  'use strict';
  const { $, h, px, lamp } = Deck;
  const comp = $('.comp', root), text = $('textarea', root), sendBtn = $('.send', root), ctxEl = $('.comp-context', root);
  // sending: the message on its way, or null; picked: the mentions put in the box that carry a target
  const cs = { sending: null, picked: [], note: null };
  if (config.placeholder) text.placeholder = config.placeholder;
  const UP = '<svg viewBox="0 0 24 24"><path d="M12 19V5M5.5 11.5L12 5l6.5 6.5"/></svg>', STOP = '<svg viewBox="0 0 24 24"><rect x="7" y="7" width="10" height="10" rx="2"/></svg>';

  function renderSend() {
    sendBtn.classList.toggle('is-running', !!cs.sending);
    sendBtn.innerHTML = cs.sending ? STOP : UP;
    sendBtn.disabled = !cs.sending && !text.value.trim();
    sendBtn.setAttribute('aria-label', cs.sending ? 'Stop' : 'Send');
  }
  function renderContext() {
    ctxEl.textContent = '';
    const where = h('span', 'where'), c = cs.note || config.context();
    where.append(lamp(c.state), h('span', '', c.text));
    const keys = h('span', 'keys'); keys.innerHTML = config.hints || '<kbd>Enter</kbd> to send · <kbd>Shift Enter</kbd> new line';
    ctxEl.append(where, keys);
  }
  function autosize() { text.style.height = 'auto'; text.style.height = Math.min(text.scrollHeight, px('--comp-text-max')) + 'px'; }

  /* @ mentions and / commands */
  const pick = (insert, target) => { if (target) cs.picked.push({ text: insert.trim(), target }); };
  const suggest = Deck.glass('suggest'); suggest.setAttribute('role', 'listbox');
  let sg = null, sgOff = null, pendingQuestion;
  function tokenAtCaret() {
    const before = text.value.slice(0, text.selectionStart);
    const m = /(^|\s)([@/])([^\s@/]*)$/.exec(before);
    return m ? { kind: m[2], q: m[3].toLowerCase(), start: before.length - m[3].length - 1 } : null;
  }
  function updateSuggest() {
    const t = tokenAtCaret(); if (!t) return closeSuggest();
    const items = t.kind === '@' ? config.mentions() : (config.commands || []).map(([c, d]) => ({ label: '/' + c, sub: d, insert: '/' + c + ' ', key: true }));
    const hits = items.filter(i => i.label.toLowerCase().replace(/^\//, '').includes(t.q)).slice(0, 8);
    if (!hits.length) return closeSuggest();
    const wasOpen = !!sg;
    sg = { start: t.start, items: hits, active: sg ? Math.min(sg.active, hits.length - 1) : 0 };
    suggest.textContent = '';
    hits.forEach((it, i) => {
      const r = h('button', 'sg-row' + (i === sg.active ? ' is-active' : '')); r.type = 'button'; r.setAttribute('role', 'option');
      const lead = h('span', 'lead');
      if (it.state || it.color) lead.append(lamp(it.state, it.color));
      const words = h('span'); words.append(h('span', 'nm' + (it.key ? ' key' : ''), it.label), h('span', 'sub', it.sub || ''));
      lead.append(words); r.append(lead);
      r.addEventListener('pointerdown', e => { e.preventDefault(); applySuggest(i); });
      suggest.append(r);
    });
    const c = comp.getBoundingClientRect(), g = px('--sp-2');
    if (!wasOpen) {
      suggest.hidden = false;
      suggest.style.left = c.left + 'px'; suggest.style.top = Math.max(g, c.top - g - suggest.offsetHeight) + 'px';
      Deck.show(suggest, [px('--sp-5'), suggest.offsetHeight]);
      sgOff = Deck.layer(suggest, () => closeSuggest(), [comp]);
    } else suggest.style.top = Math.max(g, c.top - g - suggest.offsetHeight) + 'px';
  }
  function applySuggest(i) {
    const it = sg.items[i], end = text.selectionStart;
    text.value = text.value.slice(0, sg.start) + it.insert + text.value.slice(end);
    pick(it.insert, it.target);
    const pos = sg.start + it.insert.length; text.setSelectionRange(pos, pos);
    closeSuggest(); autosize(); renderSend(); text.focus();
  }
  function closeSuggest() { if (!sg) return; sg = null; sgOff && sgOff(); sgOff = null; Deck.hide(suggest); }

  /* send: the words leave the box at once, and come back ahead of what he typed since when they were refused */
  function note(state, words, ms) { cs.note = { state, text: words }; renderContext(); if (ms) setTimeout(() => { cs.note = null; renderContext(); }, ms); }
  async function send(retry) {
    if (cs.sending) { cs.sending = null; renderSend(); if (config.onStop) config.onStop(); note('stalled', 'Stopped', 2500); return; }
    const words = text.value.trim();
    if (!words) return;
    const msg = { text: words, picked: cs.picked };
    text.value = ''; cs.picked = []; autosize(); closeSuggest();
    const answer = retry ? retry() : config.onSend(msg);
    if (!answer) { renderSend(); return; }
    cs.sending = msg; renderSend(); note('working', config.workingText);
    const got = await answer;
    if (got.state === 'stalled') { text.value = words + (text.value && '\n' + text.value); cs.picked.unshift(...msg.picked); autosize(); }
    if (cs.sending === msg) {
      cs.sending = null;
      const offer = got.choices?.length && text.value === words;
      if (offer && !got.ask) note('idle', 'Draft kept', 3500);
      else note(got.state, got.said, 3500);
      if (offer) {
        const resume = act => {
          if (!cs.sending && text.value === words) send(act);
          else note('stalled', 'The draft changed. Review it before sending.', 3500);
        };
        if (got.ask) {
          pendingQuestion ??= Deck.inspector(document.body);
          pendingQuestion.el.classList.add('manager-question');
          pendingQuestion.openBeside(sendBtn, el => el.append(Deck.answer(got.ask, {
            onAnswer(index, _label, typed) {
              pendingQuestion.close();
              resume(() => got.answer(index, typed));
            },
          })), document.body);
        } else {
          Deck.openMenu(sendBtn, got.choices.map(choice => ({
            label: choice.label, sub: choice.sub, color: choice.color, capacity: choice.capacity,
            run: () => choice.href ? window.open(choice.href, '_blank', 'noopener') : resume(choice.retry),
          })), 'up', { reason: got.said, edit: () => text.focus() });
        }
      }
    }
    renderSend();
  }
  sendBtn.addEventListener('click', () => send());
  // a mention he deletes or writes over stands for nothing any more
  text.addEventListener('input', () => { cs.picked = cs.picked.filter(p => text.value.includes(p.text)); autosize(); renderSend(); updateSuggest(); });
  text.addEventListener('click', updateSuggest);
  text.addEventListener('keydown', e => {
    if (sg) {
      if (e.key === 'ArrowDown' || e.key === 'ArrowUp') { e.preventDefault(); sg.active = (sg.active + (e.key === 'ArrowDown' ? 1 : sg.items.length - 1)) % sg.items.length; [...suggest.children].forEach((n, i) => n.classList.toggle('is-active', i === sg.active)); return; }
      if (e.key === 'Enter' || e.key === 'Tab') { e.preventDefault(); applySuggest(sg.active); return; }
    }
    if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); send(); }
    if (e.key === 'Escape' && !sg) text.blur();
  });
  document.addEventListener('keydown', e => { if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') { e.preventDefault(); text.focus(); } });
  renderSend(); renderContext(); autosize();
  return {
    focus: () => text.focus(),
    refresh: renderContext,
    note,
    insert(str, target) { text.value += (text.value && !text.value.endsWith(' ') ? ' ' : '') + str; pick(str, target); autosize(); renderSend(); text.focus(); },
  };
};
