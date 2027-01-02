/* The Mod worklist is a projection, not input to team membership, chat, or the composer's targets.
   Only this host draws controls. A view is a self-contained document, never a control-plane client. */
const SessionMods = (() => {
  'use strict';
  const { $, h } = Deck;
  const board = $('#modBoard'), work = $('#mods'), tools = $('#modTools'), list = $('#modRows');
  const sheet = $('#modSheet'), close = $('#modClose'), body = $('#modBody'), status = $('#modStatus'), views = $('#modViews');
  const serves = (mod, event) => !mod.served || mod.served.includes(event);
  const here = mod => mod.runtime === 'ts' && mod.enabled && (mod.state === 'running' || mod.state === 'stuck') && (!mod.surfaces || mod.surfaces.includes('console'));
  const why = res => res.body?.error || res.body?.reason || (res.status ? 'Splice answered ' + res.status : 'Splice is not answering');
  const post = (mod, path, payload) => API.post('/api/mods/' + encodeURIComponent(mod.name) + '/' + path, payload);
  const labelCase = text => String(text || '').replace(/[_-]+/g, ' ').replace(/\b\w/g, c => c.toUpperCase());
  const sourceLabel = (mod, kind) => {
    if (!mod) return 'Session';
    const owner = labelCase(mod.name), role = labelCase(kind);
    return owner.toLowerCase().startsWith(role.toLowerCase()) ? owner : owner + ' · ' + role;
  };
  let revision, generation = 0, waiting = 0, active = null, listingEnabled = false, changeListener = null;
  const notify = () => { if (changeListener) changeListener(); };

  function button(label, run) {
    const b = h('button', 'btn quiet press', label);
    b.type = 'button';
    b.setAttribute('aria-haspopup', 'dialog');
    b.addEventListener('click', run);
    return b;
  }

  const summary = $('#modSummary');
  summary.addEventListener('click', () => {
    summary.setAttribute('aria-expanded', String(summary.getAttribute('aria-expanded') !== 'true'));
  });

  function menu(mod) {
    const group = h('div', 'mod-tools');
    group.setAttribute('role', 'group');
    group.setAttribute('aria-label', mod.name);
    if (serves(mod, 'ui.render')) for (const page of mod.pages || []) {
      const openPage = button(page.title, () => render(begin(mod, page.title), { kind: 'page', page: page.name }));
      openPage.classList.add('mod-page');
      group.append(openPage);
    }
    if (serves(mod, 'command.run')) for (const command of mod.commands || []) {
      const runCommand = button('/' + command.name, () => run(mod, { command }));
      runCommand.classList.add('mono');
      runCommand.title = command.description;
      group.append(runCommand);
    }
    if (!group.childElementCount) return;
    group.prepend(h('span', 'mod-owner', labelCase(mod.name)));
    tools.append(group);
  }

  function state(word, text = word[0].toUpperCase() + word.slice(1)) {
    const reading = h('span', 'mod-state', text);
    reading.dataset.status = word;
    let mark;
    if (word === 'done' || word === 'paused') {
      mark = h('span', 'mod-symbol');
      mark.innerHTML = word === 'done' ? Deck.ICON.check :
        '<svg class="ico" viewBox="0 0 24 24"><path d="M8.5 5.5v13M15.5 5.5v13"/></svg>';
    } else {
      mark = Deck.lamp(word, 'currentColor');
      if (word === 'waiting') mark.classList.add('ring');
    }
    mark.setAttribute('aria-hidden', 'true');
    reading.prepend(mark);
    return reading;
  }

  function progress({ done, total }, title, word) {
    const count = done + ' of ' + total;
    const reading = h('div', 'mod-progress mono', count);
    if (done >= 0 && total > 0) {
      const rail = Deck.meter(done / total, word === 'done' ? 'var(--ink-faint)' : 'var(--verdigris)');
      rail.setAttribute('role', 'progressbar');
      rail.setAttribute('aria-label', title);
      rail.setAttribute('aria-valuemax', total);
      rail.setAttribute('aria-valuenow', Math.min(done, total));
      rail.setAttribute('aria-valuetext', count);
      reading.prepend(rail);
    }
    return reading;
  }

  function item(row, mod) {
    const li = h('li'), entry = h('div', 'mod-entry'), copy = h('div', 'mod-copy');
    const source = sourceLabel(mod, row.kind);
    li.dataset.status = row.status;
    const meta = h('div', 'mod-meta');
    meta.append(h('span', 'mod-source', source), state(row.status));
    for (const [key, value] of Object.entries(row.labels || {})) {
      const chip = h('span', 'mod-chip');
      chip.append(h('span', 'quiet', labelCase(key)), ' ', h('span', 'mono', value));
      meta.append(chip);
    }
    copy.append(meta, h('strong', 'mod-name', row.title));
    if (row.progress) copy.append(progress(row.progress, row.title, row.status));
    if (row.needs) {
      const needs = h('div', 'mod-needs', row.needs.text);
      if (row.needs.deadline) {
        const due = h('time', 'mod-due', 'Due ' + new Date(row.needs.deadline).toLocaleString());
        due.dateTime = row.needs.deadline;
        needs.append(' · ', due);
      }
      copy.append(needs);
    }
    entry.append(copy);
    li.append(entry);
    if (!mod) return li;
    if (row.status === 'waiting') {
      entry.classList.add('glass');
      entry.dataset.lens = '';
    }
    const actions = h('div', 'mod-actions');
    actions.setAttribute('role', 'group');
    actions.setAttribute('aria-label', row.title + ' · ' + source);
    if (serves(mod, 'tool.call')) for (const action of row.actions || []) {
      if (!mod.tools?.some(t => (t.name || t) === action.tool)) continue;
      const act = button(action.label, () => run(mod, { row, action }));
      act.classList.remove('quiet');
      if (!actions.childElementCount) act.classList.add('mod-act-primary');
      actions.append(act);
    }
    if (serves(mod, 'ui.render')) {
      actions.append(button('View ' + row.kind, () => render(begin(mod, row.title, row), { kind: 'row', row: row.id })));
    }
    if (actions.childElementCount) entry.append(actions);
    return li;
  }

  // The parents a person folded, by row id: every revision builds the rows again, and a fold outlives them.
  const folded = new Set();
  /** Puts a button on the parent [li] that folds its children away. While they are folded, the parent says how many of
   *  them wait for a person or failed. */
  function fold(li, id, title) {
    const children = li.lastChild, count = Deck.count(children.childElementCount, 'item');
    children.id = 'modFold' + list.querySelectorAll('.mod-fold').length;
    const toggle = h('button', 'btn quiet press mod-fold'), hidden = h('span', 'mod-hidden');
    toggle.type = 'button';
    toggle.innerHTML = Deck.ICON.chev;
    toggle.append(count);
    toggle.setAttribute('aria-label', count + ' in ' + title);
    toggle.setAttribute('aria-controls', children.id);
    for (const word of ['waiting', 'failed']) {
      const n = children.querySelectorAll(`li[data-status="${word}"]`).length;
      if (n) hidden.append(state(word, n + ' ' + word));
    }
    const draw = () => {
      toggle.setAttribute('aria-expanded', String(!folded.has(id)));
      children.hidden = folded.has(id);
      hidden.hidden = !folded.has(id);
    };
    toggle.addEventListener('click', () => {
      if (!folded.delete(id)) folded.add(id);
      draw();
    });
    draw();
    $('.mod-copy', li).append(toggle, hidden);
  }

  // Keep only the host ancestors of Mod work. Link after indexing: children may precede their parent.
  function tree(rows, mods) {
    const own = rows.filter(r => mods.has(r.mod) && r.kind !== 'session' && r.id.startsWith(r.mod + ':'));
    const parents = new Set(own.map(r => r.parent));
    const entries = new Map(own.map(r => [r.id, item(r, mods.get(r.mod))]));
    for (const row of rows) {
      if (row.kind === 'session' && !row.mod && parents.has(row.id)) entries.set(row.id, item(row));
    }
    list.replaceChildren();
    for (const row of rows) {
      const li = entries.get(row.id);
      if (!li) continue;
      const parent = entries.get(row.parent);
      if (parent && !li.contains(parent)) {
        if (parent.lastChild.tagName !== 'UL') parent.append(h('ul'));
        parent.lastChild.append(li);
      } else {
        if (row.parent) parentWarning(li, row.parent, !!parent);
        list.append(li);
      }
    }
    for (const row of rows) {
      const li = entries.get(row.id);
      if (li?.lastChild.tagName === 'UL') fold(li, row.id, row.title);
    }
    waiting = own.filter(r => r.status === 'waiting').length;
    $('#modCount').textContent = waiting ? waiting + ' waiting' : '';
    return entries;
  }

  function parentWarning(li, id, cycle, detail) {
    const why = cycle ? ' would create a loop.' : ' was not found.';
    const note = h('div', 'mod-warning');
    const mark = h('span', 'mod-detach');
    mark.setAttribute('aria-hidden', 'true');
    mark.innerHTML = '<svg class="ico" viewBox="0 0 24 24"><path d="M9 15l-2 2a3 3 0 0 1-4-4l3-3a3 3 0 0 1 4 0M15 9l2-2a3 3 0 0 1 4 4l-3 3a3 3 0 0 1-4 0M8 4v3M4 8h3M16 20v-3M20 16h-3"/></svg>';
    note.append(mark, h('span', '', 'Listed separately because its parent “' + id + '”' + why));
    if (detail) note.title = detail;
    $('.mod-copy', li).append(note);
  }

  // The daemon lifts orphans to the root and reports the removed links in that Mod's catalog entry.
  // Only a notice for a known row of the same owner belongs there. Keep other diagnostics verbatim.
  function notices(mods, entries) {
    const errors = [];
    for (const mod of mods) {
      if (!serves(mod, 'sessions.list') || !mod.lastError) continue;
      for (const message of mod.lastError.split('\n')) {
        const link = /^Mod (\w+): row (.+?)'s parent (.+) (was not found|forms a cycle)$/.exec(message);
        const row = link && link[1] === mod.name && link[2].startsWith(mod.name + ':') && entries.get(link[2]);
        if (row) parentWarning(row, link[3], link[4] === 'forms a cycle', message);
        else errors.push(message);
      }
    }
    $('#modNotice').textContent = errors.join('\n');
  }

  function show(visible) {
    board.hidden = !visible;
    if (!visible) sheet.close();
    else read();
  }

  async function catalog() {
    const res = await API.get('/api/mods');
    const mods = res.ok ? (res.body?.mods || []).filter(here) : [];
    return { mods, lists: mods.some(m => serves(m, 'sessions.list')), error: res.ok ? '' : why(res) };
  }

  /** Says why Mods were not read, and forgets the revision, so the next read that lands draws them again. */
  function failed(said) {
    revision = undefined;
    $('#modNotice').textContent = 'Could not load Mods: ' + said;
    work.hidden = false;
  }

  // Only the revision is polled. Discover a row handler before paying for a second session listing.
  // Once serving rows, read the catalog *after* the listing: that is where it reports lost parents.
  async function read() {
    if (board.hidden || document.body.classList.contains('locked')) return;
    const id = ++generation;
    const probe = await API.get('/api/mods/ui/revision');
    const next = probe.body?.revision;
    if (id !== generation) return;
    // a splice that does not answer at all is the page's own status to say
    if (!probe.ok && probe.status !== 0) { failed(why(probe)); return; }
    if (next == null || next === revision) return;
    let installed = listingEnabled ? null : await catalog();
    if (id !== generation) return;
    let listing;
    if (!installed || installed.lists) {
      listing = await API.get('/api/sessions?kind=all&surface=console');
      if (id !== generation) return;
      installed = await catalog();
      if (id !== generation) return;
    }
    const failure = installed.error || (listing && !listing.ok && why(listing));
    if (failure) { failed(failure); return; }
    revision = listing?.body.revision ?? next;
    listingEnabled = installed.lists;
    draw(installed.mods, listing?.body.rows || []);
  }

  function draw(available, rows) {
    const mods = new Map(available.map(m => [m.name, m]));
    if (active) {
      const { mod, row } = active, owner = mods.get(mod.name);
      if (!owner || owner.pid !== mod.pid || owner.version !== mod.version) sheet.close();
      else if (row) {
        const latest = rows.find(r => r.id === row.id && r.mod === mod.name);
        active.stale = !latest || latest.title !== row.title || JSON.stringify(latest.actions) !== JSON.stringify(row.actions);
        if (active.stale && !active.pending) sheet.close();
      }
    }
    tools.replaceChildren();
    available.forEach(menu);
    const entries = tree(rows, mods);
    notices(available, entries);
    work.hidden = !$('#modNotice').textContent && !tools.childElementCount && !list.childElementCount;
    notify();
  }
  function refresh() {
    revision = undefined;
    read();
  }
  $('#modRefresh').addEventListener('click', refresh);

  /* A native dialog keeps confirmation, any draft and the answer together and returns focus on Escape.
     Each asynchronous answer belongs only to that opening, even when the next one is the same Mod. */
  function begin(mod, title, row, { action, command } = {}) {
    active = { mod, row, trigger: document.activeElement };
    const role = action ? ' · Action' : command ? ' · Command' : '';
    $('#modOwner').textContent = labelCase(mod.name) + role;
    $('#modTitle').textContent = title;
    $('#modContext').textContent = command ? command.description : action ? row.title : '';
    body.replaceChildren();
    views.replaceChildren();
    say('');
    close.textContent = action || command ? 'Cancel' : 'Close';
    sheet.showModal();
    return active;
  }
  const current = task => sheet.open && task === active;
  function say(text, error = false) {
    status.classList.toggle('mod-error', error);
    status.textContent = text;
  }
  close.addEventListener('click', () => sheet.close());
  sheet.addEventListener('keydown', event => event.stopPropagation());
  sheet.addEventListener('close', () => {
    if (sheet.open) return;
    views.replaceChildren();
    body.replaceChildren();
    if (!active?.trigger.isConnected) (work.hidden ? $('#q') : $('#modSummary')).focus();
    active = null;
  });
  new MutationObserver(() => {
    if (!document.body.classList.contains('locked')) return;
    generation++;
    revision = undefined;
    waiting = 0;
    sheet.close();
    work.hidden = true;
    notify();
  }).observe(document.body, { attributes: true, attributeFilter: ['class'] });

  function run(mod, { row, action, command }) {
    const title = command ? '/' + command.name : action.label;
    const task = begin(mod, title, row, { action, command });
    const input = command ? { label: 'Arguments' } : action.input;
    const field = h(input?.multiline ? 'textarea' : 'input');
    const send = h('button', 'btn press mod-commit', command ? 'Run command' : action.confirm ? 'Confirm ' + title : title);
    const form = h('form');
    if (input) {
      const label = h('label', '', input.label);
      field.placeholder = input.placeholder || '';
      field.autocomplete = 'off';
      field.required = !command;
      label.append(field);
      form.append(label);
    }
    form.append(send);
    body.append(form);
    if (input) field.focus();
    form.addEventListener('submit', event => {
      event.preventDefault();
      if (!send.disabled) submit();
    });
    if (!input && !action.confirm) submit();

    async function submit() {
      task.pending = true;
      close.textContent = 'Close';
      if (document.activeElement === send) close.focus();
      send.disabled = true;
      field.readOnly = true;
      say('Running…');
      const res = command
        ? await post(mod, 'command', { command: command.name, args: field.value })
        : await post(mod, 'action', { tool: action.tool, arguments: { ...action.arguments, ...(input && { [input.name]: field.value }) } });
      const result = res.body;
      // an answer that holds no result says nothing of the outcome: the work may have been done
      const unknown = res.ok && result === null;
      const ok = res.ok && !unknown && !result.isError;
      task.pending = false;
      if ((ok || unknown) && action) refresh();
      else if (ok || unknown) read();
      if (!current(task)) return;
      const content = result?.content || [];
      const text = command ? result?.text : content.filter(c => c.type === 'text').map(c => c.text).join('\n');
      if (!ok) {
        say(unknown ? 'splice sent no result, so this may already have run.' : text || (res.ok ? 'The tool returned an error.' : why(res)), true);
        if (task.stale) { body.replaceChildren(); close.focus(); return; }
        send.disabled = false;
        if (unknown) send.textContent = 'Try again';
        field.readOnly = false;
        close.textContent = 'Cancel';
        (input ? field : send).focus();
        return;
      }
      task.row = null; // A successful action can remove its own row. Its answer still belongs here.
      body.replaceChildren();
      close.focus();
      say(text || 'Completed');
      const links = new Set(content.filter(c => c.type === 'resource_link').map(c => c.uri));
      if (result?._meta?.ui?.resourceUri) links.add(result._meta.ui.resourceUri);
      for (const uri of links) {
        if (mod.views?.some(v => v.uri === uri)) render(task, { kind: 'view', uri });
      }
    }
  }

  // Bind no session, caller, key or host bridge to the sandbox. Its only message is a size,
  // accepted from the current auto-sized frame itself. CSS bounds it to the dialog.
  const policy = `<!doctype html><meta name="referrer" content="no-referrer">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; base-uri 'none'; form-action 'none';
      script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; font-src data:">`;
  const measure = `<script>new ResizeObserver(() => parent.postMessage({
    type: 'mod-height', height: document.documentElement.offsetHeight
  }, '*')).observe(document.documentElement)</script>`;
  addEventListener('message', event => {
    if (!sheet.open || event.origin !== 'null' || event.data?.type !== 'mod-height') return;
    const height = event.data.height;
    if (!Number.isFinite(height) || height <= 0) return;
    for (const frame of views.querySelectorAll('iframe.auto')) {
      if (frame.contentWindow === event.source) frame.height = String(Math.ceil(height));
    }
  });
  async function render(task, slot) {
    const box = h('div', '', 'Loading view…');
    views.append(box);
    const theme = document.documentElement.dataset.theme === 'day' ? 'light' : 'dark';
    const width = Math.max(1, Math.round(box.clientWidth || sheet.clientWidth || 640));
    const res = await post(task.mod, 'render', { surface: 'console', slot, width, theme });
    if (!current(task)) return;
    if (!res.ok) {
      box.className = 'mod-error';
      box.textContent = why(res);
      return;
    }
    const { title, html, height } = res.body;
    if (slot.kind !== 'view') $('#modTitle').textContent = title;
    const frame = h('iframe');
    frame.title = title;
    frame.setAttribute('sandbox', 'allow-scripts');
    frame.referrerPolicy = 'no-referrer';
    if (height) frame.height = String(height);
    else frame.className = 'auto';
    // A sandbox has its own document. Without a matching canvas it can paint white text on white.
    const canvas = `<style>:where(:root){color-scheme:${theme};color:CanvasText;background:Canvas}</style>`;
    frame.srcdoc = policy + canvas + (height ? '' : measure) + html;
    box.replaceChildren(frame);
  }

  return { read, show, onChange(fn) { changeListener = fn; }, get waiting() { return waiting; } };
})();
