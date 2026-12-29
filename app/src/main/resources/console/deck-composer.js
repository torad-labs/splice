/* deck-composer.js: the Night Deck kit's one composer (the prototype kit's composer.js, ported on Nov 19, 2026).
   Always open; a round send that becomes Stop while a send that can be stopped is on its way; words sent meanwhile
   wait their turn; @ mentions and / commands; a context strip on the field. It sends words and nothing else, so it offers no control for anything a session would not receive.
   Deck.composer(root, config) wires the markup deck.js draws in the composer's slot.
   config: {
     commands: [[name, description]],
     mentions: () => [{ label, sub, state?, color?, insert, target? }],   // target: what a picked mention stands for
     context: () => ({ state, text }),        // the strip's resting line
     placeholder, hints,                       // the text box's placeholder; the strip's right side
     onSend: ({ text, picked }) => null | { state, said } | Promise of one   // null: acted on here, nothing was sent.
       said stands on the strip a moment; with state 'stalled' the send was refused and the words come back to the box.
       picked: [{ text, target }], the mentions with a target put in the box, the newest last
     onStop?: () => void                       // stops a send on its way; without it no Stop is offered
   } */
Deck.composer = (root, config) => {
  'use strict';
  const { $, h, px, lamp } = Deck;
  const comp = $('.comp', root), text = $('textarea', root), sendBtn = $('.send', root), ctxEl = $('.comp-context', root);
  // sending: the message on its way, or null; picked: the mentions put in the box that carry a target, each with where
  // it stands there (at); was: the box's words as last seen, which an edit is told from; next: the box is sent once the
  // message on its way has arrived
  const cs = { sending: null, picked: [], note: null, noteTimer: 0, was: '', selected: null, next: false };
  if (config.placeholder) text.placeholder = config.placeholder;
  const UP = '<svg viewBox="0 0 24 24"><path d="M12 19V5M5.5 11.5L12 5l6.5 6.5"/></svg>', STOP = '<svg viewBox="0 0 24 24"><rect x="7" y="7" width="10" height="10" rx="2"/></svg>';

  function renderSend() {
    const stops = !!cs.sending && !!config.onStop;
    sendBtn.classList.toggle('is-running', stops);
    sendBtn.innerHTML = stops ? STOP : UP;
    sendBtn.disabled = !stops && !text.value.trim();
    sendBtn.setAttribute('aria-label', stops ? 'Stop' : 'Send');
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
  const setText = value => { text.value = cs.was = value; };
  /** [start, end) of the box was written over with [size] characters: a picked mention it touched is no longer the one he
   *  picked, and one after it moves along */
  function wrote(start, end, size) {
    cs.picked = cs.picked.filter(p => p.at + p.text.length <= start || p.at >= end)
      .map(p => (p.at >= end ? { ...p, at: p.at + size - (end - start) } : p));
  }
  /** puts [insert] over [start, end) of the box, standing for [target] where it names one */
  function put(start, end, insert, target) {
    wrote(start, end, insert.length);
    setText(text.value.slice(0, start) + insert + text.value.slice(end));
    if (target) cs.picked.push({ text: insert.trim(), target, at: start + insert.length - insert.trimStart().length });
  }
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
    const it = sg.items[i];
    put(sg.start, text.selectionStart, it.insert, it.target);
    const pos = sg.start + it.insert.length; text.setSelectionRange(pos, pos);
    closeSuggest(); autosize(); renderSend(); text.focus();
  }
  function closeSuggest() { if (!sg) return; sg = null; sgOff && sgOff(); sgOff = null; Deck.hide(suggest); }

  /* send: the words leave the box at once, and come back ahead of what he typed since when they were refused */
  function note(state, words, ms) {
    clearTimeout(cs.noteTimer);
    cs.note = { state, text: words }; renderContext();
    if (ms) cs.noteTimer = setTimeout(() => { cs.note = null; renderContext(); }, ms);
  }
  const broke = err => { API.recordError('composer.send', err); return { state: 'stalled', said: 'Not sent: ' + err.message }; };
  function stop() { cs.sending = null; cs.next = false; renderSend(); config.onStop(); note('stalled', 'Stopped', 2500); }
  async function send(retry) {
    const words = text.value.trim();
    if (!words) return;
    if (cs.sending) { cs.next = true; note('working', 'Sends when the last message has arrived'); return; }
    const lead = text.value.length - text.value.trimStart().length;
    const msg = { text: words, picked: cs.picked.map(p => ({ ...p, at: p.at - lead })) };
    setText(''); cs.picked = []; autosize(); closeSuggest();
    let answer;
    try { answer = retry ? retry() : config.onSend(msg); } catch (err) { answer = broke(err); }
    if (!answer) { renderSend(); return; }
    cs.sending = msg; renderSend(); note('working', config.workingText);
    const got = await Promise.resolve(answer).catch(broke);
    if (cs.sending !== msg) return; // stopped since: the box holds what he typed after it
    cs.sending = null;
    const next = cs.next && got.state !== 'stalled';
    cs.next = false;
    if (got.state === 'stalled') {
      const back = text.value ? words + '\n' : words;
      wrote(0, 0, back.length);
      setText(back + text.value);
      cs.picked.unshift(...msg.picked); autosize();
    }
    note(got.state, got.said, 3500);
    if (got.choices?.length && text.value === words) {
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
          label: choice.label, sub: choice.sub,
          run: () => choice.href ? window.open(choice.href, '_blank', 'noopener') : resume(choice.retry),
        })), 'up');
      }
    }
    renderSend();
    if (next) send();
  }
  sendBtn.addEventListener('click', () => (cs.sending && config.onStop ? stop() : send()));
  // A mention he deletes or writes over stands for nothing any more. What an edit wrote over is what changed between the
  // two texts, and all he had selected, since words put over a selection can begin or end as it did.
  text.addEventListener('beforeinput', () => { cs.selected = text.selectionStart < text.selectionEnd ? [text.selectionStart, text.selectionEnd] : null; });
  text.addEventListener('input', () => {
    const was = cs.was, now = text.value, most = Math.min(was.length, now.length);
    let start = 0, tail = 0;
    while (start < most && was[start] === now[start]) start++;
    while (tail < most - start && was[was.length - 1 - tail] === now[now.length - 1 - tail]) tail++;
    let end = was.length - tail;
    if (cs.selected) { start = Math.min(start, cs.selected[0]); end = Math.max(end, cs.selected[1]); }
    wrote(start, end, now.length - was.length + end - start);
    cs.was = now; cs.selected = null;
    if (cs.next) { cs.next = false; note('working', config.workingText); } // he is still writing
    autosize(); renderSend(); updateSuggest();
  });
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
    insert(str, target) { const end = text.value.length; put(end, end, (text.value && !text.value.endsWith(' ') ? ' ' : '') + str, target); autosize(); renderSend(); text.focus(); },
  };
};
