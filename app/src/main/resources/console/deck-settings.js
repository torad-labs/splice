/* Settings: the approved Night Deck machine (prototype settings/m-machine), on splice's live reads. Splice drawn as what
   it is: Sessions -> one gate per command -> Stalled responses -> Reasoning display back, and the system row (Usage
   alerts, MCP servers, Splice Mods, Claude Code Desktop Policy, Desktop harnesses, Storage, Projects, Splice, Advanced;
   Splice Mods since Nov 21, 2026: what each mod adds to a session and its switches in a full modal, modes/README.md;
   Claude Code Desktop Policy since Nov 23, 2026: the Claude Desktop policy keys a person sets from splice,
   deck-desktop-policy.js; Desktop harnesses since Nov 23, 2026: which program a Claude Desktop session runs on for each
   model family, deck-desktop-harnesses.js). Each part shows its live figure; pressing one grows its glass (or full modal
   for Splice Mods) holding only its controls. A value is picked, never typed, unless it truly is free, and every change
   saves the moment it is made, its row saying what splice answered: Applied, At restart, or Not saved with why (the old
   value back). At rest a row names where its value comes from. The model and every read and write are
   deck-settings-model.js. */
(() => {
  'use strict';
  const { $, $$, h } = Deck, S = window.SETTINGS_LIVE, F = S.fmt, SP = window.SPLICE, DP = window.DESKTOP_POLICY, DH = window.DESKTOP_HARNESSES;
  const mc = $('#mc'), ins = Deck.inspector(mc);
  const pc = cmd => (SP.providerOf(cmd) || {}).color || 'var(--ink-faint)';
  // some settings are still kept per legacy head (a key, never shown): each row reads as the provider that head serves
  const provName = cmd => { const p = SP.providerOf(cmd); return p ? SP.label(p) : 'Another provider'; };
  /** a gate's name: its provider's, with its command where the provider has several, each with a limit of its own */
  const gateName = cmd => {
    const p = SP.providerOf(cmd), c = S.commands.find(x => x.key === cmd);
    return provName(cmd) + (p && p.heads.length > 1 && c ? ' · ' + c.label : '');
  };
  const providerKey = cmd => S.topology?.heads?.[cmd]?.provider;
  const targetHint = (key, cmd) => {
    const target = S.knob(key).target;
    if (target === null) return 'Set in splice.toml';
    if (target === 'head') return 'Edits this command only';
    if (target !== 'provider') return '';
    const name = providerKey(cmd);
    return `Edits provider${name ? ' ' + name : ''} · shared by its commands`;
  };
  const days = d => (d === 'forever' ? 'Forever' : d === 0 ? 'Today' : d === 365 ? '1 year' : d === 1 ? '1 day' : `${d} d`);
  const unread = 'Settings did not load';
  const optLabel = (opts, v, loaded = true) => (opts.find(o => o.v === v) || {}).label || (v == null ? (loaded ? 'Default' : '—') : String(v));
  const n0 = n => (n == null ? '—' : Math.round(n).toLocaleString('en-US'));
  const READ_MS = 30000;
  const pctOf = n => (n == null ? '—' : `${n}%`);

  /* ---------- which settings each part holds ---------- */
  const PARTS = {
    cc: ['effort', 'progressLine', 'leaveOutUnknownFields', 'verbosity'],
    reasoning: ['reasoning', 'replayReasoning'],
    gates: ['maxInflight', 'maxQueued', 'maxRequestBytes', 'requestReadTimeoutMs', 'ingressReadIdleMs', 'materializationHeapBytes'],
    watch: ['stallLine'],
    limits: ['planPoll', 'usageWarnPct', 'budgetDefaultAction', 'sessionWake', 'alerts', 'usageWarnTokens5h'],
    mcp: ['mcpShare', 'mcpMove', 'mcpHarnesses', 'mcpImport', 'mcpIdleTimeoutMs', 'mcpUnshared', 'mcpMaxServers', 'mcpRequestTimeoutMs', 'mcpInitializeTimeoutMs'],
    modes: [],   // no setting of /api/config: its cards are the Splice Mods GET /api/modes lists (openModsModal)
    desktop: [], // no setting of /api/config: its rows are Claude Code Desktop Policy, GET /api/desktop/policy (deck-desktop-policy.js)
    harnesses: [], // no setting of /api/config: its rows are the Desktop harness map, GET /api/desktop/harnesses (deck-desktop-harnesses.js)
    storage: ['transcriptView', 'keep', 'traceMaxBodyChars'],
    projects: ['projectsFolders', 'statuslineGitRoots'],
    splice: ['version', 'restart', 'debug', 'files', 'fixed'],
  };
  const NAME = { cc: 'Sessions', reasoning: 'Reasoning display', gates: 'Concurrent requests', watch: 'Stalled responses', mcp: 'MCP servers', modes: 'Splice Mods', desktop: 'Claude Code Desktop Policy', harnesses: 'Desktop harnesses', storage: 'Storage', limits: 'Usage alerts', projects: 'Projects', splice: 'Splice', internals: 'Advanced' };
  const keysOf = item => {
    if (!item) return [];
    const ks = [];
    if (item.key) ks.push(item.key);
    if (Array.isArray(item.keys)) ks.push(...item.keys); else if (item.keys) ks.push(...Object.values(item.keys));
    (item.parts || []).forEach(p => ks.push(p.key));
    (item.rows || []).forEach(r => { if (r.key) ks.push(r.key); if (r.toggle) ks.push(r.toggle); if (r.combo) ks.push(...r.combo.keys); });
    return ks.filter(k => S.knob(k));
  };
  /** the rare settings: the Advanced part holds them, grouped by where they belong */
  const rareKey = key => S.deck.some(sec => sec.items.some(it => (it.adv && keysOf(it).includes(key)) || (it.rows || []).some(r => r.adv && keysOf({ rows: [r] }).includes(key))));
  const partKeys = p => (p === 'internals' ? S.knobs.filter(k => rareKey(k.key)).map(k => k.key) : PARTS[p].flatMap(id => keysOf(S.item(id))));
  const changed = p => partKeys(p).some(k => S.isDefault(k) === false || Object.keys(S.knob(k).own).length);
  const waiting = p => S.pending().some(c => partKeys(p).includes(c.key));

  /* ---------- the parts on the field ---------- */
  function fill(el, { name, fig, unit, cap, vis, part, wait, dot }) {
    el.replaceChildren();
    const go = h('span', 'pt-go'); go.innerHTML = Deck.ICON.open; el.append(go);
    const n = h('span', 'pt-name', name);
    if (wait || (part && waiting(part))) n.append(h('i', 'pt-wait'));
    else if (dot || (part && changed(part))) n.append(h('i', 'pt-changed'));
    const f = h('span', 'pt-fig', fig); if (unit) f.append(' ', h('small', '', unit));
    el.append(n, f);
    if (cap) el.append(h('span', 'pt-cap', cap));
    if (vis) { const v = h('div', 'pt-vis'); v.append(vis); el.append(v); }
  }
  const meterRow = (word, u, c, mark) => {
    const r = h('div', 'mtr'), b = h('span', 'mtr-bar'), i = h('i');
    i.style.setProperty('--u', Math.min(1, u || 0)); if (c) b.style.setProperty('--c', c); b.append(i);
    if (mark != null) { const m = h('em'); m.style.setProperty('--x', mark); b.append(m); }
    r.append(h('span', '', word), b); return r;
  };
  const AX = { from: 10000, to: 7200000 };
  const ax = ms => Math.max(0, Math.min(1, Math.log(ms / AX.from) / Math.log(AX.to / AX.from)));
  function stallVis() {
    const box = h('div'), sw = h('div', 'sw'); sw.append(h('i', 'sw-line'));
    const longest = S.item('stallLine').longest;
    const fb = S.valueOf('firstByteTimeoutMs'), si = S.valueOf('streamIdleMs');
    const ticks = [
      ...(fb === si ? [{ ms: fb, c: 'var(--prussian)', up: true }] : [{ ms: fb, c: 'var(--prussian)', up: true }, { ms: si, c: 'var(--prussian)', up: true }]),
      { ms: S.valueOf('stallReanchorMs'), c: 'var(--verdigris)' },
      { ms: S.valueOf('upstreamTimeoutMs'), c: 'var(--vermilion)', up: true },
      ...(longest ? [{ ms: longest, c: 'var(--ink)', word: F.exact(longest) }] : []),
    ].filter(t => t.ms > 0);
    ticks.forEach(t => { const e = h('span', 'sw-t' + (t.up ? ' up' : '')); e.style.setProperty('--x', ax(t.ms)); e.style.setProperty('--c', t.c); e.append(h('span', '', t.word || F.dur(t.ms))); sw.append(e); });
    const ends = h('div', 'sw-ends'); ends.append(h('span', '', '10 s'), h('span', '', '2 h'));
    box.append(sw, ends); return box;
  }
  function draw() {
    const v = S.valueOf, eff = S.item('effort'), pair = S.item('reasoning');
    fill($('[data-part="cc"]'), { part: 'cc', name: NAME.cc, fig: n0(S.running.sessions), unit: 'running', cap: `Default effort: ${optLabel(eff.options, v('effort'), !!S.knob('effort'))}` });
    fill($('[data-part="reasoning"]'), { part: 'reasoning', name: NAME.reasoning, fig: `${optLabel(pair.parts[0].options, v('summary'), !!S.knob('summary'))} · ${optLabel(pair.parts[1].options, v('showReasoning'), !!S.knob('showReasoning'))}` });
    drawGates();
    const sl = S.item('stallLine'), tier = v('streamIdleMs');
    fill($('[data-part="watch"]'), { part: 'watch', name: NAME.watch, fig: n0(sl.silent), unit: 'this week',
      cap: (tier == null ? '' : `Stalled over ${F.dur(tier)} · `) + `${n0(sl.gaveUp)} gave up`, vis: tier == null ? null : stallVis() });
    const lv = h('div'), outs = h('div', 'outs');
    if (v('usageWarnPct') != null) lv.append(meterRow(pctOf(v('usageWarnPct')), 0, null, v('usageWarnPct') / 100));
    [['Command', !!S.alerts.command], ['Desktop', !!S.alerts.desktop], ['Webhook', !!S.alerts.webhook]].forEach(([w, on]) => { const o = h('span'); o.append(Deck.lamp(on ? 'ready' : 'next', on ? 'var(--verdigris)' : 'var(--ink-faint)'), w); outs.append(o); });
    lv.append(outs);
    fill($('[data-part="limits"]'), { part: 'limits', name: NAME.limits, fig: pctOf(v('usageWarnPct')), cap: 'Alert threshold for plan usage', vis: lv });
    const m = S.mcp, mv = h('div');
    if (m.bytesNow) mv.append(meterRow('Now', 1, 'var(--ink-faint)'), meterRow('Shared', (m.bytesIfShared || 0) / m.bytesNow, 'var(--verdigris)'));
    const hList = m.harnesses && Array.isArray(m.harnesses.harnesses) ? m.harnesses.harnesses : [];
    const hConn = hList.filter(x => x.connected).length;
    const mcpCap = [m.bytesIfShared != null ? `${F.bytes(m.bytesIfShared)} with one shared copy` : '', hConn ? `${Deck.count(hConn, 'harness', 'harnesses')} synced` : ''].filter(Boolean).join(' · ');
    fill($('[data-part="mcp"]'), { part: 'mcp', name: NAME.mcp, fig: F.bytes(m.bytesNow), cap: mcpCap, vis: mv });
    // count real Splice Mods separately from starter templates so scaffolding never clutters the everyday figure
    const md = S.modes;
    const mdReal = md ? md.filter(x => !S.isTemplateMode(x)) : null;
    const mdTpl = md ? md.filter(x => S.isTemplateMode(x)) : null;
    const mdOn = mdReal ? mdReal.filter(x => S.isModeOn(x)).length : null;
    // the figure counts the mods this page switches; the catalog's other kinds are named beside it, never added to it
    const mdOther = S.otherExtensions().length;
    const mdCap = !md ? 'Not read'
      : mdOther ? ['Tools & hooks', mdTpl.length ? Deck.count(mdTpl.length, 'template') : '', Deck.count(mdOther, 'other extension')].filter(Boolean).join(' · ')
        : mdTpl.length ? `Tools & hooks Splice adds · ${Deck.count(mdTpl.length, 'template')}`
          : 'Tools & hooks Splice adds to a session';
    fill($('[data-part="modes"]'), { part: 'modes', name: NAME.modes, fig: md ? String(mdOn) : '—', unit: md ? `of ${mdReal.length} on` : '', cap: mdCap });
    const dp = DP.summary();
    fill($('[data-part="desktop"]'), { part: 'desktop', name: NAME.desktop, fig: dp.fig, unit: dp.unit, cap: dp.cap, wait: dp.waiting, dot: dp.changed });
    const dh = DH.summary();
    fill($('[data-part="harnesses"]'), { part: 'harnesses', name: NAME.harnesses, fig: dh.fig, unit: dh.unit, cap: dh.cap, wait: dh.waiting, dot: dh.changed });
    const st = S.data.stores.filter(s => s.bytes != null), total = st.length ? st.reduce((n, s) => n + s.bytes, 0) : null;
    const history = v('historyRetentionDays');
    const sv = h('div');
    if (total) {
      const stk = h('div', 'stk'), keys = h('div', 'stk-k');
      const big = [['transcript_copies', 'Backups', S.knob('keepTranscriptCopies') ? S.comboValue(['keepTranscriptCopies', 'transcriptCopyDays']) : null, 'var(--seg-a)'], ['history', 'History', history, 'var(--seg-b)']];
      let rest = total;
      big.forEach(([id, word, keep, a]) => {
        const s = st.find(x => x.id === id); if (!s) return; rest -= s.bytes || 0;
        const seg = h('i'); seg.style.setProperty('--share', (s.bytes || 0) / total); seg.style.setProperty('--a', a); stk.append(seg);
        const k = h('span'), swt = h('i'); swt.style.setProperty('--a', a); k.append(swt, word + ' ', h('b', '', keep === 'off' ? 'Off' : keep == null ? '—' : days(keep))); keys.append(k);
      });
      const r = h('i'); r.style.setProperty('--share', Math.max(rest / total, 0.004)); r.style.setProperty('--a', 'var(--seg-d)'); stk.append(r);
      sv.append(stk, keys);
    }
    const windowOnly = history != null && !st.some(s => s.id === 'history');
    fill($('[data-part="storage"]'), { part: 'storage', name: NAME.storage, fig: F.bytes(total), unit: 'on disk', vis: sv,
      cap: windowOnly ? 'History ' + days(history) : null });
    const folders = S.folders('projectsFolders');
    fill($('[data-part="projects"]'), { part: 'projects', name: NAME.projects, fig: S.projects.read ? String(S.projects.list.length) : '—', cap: !S.projects.read ? 'Not read' : !S.knob('projectsFolders') ? 'Project folders not read' : folders.length ? `Project folders: ${folders.length}` : 'Detected from git repos' });
    const pend = S.pending().length;
    fill($('[data-part="splice"]'), { part: 'splice', name: NAME.splice, fig: S.version.installed || '—', cap: pend ? `${pend} waiting for restart` : S.version.previous ? `Rollback: ${S.version.previous}` : '' });
    const rare = S.knobs.filter(k => rareKey(k.key)).length;
    fill($('[data-part="internals"]'), { part: 'internals', name: NAME.internals, fig: S.configRead ? String(rare) : '—', unit: 'settings', cap: 'Queue, uploads, memory, logs, metrics' });
    $('#mcEyebrow').textContent = S.version.installed ? `Splice ${S.version.installed}` : 'Splice';
    const status = $('#mcRunning'), lamp = status.previousElementSibling;
    lamp.classList.toggle('live', !!S.configRead);
    lamp.classList.toggle('ring', !S.configRead);
    lamp.style.setProperty('--c', S.configRead ? 'var(--verdigris)' : 'var(--vermilion)');
    status.textContent = S.configRead ? (S.running.requests == null ? 'Requests not read' : `${Deck.count(S.running.requests, 'request')} running`) : S.configRead == null ? 'Not answering' : unread;
    Deck.setNeed(pend, 'Restart · {n}', () => open('splice'));
    requestAnimationFrame(wires);
  }
  /** the gates that get a line of their own, and the rest, which share one: those with no request today */
  function gateRows() {
    const rows = S.item('maxInflight').rows, busy = rows.some(r => r.peak > 0);
    const shown = busy ? rows.filter(r => r.peak !== 0) : rows.slice(0, 3);
    return { shown, rest: rows.filter(r => !shown.includes(r)) };
  }
  const noRequests = rows => rows.every(r => r.peak === 0);
  function drawGates() {
    const box = $('#gates');
    const head = box.querySelector('[data-part="gates"]') || (() => { const b = h('button', 'pt press'); b.type = 'button'; b.dataset.part = 'gates'; box.append(b); return b; })();
    // one line per limit: two commands of one provider peak at different times, so their peaks never add up to one
    const { shown, rest } = gateRows(), all = shown.concat(rest);
    const top = all.length && (all[0].peak > 0 || noRequests(all)) ? all[0].peak : null;
    fill(head, { part: 'gates', name: NAME.gates, fig: n0(top), unit: 'peak today', cap: 'Peak today / limit' });
    box.querySelectorAll('.gl').forEach(n => n.remove());
    shown.forEach(r => {
      const lim = S.valueOf('maxInflight', r.cmd), b = h('button', 'gl press'); b.type = 'button'; b.dataset.gate = r.cmd; b.style.setProperty('--pc', pc(r.cmd));
      const nm = h('span', 'gl-nm'); nm.append(h('i'), gateName(r.cmd)); nm.title = nm.textContent;
      const bar = h('span', 'gl-bar'), fillI = h('i'); fillI.style.setProperty('--u', lim ? Math.max(0.015, r.peak / lim) : 0.015); bar.append(fillI);
      const val = h('span', 'gl-val'); val.append(h('b', '', n0(r.peak)), lim == null ? ' peak' : ` of ${lim || 'no limit'}`);
      const go = h('span', 'pt-go'); go.innerHTML = Deck.ICON.open;
      b.append(nm, bar, val, go); box.append(b);
    });
    if (rest.length) { const b = h('button', 'gl is-idle press'); b.type = 'button'; b.dataset.gate = '*'; const go = h('span', 'pt-go'); go.innerHTML = Deck.ICON.open; b.append(h('span', 'gl-nm', `${rest.length} more`), h('span'), h('span', 'gl-val', noRequests(rest) ? '0 today' : '—'), go); box.append(b); }
  }

  /* ---------- wires: the request path, and reasoning back ---------- */
  function wires() {
    const svg = $('#wires'), f = $('#flow').getBoundingClientRect();
    const at = (sel, side) => { const r = $(sel).getBoundingClientRect(); const y = side === 'b' ? r.bottom - f.top : r.top - f.top + Math.min(r.height / 2, Deck.px('--wire-anchor-max')); return { x: side === 'r' ? r.right - f.left : side === 'l' ? r.left - f.left : r.left - f.left + r.width / 2, y }; };
    const seg = (a, b) => `M${a.x} ${a.y} C${(a.x + b.x) / 2} ${a.y} ${(a.x + b.x) / 2} ${b.y} ${b.x} ${b.y}`;
    const paths = [[at('[data-part="cc"]', 'r'), at('[data-part="gates"]', 'l')], [at('[data-part="gates"]', 'r'), at('[data-part="watch"]', 'l')]];
    const live = S.running.requests > 0;
    const back = $('[data-part="reasoning"]').getBoundingClientRect(), by = back.top - f.top + back.height / 2;
    const w = at('[data-part="watch"]', 'b'), c = at('[data-part="cc"]', 'b'), bend = Deck.px('--wire-bend');
    const d = `M${w.x} ${w.y} C${w.x} ${by} ${w.x} ${by} ${w.x - bend} ${by} L${c.x + bend} ${by} C${c.x} ${by} ${c.x} ${by} ${c.x} ${c.y}`;
    svg.innerHTML = paths.map(([a, b]) => `<path class="${live ? 'live' : ''}" d="${seg(a, b)}"/><circle cx="${b.x}" cy="${b.y}"/>`).join('') + `<path class="back" d="${d}"/><circle cx="${c.x}" cy="${c.y}"/>`;
  }
  addEventListener('resize', () => requestAnimationFrame(wires));

  /* ---------- the lens & full modal: one part's controls, grown out of the part ---------- */
  let openPart = null, openAnchor = null, busy = 0;
  let modsOpen = false, modsOff = null, modsQuery = '', modsMasterError = null;
  const modsExpanded = new Set();
  const MOD_CHEV = '<svg class="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M6 9l6 6 6-6"/></svg>';
  const modsBackdrop = h('div', 'mods-backdrop');
  modsBackdrop.hidden = true;
  const modsModal = h('div', 'glass mods-modal');
  modsModal.hidden = true;
  modsModal.tabIndex = -1;
  modsModal.setAttribute('data-lens', '');
  modsModal.setAttribute('role', 'dialog');
  modsModal.setAttribute('aria-modal', 'true');
  modsModal.setAttribute('aria-labelledby', 'modsModalTitle');
  modsBackdrop.append(modsModal);
  document.body.append(modsBackdrop);

  let openDigest = '';
  function lensDigest(part, gate) {
    if (!part) return '';
    if (part === 'desktop') return JSON.stringify({ data: DP.data, status: DP.status });
    if (part === 'harnesses') return JSON.stringify({ data: DH.data, status: DH.status });
    if (part === 'modes') return JSON.stringify({ modes: S.modes, others: S.otherExtensions().map(extDigest), about: (S.modes || []).map(m => extDigest(S.catalogEntry(m))), providers: SP.providers.map(p => [p.key, p.name]), error: modsMasterError });
    return JSON.stringify({
      part, gate: gate || null, configRead: S.configRead,
      knobs: S.knobs, commands: S.commands, week: S.week, mcp: S.mcp, data: S.data,
      projects: S.projects, alerts: S.alerts, budgetProblems: S.budgetProblems, version: S.version, running: S.running,
      restartState: S.restartState, upgradeRun: S.upgradeRun, pending: S.pending(),
    });
  }

  function closeModsModal(refocus = true) {
    if (!modsOpen) return;
    const a = openPart === 'modes' ? openAnchor : null;
    modsOpen = false;
    modsMasterError = null;
    if (openPart === 'modes') { openPart = null; openAnchor = null; openDigest = ''; }
    if (a) a.setAttribute('aria-expanded', 'false');
    modsOff && modsOff(); modsOff = null;
    Deck.hide(modsModal).then(() => {
      if (!modsOpen) modsBackdrop.hidden = true;
      if (refocus && a && a.focus) a.focus({ preventScroll: true });
    });
  }
  function openModsModal(anchor) {
    anchor = anchor || $('[data-part="modes"]');
    if (!ins.el.hidden) ins.close();
    closeFind();
    $$('[aria-expanded="true"]').forEach(x => x.setAttribute('aria-expanded', 'false'));
    if (anchor) anchor.setAttribute('aria-expanded', 'true');
    const wasOpen = modsOpen;
    openPart = 'modes'; openAnchor = anchor; modsOpen = true;
    openDigest = lensDigest('modes');
    paintModsModal();
    if (!wasOpen) {
      modsBackdrop.hidden = false;
      Deck.show(modsModal);
      modsOff = Deck.layer(modsModal, () => closeModsModal());
      requestAnimationFrame(() => modsModal.focus({ preventScroll: true }));
    }
  }

  function open(part, anchor, focusItem, quiet = false) {
    anchor = anchor || $(`[data-part="${part}"]`);
    if (part === 'modes') { openModsModal(anchor); return; }
    closeModsModal(false);
    $$('[aria-expanded="true"]').forEach(x => x.setAttribute('aria-expanded', 'false'));
    anchor.setAttribute('aria-expanded', 'true');
    openPart = part; openAnchor = anchor;
    openDigest = lensDigest(part, anchor.dataset.gate);
    ins.openBeside(anchor, el => {
      el.classList.toggle('wide', ['watch', 'storage', 'gates', 'limits', 'reasoning', 'cc', 'internals', 'mcp', 'desktop', 'harnesses'].includes(part) || (!!anchor.dataset.gate && anchor.dataset.gate !== '*'));
      const hd = h('div', 'hd'), gate = anchor.dataset.gate;
      if (gate && gate !== '*') hd.append(Deck.lamp('ready', pc(gate)));
      hd.append(h('h3', '', gate ? (gate === '*' ? (noRequests(gateRows().rest) ? 'No requests today' : 'Other commands') : gateName(gate)) : NAME[part]));
      const x = Deck.iconBtn('close', 'Close'); x.addEventListener('click', () => ins.close()); hd.append(x);
      el.append(hd);
      const body = h('div'); el.append(body);
      if (gate) gateLens(body, gate); else lensFor(part, body);
      if (!body.childElementCount) body.append(h('div', 'lr', unread));
    }, mc, { quiet });
    if (focusItem) { const row = ins.el.querySelector(`[data-item="${CSS.escape(focusItem)}"]`); if (row) { row.classList.add('is-flash'); setTimeout(() => row.classList.remove('is-flash'), Deck.px('--dur') * 6); } }
  }
  new MutationObserver(() => { if (ins.el.hidden && openAnchor && openPart !== 'modes') { openAnchor.setAttribute('aria-expanded', 'false'); openAnchor = null; openPart = null; openDigest = ''; } }).observe(ins.el, { attributes: true, attributeFilter: ['hidden'] });
  const typing = () => ((!ins.el.hidden && ins.el.contains(document.activeElement)) || (modsOpen && modsModal.contains(document.activeElement))) && /^(INPUT|TEXTAREA|SELECT)$/.test(document.activeElement.tagName);
  /** an ask (a shorter keep, an upgrade) or an unsaved policy draft waits for its answer: a read never draws the glass again under it */
  const asking = () => !ins.el.hidden && (!!ins.el.querySelector('.lr-ask') || (openPart === 'desktop' && DP.editing && DP.editing()));
  const reopen = (force = false) => {
    const forced = force === true;
    if (!openPart || !openAnchor || busy || (!forced && (typing() || asking()))) return;
    const gate = openAnchor.dataset.gate;
    const nextDigest = lensDigest(openPart, gate);
    if (!forced && nextDigest === openDigest) return;
    openDigest = nextDigest;
    if (openPart === 'modes' && modsOpen) {
      const b = modsModal.querySelector('.mods-body');
      const sy = b ? b.scrollTop : 0;
      paintModsModal();
      const b2 = modsModal.querySelector('.mods-body');
      if (b2) b2.scrollTop = sy;
      return;
    }
    const sy = ins.el.scrollTop;
    const a = gate ? $(`.gl[data-gate="${CSS.escape(gate)}"]`) : $(`[data-part="${openPart}"]`);
    if (!a) { ins.close(); return; }
    open(openPart, a, null, true); ins.el.scrollTop = sy;
  };

  /* Splice Mods (modes/README.md): full spacious modal grouped by mod, with human-readable display names, real mods
     separated from starter templates, one master switch to turn all eligible real mods on/off at once, plus per-mod
     session switches and per-provider overrides. */
  const MODE_KIND = { door: 'Answered inside Splice', mcp: 'MCP server' };
  const MODE_LEFT_OUT = { desktop: "Not offered to Claude Desktop's own sessions", door: 'Not offered to claude on the door', head: "Not offered to the terminal's own sessions" };
  const MODE_ONLY_FOR = { desktop: 'Claude Desktop', door: 'claude on the door', head: "the terminal's own sessions" };
  const onOff = st => (st && st.on ? 'on' : 'off');
  const modMatches = (m, q) => {
    if (!q) return true;
    const hay = [
      S.modeDisplayName(m), m.name, m.summary, m.kind,
      ...(m.tools || []).flatMap(t => [t.name, t.offered_as, t.description]),
      ...(m.hooks || []).map(hk => hk.moment),
    ].filter(Boolean).join(' ').toLowerCase();
    return hay.includes(q);
  };
  /** status lamp, badge label and CSS modifier for one mod card */
  function modStatus(m, blocked) {
    if (blocked) return { state: 'limit', color: 'var(--vermilion)', word: 'Blocked', cls: 'is-blocked' };
    if (S.isModeFullyOn(m)) return { state: 'ready', color: 'var(--verdigris)', word: 'On', cls: 'is-on' };
    const heads = Object.values(m.heads || {});
    const anyHead = heads.some(st => st && st.on);
    const onlyFor = S.modeOnlyFor(m);
    if (onlyFor.includes('desktop') && !anyHead) return { state: 'next', color: 'var(--ormolu)', word: 'Desktop only', cls: 'is-partial' };
    if (S.isModeOn(m)) return { state: 'next', color: 'var(--ormolu)', word: 'Custom', cls: 'is-partial' };
    return { state: 'idle', color: 'var(--ink-faint)', word: 'Off', cls: 'is-off' };
  }
  /** kind & capability badges for one mod card */
  function modBadges(m, isTemplate) {
    const wrap = h('div', 'mod-badges');
    const tools = m.tools || [], hooks = m.hooks || [], resources = m.resources || [];
    if (m.lifecycle_only || (!tools.length && hooks.length)) {
      wrap.append(h('span', 'mod-badge is-lifecycle', 'Request Lifecycle'), h('span', 'mod-badge is-subtle', 'Hooks-only'));
    } else if (m.kind === 'mcp' && resources.length) {
      wrap.append(h('span', 'mod-badge is-mcp', 'MCP App'));
    } else if (m.kind === 'mcp') {
      wrap.append(h('span', 'mod-badge is-mcp', 'MCP Server'));
    } else if (m.kind === 'door') {
      wrap.append(h('span', 'mod-badge is-door', 'Door Tools'));
    } else if (m.kind) {
      wrap.append(h('span', 'mod-badge', m.kind));
    }
    if (m.external) wrap.append(h('span', 'mod-badge is-external', 'External'));
    const ext = m.runtime ? m : S.catalogEntry(m);
    if (ext && RUNTIME_BADGE[ext.runtime]) wrap.append(h('span', 'mod-badge is-subtle', RUNTIME_BADGE[ext.runtime]));
    if (isTemplate) wrap.append(h('span', 'mod-badge is-template', 'Starter Template'));
    if (tools.length) wrap.append(h('span', 'mod-badge is-subtle', Deck.count(tools.length, 'tool')));
    if (hooks.length) wrap.append(h('span', 'mod-badge is-subtle', Deck.count(hooks.length, 'hook')));
    hooks.forEach(hk => wrap.append(h('span', 'mod-badge is-hook', hk.moment)));
    return wrap;
  }
  /* One catalog (GET /api/mods, Jan 2, 2027): every extension Splice has is on this one page. The modes keep their
     cards and switches; a TypeScript mod, a project's archive and a capability each get a card that says what it is,
     how it runs, where it is declared and how it is switched. Nothing here is switched from this page. */
  const RUNTIME_BADGE = { ts: 'Bun process', builtin: 'Built in', jar: 'JAR', http: 'HTTP worker', mcp: 'MCP tool' };
  const EXT_SECTIONS = [
    { id: 'project-mods', title: 'Project Mods', sub: "JAR archives in a trusted project's mods folder · offered to that project's sessions only",
      has: e => e.extension === 'mode', on: e => S.isModeOn(e), word: 'on' },
    { id: 'typescript', title: 'TypeScript Mods', sub: 'Folders with a manifest, each in its own Bun process · added with splice mod install or dropped into a mods folder',
      has: e => e.extension === 'mod', on: e => !!e.enabled, word: 'enabled' },
    { id: 'capabilities', title: 'Capabilities', sub: 'Workers splice.toml declares · called by a rule around a turn, or offered to the model as a tool',
      has: e => e.extension === 'capability', on: e => !!e.enabled, word: 'on' },
  ];
  const toolNames = e => (e.tools || []).map(t => (typeof t === 'string' ? t : t.offered_as || t.name));
  /** a mode lists its hooks; a mod's manifest holds one object, by event */
  const hookNames = e => (Array.isArray(e.hooks) ? e.hooks.map(hk => hk.moment) : Object.keys(e.hooks || {}));
  /** a mod's settings in words: each by name, a secret said to be one */
  const settingNames = e => Object.entries(e.config || {}).map(([k, s]) => (s.type === 'secret' ? k + ' (secret)' : k));
  const extName = e => (e.extension === 'mode' ? S.modeDisplayName(e) : e.name);
  /** what of a catalog entry this page shows: the glass is drawn again only when one of these changes */
  const extDigest = e => e && [e.id, e.runtime, e.runs, e.declared && e.declared.text, e.enabled, e.state, e.why, e.lastError, e.version, e.heads, e.on, e.callers, e.missing];
  const extMatches = (e, q) => {
    if (!q) return true;
    const hay = [extName(e), e.name, e.description, e.summary, e.extension, e.kind, e.runs, RUNTIME_BADGE[e.runtime], e.declared && e.declared.text, e.project,
      ...(e.tools || []).flatMap(t => (typeof t === 'string' ? [t] : [t.name, t.offered_as, t.description])),
      ...hookNames(e)].filter(Boolean).join(' ').toLowerCase();
    return hay.includes(q);
  };
  /** status lamp, word and CSS modifier for a card this page does not switch */
  function extStatus(e) {
    const on = { state: 'ready', color: 'var(--verdigris)', cls: 'is-on' }, off = { state: 'idle', color: 'var(--ink-faint)', cls: 'is-off' };
    if (e.extension === 'mode') return modStatus(e, S.modeBlockedReason(e));
    if (e.extension === 'capability') return e.enabled ? { ...on, word: 'On' } : { ...off, word: 'Off' };
    if (e.failed) return { state: 'limit', color: 'var(--vermilion)', word: 'Failed', cls: 'is-blocked' };
    if (!e.enabled) return { ...off, word: 'Disabled' };
    if (e.state === 'running' && e.missing?.length) return { state: 'next', color: 'var(--ormolu)', word: 'Needs a grant', cls: 'is-partial' };
    if (e.state === 'running') return { ...on, word: 'Running' };
    return { state: 'next', color: 'var(--ormolu)', word: e.state ? e.state[0].toUpperCase() + e.state.slice(1) : 'Enabled', cls: 'is-partial' };
  }
  function extBadges(e) {
    if (e.extension === 'mode') { const wrap = modBadges(e, false); wrap.append(h('span', 'mod-badge is-external', 'Project')); return wrap; }
    const wrap = h('div', 'mod-badges');
    wrap.append(h('span', 'mod-badge', e.extension === 'mod' ? 'TypeScript Mod' : 'Capability'));
    if (RUNTIME_BADGE[e.runtime]) wrap.append(h('span', 'mod-badge is-subtle', RUNTIME_BADGE[e.runtime]));
    if (e.project) wrap.append(h('span', 'mod-badge is-external', 'Project'));
    if (e.linked) wrap.append(h('span', 'mod-badge is-subtle', 'Linked'));
    if (e.version) wrap.append(h('span', 'mod-badge is-subtle', e.version));
    const tools = Array.isArray(e.tools) ? e.tools.length : e.tool ? 1 : 0;
    if (tools) wrap.append(h('span', 'mod-badge is-subtle', Deck.count(tools, 'tool')));
    return wrap;
  }
  /** a capability's worker in words: what it is and where */
  const workerWords = w => (!w ? '' : w.kind === 'http' ? w.url : w.kind === 'mcp' ? `${w.server} · ${w.tool}` : w.name || w.kind);
  const extSummary = e => (e.extension === 'mode' ? e.summary : e.extension === 'mod' ? e.description
    : [e.call === 'rule' ? 'Called by its rule' : e.call === 'agent' ? 'Offered to the model as a tool' : 'Called by its rule and offered to the model', workerWords(e.worker)].filter(Boolean).join(' · ')) || extName(e);
  /** the two facts every entry of the catalog says of itself, in the daemon's own words */
  function aboutFacts(e) {
    if (!e || (!e.runs && !(e.declared && e.declared.text))) return null;
    const dl = h('dl', 'mod-facts');
    if (e.runs) dl.append(h('dt', '', 'Runs as'), h('dd', '', e.runs));
    if (e.declared && e.declared.text) dl.append(h('dt', '', 'Declared in'), h('dd', 'mono', e.declared.text));
    return dl;
  }
  /** how a card this page does not switch is switched, and by whom */
  function extSwitchWords(e) {
    if (e.extension === 'capability') return { words: `Switched in splice.toml: heads in [${(e.declared && e.declared.table) || 'capabilities.' + e.name}] names the providers it is on for.` };
    if (e.extension === 'mode') return { words: `Offered to sessions of ${e.project} only, while Claude Code trusts that folder.` };
    const where = e.declared && e.declared.where;
    if (where === 'project') return { words: `Served to sessions of ${e.project} only, while its folder is there and Claude Code trusts the project.` };
    if (where === 'mods-folder') return { words: 'Runs while its folder is in the mods folder. Move the folder out to stop it.' };
    return { words: 'Switched in a terminal:', command: `splice mod ${e.enabled ? 'disable' : 'enable'} ${e.name}` };
  }
  /** one collapsible card for a catalog entry this page does not switch */
  function extCard(e, onToggle) {
    const st = extStatus(e), name = extName(e), blocked = e.extension === 'mod' && e.failed ? (e.why || 'It is not running') : null;
    const { card, toggle, body } = cardShell({ key: e.id, name, st, badges: extBadges(e), preview: blocked || extSummary(e), blocked, onToggle });
    card.dataset.extCard = e.id;
    toggle.dataset.extToggle = e.id;
    const info = h('div', 'mod-info');
    info.append(h('p', 'mod-summary', extSummary(e)));
    if (blocked) info.append(h('div', 'mod-callout', blocked));
    const facts = aboutFacts(e) || h('dl', 'mod-facts');
    const fact = (k, v) => { if (v != null && v !== '') facts.append(h('dt', '', k), h('dd', 'mono', String(v))); };
    if (e.extension === 'capability') {
      fact('On for', (e.heads || []).join(', ') || 'No provider');
      fact('Worker', [e.worker && e.worker.kind, workerWords(e.worker)].filter(Boolean).join(' · '));
      fact('Tool', e.tool);
      fact('Result', [e.place, e.may].filter(Boolean).join(' · '));
      fact('Time limit', e.timeout_s == null ? null : e.timeout_s + ' s');
      fact('On failure', e.on_failure);
    } else if (e.extension === 'mod') {
      fact('Why', e.failed ? null : e.why);
      const spliceTools = (e.tools || []).filter(t => t.answered_by === 'splice').map(t => t.name);
      fact('Tools', toolNames(e).filter(t => !spliceTools.includes(t)).join(', '));
      fact('Splice tools', spliceTools.length ? spliceTools.join(', ') + ' · not run by this version' : '');
      fact('Hook settings', hookNames(e).length ? hookNames(e).join(', ') + ' · not applied by this version' : '');
      fact('Settings', settingNames(e).length ? settingNames(e).join(', ') + ' · not read by this version' : '');
      fact('Granted', (e.granted || []).join(', '));
      fact('Pages', (e.pages || []).map(p => p.title || p.name).join(', '));
      fact('Commands', (e.commands || []).map(c => '/' + c.name).join(', '));
      fact('Last error', e.lastError);
    } else {
      fact('Tools', toolNames(e).join(', '));
      fact('Hooks', hookNames(e).join(', '));
    }
    if (facts.childElementCount) info.append(facts);
    for (const need of e.missing || []) {
      const offer = h('div', 'mod-callout', need.text + ' To grant it, run in a terminal:');
      offer.dataset.missing = need.capability;
      offer.append(h('code', 'mod-switch-cmd', need.command));
      info.append(offer);
    }
    const controls = h('div', 'mod-controls');
    const how = extSwitchWords(e), said = h('div', 'small mod-switch-words', how.words);
    if (how.command) said.append(h('code', 'mod-switch-cmd', how.command));
    controls.append(h('div', 'eyebrow', 'Switch'), said);
    body.append(info, controls);
    return card;
  }
  /** the other kinds after applying modsQuery, by section */
  function visibleExtensions() {
    const q = modsQuery.trim().toLowerCase();
    const list = S.otherExtensions();
    return EXT_SECTIONS.map(sec => ({ sec, all: list.filter(sec.has), shown: list.filter(e => sec.has(e) && extMatches(e, q)) })).filter(x => x.all.length);
  }
  /** every card the modal shows now, by the key its fold is kept under */
  const shownKeys = () => { const { real, templates } = visibleMods(); return [...real, ...templates].map(m => m.name).concat(visibleExtensions().flatMap(x => x.shown.map(e => e.id))); };
  /** whether the mod [m], as splice holds it now, is on in every session: true, false, or null when only in some */
  const inEverySession = m => {
    const now = (S.modes || []).find(x => x.name === m.name) || m;
    return S.isModeFullyOn(now) ? true : !S.isModeOn(now) ? false : null;
  };
  /** the switch for every session of a mod with on_for: Default (splice.toml says nothing), On or Off, and a line on
   *  what Claude Desktop and claude in a terminal get now and what the default is */
  function modeEvery(m, displayName, blocked) {
    const box = h('div', 'mod-ctrl-block'); box.dataset.item = 'mode:' + m.name + ':every';
    const line = h('div', 'lr-cmd mod-scope-line'); line.dataset.mode = m.name; line.dataset.every = ''; line.dataset.item = 'mode:' + m.name + ':every-switch';
    const sv = Deck.saveState({ rest: () => '' });
    const t = told.get(line.dataset.item);
    if (t && Date.now() - t.at < Deck.px('--dur') * 8) sv.set(t.state, t.word);
    const held = x => (x.on && x.on.from === 'splice.toml' ? x.on.value : null);
    const opts = [{ v: null, label: 'Default' }, { v: true, label: 'On' }, { v: false, label: 'Off' }];
    const pick = v => commit(line, sv, () => S.setModeEvery(m.name, v), () => c.set(held((S.modes || []).find(x => x.name === m.name) || m)))
      .then(res => { if (res.state !== 'refused') reopen(true); });
    let c; c = Deck.choice(opts, held(m), pick, { label: displayName + ' in every session' });
    if (blocked) c.querySelectorAll('button').forEach(b => { b.disabled = true; });
    const right = h('span', 'lr-acts'); right.append(sv);
    line.append(h('span', 'mod-scope-lbl', 'Every session'), c, right);
    const callers = m.callers || {};
    const dflt = (m.on_for || []).map(x => MODE_ONLY_FOR[x] || x).join(', ');
    const now = h('div', 'faint small lr-now');
    now.textContent = `Now ${onOff(callers.desktop)} in Claude Desktop, ${onOff(callers.door)} in claude in a terminal. Default: on in ${dflt} only. Claude Desktop takes a change when it is reopened.`;
    box.append(line, now);
    return box;
  }
  /** all-sessions switch for a standard mod (without on_for): turns every offerable provider on/off together */
  function modeAllSessions(m, displayName, blocked) {
    const box = h('div', 'mod-ctrl-block'); box.dataset.item = 'mode:' + m.name + ':all';
    const line = h('div', 'lr-cmd mod-scope-line'); line.dataset.mode = m.name; line.dataset.allSessions = ''; line.dataset.item = 'mode:' + m.name + ':all-switch';
    const sv = Deck.saveState({ rest: () => '' });
    const t = told.get(line.dataset.item);
    if (t && Date.now() - t.at < Deck.px('--dur') * 8) sv.set(t.state, t.word);
    const opts = [{ v: false, label: 'Off' }, { v: true, label: 'On' }];
    const pick = v => commit(line, sv, () => S.setModeEvery(m.name, v, true), () => c.set(inEverySession(m)))
      .then(res => { if (res.state !== 'refused') reopen(true); });
    let c; c = Deck.choice(opts, inEverySession(m), pick, { label: displayName + ' in all sessions' });
    if (blocked) c.querySelectorAll('button').forEach(b => { b.disabled = true; });
    const right = h('span', 'lr-acts'); right.append(sv);
    line.append(h('span', 'mod-scope-lbl', 'All sessions'), c, right);
    box.append(line);
    return box;
  }
  /** quick All-sessions On/Off toggle in the collapsed mod header row */
  function modQuickToggle(m, displayName, blocked) {
    const wrap = h('div', 'mod-quick');
    wrap.dataset.modQuick = m.name;
    wrap.addEventListener('click', e => e.stopPropagation());
    const sv = Deck.saveState({ rest: () => '' });
    const partly = (m.on_for || []).length > 0;
    let c;
    c = Deck.choice(
      [{ v: false, label: 'Off' }, { v: true, label: 'On' }],
      inEverySession(m),
      v => commit(wrap, sv, () => S.setModeEvery(m.name, v, !partly), () => c.set(inEverySession(m)))
        .then(res => { if (res.state !== 'refused') reopen(true); }),
      { label: `Quick toggle ${displayName}` },
    );
    if (blocked) c.querySelectorAll('button').forEach(b => { b.disabled = true; });
    wrap.append(c);
    return wrap;
  }
  /** a card's header and its folding body, as every card of the modal has them: lamp, name, badges, a one-line preview,
   *  the state word and the chevron. [key] is what its fold is kept under; [quick] sits before the state word. */
  function cardShell({ key, name, st, badges, preview, blocked, cls = '', quick, onToggle }) {
    const isOpen = modsExpanded.has(key);
    const card = h('article', 'mod-card' + (isOpen ? ' is-expanded' : '') + (blocked ? ' is-blocked' : '') + cls);
    const hd = h('div', 'mod-card-hd');
    const toggle = h('button', 'mod-toggle');
    toggle.type = 'button';
    toggle.setAttribute('aria-expanded', String(isOpen));
    const id = h('div', 'mod-card-id');
    const titleRow = h('div', 'mod-title-row');
    titleRow.append(Deck.lamp(st.state, st.color), h('h3', 'mod-name', name));
    id.append(titleRow, badges);
    toggle.append(id, h('div', 'mod-preview' + (blocked ? ' is-blocked' : ''), preview));

    const hdRight = h('div', 'mod-hd-right');
    const pill = h('span', 'mod-state ' + st.cls, st.word);
    const chev = h('button', 'mod-chev');
    chev.type = 'button';
    chev.setAttribute('aria-label', isOpen ? `Collapse ${name}` : `Expand ${name}`);
    chev.setAttribute('aria-expanded', String(isOpen));
    chev.innerHTML = MOD_CHEV;

    const body = h('div', 'mod-card-body');
    body.hidden = !isOpen;
    const flip = () => {
      const next = !modsExpanded.has(key);
      if (next) modsExpanded.add(key); else modsExpanded.delete(key);
      card.classList.toggle('is-expanded', next);
      body.hidden = !next;
      toggle.setAttribute('aria-expanded', String(next));
      chev.setAttribute('aria-expanded', String(next));
      chev.setAttribute('aria-label', next ? `Collapse ${name}` : `Expand ${name}`);
      if (onToggle) onToggle();
    };
    toggle.addEventListener('click', flip);
    chev.addEventListener('click', flip);

    if (quick) hdRight.append(quick);
    hdRight.append(pill, chev);
    hd.append(toggle, hdRight);
    card.append(hd, body);
    return { card, toggle, body };
  }
  /** one collapsible card for a single Splice Mod */
  function modCard(m, isTemplate, onToggle) {
    const displayName = S.modeDisplayName(m);
    const blocked = S.modeBlockedReason(m);
    const stInfo = modStatus(m, blocked);
    const { card, toggle, body } = cardShell({
      key: m.name, name: displayName, st: stInfo, badges: modBadges(m, isTemplate), preview: blocked || m.summary || displayName, blocked,
      cls: isTemplate ? ' is-template' : '', quick: modQuickToggle(m, displayName, blocked), onToggle,
    });
    card.dataset.modCard = m.name;
    toggle.dataset.modToggle = m.name;
    // the switch is saved; the Claude Desktop folders named here still hold the list from before it
    if (m.not_published?.length) body.before(h('div', 'mod-callout', `Saved, but Claude Desktop was not updated: ${m.not_published.join('; ')}`));

    const info = h('div', 'mod-info');
    info.append(h('p', 'mod-summary', m.summary || displayName));
    const metaParts = [MODE_KIND[m.kind] || m.kind, ...(m.callers_off || []).map(c => MODE_LEFT_OUT[c])].filter(Boolean);
    if (metaParts.length) info.append(h('div', 'mod-meta faint small', metaParts.join(' · ')));
    if (blocked) info.append(h('div', 'mod-callout', blocked));
    const facts = aboutFacts(S.catalogEntry(m));
    if (facts) info.append(facts);

    const tools = m.tools || [], hooks = m.hooks || [];
    if (tools.length) {
      const sec = h('div', 'mod-detail-group');
      sec.append(h('div', 'eyebrow', `Tools · ${tools.length}`));
      const tlist = h('div', 'mod-tools');
      tools.forEach(t => {
        const d = h('div', 'mod-tool');
        d.append(h('code', 'mod-tool-id', t.offered_as || t.name), h('span', 'mod-tool-desc', t.description || t.name));
        tlist.append(d);
      });
      sec.append(tlist);
      info.append(sec);
    }
    if (hooks.length) {
      const sec = h('div', 'mod-detail-group');
      sec.append(h('div', 'eyebrow', `Lifecycle hooks · ${hooks.length}`));
      const hlist = h('div', 'mod-hooks');
      hooks.forEach(hk => {
        const w = typeof hk.worker === 'string' ? hk.worker : hk.worker && hk.worker.kind ? hk.worker.kind : 'in-process';
        const d = h('div', 'mod-hook');
        d.append(h('span', 'mod-hook-m', `Hook · ${hk.moment}`), h('b', 'mod-hook-meta', `${w} · ${hk.timeout_s}s · ${hk.on_failure}`));
        hlist.append(d);
      });
      sec.append(hlist);
      info.append(sec);
    }
    if (!tools.length && !hooks.length) info.append(h('div', 'faint small', 'No tools or hooks'));

    const controls = h('div', 'mod-controls');
    const partly = (m.on_for || []).length > 0;
    controls.append(partly ? modeEvery(m, displayName, blocked) : modeAllSessions(m, displayName, blocked));

    const headEntries = Object.entries(m.heads || {});
    if (headEntries.length) {
      const cmdBox = h('div', 'mod-cmds'); cmdBox.dataset.item = 'mode:' + m.name + ':cmds';
      cmdBox.append(h('div', 'eyebrow mod-cmds-hd', partly ? 'In the terminal, by provider' : 'By provider'));
      for (const [cmd, st] of headEntries) {
        const line = h('div', 'lr-cmd'), nm = h('span'), dot = h('i'); dot.style.setProperty('--pc', pc(cmd)); nm.append(dot, provName(cmd));
        line.dataset.mode = m.name; line.dataset.cmd = cmd; line.dataset.item = 'mode:' + m.name + ':' + cmd;
        if (st.from === 'never') {
          line.append(nm, h('span', 'faint small', 'Never offered on this provider'), h('span'));
        } else if (blocked) {
          line.append(nm, h('span', 'faint small', 'Unavailable'), h('span'));
        } else {
          const sv = Deck.saveState({ rest: () => (st.from === 'head' ? 'Override' : '') });
          const prev = told.get(line.dataset.item);
          if (prev && Date.now() - prev.at < Deck.px('--dur') * 8) sv.set(prev.state, prev.word);
          const held = () => { const now = ((S.modes || []).find(x => x.name === m.name) || m).heads[cmd]; return !!(now && now.on); };
          let c; c = Deck.choice(
            [{ v: true, label: 'On' }, { v: false, label: 'Off' }],
            !!st.on,
            v => commit(line, sv, () => S.setMode(m.name, cmd, v), () => c.set(held())).then(res => { if (res.state !== 'refused') reopen(true); }),
            { label: displayName + ' on ' + provName(cmd) },
          );
          const right = h('span', 'lr-acts'); right.append(sv);
          line.append(nm, c, right);
        }
        cmdBox.append(line);
      }
      controls.append(cmdBox);
    }

    body.append(info, controls);
    return card;
  }
  /** visible mods after applying modsQuery */
  function visibleMods() {
    const list = S.modes || [];
    const q = modsQuery.trim().toLowerCase();
    const byName = (a, b) => S.modeDisplayName(a).localeCompare(S.modeDisplayName(b));
    return {
      real: list.filter(m => !S.isTemplateMode(m) && modMatches(m, q)).sort(byName),
      templates: list.filter(m => S.isTemplateMode(m) && modMatches(m, q)).sort(byName),
    };
  }
  /** render the scrollable mod groups inside [bodyEl], filtered by modsQuery */
  function paintModsBody(bodyEl, syncExpandBtn) {
    bodyEl.replaceChildren();
    const blocked = SP.off.filter(p => /^(mods|modes)\./.test(p.part));
    bodyEl.append(...blocked.map(SP.offRow));
    const list = S.modes;
    const others = visibleExtensions();
    if (!list && !others.length) { bodyEl.append(h('div', 'mods-empty faint', 'Not read')); return; }
    if (!(list || []).length && !others.length) {
      if (!blocked.length) bodyEl.append(h('div', 'mods-empty faint', 'This Splice carries no mods'));
      return;
    }
    const { real, templates } = visibleMods();
    if (!real.length && !templates.length && !others.some(x => x.shown.length)) {
      bodyEl.append(h('div', 'mods-empty faint', `No Splice Mods match "${modsQuery.trim()}"`));
      if (syncExpandBtn) syncExpandBtn();
      return;
    }
    if (real.length) {
      const sec = h('section', 'mods-sec'); sec.dataset.section = 'real';
      const shd = h('div', 'mods-sec-hd');
      const onCount = real.filter(m => S.isModeOn(m)).length;
      const left = h('div');
      left.append(h('div', 'eyebrow', 'Splice Mods'), h('p', 'mods-sec-sub', 'Active capabilities Splice adds to sessions'));
      shd.append(left, h('span', 'mods-count mono small', `${onCount} of ${real.length} on`));
      sec.append(shd);
      const grid = h('div', 'mods-list');
      real.forEach(m => grid.append(modCard(m, false, syncExpandBtn)));
      sec.append(grid);
      bodyEl.append(sec);
    }
    if (templates.length) {
      const sec = h('section', 'mods-sec is-templates'); sec.dataset.section = 'templates';
      const shd = h('div', 'mods-sec-hd');
      const left = h('div');
      left.append(h('div', 'eyebrow', 'Starter Templates'), h('p', 'mods-sec-sub', 'Developer scaffolding and copyable examples · skipped by Enable all'));
      shd.append(left, h('span', 'mods-count mono small', Deck.count(templates.length, 'template')));
      sec.append(shd);
      const grid = h('div', 'mods-list');
      templates.forEach(m => grid.append(modCard(m, true, syncExpandBtn)));
      sec.append(grid);
      bodyEl.append(sec);
    }
    // one catalog: the kinds this page does not switch, each in a section of its own
    for (const { sec: kind, all, shown } of others) {
      if (!shown.length) continue;
      const sec = h('section', 'mods-sec is-others'); sec.dataset.section = kind.id;
      const shd = h('div', 'mods-sec-hd');
      const left = h('div');
      left.append(h('div', 'eyebrow', kind.title), h('p', 'mods-sec-sub', kind.sub));
      shd.append(left, h('span', 'mods-count mono small', `${all.filter(kind.on).length} of ${all.length} ${kind.word}`));
      sec.append(shd);
      const grid = h('div', 'mods-list');
      shown.forEach(e => grid.append(extCard(e, syncExpandBtn)));
      sec.append(grid);
      bodyEl.append(sec);
    }
    if (syncExpandBtn) syncExpandBtn();
  }
  /** render the full Splice Mods modal: sticky header, Enable-all master bar, and collapsible mod cards */
  function paintModsModal() {
    const list = S.modes;
    const real = list ? list.filter(m => !S.isTemplateMode(m)) : [];
    const templates = list ? list.filter(m => S.isTemplateMode(m)) : [];
    const realOn = real.filter(m => S.isModeOn(m)).length;

    modsModal.replaceChildren();

    const hd = h('header', 'mods-hd');
    const hdLeft = h('div', 'mods-hd-l');
    const title = h('h2', '', NAME.modes); title.id = 'modsModalTitle';
    // with other kinds listed, the figure says what it counts: the mods this window switches
    const others = S.otherExtensions().length;
    const subText = !list && !others ? 'Not read'
      : !(list || []).length && !others ? 'No mods loaded'
        : [(list || []).length ? `${realOn} of ${real.length} ${others ? NAME.modes + ' ' : ''}on` : '',
          templates.length ? Deck.count(templates.length, 'starter template') : '', others ? Deck.count(others, 'other extension') : ''].filter(Boolean).join(' · ');
    hdLeft.append(title, h('div', 'mods-hd-sub faint small mono', subText));

    const hdRight = h('div', 'mods-hd-r');
    const bodyEl = h('div', 'mods-body');
    let expandBtn = null;
    const syncExpandBtn = () => {
      if (!expandBtn) return;
      const shown = shownKeys();
      const allOpen = shown.length > 0 && shown.every(k => modsExpanded.has(k));
      expandBtn.textContent = allOpen ? 'Collapse all' : 'Expand all';
      expandBtn.disabled = !shown.length;
    };
    if ((list && list.length) || others) {
      const search = h('input', 'lr-in mods-search');
      search.type = 'search';
      search.placeholder = 'Filter mods, tools, or hooks';
      search.setAttribute('aria-label', 'Filter Splice Mods');
      search.value = modsQuery;
      search.addEventListener('input', () => { modsQuery = search.value; paintModsBody(bodyEl, syncExpandBtn); });
      search.addEventListener('keydown', e => { if (e.key !== 'Escape') e.stopPropagation(); });
      expandBtn = h('button', 'btn quiet press mods-expand-all', 'Expand all');
      expandBtn.type = 'button';
      expandBtn.addEventListener('click', () => {
        const shown = shownKeys();
        const allOpen = shown.length > 0 && shown.every(k => modsExpanded.has(k));
        shown.forEach(k => { if (allOpen) modsExpanded.delete(k); else modsExpanded.add(k); });
        paintModsBody(bodyEl, syncExpandBtn);
      });
      hdRight.append(search, expandBtn);
    }
    const closeBtn = Deck.iconBtn('close', 'Close');
    closeBtn.addEventListener('click', () => closeModsModal());
    hdRight.append(closeBtn);
    hd.append(hdLeft, hdRight);
    modsModal.append(hd);

    if (real.length) {
      const eligible = real.filter(m => !S.modeBlockedReason(m));
      const blockedCount = real.length - eligible.length;
      const allOn = eligible.length > 0 && eligible.every(m => S.isModeFullyOn(m));
      const allOff = eligible.length > 0 && eligible.every(m => !S.isModeOn(m));
      const masterVal = allOn ? true : allOff ? false : null;

      const master = h('div', 'mods-master'); master.dataset.item = 'mods:all';
      const mInfo = h('div', 'mods-master-info');
      const mTitle = h('div', 'mods-master-title', 'Enable all Splice Mods');
      const subParts = [
        eligible.length ? `Switch all ${Deck.count(eligible.length, 'real mod')} on or off at once` : 'No eligible real mods to toggle',
        templates.length ? 'skips Starter Templates' : '',
        blockedCount ? `${blockedCount} blocked` : '',
      ].filter(Boolean);
      mInfo.append(mTitle, h('div', 'faint small', subParts.join(' · ')));

      const mCtl = h('div', 'mods-master-ctl');
      const mSv = Deck.saveState({ rest: () => (allOn ? 'All on' : allOff ? 'All off' : `${realOn} of ${real.length} on`) });
      const prev = told.get('mods:all');
      if (prev && Date.now() - prev.at < Deck.px('--dur') * 8) mSv.set(prev.state, prev.word);
      const runMaster = v => {
        modsMasterError = null;
        const buttons = [...modsModal.querySelectorAll('.seg-o')].filter(b => !b.disabled);
        buttons.forEach(b => { b.disabled = true; });
        return commit(master, mSv, () => S.setAllRealModes(v), () => c.set(masterVal)).then(res => {
          if (res.state === 'refused') modsMasterError = res.why || 'Not saved';
          reopen(true);
          return res;
        });
      };
      let c; c = Deck.choice([{ v: false, label: 'Off' }, { v: true, label: 'On' }], masterVal, runMaster, { label: 'Enable all Splice Mods' });
      if (!eligible.length) c.querySelectorAll('button').forEach(b => { b.disabled = true; });
      mCtl.append(c, mSv);
      master.append(mInfo, mCtl);
      if (modsMasterError) master.append(h('div', 'lr-why', modsMasterError));
      modsModal.append(master);
    }

    paintModsBody(bodyEl, syncExpandBtn);
    modsModal.append(bodyEl);
  }

  function lensFor(part, body) {
    if (part === 'internals') return internalsLens(body);
    if (part === 'desktop') return DP.lens(body, { commit, reopen: () => reopen(true) });
    if (part === 'harnesses') return DH.lens(body, { commit, reopen: () => reopen(true) });
    PARTS[part].map(S.item).filter(i => i && !i.adv).forEach(i => body.append(...render(i, 'main')));
  }
  function internalsLens(body) {
    for (const sec of S.deck) {
      const items = sec.items.filter(i => i.adv || (i.rows || []).some(r => r.adv));
      const rows = items.flatMap(i => render(i, i.adv ? 'all' : 'rare'));
      if (rows.length) body.append(h('div', 'eyebrow lr-sec', sec.title), ...rows);
    }
  }
  const keepRow = (mode, r) => mode === 'all' || (mode === 'rare' ? !!r.adv : !r.adv);

  /** one row: name (and a short line), the state at its end (at rest, where its value comes from), the control under it */
  function row(id, name, sub, key, cmd) {
    const r = h('div', 'lr'); r.dataset.item = id;
    const nm = h('div', 'lr-nm', name); if (sub) nm.append(h('small', '', sub));
    const sv = Deck.saveState({ rest: () => (key ? S.sourceWord(key, cmd) : '') });
    if (key && S.knob(key)?.envName && !(cmd && cmd in S.knob(key).own)) {
      sv.classList.add('lr-sub');
      sv.style.maxWidth = 'none';
    }
    if (cmd) r.dataset.feedback = id + ':' + cmd;
    const t = told.get(r.dataset.feedback || id);
    if (t && Date.now() - t.at < Deck.px('--dur') * 8) sv.set(t.state, t.word);
    else if (key) { const k = S.knob(key); const prov = cmd && k?.sources[cmd] === 'provider' ? providerKey(cmd) : null; if (k && !k.editable) sv.set('idle', k.readOnlyWhy || 'Set in splice.toml'); else if (k && S.pending().some(c => c.key === key && ((c.cmd || null) === (cmd || null) || (prov && c.provider === prov)))) sv.set('restart'); }
    const ctl = h('div', 'lr-ctl');
    r.append(nm, sv, ctl);
    return { r, sv, ctl };
  }
  /** what a row last said splice answered, so a row drawn again (a read came in) keeps saying it until it settles */
  const told = new Map();
  /** run a save, say on the row what splice answered, put the control back where it refused */
  async function commit(r, sv, run, revert) {
    r.querySelector('.lr-why')?.remove();
    const snapshot = S.knobs;
    sv.set('saving'); busy++;
    let res;
    try { res = await run(); } finally { busy--; }
    sv.set(res.state, res.word);
    if (r.dataset.item && (res.state === 'applied' || res.state === 'saved')) told.set(r.dataset.feedback || r.dataset.item, { state: res.state, word: res.word, at: Date.now() });
    if (res.state === 'refused') { revert && revert(); r.append(h('div', 'lr-why', res.why || 'Not saved')); }
    draw();
    if (snapshot !== S.knobs && res.state !== 'refused') reopen();
    return res;
  }
  /** a picked value on its steps; a value that is not one of them is drawn as its own step, so the row reads what holds */
  const notch = (stops, v, on, marks) => {
    const list = v != null && !stops.some(s => s.v === v) && typeof v === 'number' && stops.every(s => typeof s.v === 'number' || s.v === 'off')
      ? [...stops, { v, label: String(v) }].sort((a, b) => (a.v === 'off' ? -1 : b.v === 'off' ? 1 : a.v === 0 ? 1 : b.v === 0 ? -1 : a.v - b.v)) : stops;
    return Deck.notch(list, v, on, { format: x => String(x), marks });
  };

  function render(item, mode = 'main') {
    const out = [];
    switch (item.kind) {
      case 'pick': case 'toggle': case 'steps': {
        if (!S.knob(item.key)) break;
        const opts = item.kind === 'toggle' ? [{ v: false, label: 'Off' }, { v: true, label: 'On' }] : item.options;
        const { r, sv, ctl } = row(item.id, item.label, item.hint, item.key);
        const make = (cmd, onSv, onRow) => {
          let c;
          const save = v => commit(onRow, onSv, () => S.save(item.key, v, cmd), () => c.set(S.valueOf(item.key, cmd)));
          c = item.kind === 'steps' ? notch(item.stops, S.valueOf(item.key, cmd), save) : Deck.choice(opts, S.valueOf(item.key, cmd), save);
          return c;
        };
        ctl.append(make(null, sv, r));
        (item.problems || []).forEach(p => r.append(h('div', 'lr-problem', p)));
        out.push(r);
        if (item.perCommand && S.knob(item.key).target !== null) out.push(perCommand(item, make));
        break;
      }
      case 'pair': {
        const parts = item.parts.filter(p => S.knob(p.key));
        if (!parts.length) break;
        const { r, sv, ctl } = row(item.id, item.label, null, parts[0].key);
        const build = (cmd, onSv, onRow) => {
          const wrap = h('div', 'lr-ctl');
          const cs = parts.map(p => {
            const box = h('div'); box.append(h('div', 'eyebrow', p.label));
            let c; c = Deck.choice(p.options, S.valueOf(p.key, cmd), v => commit(onRow, onSv, () => S.save(p.key, v, cmd), () => c.set(S.valueOf(p.key, cmd))).then(dim));
            box.append(c); wrap.append(box); return c;
          });
          const dim = () => { if (cs[1]) cs[0].classList.toggle('is-dim', cs[1].value() === 'off'); };
          dim(); return wrap;
        };
        const w = build(null, sv, r); ctl.replaceWith(w);
        out.push(r);
        if (parts.every(p => S.knob(p.key).target !== null)) out.push(perCommand({ ...item, key: parts[0].key, keys: parts.map(p => p.key) }, build));
        break;
      }
      case 'combo': {
        if (!item.keys.every(k => S.knob(k))) break;
        const { r, sv, ctl } = row(item.id, item.label, null, item.keys[1]);
        let c; c = notch(item.stops, S.comboValue(item.keys), v => commit(r, sv, () => S.saveCombo(item.keys, v), () => c.set(S.comboValue(item.keys))));
        ctl.append(c); out.push(r); break;
      }
      case 'timeline': {
        const longest = item.longest;
        if (mode === 'main') {
          const c0 = h('div', 'lr'), cs = h('div', 'lr-cons');
          cs.append(h('span', '', `This week: ${n0(item.silent)} stalled over ${F.dur(S.valueOf('streamIdleMs'))}${longest ? ` · longest ${F.exact(longest)}` : ''}`), h('span', '', `${n0(item.gaveUp)} gave up`));
          c0.append(cs); out.push(c0);
        }
        item.rows.filter(t => keepRow(mode, t) && S.knob(t.key)).forEach(t => {
          const { r, sv, ctl } = row(t.key, t.label, t.hint, t.key);
          const lo = t.stops[0].v, hi = t.stops[t.stops.length - 1].v;
          const marks = longest && longest >= lo && longest <= hi ? [{ at: longest, word: F.exact(longest), c: 'var(--ink)', show: true }] : [];
          let c; c = notch(t.stops, S.valueOf(t.key), v => commit(r, sv, () => S.save(t.key, v), () => c.set(S.valueOf(t.key))), marks);
          ctl.append(c); out.push(r);
        });
        break;
      }
      case 'perCommandLimit': {
        if (!S.knob(item.key)) break;
        const { r, sv, ctl } = row(item.id, 'Default limit', 'Providers without a custom limit', item.key);
        let c; c = notch(item.stops, S.valueOf(item.key), v => commit(r, sv, () => S.save(item.key, v), () => c.set(S.valueOf(item.key))));
        ctl.append(c); out.push(r);
        const own = Object.keys(S.knob(item.key).own);
        if (own.length) {
          const sub = h('div', 'lr'), list = h('div', 'kvs lr-sub');
          own.forEach(cmd => { const d = h('div'); d.append(h('span', '', provName(cmd)), h('b', '', String(S.knob(item.key).own[cmd] || 'No limit'))); list.append(d); });
          sub.append(h('div', 'lr-nm', 'Custom limits'), h('span'), list); out.push(sub);
        }
        break;
      }
      case 'stores': item.rows.filter(s => keepRow(mode, s) && (s.combo ? s.combo.keys.every(k => S.knob(k)) : S.knob(s.key || s.toggle))).forEach(s => out.push(storeRow(s))); break;
      case 'outlets': out.push(...outlets(item)); break;
      case 'share': {
        const { r, sv, ctl } = row(item.id, item.label);
        let c; c = Deck.choice(item.options, S.mcp.shared, v => commit(r, sv, () => S.setShare(v), () => c.set(S.mcp.shared)));
        ctl.append(c); out.push(r); break;
      }
      case 'mcpMove': out.push(...mcpMoveRows(item)); break;
      case 'mcpHarnesses': out.push(...mcpHarnessesRows(item)); break;
      case 'mcpImport': out.push(...mcpImportRows(item)); break;
      case 'folders': if (S.knob(item.key)) out.push(folders(item)); break;
      case 'list': {
        const { r, ctl } = row(item.id, `${item.label} · ${item.rows.length}`); r.querySelector('.sv').remove();
        const list = h('div', 'kvs fill'); item.rows.forEach(x => { const d = h('div'); d.append(h('span', '', x.name), h('b', '', x.value || '')); list.append(d); });
        if (!item.rows.length) list.append(h('div', 'faint', 'None'));
        ctl.append(list); out.push(r); break;
      }
      case 'info': {
        if (!item.rows.length) break;
        const { r, ctl } = row(item.id, item.label); r.querySelector('.sv').remove();
        const list = h('div', 'kvs fill'); item.rows.forEach(x => { const d = h('div'); d.append(h('span', '', x.label), h('b', '', x.value)); list.append(d); });
        ctl.append(list); out.push(r); break;
      }
      case 'version': out.push(versionRow(item)); break;
      case 'restart': out.push(...restartRows()); break;
      case 'otlp': if (S.knob(item.keys.endpoint)) out.push(...otlpRows(item)); break;
    }
    return out;
  }

  /* per command: a command's own value as a compact line under its setting, with Back to default; Add provider */
  function perCommand(item, make) {
    const keys = item.keys || [item.key];
    const box = h('div', 'lr'); box.dataset.item = item.id + ':cmds';
    const sub = h('div', 'lr-sub');
    const cmds = [...new Set(keys.flatMap(k => Object.keys(S.knob(k).own)))];
    const shared = S.knob(item.key).target === 'provider';
    const shown = new Set();
    cmds.forEach(cmd => {
      const provider = shared && providerKey(cmd);
      const ownKeys = keys.filter(k => cmd in S.knob(k).own);
      const inherited = provider && ownKeys.length > 0 && ownKeys.every(k => S.knob(k).sources[cmd] === 'provider');
      if (inherited && shown.has(provider)) return;
      if (inherited) shown.add(provider);
      const leadKey = ownKeys[0];
      const { r: line, sv, ctl } = row(item.id + ':' + cmd, inherited ? provider : provName(cmd),
        inherited ? 'Shared by its commands' : targetHint(leadKey, cmd), leadKey, cmd);
      const back = h('button', 'btn quiet press', 'Back to default'); back.type = 'button';
      back.addEventListener('click', () => commit(line, sv, async () => {
        let st = { state: 'applied' };
        for (const k of keys) if (cmd in S.knob(k).own) { const res = await S.save(k, null, cmd); if (res.state === 'refused') return res; if (res.state === 'restart') st = res; }
        return st;
      }).then(result => { if (result.state !== 'refused') reopen(true); }));
      ctl.append(make(cmd, sv, line), back);
      sub.append(line);
    });
    const available = S.commands.filter(c => {
      if (cmds.includes(c.key)) return false;
      const provider = shared && providerKey(c.key);
      if (!provider) return true;
      if (shown.has(provider)) return false;
      shown.add(provider);
      return true;
    });
    if (available.length) {
      const add = h('button', 'btn quiet press', S.knob(item.key).target === 'head' ? 'Add command' : 'Add provider');
      const sv = Deck.saveState();
      add.type = 'button';
      add.addEventListener('click', () => Deck.openMenu(add, available.map(c => ({
        label: shared && providerKey(c.key) || provName(c.key), sub: shared ? 'Shared by its commands' : targetHint(item.key, c.key),
        run: () => commit(box, sv, async () => {
          let st = { state: 'applied' };
          for (const k of keys) {
            const opts = item.parts ? item.parts.find(p => p.key === k)?.options : item.options;
            const current = S.valueOf(k);
            const seed = current != null ? current : (k === 'effort' ? 'high' : opts?.find(o => o.v != null)?.v);
            if (seed == null) continue;
            const result = await S.save(k, seed, c.key);
            if (result.state === 'refused') return result;
            if (result.state === 'restart') st = result;
          }
          return st;
        }).then(result => { if (result.state !== 'refused') reopen(); }),
      })), 'down'));
      const acts = h('div', 'lr-acts'); acts.append(add, sv); sub.append(acts);
    }
    box.append(sub); return box;
  }

  function gateLens(body, cmd) {
    const item = S.item('maxInflight');
    if (!S.knob('maxInflight')) { body.append(h('div', 'lr', unread)); return; }
    if (cmd === '*') {
      const list = h('div', 'kvs');
      gateRows().rest.forEach(r => { const d = h('div'); d.append(h('span', '', gateName(r.cmd)), h('b', '', `limit ${S.valueOf('maxInflight', r.cmd) || 'none'}`)); list.append(d); });
      body.append(list); return;
    }
    const { peak } = item.rows.find(r => r.cmd === cmd);
    const own = cmd in S.knob('maxInflight').own;
    const { r, sv, ctl } = row('maxInflight', item.label, targetHint(item.key, cmd) || (own ? 'Custom limit' : 'Default limit'), item.key, cmd);
    if (S.knob(item.key).target === null) {
      ctl.append(String(S.valueOf(item.key, cmd) || 'No limit'));
      body.append(r);
      return;
    }
    const cons = h('div', 'lr-cons');
    // the consequence, in this command's own figures: today's peak against the limit
    const say = lim => { cons.replaceChildren(h('span', '', lim ? `Limit ${lim}` : 'No limit'), h('span', '', peak == null ? 'Peak today: not read' : lim && lim < peak ? `Peak today: ${peak}, so ${peak - lim} would have queued` : `Peak today: ${peak}, within the limit`)); };
    let c; c = notch(item.stops, S.valueOf('maxInflight', cmd), v => { say(v); commit(r, sv, () => S.save('maxInflight', v, cmd), () => { c.set(S.valueOf('maxInflight', cmd)); say(S.valueOf('maxInflight', cmd)); }); }, peak == null ? [] : [{ at: peak || 1, word: `Peak ${peak}`, c: pc(cmd), show: true }]);
    ctl.append(c);
    if (own) { const b = h('button', 'btn quiet press', 'Back to default'); b.type = 'button'; b.addEventListener('click', () => commit(r, sv, () => S.save('maxInflight', null, cmd)).then(() => reopen(true))); ctl.append(b); }
    r.append(cons); say(S.valueOf('maxInflight', cmd));
    body.append(r);
    // the rest of the gate: the settings every command shares
    ['maxQueued', 'maxRequestBytes'].map(S.item).filter(Boolean).forEach(i => body.append(...render(i, 'main')));
  }

  function storeRow(s) {
    const key = s.key || s.toggle || s.combo.keys[1];
    const { r, sv, ctl } = row(s.id, s.label, s.size == null ? '' : F.bytes(s.size), key);
    let c;
    const cur = () => {
      if (s.follows && S.isDefault(key)) return null;
      return s.combo ? S.comboValue(s.combo.keys) : S.valueOf(key);
    };
    const save = v => (s.combo ? S.saveCombo(s.combo.keys, v) : s.key === 'historyRetentionDays' ? S.shortenHistory(v, null) : S.save(s.key || s.toggle, v));
    // a shorter keep asks first, saying what it deletes, and saves only on the yes; only the last value picked asks
    let picks = 0;
    const ask = async v => {
      const pick = ++picks;
      r.querySelector('.lr-ask')?.remove();
      const before = cur(), shorter = typeof v === 'number' && (before === 'forever' || before === 'off' || typeof before !== 'number' || v < before);
      busy++; // a read never draws the row again under a value whose answer is still on its way
      const d = s.asks && shorter ? await S.wouldDelete(s.key || s.combo.keys[1], v) : null;
      busy--;
      if (pick !== picks) return;
      if (!d || !d.bytes) return commit(r, sv, () => save(v), () => c.set(cur()));
      const a = h('div', 'lr-ask');
      a.append(h('span', '', `Deletes ${F.bytes(d.bytes)} · ${Deck.count(d.items, d.word.replace(/s$/, ''), d.word)}${d.estimated ? ', about' : ''}`));
      const del = h('button', 'btn primary press', 'Delete'), no = h('button', 'btn quiet press', 'Cancel'); del.type = no.type = 'button';
      del.addEventListener('click', () => {
        a.remove();
        if (s.key === 'historyRetentionDays') return commit(r, sv, () => S.shortenHistory(v, d.cutoff), () => c.set(cur()));
        commit(r, sv, () => save(v), () => c.set(cur())).then(() => S.read().then(() => { draw(); reopen(); }));
      });
      no.addEventListener('click', () => { a.remove(); c.set(cur()); });
      a.append(no, del); r.append(a);
    };
    if (s.follows) {
      const options = s.stops.slice();
      if (cur() != null && !options.some(o => o.v === cur())) options.push({ v: cur(), label: `${cur()} days` });
      c = Deck.choice(options, cur(), ask, { max: 0, empty: s.follows });
    } else if (s.toggle) {
      c = Deck.choice([{ v: false, label: 'Off' }, { v: true, label: 'On' }], cur(), ask);
    } else c = notch(s.stops, cur(), ask);
    ctl.append(c); return r;
  }

  function outlets(item) {
    const out = [];
    item.outlets.forEach(o => {
      const { r, sv, ctl } = row('alerts.' + o.id, o.label, o.readOnly ? o.source : '');
      if (o.readOnly) { sv.set('idle', o.value); ctl.remove(); }
      else if (o.kind === 'toggle') { let c; c = Deck.choice([{ v: false, label: 'Off' }, { v: true, label: 'On' }], !!S.alerts[o.id], v => commit(r, sv, () => S.setAlert(o.id, v), () => c.set(!!S.alerts[o.id]))); ctl.append(c); }
      else {
        const i = h('input', 'lr-in'); i.placeholder = 'https://'; i.value = S.alerts[o.id] || ''; i.spellcheck = false;
        const go = () => { if ((i.value.trim() || null) === (S.alerts[o.id] || null)) return; const before = S.alerts[o.id] || ''; commit(r, sv, () => S.setAlert(o.id, i.value.trim()), () => { i.value = before; }); };
        i.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); go(); } e.stopPropagation(); }); i.addEventListener('change', go); ctl.append(i);
      }
      out.push(r);
    });
    const { r, sv, ctl } = row('alerts.events', item.events.join(' · '));
    r.querySelector('.lr-nm').classList.add('faint');
    const t = h('button', 'btn press', item.action.label); t.type = 'button';
    t.addEventListener('click', () => commit(r, sv, () => S.testAlert()));
    ctl.append(t); out.push(r);
    return out;
  }

  function runMcpAction(btn, targetRow, targetSv, run) {
    if (btn.disabled) return;
    const enabled = [...ins.el.querySelectorAll('.btn')].filter(b => !b.disabled);
    enabled.forEach(b => { b.disabled = true; });
    commit(targetRow, targetSv, run).then(res => {
      if (res && res.state !== 'refused') reopen(true);
      else enabled.forEach(b => { b.disabled = false; });
    });
  }

  function mcpMoveRows(item) {
    if (!S.mcp.harnesses) return [];
    const { servers, open, held } = S.mcpToMove();
    if (!held && !servers.length) return [];
    const names = [...new Set(servers.map(x => x.source_label || x.source))];
    const what = servers.length ? `${Deck.count(servers.length, 'server')} from ${names.join(' and ')}`
      : open.length ? `${open.map(x => x.label || x.id).join(' and ')} still ${open.length > 1 ? 'start copies' : 'starts copies'} of their own` : '';
    const { r, sv, ctl } = row(item.id, item.label, what ? `${what} · changed files are backed up` : 'Every app here uses the servers in Splice');
    if (what) {
      const b = h('button', 'btn primary press', 'Move all to Splice'); b.type = 'button';
      b.addEventListener('click', () => runMcpAction(b, r, sv, () => S.moveMcp()));
      ctl.append(b);
    }
    return [r];
  }

  function mcpHarnessesRows(item) {
    const data = S.mcp.harnesses;
    if (!data || !Array.isArray(data.harnesses)) return [];
    const detectedIds = data.harnesses.filter(x => x.detected).map(x => x.id);
    const { r, sv, ctl } = row(item.id, item.label, 'Sync Splice MCP servers to each harness');
    const syncAll = h('button', 'btn quiet press', 'Sync all detected'); syncAll.type = 'button';
    syncAll.disabled = !detectedIds.length;
    syncAll.addEventListener('click', () => runMcpAction(syncAll, r, sv, () => S.syncMcp(detectedIds, false)));
    ctl.append(syncAll);
    const sub = h('div', 'lr-sub');
    data.harnesses.forEach(hr => {
      const line = h('div', 'lr-cmd');
      const lineId = `${item.id}:${hr.id}`;
      line.dataset.item = lineId;
      const nm = h('span');
      const lamp = Deck.lamp(hr.connected ? 'ready' : 'next', hr.connected ? 'var(--verdigris)' : 'var(--ink-faint)');
      nm.append(lamp, hr.label || hr.id);
      const statusText = hr.connected ? 'Connected' : hr.detected ? 'Detected' : 'Not detected';
      const rowSv = Deck.saveState({ rest: () => statusText });
      const prev = told.get(lineId);
      if (prev && Date.now() - prev.at < Deck.px('--dur') * 8) rowSv.set(prev.state, prev.word);
      const btn = h('button', 'btn quiet press', hr.connected ? 'Resync' : 'Sync'); btn.type = 'button';
      btn.addEventListener('click', () => runMcpAction(btn, line, rowSv, () => S.syncMcp([hr.id], false)));
      const right = h('span', 'lr-acts'); right.append(btn, rowSv);
      line.append(nm, h('span', 'faint small', hr.id), right);
      sub.append(line);
    });
    r.append(sub);
    return [r];
  }

  function mcpImportRows(item) {
    const data = S.mcp.harnesses;
    if (!data) return [];
    const active = Array.isArray(data.servers) ? data.servers : [];
    const avail = Array.isArray(data.available) ? data.available : [];
    const subText = `${Deck.count(active.length, 'server')} in Splice MCP · ${avail.length} available to import`;
    const { r, sv, ctl } = row(item.id, item.label, subText);
    if (avail.length) {
      const availNames = avail.map(s => s.name);
      const allBtn = h('button', 'btn quiet press', `Import all (${avail.length})`); allBtn.type = 'button';
      allBtn.addEventListener('click', () => runMcpAction(allBtn, r, sv, () => S.importMcp([], availNames)));
      ctl.append(allBtn);
      const list = h('div', 'kvs fill lr-sub');
      avail.forEach(srv => {
        const d = h('div');
        const btn = h('button', 'btn quiet press', 'Import'); btn.type = 'button';
        btn.addEventListener('click', () => runMcpAction(btn, r, sv, () => S.importMcp([], [srv.name])));
        d.append(h('span', '', `${srv.name} · ${srv.transport} · ${srv.source}`), btn);
        list.append(d);
      });
      r.append(list);
    } else {
      ctl.append(h('span', 'faint small', 'All detected MCP servers are in Splice MCP'));
    }
    if (active.length) {
      const list = h('div', 'kvs fill lr-sub');
      active.forEach(srv => {
        const d = h('div');
        d.append(h('span', '', srv.name), h('b', '', `${srv.transport} · ${srv.source}`));
        list.append(d);
      });
      r.append(list);
    }
    return [r];
  }

  function folders(item) {
    const { r, sv, ctl } = row(item.id, item.label, item.hint, item.key);
    const list = h('div', 'kvs fill');
    const paint = () => {
      list.replaceChildren();
      const fs = S.folders(item.key);
      if (!fs.length) list.append(h('div', 'faint', item.empty));
      fs.forEach(p => { const d = h('div'), rm = h('button', 'btn quiet press', 'Remove'); rm.type = 'button'; rm.addEventListener('click', () => commit(r, sv, () => S.removeFolder(item.key, p)).then(paint)); d.append(h('b', '', p), rm); list.append(d); });
    };
    paint();
    const add = h('button', 'btn quiet press', 'Add folder'); add.type = 'button';
    add.addEventListener('click', () => Deck.openMenu(add, item.candidates.filter(p => !S.folders(item.key).includes(p)).map(p => ({ label: p, sub: Deck.count(S.projectsUnder(p), 'project'), run: () => commit(r, sv, () => S.addFolder(item.key, p)).then(paint) })), 'down'));
    ctl.append(list, add); return r;
  }

  /** what restarts splice (Restart now, an upgrade, a rollback) asks first only when running requests would actually be
   *  cut (a daemon that hands over finishes answers on commands with hands_over = true without asking), or when splice
   *  does not say what is running */
  async function askIfRunning(r, word, go) {
    busy++; // a read never draws the row again under the question
    await S.readRunning();
    busy--;
    r.querySelector('.lr-ask')?.remove();
    const cut = S.running.cutRequests;
    if (cut === 0) { go(); return; }
    const b = (cls, w, f) => { const x = h('button', cls + ' press', w); x.type = 'button'; x.addEventListener('click', f); return x; };
    const a = h('div', 'lr-ask');
    a.append(h('span', '', cut == null ? 'Splice did not say what is running. Restarting may interrupt requests.' : `Restarting will interrupt ${Deck.count(cut, 'request')}.`), b('btn quiet', 'Cancel', () => a.remove()), b('btn primary', word, () => { a.remove(); go(); }));
    r.append(a);
    ins.el.scrollIntoView({ block: 'nearest' });
  }
  function upgradeSteps(run) {
    const out = (run && Array.isArray(run.output) ? run.output : []).join('\n');
    const waited = /waiting first for the compactions|waiting for \d+ compaction/i.test(out);
    const restarting = /starting the next daemon|restarting|daemon\s+restarted/i.test(out);
    const done = run && run.state === 'succeeded';
    const names = waited ? ['Checked', 'Waiting for compactions', 'Restarting', 'Serving'] : ['Checked', 'Restarting', 'Serving'];
    const active = done ? names.length : restarting ? names.indexOf('Restarting') : waited ? 1 : 0;
    const list = h('div', 'kvs fill lr-sub');
    names.forEach((label, i) => {
      const d = h('div');
      d.append(h('span', '', label), h('b', '', i < active ? 'Done' : i === active ? 'Running' : 'Pending'));
      list.append(d);
    });
    return list;
  }
  function runResult(run, retry) {
    const back = run.args.includes('--rollback'), lost = run.state === 'lost';
    const title = lost ? (back ? 'Rollback ended without an answer' : 'Upgrade ended without an answer')
      : (back ? 'Did not roll back' : 'Did not upgrade');
    const panel = h('div', 'lr-sub run-result span-all');
    panel.append(h('strong', '', title));
    const time = run.started_at_epoch_millis ? new Date(run.started_at_epoch_millis).toLocaleString() : '';
    panel.append(h('span', 'small faint', [time, S.version.installed && 'Now on ' + S.version.installed].filter(Boolean).join(' · ')));
    const output = run.output || [];
    const reason = run.said || output.slice(-5).join('\n');
    if (reason) panel.append(h('div', 'run-feedback', reason));
    const actions = {
      set_aside: back ? 'Set aside and roll back' : 'Set aside and upgrade',
      unchecked: 'Go on without the check',
      leave_out_broken: 'Restart without these parts',
    };
    const word = actions[run.choice] || 'Try again';
    const button = h('button', 'btn press', word);
    button.type = 'button';
    button.addEventListener('click', () => retry(word));
    panel.append(button);
    if (output.length) {
      const details = h('details', 'small');
      details.append(h('summary', '', 'Show output'), h('pre', 'run-feedback', output.join('\n')));
      panel.append(details);
    }
    return panel;
  }
  function versionRow(item) {
    const { r, sv, ctl } = row('version', item.label);
    const paint = () => {
      ctl.replaceChildren(h('span', 'vbig', S.version.installed || '—'));
      r.querySelectorAll('.lr-sub').forEach(x => x.remove());
      const run = h('span', 'faint small mono', `${n0(S.running.requests)} running`);
      const btn = (cls, word, go) => { const b = h('button', cls + ' press', word); b.type = 'button'; b.addEventListener('click', go); return b; };
      const askThen = (word, go) => askIfRunning(r, word, go);
      if (S.version.latest && S.version.latest !== S.version.installed) ctl.append(btn('btn', `Upgrade to ${S.version.latest}`, () => askThen('Upgrade', () => commit(r, sv, () => S.upgrade()))), run);
      else ctl.append(btn('btn quiet', 'Check', () => commit(r, sv, () => S.checkVersion()).then(paint)));
      if (S.version.previous) ctl.append(btn('btn quiet', `Rollback to ${S.version.previous}`, () => askThen('Rollback', () => commit(r, sv, () => S.goBack()))));
      const last = S.upgradeRun;
      if (last && (last.state === 'lost' || last.state === 'failed')) {
        r.append(runResult(last, word => askThen(word, () => commit(r, sv, () => S.runAgain(last)))));
      } else if (last && last.state) {
        r.append(upgradeSteps(last));
        if (last.said) r.append(h('div', 'lr-sub run-feedback span-all', last.said));
      }
    };
    paint(); return r;
  }

  function restartRows() {
    const out = [], pend = S.pending();
    const seamless = S.restartState.handsOver && S.running.cutRequests === 0;
    const hint = pend.length ? `${pend.length} waiting` : seamless ? 'Answers in progress finish' : '';
    const { r, sv, ctl } = row('restart', 'Restart', hint);
    pend.forEach(c => { const d = h('div', 'ch span-all'); d.append(h('span', '', labelOf(c.key) + (c.provider ? ` · Provider ${c.provider}` : c.cmd ? ` · ${provName(c.cmd)}` : '')), h('b', '', show(c.key, c.to)), h('span')); r.append(d); });
    const now = h('button', 'btn' + (pend.length ? ' primary' : '') + ' press', 'Restart now'), idle = h('button', 'btn quiet press', 'Restart when idle'); now.type = idle.type = 'button';
    const run = h('span', 'faint small mono', `${n0(S.running.requests)} running`);
    // the row keeps saying Back once splice answers again; what waited for the restart has gone from it
    const back = res => { if (res.state !== 'refused') r.querySelectorAll('.ch').forEach(x => x.remove()); };
    const restart = async (mode, leave = []) => {
      r.querySelector('.lr-ask')?.remove();
      const result = await commit(r, sv, () => S.restart(mode, leave));
      back(result);
      if (!result.losing?.length) return;
      const ask = h('div', 'lr-ask');
      const parts = result.losing.map(part => part.part);
      const no = h('button', 'btn quiet press', 'Cancel');
      const yes = h('button', 'btn primary press', 'Restart without ' + (parts.length === 1 ? parts[0] : 'these parts'));
      no.type = yes.type = 'button';
      no.addEventListener('click', () => { ask.remove(); r.querySelector('.lr-why')?.remove(); sv.set('idle'); });
      yes.addEventListener('click', () => restart(mode, parts));
      ask.append(...result.losing.map(part => h('span', '', part.part + ': ' + part.reason)), no, yes);
      r.append(ask);
      no.focus();
    };
    now.addEventListener('click', () => askIfRunning(r, 'Restart now', () => restart(S.restartState.handsOver ? 'default' : 'now')));
    idle.addEventListener('click', () => restart('wait'));
    ctl.append(now, idle, run); out.push(r);
    return out;
  }
  /** a setting's name, as the deck words it */
  function labelOf(key) {
    for (const sec of S.deck) for (const it of sec.items) {
      if (it.key === key) return it.label;
      const p = (it.parts || []).find(x => x.key === key); if (p) return `${it.label} · ${p.label}`;
      const rr = (it.rows || []).find(x => x.key === key || x.toggle === key || (x.combo && x.combo.keys.includes(key))); if (rr) return rr.label;
      if (it.keys && (Array.isArray(it.keys) ? it.keys : Object.values(it.keys)).includes(key)) return it.label;
    }
    return key;
  }
  /** a stored value as the words its control uses */
  function show(key, v) {
    if (v === null || v === undefined) return 'Default';
    if (typeof v === 'boolean') return v ? 'On' : 'Off';
    for (const sec of S.deck) for (const it of sec.items) {
      // only the choices of this very setting: another one's can hold the same value under another word
      const its = it.key === key || (it.kind === 'combo' && it.keys.includes(key));
      const pools = [its && it.options, its && it.stops, ...(it.parts || []).map(p => p.key === key && p.options), ...(it.rows || []).map(x => (x.key === key || (x.combo && x.combo.keys[1] === key)) && x.stops)];
      for (const pool of pools) { const o = (pool || []).find(x => x && x.v === v); if (o) return o.label; }
    }
    return typeof v === 'number' && v >= 1000 && key.endsWith('Ms') ? F.dur(v) : String(v);
  }

  function otlpRows(item) {
    const K = item.keys, out = [];
    { const { r, sv, ctl } = row('otlp', item.label, null, K.endpoint);
      const i = h('input', 'lr-in'); i.placeholder = item.placeholder; i.value = S.valueOf(K.endpoint) || ''; i.spellcheck = false;
      const go = () => { const v = i.value.trim(); if (v === (S.valueOf(K.endpoint) || '')) return; const before = S.valueOf(K.endpoint) || ''; commit(r, sv, () => S.save(K.endpoint, v), () => { i.value = before; }).then(() => reopen(true)); };
      i.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); go(); } e.stopPropagation(); }); i.addEventListener('change', go);
      ctl.append(i); out.push(r); }
    const on = !!S.valueOf(K.endpoint);
    if (S.knob(K.protocol)) { const { r, sv, ctl } = row('otlp.protocol', 'Protocol', null, K.protocol);
      let c; c = Deck.choice(item.protocols, S.valueOf(K.protocol), v => commit(r, sv, () => S.save(K.protocol, v), () => c.set(S.valueOf(K.protocol))));
      ctl.append(c); r.classList.toggle('is-dim', !on); out.push(r); }
    if (S.knob(K.signals)) { const { r, sv, ctl } = row('otlp.signals', 'Signals', null, K.signals);
      const cur = () => String(S.valueOf(K.signals) || '').split(',').filter(Boolean);
      item.signals.forEach(sg => { const box = h('div'); box.append(h('div', 'eyebrow', sg.label)); let c; c = Deck.choice([{ v: false, label: 'Off' }, { v: true, label: 'On' }], cur().includes(sg.v), v => { const set = new Set(cur()); v ? set.add(sg.v) : set.delete(sg.v); commit(r, sv, () => S.save(K.signals, [...set].join(',')), () => c.set(cur().includes(sg.v))); }); box.append(c); ctl.append(box); });
      r.classList.toggle('is-dim', !on); out.push(r); }
    if (S.knob(K.headers)) { const { r, sv } = row('otlp.headers', 'Headers'); sv.set('idle', S.valueOf(K.headers) && S.valueOf(K.headers) !== '{}' ? 'Set' : 'None'); r.querySelector('.lr-ctl').remove(); r.classList.toggle('is-dim', !on); out.push(r); }
    return out;
  }

  /* ---------- pressing a part ---------- */
  mc.addEventListener('click', e => {
    if (!S.deck.length) return;
    const g = e.target.closest('.gl'); if (g) { if (ins.open === g) ins.close(); else open('gates', g); return; }
    const p = e.target.closest('.pt'); if (!p || !p.dataset.part) return;
    if (p.dataset.part === 'modes') { if (modsOpen) closeModsModal(); else open('modes', p); return; }
    if (ins.open === p) ins.close(); else open(p.dataset.part, p);
  });

  /* ---------- "/" finds a setting, by its name, its words or its key ---------- */
  const find = Deck.glass('lens find', document.body), fin = h('input'), flist = h('div', 'find-list');
  fin.placeholder = 'Search'; fin.setAttribute('aria-label', 'Search settings'); find.append(fin, flist);
  let fOff = null, fSel = 0, fHits = [];
  const partOfItem = () => Object.fromEntries(Object.entries(PARTS).flatMap(([p, ids]) => ids.map(id => [id, p])));
  const itemOfKey = key => { for (const sec of S.deck) for (const it of sec.items) if (keysOf(it).includes(key)) return it; return null; };
  const ALSO = { timeout: ['upstreamTimeoutMs', 'firstByteTimeoutMs', 'streamIdleMs', 'mcpRequestTimeoutMs', 'requestReadTimeoutMs'], stuck: ['streamIdleMs', 'stallReanchorMs', 'upstreamTimeoutMs'], disk: ['historyRetentionDays', 'transcriptCopyDays', 'traceRetentionDays', 'activityRetentionDays'], quota: ['quotaPoll', 'usageWarnPct'], memory: ['materializationHeapBytes', 'mcpMaxServers'] };
  function paintFind() {
    const q = fin.value.trim().toLowerCase(), parts = partOfItem();
    const index = S.knobs.map(k => { const it = itemOfKey(k.key); return { k, it, part: rareKey(k.key) ? 'internals' : it ? parts[it.id] : null, label: labelOf(k.key) }; }).filter(x => x.part)
      .map(x => ({ ...x, words: [x.label, x.k.key, x.it.label].join(' ').toLowerCase() }));
    fHits = !q ? [] : index.filter(x => x.words.includes(q) || Object.entries(ALSO).some(([w, ks]) => w.startsWith(q) && ks.includes(x.k.key)))
      // settings that share one row read as one
      .filter((x, i, all) => all.findIndex(y => y.it === x.it && y.label === x.label) === i).slice(0, 12);
    fSel = Math.min(fSel, Math.max(0, fHits.length - 1));
    flist.replaceChildren(...fHits.map((x, i) => { const b = h('button', i === fSel ? 'is-on' : ''); b.type = 'button'; b.append(h('span', '', x.label), h('b', '', NAME[x.part])); b.addEventListener('click', () => go(x)); return b; }));
  }
  const go = x => { closeFind(); const rows = x.it.rows && x.it.kind === 'stores' ? (x.it.rows.find(r => keysOf({ rows: [r] }).includes(x.k.key)) || {}).id : x.it.kind === 'timeline' ? x.k.key : x.it.id; open(x.part, null, rows); };
  const closeFind = () => { if (find.hidden) return; fOff && fOff(); fOff = null; Deck.hide(find); };
  fin.addEventListener('input', () => { fSel = 0; paintFind(); });
  fin.addEventListener('keydown', e => {
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') { e.preventDefault(); fSel = Math.max(0, Math.min(fHits.length - 1, fSel + (e.key === 'ArrowDown' ? 1 : -1))); paintFind(); }
    if (e.key === 'Enter' && fHits[fSel]) { e.preventDefault(); go(fHits[fSel]); }
  });
  addEventListener('keydown', e => {
    if (e.key !== '/' || /INPUT|TEXTAREA/.test(document.activeElement.tagName)) return;
    e.preventDefault();
    if (modsOpen) { const s = modsModal.querySelector('.mods-search'); if (s) { s.focus(); return; } }
    ins.close(); closeModsModal(false); fin.value = ''; paintFind();
    Deck.show(find, [find.offsetWidth / 2, 0]); fOff = Deck.layer(find, closeFind); fin.focus();
  });

  /* ---------- clock and the reads ---------- */
  const clock = () => { $('#mcClock').textContent = Deck.clock(); };
  clock(); setInterval(clock, 30000);
  S.onWeek(() => { if (!busy) { draw(); reopen(); } });
  /* an address names a part to open (other pages' doors: #data, #projects), and only a part this page has */
  const HASH = { sessions: 'cc', data: 'storage', storage: 'storage', projects: 'projects', mcp: 'mcp', modes: 'modes', mods: 'modes', 'splice-mods': 'modes', desktop: 'desktop', 'desktop-policy': 'desktop', 'claude-code-desktop-policy': 'desktop', harnesses: 'harnesses', 'desktop-harnesses': 'harnesses', limits: 'limits', alerts: 'limits', version: 'splice', splice: 'splice', reasoning: 'reasoning', stalls: 'watch', gates: 'gates', advanced: 'internals' };
  let hashDone = false;
  const openFromHash = () => {
    if (hashDone) return; hashDone = true;
    const k = decodeURIComponent(location.hash.slice(1));
    if (Object.hasOwn(HASH, k)) open(HASH[k]);
  };
  document.addEventListener('click', event => {
    if (!event.target.closest('#configOff a')) return;
    event.preventDefault();
    open('splice');
  });
  let reading = false;
  const readNow = async () => {
    if (reading || busy || typing() || document.hidden || document.body.classList.contains('locked')) return;
    reading = true;
    try {
      const [ok] = await Promise.all([S.read(), DP.read(), DH.read()]);
      draw(); reopen(); if (ok) openFromHash();
    } finally { reading = false; }
  };
  SP.ready.then(readNow);
  setInterval(readNow, READ_MS);
  addEventListener('splice:signed-in', readNow);
})();
