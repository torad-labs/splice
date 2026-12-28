/* Teams: the approved Night Deck page (prototype teams/final), on splice's live reads. Each live team is a band: the team
   on the left (goal, repo, members working, requests and API value over 7 days, its lead's login and the week it has
   used), its members on the right as a map, the lead first with a wire to each member carrying today's message count.
   Pressing a member, a wire or the team grows its glass; under the teams, the running sessions on no team, a new team
   and the ended teams.

   Reads, every five seconds while the page is shown and nothing in a glass is being typed, as the old page read them:
   /api/teams (archived included), /api/sessions, /api/accounts, and per live team /api/teams/{id}/economics (each
   member's week) and /api/teams/{id}/chat over this browser's day (the messages between members). Writes go where the
   old page sent them: PUT /api/teams (new), PUT /api/teams/{id} (name, goal, repo, and a member's role, model and login
   in its slot), PUT /api/teams/{id}/sessions (who sits in a slot), PUT …/slots/{slot}/instructions, POST
   …/slots/{slot}/start|stop|answer, POST /api/teams/{id}/end then /archive, POST /api/teams/{id}/restore, and a message
   to a member through POST /api/sessions/{session}/say, the route the console steers a session by. */
(() => {
  'use strict';
  const { $, $$, h, px, why } = Deck, SP = window.SPLICE;
  const tm = $('#tm'), ins = Deck.inspector(tm);
  const enc = encodeURIComponent;
  const READ_MS = 5000, DAY = 86400000, WEEK_MS = 7 * DAY, CO_ACTIVE_MS = 30 * 60000;
  const DISMISSED_KEY = 'splice.teams.dismissed-suggestions';
  const projAccent = key => (SP.projectAccent ? SP.projectAccent(key) : null);
  const normPath = p => String(p || '').trim().replace(/\/+$/, '').toLowerCase();
  const baseName = p => { const s = String(p || '').trim().replace(/\/+$/, ''); return s ? (s.split('/').filter(Boolean).pop() || s) : ''; };
  const parentDir = p => { const s = String(p || '').trim().replace(/\/+$/, ''); const i = s.lastIndexOf('/'); return i > 0 ? s.slice(0, i) : ''; };
  const epoch = v => (typeof v === 'number' ? v : Date.parse(v || '')) || 0;
  const dismissed = (() => {
    try {
      const raw = JSON.parse(localStorage.getItem(DISMISSED_KEY) || '[]');
      return new Set(Array.isArray(raw) ? raw.filter(x => typeof x === 'string') : []);
    } catch (err) { API.recordError('teams.loadDismissed', err); return new Set(); }
  })();
  function saveDismissed() {
    try { localStorage.setItem(DISMISSED_KEY, JSON.stringify([...dismissed])); } catch (err) { API.recordError('teams.saveDismissed', err); }
  }

  /* ---------- words and figures ---------- */
  const pc = t => SP.sessionProvider(t)?.color || 'var(--ink-faint)';
  function modelLabel(p, name, id) {
    const choice = SP.choiceLabel(p, name, id);
    return [choice.provider, choice.name].filter(Boolean).join(' · ');
  }
  function targetName(t) {
    const p = SP.sessionProvider(t);
    if (!t.model) return p ? SP.label(p) : 'No model picked';
    const name = SP.modelName(t.model, p?.key);
    if (!p) return name;
    const row = p.models.find(m => m[2] === t.model || m[3] === t.model);
    return modelLabel(p, name, row ? row[1] : t.model);
  }
  const kfmt = n => n == null ? '—' : n >= 1e6 ? `${(n / 1e6).toFixed(1)}M` : n >= 1e3 ? `${(n / 1e3).toFixed(1)}k` : String(Math.round(n));
  const usd = n => n == null ? '—' : `$${Math.round(n).toLocaleString('en-US')}`;
  // past two days an age reads in days (the shell's ago), so a team ended last week says 9 d, not 216 h
  const ago = ms => (ms < 60000 ? 'now' : Deck.ago(ms));
  const ROLES = ['Lead', 'Builder', 'Reviewer', 'Cases', 'Coordinator'];
  const LAMP = { working: 'working', needs: 'needs', idle: 'idle', stalled: 'stalled', stopped: 'ended', starting: 'next' };
  const GO = '<svg class="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M5 19L19 5M6 5h13v13"/></svg>';
  const MSG = '<svg class="ico" viewBox="0 0 24 24"><path d="M5 8h14M15 3.5L19.5 8 15 12.5M19 16H5M9 11.5L4.5 16 9 20.5"/></svg>';
  function memberLamp(m) {
    const lamp = Deck.lamp(m.startError ? 'stalled' : LAMP[m.state]);
    lamp.classList.toggle('tm-stop', m.state === 'stopped');
    return lamp;
  }
  const leadOf = t => t.members.find(m => m.lead) || t.members[0];
  const total = (members, key) => members.length && members.every(m => m.week[key] == null) ? null : members.reduce((n, m) => n + (m.week[key] || 0), 0);
  // Keep the reported figures, but don't draw a share against an incomplete week.
  const whole = (members, key) => members.some(m => m.week[key] == null) ? null : total(members, key);
  function share(value, of, scope, color = 'var(--prussian)') {
    const meter = Deck.meter(of ? value / of : 0, color);
    meter.setAttribute('aria-hidden', 'true');
    meter.classList.toggle('unread', of == null);
    meter.hidden = of === 0;
    meter.title = of == null ? 'Incomplete data' : of ? Deck.pct(value / of) + ' of ' + scope : 'No activity';
    return meter;
  }
  function figure(value, label, mark) {
    const f = h('div', 'tc-fig');
    f.append(h('b', '', String(value)), h('span', 'fig-label', label), mark);
    return f;
  }
  const loginUsers = lg => T.teams.reduce((n, t) => n + t.members.filter(m => m.login?.row === lg.row && m.state !== 'stopped').length, 0);
  const goMark = () => { const g = h('span', 'pt-go'); g.innerHTML = GO; return g; };
  const clockNow = () => Deck.clock();

  /* ---------- the live read, in the page's shape ---------- */
  let T = { teams: [], loose: [], ended: [], repos: [], projects: [], suggestions: [] }, rows = [], sessions = new Map(), accounts = [], providerPools = {}, projects = [], readOk = null, readAt = 0;
  const today = () => { const f = new Date(); f.setHours(0, 0, 0, 0); return [+f, +f + DAY]; };
  /** A joined login can have a different label on each head and gateway provider. */
  function labelOn(r, head, p) {
    if (head !== 'door') return r.heads?.includes(head) && (r.account_labels?.[head] || r.selector_key || r.label);
    return p && (r.gateway_labels?.[p.key] || (r.provider === p.key && (r.selector_key || r.label)));
  }
  function login(row, label) {
    return { label, row, name: row?.display_name || row?.email || label,
      weekPct: row?.seven_day_used_percent == null ? null : Math.round(row.seven_day_used_percent) };
  }
  function loginOf(t, label) {
    if (!label) return null;
    const p = SP.sessionProvider(t);
    return login(accounts.find(r => labelOn(r, t.head, p) === label), label);
  }
  function loginsFor(t) {
    const p = SP.sessionProvider(t);
    const pool = t.head === 'door' && p ? providerPools[p.key] : null;
    return accounts.flatMap(r => {
      // A joined row can be pooled on one provider and single on another. Native places have real selectors.
      if (pool?.single_login ?? (r.single_login && !r.login_place)) return [];
      if (r.credential_present === false || (t.head !== 'door' && r.kind === 'api-key')) return [];
      const label = labelOn(r, t.head, p);
      return label ? [login(r, label)] : [];
    });
  }
  function pinOn(from, to, pin) {
    if (!pin) return;
    const p = SP.sessionProvider(from);
    if (p?.key !== SP.sessionProvider(to)?.key) return;
    if (from.head === to.head) return pin;
    const row = accounts.find(r => labelOn(r, from.head, p) === pin);
    return (row && labelOn(row, to.head, p)) || pin;
  }
  /** Keep an explicit pin, never turn the login that happened to serve the last request into one. */
  function capture(s) {
    const target = SP.slotTarget(s);
    return { ...target, account: pinOn(s, target, s.account_pin) };
  }
  function stateOf(slot, s, screen) {
    if (screen) return 'needs';
    if (!slot.session || !s || s.availability === 'gone') return 'stopped';
    if (s.waiting_for) return 'needs';
    if (s.availability !== 'stale' && (s.status === 'working' || s.status === 'busy')) return 'working';
    if (s.status === 'stalled') return 'stalled';
    return 'idle';
  }
  function memberOf(t, slot, week, screen) {
    const s = slot.session ? sessions.get(slot.session) : null;
    const state = stateOf(slot, s, screen);
    // The band reports the running session. A saved model or login is for the next start, not a live switch.
    const live = s && state !== 'stopped';
    const current = live ? SP.slotTarget(s) : slot;
    const path = slotPath(t, slot, 'start');
    if (state !== 'stopped') startErrors.delete(path);
    // a permission prompt, or the folder trust question a start stopped on before its session registered, is on the screen
    const ask = state === 'needs' ? Deck.askOf(s, screen) : null;
    return {
      id: slot.id, slot, session: slot.session || null, name: (s && (s.name || s.title)) || slot.id, role: slot.role || 'Builder', lead: !!slot.lead,
      head: current.head, model: current.model || (live ? s.served_model || s.model : null), startError: startErrors.get(path),
      login: live ? loginOf(s, s.account) : loginOf(slot, slot.account),
      state, word: state === 'stopped' ? 'Stopped' : Deck.stateWord(state, !!s && s.availability === 'stale'), instructions: slot.instructions || '', last: Deck.lastSaid(s && s.last),
      ask: ask && ask.choices.length ? ask : null,
      waiting: state === 'needs' ? (s && s.waiting_for) || 'Needs you' : null,
      sinceMs: s && s.status_updated_at ? Date.now() - s.status_updated_at : 0,
      week: week ? { requests: week.turns, outputTokens: week.tokens ? week.tokens.output : null, apiValue: week.cost_usd } : { requests: null, outputTokens: null, apiValue: null },
    };
  }
  async function read() {
    const [tr, sr, ar, pr] = await Promise.all([
      API.get('/api/teams'), API.get('/api/sessions'), API.get('/api/accounts'), API.get('/api/projects'),
    ]);
    readOk = tr.ok;
    if (!tr.ok) { paintHead(); return; }
    rows = (tr.body && tr.body.teams) || [];
    if (sr.ok) sessions = new Map(((sr.body && sr.body.sessions) || []).map(s => [s.session_id, s]));
    if (ar.ok) {
      accounts = ar.body?.accounts || [];
      providerPools = ar.body?.provider_pools || {};
    }
    if (pr.ok) projects = (pr.body && Array.isArray(pr.body.projects) ? pr.body.projects : []);
    const live = rows.filter(r => !r.archived), [from, to] = today();
    const per = await Promise.all(live.map(r => Promise.all([
      API.get('/api/teams/' + enc(r.id) + '/economics'), API.get('/api/teams/' + enc(r.id) + '/chat?from=' + from + '&to=' + to),
    ])));
    // a member waiting on what its transcript does not carry, or bound to a session that never registered, is read off
    // its screen, as the old page read it
    const unasked = live.flatMap(r => (r.slots || []).filter(slot => {
      const s = slot.session ? sessions.get(slot.session) : null;
      return slot.session && (!s || (s.waiting_for && !Deck.askedOf(s)));
    }).map(slot => [r, slot]));
    const screens = new Map((await Promise.all(unasked.map(([r, slot]) => API.get('/api/teams/' + enc(r.id) + '/slots/' + enc(slot.id) + '/screen'))))
      .map((res, i) => [unasked[i][0].id + '/' + unasked[i][1].id, res.ok && res.body && Array.isArray(res.body.choices) && res.body.choices.length ? res.body : null]));
    T.teams = live.map((r, i) => {
      const [ec, ch] = per[i];
      const weeks = new Map(((ec.ok && ec.body.slots) || []).map(x => [x.slot, x.week]));
      const t = { id: r.id, name: r.name, goal: r.goal || '', repo: r.repo || '', row: r, members: [], messages: (ch.ok && ch.body.messages) || [] };
      t.members = (r.slots || []).map(slot => memberOf(t, slot, weeks.get(slot.id), screens.get(r.id + '/' + slot.id)));
      return t;
    });
    const bound = new Set(live.flatMap(r => (r.slots || []).map(s => s.session).filter(Boolean)));
    T.loose = [...sessions.values()].filter(s => s.availability === 'live' && !bound.has(s.session_id)).map(s => ({
      id: s.session_id, name: s.name || s.title || s.session_id.slice(0, 8), project: s.project ? s.project.name : null, ...SP.slotTarget(s), row: s,
    }));
    T.ended = rows.filter(r => r.archived).map(r => ({ id: r.id, name: r.name, repo: r.repo, members: (r.slots || []).length, endedMs: r.updated_epoch_millis || 0 }))
      .sort((a, b) => b.endedMs - a.endedMs);
    T.repos = [...new Set([...rows.map(r => r.repo), ...projects.map(p => p.root || p.id), ...[...sessions.values()].map(s => s.repo && s.repo.root)].filter(Boolean))];
    T.projects = projects;
    T.suggestions = computeSuggestions(bound);
    readAt = Date.now();
    // The open glass is drawn again only when the field under it was: its anchor is then a new element, and what it
    // shows may have moved. A read that changed nothing leaves it as the person has it. It was drawn again after
    // every read, every five seconds, so a menu opened in it closed by itself (Nov 21, 2026: a check that opened
    // the login menu and then pressed a login failed when a read landed between the two).
    redrawn = draw() || redrawn;
    if (redrawn && !busy()) { redrawn = false; reopen(); }
  }

  /* ---------- the teams ---------- */
  function paintHead() {
    const working = T.teams.reduce((n, t) => n + t.members.filter(m => m.state === 'working').length, 0);
    const members = T.teams.reduce((n, t) => n + t.members.length, 0);
    const say = (el, v) => { if (el.textContent !== v) el.textContent = v; };
    say($('#tmEyebrow'), readOk === false && !readAt ? 'splice is not answering' : `${Deck.count(T.teams.length, 'team')} · ${Deck.count(members, 'member')}`);
    const st = $('#tmStatus'), state = readOk === false ? 'stalled' : working ? 'working' : 'idle';
    // the lamp is made again only when its state changes: made on every read, it was always just coming alive
    if (st._state !== state) { st._state = state; st.replaceChildren(Deck.lamp(state), h('span'), h('span', 'faint', '·'), h('span')); }
    say(st.children[1], readOk === false ? 'Not answering' : `${working} working`);
    say(st.lastElementChild, clockNow());
  }
  function draw() {
    const needs = T.teams.flatMap(t => t.members.filter(m => m.state === 'needs').map(m => [t, m]));
    paintHead();
    Deck.setNeed(needs.length, 'needs you', () => { const [t, m] = needs[0]; open(t, m); });
    const order = [...T.teams].sort((a, b) => rank(b) - rank(a));
    // the bands are built on every read and stand in the page only when they differ from the ones there: built in
    // again each time, every lamp in them was always just coming alive. The wires are drawn again when the bands
    // changed, or what they draw did: who is working, and how many messages passed between whom.
    const members = order.flatMap(t => t.members);
    const week = { requests: whole(members, 'requests'), apiValue: whole(members, 'apiValue') };
    const placed = Deck.put($('#bands'), order.length ? order.map(t => band(t, week)) : [h('p', 'faint', readOk === false ? 'splice is not answering' : 'No teams')]);
    const sugChanged = drawSuggestions();
    const under = more();
    const wired = JSON.stringify(order.map(t => [t.id, t.members.map(m => m.id + ':' + m.state), t.messages.map(x => x.from_slot + '>' + x.to_slot)]));
    if (placed || wired !== drawnWires) { drawnWires = wired; requestAnimationFrame(wiresAll); }
    // a member's glass shows its whole prompt, which its band does not: another prompt is drawn there too
    const asks = JSON.stringify(needs.map(([t, m]) => [t.id, m.id, m.ask])), asked = asks !== drawnAsks;
    drawnAsks = asks;
    return placed || sugChanged || under || asked;
  }
  let drawnWires = '', drawnAsks = '';
  const rank = t => t.members.some(m => m.state === 'needs') * 100 + t.members.filter(m => m.state === 'working').length;

  function band(t, week) {
    const b = h('div', 'band'); b.dataset.team = t.id;
    if (fresh.has(t.id)) { b.classList.add('is-new'); fresh.delete(t.id); }
    b.append(teamCard(t, week), map(t));
    return b;
  }
  const fresh = new Set();
  function teamCard(t, week) {
    const c = h('button', 'pt tc press'); c.type = 'button'; c.dataset.open = 'team'; c.dataset.team = t.id;
    const accent = projAccent(t.repo || t.name);
    if (accent) { c.classList.add('has-proj'); c.style.setProperty('--proj-accent', accent); }
    const needs = t.members.some(m => m.state === 'needs'), working = t.members.filter(m => m.state === 'working').length;
    const name = h('span', 'pt-name'); name.append(Deck.lamp(needs ? 'needs' : working ? 'working' : 'idle'), 'Team');
    const figs = h('div', 'tc-figs'), seats = h('span', 'tm-seats');
    for (const m of t.members) {
      const seat = memberLamp(m);
      seat.title = m.name + ' · ' + m.word;
      seats.append(seat);
    }
    const requests = total(t.members, 'requests'), apiValue = total(t.members, 'apiValue');
    figs.append(
      figure(t.members.length, 'Members', seats),
      figure(working, 'Working', share(working, t.members.length, 'members', 'var(--verdigris)')),
      figure(kfmt(requests), 'Requests · 7 d', share(requests, week.requests, 'team requests across the board')),
      figure(usd(apiValue), 'API value · 7 d', share(apiValue, week.apiValue, 'team API value across the board')),
    );
    const heading = h('div', 'tc-heading');
    heading.append(h('span', 'tc-title', t.name), name);
    c.append(goMark(), heading, h('span', 'tc-goal', t.goal), figs);
    const lead = leadOf(t), lg = lead && lead.login;
    if (lg) {
      const row = h('div', 'tc-login');
      const bar = share(lg.weekPct, lg.weekPct == null ? null : 100, 'week', lg.weekPct >= 90 ? 'var(--vermilion)' : 'var(--prussian)');
      const value = lg.weekPct == null ? h('span', '', 'Week not read') : h('b', '', `${lg.weekPct}% of week`);
      row.append(h('span', '', `Login ${lg.name}`), value, bar); c.append(row);
    }
    if (t.repo) {
      const rp = h('span', 'tc-repo');
      if (accent) { const pd = h('span', 'proj-dot'); pd.setAttribute('aria-hidden', 'true'); rp.append(pd); }
      rp.append(h('span', 'tc-repo-txt', repoName(t.repo)));
      rp.title = t.repo;
      c.append(rp);
    }
    return c;
  }
  function modelMark(target) {
    const mark = h('span', 'mb-model', targetName(target));
    mark.title = mark.textContent;
    const provider = SP.sessionProvider(target);
    if (provider) { const dot = h('i'); dot.style.setProperty('--pc', provider.color); mark.prepend(dot); }
    return mark;
  }
  function memberCard(t, m, lead, requests) {
    const b = h('button', 'pt mb press' + (lead ? ' lead' : '') + (m.state === 'needs' ? ' is-needs' : '')); b.type = 'button';
    b.dataset.open = 'member'; b.dataset.team = t.id; b.dataset.member = m.id;
    const top = h('span', 'mb-top'), role = h('span', 'mb-role', m.role);
    role.hidden = m.name.toLowerCase() === m.role.toLowerCase();
    top.append(h('span', 'mb-name', m.name), role);
    const meta = h('span', 'mb-meta');
    meta.append(modelMark(m), h('b', '', `${kfmt(m.week.requests)} req`));
    const last = m.state === 'needs' ? `Needs you · ${m.ask ? m.ask.question : m.waiting}` : m.state === 'stopped' ? m.word : m.last || m.word;
    const line = h('span', 'mb-last', m.startError ? 'Start failed · ' + m.startError : last);
    if (m.startError) { line.title = line.textContent; b.classList.add('is-needs'); }
    const status = h('span', 'mb-status'); status.title = m.word;
    status.append(memberLamp(m), line);
    b.append(goMark(), top, status, meta);
    if (lead && t.members.length === 1) {
      meta.prepend(h('span', 'fig-label', 'Model'));
      const usage = h('div', 'mb-usage');
      for (const [v, label] of [[m.week.requests, 'Requests · 7 d'], [m.week.outputTokens, 'Output tokens · 7 d']]) {
        const quantity = h('div', 'tc-fig');
        quantity.append(h('b', '', kfmt(v)), h('span', 'fig-label', label));
        usage.append(quantity);
      }
      b.append(usage);
    } else b.append(share(m.week.requests, requests, 'team requests over 7 days', pc(m)));
    return b;
  }
  /** the map: lead in the first column, the other members in the third, wires drawn after layout */
  function map(t) {
    const mp = h('div', 'map'); mp.dataset.team = t.id;
    const lead = leadOf(t), rest = t.members.filter(m => m !== lead);
    mp.style.setProperty('--rows', Math.max(1, rest.length));
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg'); svg.setAttribute('class', 'wires'); svg.setAttribute('aria-hidden', 'true');
    mp.append(svg);
    const requests = whole(t.members, 'requests');
    if (lead) mp.append(memberCard(t, lead, true, requests));
    rest.forEach((m, i) => { const c = memberCard(t, m, false, requests); c.style.gridRow = String(i + 1); mp.append(c); });
    return mp;
  }
  /** today's messages between two members, either way */
  const between = (t, a, b) => t.messages.filter(x => (x.from_slot === a.id && x.to_slot === b.id) || (x.from_slot === b.id && x.to_slot === a.id));
  function wires(mp) {
    const t = T.teams.find(x => x.id === mp.dataset.team); if (!t || !t.members.length) return;
    const svg = mp.querySelector('.wires'), box = mp.getBoundingClientRect();
    const oldLabels = new Set(mp.querySelectorAll('.msg'));
    const card = id => mp.querySelector(`[data-member="${CSS.escape(id)}"]`).getBoundingClientRect();
    const lead = leadOf(t), L = card(lead.id), rest = t.members.filter(m => m !== lead);
    let d = '';
    const label = (x, y, a, b, n) => {
      // Docking the inspector changes the wire length, not the button that opened it.
      let btn = mp.querySelector(`.msg[data-a="${CSS.escape(a.id)}"][data-b="${CSS.escape(b.id)}"]`);
      if (!btn) {
        btn = h('button', 'msg press'); btn.type = 'button'; btn.dataset.open = 'messages'; btn.dataset.team = t.id; btn.dataset.a = a.id; btn.dataset.b = b.id;
        const ic = h('span'); ic.innerHTML = MSG; btn.append(ic, String(n)); mp.append(btn);
      } else { oldLabels.delete(btn); btn.lastChild.textContent = String(n); }
      btn.style.setProperty('--x', `${x}px`); btn.style.setProperty('--y', `${y}px`);
      btn.dataset.peers = `${a.name} ↔ ${b.name}`;
      btn.setAttribute('aria-label', `${Deck.count(n, 'message')} between ${a.name} and ${b.name} today`);
    };
    rest.forEach(m => {
      const R = card(m.id), a = { x: L.right - box.left, y: L.top - box.top + L.height / 2 }, b = { x: R.left - box.left, y: R.top - box.top + R.height / 2 };
      const mx = (a.x + b.x) / 2, live = m.state === 'working' || lead.state === 'working';
      d += `<path class="${live ? 'live' : ''}" d="M${a.x} ${a.y} C${mx} ${a.y} ${mx} ${b.y} ${b.x} ${b.y}"/><circle cx="${b.x}" cy="${b.y}"/>`;
      const n = between(t, lead, m).length; if (n) label(mx, (a.y + b.y) / 2, lead, m, n);
    });
    // messages between two members who are not the lead: an arc on the far side of the column
    for (let i = 0; i < rest.length; i++) for (let j = i + 1; j < rest.length; j++) {
      const n = between(t, rest[i], rest[j]).length; if (!n) continue;
      const A = card(rest[i].id), B = card(rest[j].id), x = A.right - box.left, ya = A.top - box.top + A.height / 2, yb = B.top - box.top + B.height / 2, out = x + Math.min(box.width - x, Math.max(px('--wire-out'), (yb - ya) * 0.32));
      d += `<path class="side" d="M${x} ${ya} C${out} ${ya} ${out} ${yb} ${x} ${yb}"/>`;
      label(x + (out - x) * 0.75, (ya + yb) / 2, rest[i], rest[j], n);
    }
    oldLabels.forEach(btn => btn.remove());
    svg.innerHTML = d;
  }
  const wiresAll = () => $$('.map').forEach(wires);
  new ResizeObserver(wiresAll).observe($('#bands'));

  /* ---------- suggested teams: live/recent usage, project roots, worktrees, co-active repos ---------- */
  const sessionRoot = s => (s.repo && s.repo.root) || (s.project && s.project.id) || '';
  const sessionProject = s => (s.project && (s.project.name || s.project.label)) || baseName(sessionRoot(s)) || '';
  const sessionWorktree = s => (s.repo && s.repo.worktree ? s.repo.worktree : '');
  const sessionName = s => s.name || s.title || s.session_id.slice(0, 8);
  const sessionActivityAt = s => Math.max(epoch(s.status_updated_at), epoch(s.updated_at), epoch(s.started_at), epoch(s.last && s.last.ts));
  const isWorking = s => s.availability === 'live' && (s.status === 'working' || s.status === 'busy' || !!s.waiting_for);
  function orderMembersForLead(list, projName) {
    const pLower = (projName || '').toLowerCase();
    return list.slice().sort((a, b) => {
      const aLead = sessionName(a).toLowerCase() === pLower || /-lead$/i.test(sessionName(a)) ? 0 : 1;
      const bLead = sessionName(b).toLowerCase() === pLower || /-lead$/i.test(sessionName(b)) ? 0 : 1;
      if (aLead !== bLead) return aLead - bLead;
      const aWork = isWorking(a) ? 0 : 1, bWork = isWorking(b) ? 0 : 1;
      if (aWork !== bWork) return aWork - bWork;
      return sessionName(a).localeCompare(sessionName(b));
    });
  }
  const suggestedMember = (s, worktree) => ({ id: s.session_id, name: sessionName(s), ...SP.slotTarget(s), worktree });
  function computeSuggestions(bound) {
    const now = Date.now(), weekAgo = now - WEEK_MS;
    const existingRepos = new Set(T.teams.map(t => normPath(t.repo)).filter(Boolean));
    const existingNames = new Set(T.teams.map(t => t.name.trim().toLowerCase()).filter(Boolean));
    const allSessions = [...sessions.values()];
    const liveFree = allSessions.filter(s => s.availability === 'live' && !bound.has(s.session_id));

    // Per-project statistics across live + recent (7-day) sessions and /api/projects
    const byRepo = new Map();
    const ensureRepo = (root, name) => {
      const k = normPath(root);
      if (!k) return null;
      if (!byRepo.has(k)) byRepo.set(k, { key: k, root, name: name || baseName(root), liveFree: [], weekSessions: [], liveTrees: new Set(), allTrees: new Set() });
      const e = byRepo.get(k);
      if (name && !e.name) e.name = name;
      return e;
    };
    for (const p of projects) ensureRepo(p.root || p.id, p.name || p.label);
    for (const s of allSessions) {
      const root = sessionRoot(s);
      const entry = ensureRepo(root, sessionProject(s));
      if (!entry) continue;
      const at = sessionActivityAt(s);
      const tree = sessionWorktree(s);
      if (s.availability === 'live' || !at || at >= weekAgo) {
        entry.weekSessions.push(s);
        if (tree) entry.allTrees.add(normPath(tree));
      }
      if (s.availability === 'live' && !bound.has(s.session_id)) {
        entry.liveFree.push(s);
        if (tree) entry.liveTrees.add(normPath(tree));
      }
    }

    const raw = [];
    const coveredRepos = new Set();

    // 1. Multi-worktree or multi-session ungrouped project root (not yet covered by a live team)
    for (const e of byRepo.values()) {
      if (existingRepos.has(e.key)) continue;
      const liveN = e.liveFree.length;
      const treeN = e.liveTrees.size;
      if (liveN < 2 && treeN < 2) continue;
      const workingN = e.liveFree.filter(isWorking).length;
      const weekN = e.weekSessions.length;
      const nm = existingNames.has(e.name.toLowerCase()) ? `${e.name}-team` : e.name;
      if (existingNames.has(nm.toLowerCase())) continue;
      const ordered = orderMembersForLead(e.liveFree, e.name);
      const whyParts = [];
      if (treeN >= 2) whyParts.push(Deck.count(treeN, 'active worktree'));
      else whyParts.push('Shared project root');
      if (workingN > 0) whyParts.push(`${workingN} working now`);
      else whyParts.push(Deck.count(liveN, 'ungrouped session'));
      if (weekN > liveN) whyParts.push(`${Deck.count(weekN, 'session')} this week`);
      raw.push({
        key: 'repo:' + e.key,
        name: nm,
        project: e.name,
        repo: e.root,
        reason: whyParts.join(' · '),
        members: ordered.map(s => suggestedMember(s, baseName(sessionWorktree(s)))),
        sessionIds: ordered.map(s => s.session_id),
        slots: null,
        score: 100 + workingN * 25 + treeN * 20 + liveN * 10 + Math.min(20, weekN),
      });
      coveredRepos.add(e.key);
    }

    // 2. Shared worktree branch with 2+ ungrouped live sessions (even if the parent repo already has a team)
    const byTree = new Map();
    for (const s of liveFree) {
      const tree = sessionWorktree(s);
      const root = sessionRoot(s);
      if (!tree || normPath(tree) === normPath(root)) continue;
      const rk = normPath(root);
      if (rk && coveredRepos.has(rk)) continue;
      const tk = normPath(tree);
      if (!byTree.has(tk)) byTree.set(tk, { key: tk, tree, root: root || tree, project: sessionProject(s), list: [] });
      byTree.get(tk).list.push(s);
    }
    for (const e of byTree.values()) {
      if (e.list.length < 2) continue;
      const wtName = baseName(e.tree);
      if (!wtName || existingNames.has(wtName.toLowerCase())) continue;
      const workingN = e.list.filter(isWorking).length;
      const ordered = orderMembersForLead(e.list, wtName);
      const whyParts = ['Shared worktree', Deck.count(ordered.length, 'ungrouped session')];
      if (workingN > 0) whyParts.push(`${workingN} working now`);
      raw.push({
        key: 'wt:' + e.key,
        name: wtName,
        project: e.project || wtName,
        repo: e.root,
        reason: whyParts.join(' · '),
        members: ordered.map(s => suggestedMember(s, wtName)),
        sessionIds: ordered.map(s => s.session_id),
        slots: null,
        score: 90 + workingN * 20 + ordered.length * 10,
      });
    }

    // 3. Co-active sibling repos: 2+ ungrouped live sessions working concurrently across distinct uncovered repos
    const soloActive = [];
    for (const e of byRepo.values()) {
      if (existingRepos.has(e.key) || coveredRepos.has(e.key)) continue;
      if (e.liveFree.length !== 1) continue;
      const s = e.liveFree[0];
      const at = sessionActivityAt(s);
      if (isWorking(s) || (at && now - at <= CO_ACTIVE_MS)) soloActive.push({ repo: e, session: s, parent: normPath(parentDir(e.root)) });
    }
    if (soloActive.length >= 2) {
      // prefer repos sharing a parent workspace directory; otherwise take the co-active group
      const byParent = new Map();
      for (const item of soloActive) {
        const pk = item.parent || '*';
        if (!byParent.has(pk)) byParent.set(pk, []);
        byParent.get(pk).push(item);
      }
      const group = [...byParent.values()].sort((a, b) => b.length - a.length)[0];
      if (group && group.length >= 2) {
        const picked = group.slice(0, 4);
        const repoNames = picked.map(x => x.repo.name).sort();
        const coName = repoNames.length === 2 ? `${repoNames[0]}-${repoNames[1]}` : `${baseName(parentDir(picked[0].repo.root)) || repoNames[0]}-cross`;
        if (!existingNames.has(coName.toLowerCase())) {
          const ordered = orderMembersForLead(picked.map(x => x.session), '');
          const workingN = ordered.filter(isWorking).length;
          const whyParts = ['Co-active repos', `${Deck.count(picked.length, 'repo')} active together`];
          if (workingN > 0) whyParts.push(`${workingN} working now`);
          raw.push({
            key: 'co:' + picked.map(x => x.repo.key).sort().join('+'),
            name: coName,
            project: repoNames.join(' + '),
            repo: picked[0].repo.root,
            reason: whyParts.join(' · '),
            members: ordered.map(s => suggestedMember(s, sessionProject(s))),
            sessionIds: ordered.map(s => s.session_id),
            slots: null,
            score: 65 + workingN * 15 + picked.length * 8,
          });
        }
      }
    }

    // 4. High-usage project setup without a team (multiple worktrees or >= 3 sessions this week)
    for (const e of byRepo.values()) {
      if (existingRepos.has(e.key) || coveredRepos.has(e.key)) continue;
      const weekN = e.weekSessions.length;
      const treeN = e.allTrees.size;
      const hasLive = e.liveFree.length > 0;
      if (weekN < 3 && treeN < 2) continue;
      const nm = existingNames.has(e.name.toLowerCase()) ? `${e.name}-team` : e.name;
      if (existingNames.has(nm.toLowerCase())) continue;
      const whyParts = [];
      if (treeN >= 2) whyParts.push(Deck.count(treeN, 'worktree'));
      whyParts.push(`${Deck.count(weekN, 'session')} this week`);
      whyParts.push('no team yet');
      const liveIds = e.liveFree.map(s => s.session_id);
      // Usage suggests a team, not a route. Only the new slots need a model choice.
      const members = e.liveFree.map(s => suggestedMember(s, baseName(sessionWorktree(s))));
      const slots = hasLive ? [] : [{ id: 'lead', role: 'Lead', lead: true }];
      slots.push({ id: 'builder-1', role: 'Builder', lead: false });
      members.push(...slots.map(slot => ({ name: hasLive ? 'Builder slot' : slot.role })));
      raw.push({
        key: 'proj:' + e.key,
        name: nm,
        project: e.name,
        repo: e.root,
        reason: whyParts.join(' · '),
        members,
        sessionIds: liveIds,
        slots,
        score: 40 + Math.min(30, weekN * 4) + treeN * 10 + (hasLive ? 15 : 0),
      });
    }

    raw.sort((a, b) => b.score - a.score || a.name.localeCompare(b.name));
    return raw;
  }

  let drawnSuggestSig = '';
  function drawSuggestions() {
    const sec = $('#suggested');
    if (!sec) return false;
    const all = T.suggestions || [];
    const visible = all.filter(sg => !dismissed.has(sg.key)).slice(0, 4);
    const dismissedCount = all.filter(sg => dismissed.has(sg.key)).length;
    const sig = JSON.stringify({ d: dismissedCount, v: visible.map(x => [x.key, x.name, x.project, x.reason, x.members]) });
    if (sig === drawnSuggestSig) return false;
    drawnSuggestSig = sig;
    if (!visible.length) {
      sec.hidden = true;
      sec.replaceChildren();
      return true;
    }
    sec.hidden = false;
    const head = h('div', 'sg-head');
    const headL = h('div', 'sg-head-l');
    headL.append(h('span', 'eyebrow', 'Suggested teams'), h('span', 'sg-sub', `${Deck.count(visible.length, 'suggestion')} from active sessions and projects`));
    head.append(headL);
    if (dismissedCount > 0) {
      head.append(btn('btn quiet', `Show ${dismissedCount} dismissed`, () => {
        for (const sg of all) dismissed.delete(sg.key);
        saveDismissed();
        drawSuggestions();
      }));
    }
    const grid = h('div', 'sg-grid');
    for (const sg of visible) {
      const card = h('article', 'sg-card');
      card.dataset.suggest = sg.key;
      const accent = projAccent(sg.repo || sg.project || sg.name);
      if (accent) { card.classList.add('has-proj'); card.style.setProperty('--proj-accent', accent); }
      const top = h('div', 'sg-top');
      const proj = h('span', 'sg-proj');
      if (accent) { const pd = h('span', 'proj-dot'); pd.setAttribute('aria-hidden', 'true'); proj.append(pd); }
      proj.append(h('span', 'sg-proj-txt', sg.project || baseName(sg.repo) || 'Workspace'));
      top.append(proj);
      const title = h('h2', 'sg-title', sg.name);
      const whyEl = h('p', 'sg-why', sg.reason);
      const membersEl = h('div', 'sg-members');
      sg.members.slice(0, 6).forEach(m => {
        const chip = h('span', 'sg-chip');
        const dot = h('i'); dot.style.setProperty('--pc', pc(m));
        const label = m.worktree && m.worktree !== sg.project ? `${m.name} · ${m.worktree}` : m.name;
        chip.title = m.id ? label + ' · ' + targetName(m) : label;
        chip.append(dot, h('span', 'sg-chip-nm', label));
        membersEl.append(chip);
      });
      if (sg.members.length > 6) membersEl.append(h('span', 'sg-chip', `+${sg.members.length - 6}`));
      const acts = h('div', 'sg-acts');
      const sv = Deck.saveState({ rest: () => '' });
      let target;
      const createBtn = btn('btn primary', 'Create team', () => {
        createBtn.disabled = true;
        commit(sv, async () => {
          const extra = (sg.slots || []).map(slot => ({ ...slot, ...target }));
          const res = await makeTeam(sg.name, sg.repo, sg.sessionIds, extra);
          if (!res.ok) createBtn.disabled = false;
          return res;
        }, 'Created');
      });
      if (sg.slots) {
        createBtn.disabled = true;
        membersEl.append(modelPicker(null, next => { target = next; createBtn.disabled = false; }));
      }
      const dismissBtn = btn('btn quiet', 'Dismiss', () => {
        dismissed.add(sg.key);
        saveDismissed();
        drawSuggestions();
      });
      acts.append(createBtn, dismissBtn, sv);
      const hdr = h('div'); hdr.append(top, title);
      card.append(hdr, whyEl, membersEl, acts);
      grid.append(card);
    }
    sec.replaceChildren(head, grid);
    return true;
  }

  /* ---------- under the teams ---------- */
  const DEFAULT_BUILDERS = 2;
  function lineup(builders) {
    const map = h('span', 'draft-map'), seats = h('span', 'draft-builders');
    map.setAttribute('aria-hidden', 'true');
    map.append(h('span', 'draft-lead', 'Lead'), seats);
    for (let n = 1; n <= builders; n++) seats.append(h('span', '', 'Builder ' + n));
    return map;
  }
  function previewLineup(builders) {
    const preview = $('#more .draft-map');
    if (preview.lastElementChild.childElementCount !== builders) preview.replaceWith(lineup(builders));
  }
  function more() {
    const loose = h('button', 'pt press'); loose.type = 'button'; loose.dataset.open = 'loose';
    const chips = h('div', 'chips');
    if (T.loose.length) {
      const keys = h('span', 'tm-directory-head');
      keys.append(h('span', '', 'Session'), h('span', '', 'Model'), h('span', '', 'Status'));
      chips.append(keys);
    }
    for (const s of T.loose.slice(0, 8)) {
      const entry = h('span', 'tm-session'), model = modelMark({ ...s.row, model: s.row.model || s.row.served_model });
      const state = stateOf({ session: s.id }, s.row), status = h('span', 'tm-session-state', Deck.stateWord(state));
      status.prepend(Deck.lamp(LAMP[state]));
      entry.title = s.name + ' · ' + model.title;
      entry.style.setProperty('--pc', pc(s));
      entry.append(h('span', 'chip-nm', s.name), model, status);
      chips.append(entry);
    }
    if (T.loose.length > 8) chips.append(h('span', '', `+${T.loose.length - 8}`));
    const f1 = h('span', 'pt-fig', String(T.loose.length)); f1.append(' ', h('small', '', T.loose.length === 1 ? 'session' : 'sessions'));
    loose.append(goMark(), h('span', 'pt-name', 'Running, not on a team'), f1, chips);
    const nw = h('button', 'pt press'); nw.type = 'button'; nw.dataset.open = 'new';
    const plus = h('span', 'tm-plus');
    plus.innerHTML = '<svg class="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 5v14M5 12h14"/></svg>';
    nw.append(goMark(), h('span', 'pt-name', 'New team'), plus, h('span', 'pt-cap', 'Name, repo, lead and builders'), lineup(DEFAULT_BUILDERS));
    const en = h('button', 'pt press'); en.type = 'button'; en.dataset.open = 'ended';
    const archive = h('span', 'tm-archive');
    archive.innerHTML = '<svg class="ico" viewBox="0 0 24 24" aria-hidden="true"><path d="M3 4h18v4H3zM5 8v12h14V8M10 12h4"/></svg>';
    const now = Date.now(), week = T.ended.filter(e => now - e.endedMs < WEEK_MS).length;
    const f3 = h('span', 'pt-fig', String(week)); f3.append(' ', h('small', '', 'this week'));
    en.append(goMark(), h('span', 'pt-name', 'Ended teams'), archive, f3);
    const last = T.ended[0];
    if (last) {
      const day = last.endedMs && new Date(last.endedMs).toLocaleDateString('en-US', { timeZone: 'America/Chicago', month: 'short', day: 'numeric', year: 'numeric' });
      en.append(h('span', 'pt-cap', day ? `${last.name} · ${day}` : last.name));
    }
    return Deck.put($('#more'), [loose, nw, en]);
  }

  /* ---------- the lens: grown out of what was pressed ---------- */
  let openKey = null, openAnchor = null;
  function open(t, m, anchor) {
    anchor = anchor || (m ? $(`.map[data-team="${CSS.escape(t.id)}"] [data-member="${CSS.escape(m.id)}"]`) : $(`.tc[data-team="${CSS.escape(t.id)}"]`));
    if (anchor) show(anchor, { kind: m ? 'member' : 'team', t, m });
  }
  function show(anchor, what) {
    $$('[aria-expanded="true"]').forEach(x => x.setAttribute('aria-expanded', 'false'));
    anchor.setAttribute('aria-expanded', 'true'); openAnchor = anchor; openKey = what;
    ins.openBeside(anchor, el => {
      el.dataset.panel = what.kind;
      el.classList.toggle('wide', what.kind !== 'messages');
      const hd = h('div', 'hd'), title = h('h3', '', titleOf(what));
      title.id = 'tmLensTitle';
      el.setAttribute('aria-labelledby', title.id);
      hd.append(title);
      if (what.kind === 'member') hd.append(h('span', 'tm-belongs', what.t.name));
      const x = Deck.iconBtn('close', 'Close'); x.addEventListener('click', () => closeLens()); hd.append(x);
      const body = h('div'); el.append(hd, body);
      ({ member: memberLens, team: teamLens, messages: messagesLens, loose: looseLens, new: newLens, ended: endedLens })[what.kind](body, what);
    }, tm);
  }
  const titleOf = w => w.kind === 'member' ? w.m.name : w.kind === 'team' ? w.t.name : w.kind === 'messages' ? 'Messages today' : w.kind === 'loose' ? 'Running, not on a team' : w.kind === 'new' ? 'New team' : 'Ended teams';
  /** closes the glass and forgets it at once, so a read landing while it fades never opens it again */
  function closeLens() { openKey = null; if (openAnchor) openAnchor.setAttribute('aria-expanded', 'false'); openAnchor = null; unanswered = null; ins.close(); }
  new MutationObserver(() => {
    if (ins.el.hidden && openAnchor) { openAnchor.setAttribute('aria-expanded', 'false'); openAnchor = null; openKey = null; unanswered = null; }
    if (ins.el.hidden || ins.el.dataset.panel !== 'new') previewLineup(DEFAULT_BUILDERS);
  }).observe(ins.el, { attributes: true, attributeFilter: ['hidden', 'data-panel'] });
  /** after a read that redraws the field, the same lens again on the new element, its figures from the read; one he is
   *  typing in, or whose save is on its way, is left as it is */
  function reopen() {
    if (!openKey || busy()) return;
    const w = openKey;
    const t = w.t && T.teams.find(x => x.id === w.t.id);
    if (w.t && !t) { closeLens(); return; }
    const m = w.m && t.members.find(x => x.id === w.m.id);
    if (w.m && !m) { closeLens(); return; }
    const sel = w.kind === 'member' ? `.map[data-team="${CSS.escape(t.id)}"] [data-member="${CSS.escape(m.id)}"]` : w.kind === 'team' ? `.tc[data-team="${CSS.escape(t.id)}"]`
      : w.kind === 'messages' ? `.map[data-team="${CSS.escape(t.id)}"] .msg[data-a="${CSS.escape(w.a.id)}"][data-b="${CSS.escape(w.b.id)}"]` : `[data-open="${w.kind}"]`;
    const a = $(sel);
    if (!a) { closeLens(); return; }
    show(a, Object.assign({}, w, { t, m, a: w.a && t && t.members.find(x => x.id === w.a.id), b: w.b && t && t.members.find(x => x.id === w.b.id) }));
  }
  let saving = 0;
  // the field was drawn again under an open glass that has not been drawn again since
  let redrawn = false;
  // a save running or a field being typed in: the open glass is not drawn again under them
  const busy = () => saving > 0 || (!ins.el.hidden && ins.el.contains(document.activeElement) && /^(INPUT|TEXTAREA)$/.test(document.activeElement.tagName));

  function row(name, sub) {
    const r = h('div', 'lr'), nm = h('div', 'lr-nm', name); if (sub) nm.append(h('small', '', sub));
    const sv = Deck.saveState({ rest: () => '' }), ctl = h('div', 'lr-ctl');
    r.append(nm, sv, ctl); return { r, sv, ctl };
  }
  /** a write, said where it was made: Saving, then what splice answered; a refusal says why */
  async function commit(sv, run, word) {
    sv.set('saving'); saving++;
    let res;
    try { res = await run(); } finally { saving--; }
    if (res.ok) sv.set('applied', word); else sv.set('refused', why(res));
    if (res.ok) await read();
    else if (res.failedSlot) await showFailedSlot(res.failedSlot);
    return res;
  }
  const btn = (cls, word, on) => { const b = h('button', cls + ' press', word); b.type = 'button'; if (on) b.addEventListener('click', on); return b; };

  /* ---------- writes, on the routes the console has always used ---------- */
  /** a slot as PUT /api/teams/{id} takes it */
  const slotBody = s => ({ id: s.id, role: String(s.role || '').trim() || s.id, head: s.head, model: s.model || undefined, account: s.account || undefined,
    lead: Boolean(s.lead), bind_by_rule: s.bind_by_rule || undefined, instructions: s.instructions || undefined });
  /** the team saved as it stands, with [change] applied to its slots and fields */
  function putTeam(t, change = {}) {
    let slots = t.row.slots.map(s => Object.assign({}, s, (change.slots || {})[s.id] || {}));
    if (change.drop) slots = slots.filter(s => s.id !== change.drop);
    if (change.add) slots = slots.concat(change.add);
    const body = { id: t.id, name: change.name ?? t.name, goal: change.goal ?? t.goal, repo: change.repo ?? t.repo, slots: slots.map(slotBody) };
    return API.put('/api/teams/' + enc(t.id), body);
  }
  const slotPath = (t, m, act) => '/api/teams/' + enc(t.id) + '/slots/' + enc(m.id) + '/' + act;
  const once = () => 'console-' + Date.now().toString(36) + Math.random().toString(36).slice(2, 8);
  const pendingCreates = new Map(), startErrors = new Map();

  /** Start each requested slot independently. A refusal belongs to that slot, not to the already saved team. */
  async function startSlots(t, slots) {
    const results = await Promise.all(slots.map(async slot => {
      const path = slotPath(t, slot, 'start');
      const res = await API.post(path, {});
      if (res.ok) startErrors.delete(path);
      else startErrors.set(path, why(res));
      return res;
    }));
    const i = results.findIndex(res => !res.ok);
    if (i < 0) return results[0];
    return { ...results[i], failedSlot: { team: t.id, id: slots[i].id } };
  }
  async function showFailedSlot({ team, id }) {
    // The catalog or login that was offered may have disappeared since the page loaded.
    await SP.refresh();
    await read();
    const t = T.teams.find(x => x.id === team);
    const m = t?.members.find(x => x.id === id);
    if (!m?.startError || (openKey && openKey.t?.id !== team)) return;
    const card = $(`.map[data-team="${CSS.escape(team)}"] [data-member="${CSS.escape(id)}"]`);
    card.scrollIntoView({ block: 'center' });
    open(t, m, card);
  }
  /** a slot id the team does not hold yet */
  const freeSlot = (t, base) => { let n = 1; while (t.row.slots.some(s => s.id === base + (n > 1 ? '-' + n : ''))) n++; return base + (n > 1 ? '-' + n : ''); };

  /** the last answer that did not go: whose it was, why, and the words typed for it, shown in that member's glass */
  let unanswered = null;
  async function answerMember(t, m, i, typed) {
    saving++;
    const got = await Deck.sendAnswer(slotPath(t, m, 'answer'), m.session, m.ask, i, typed);
    saving--;
    unanswered = got.ok ? null : { member: t.id + '/' + m.id, said: got.said, words: typed };
    // what the member waits on now is drawn afresh, the same question again included
    redrawn = true;
    await read();
  }
  function memberLens(body, { t, m }) {
    const failed = unanswered && unanswered.member === t.id + '/' + m.id ? unanswered : null;
    if (m.startError) body.append(h('div', 'lr-why', `${t.name} is saved. Last start failed: ${m.startError}`));
    if (m.state === 'needs') {
      const r = h('div', 'lr');
      // the answer is the key the person would press: the option's own number, with the words drawn under it
      if (m.ask) r.append(Deck.answer(m.ask, { waited: m.sinceMs ? `waiting ${ago(m.sinceMs)}` : undefined, onAnswer: (i, label, typed) => answerMember(t, m, i, typed) }));
      else r.append(h('div', 'lr-nm', m.waiting || 'Needs you'), h('span'), h('div', 'last', 'Its terminal shows the choices; open it in Sessions to answer.'));
      body.append(r);
    }
    if (failed) { const r = h('div', 'lr'); r.append(h('div', 'lr-why', failed.said)); if (failed.words) r.append(h('div', 'last', 'Your words are kept under Message below.')); body.append(r); }
    { const r = h('div', 'lr'), f = h('div', 'figs span-all'), status = h('div', 'tm-state');
      const word = h('strong', '', m.word); word.prepend(memberLamp(m));
      status.append(word, h('span', 'fig-label', m.state !== 'stopped' && m.sinceMs ? `Status · ${ago(m.sinceMs)}` : 'Status'));
      f.append(status);
      for (const [key, label, format] of [['requests', 'Requests', kfmt], ['outputTokens', 'Output tokens', kfmt], ['apiValue', 'API value', usd]]) {
        const value = m.week[key];
        f.append(figure(format(value), label + ' · 7 d', share(value, whole(t.members, key), t.name + ' · ' + label, pc(m))));
      }
      r.append(f); body.append(r); }
    if (m.last) { const r = h('div', 'lr'); r.append(h('div', 'lr-nm', 'Last message'), h('span'), h('div', 'last', m.last)); body.append(r); }
    { const { r, sv, ctl } = row('Role', m.lead ? 'Messages reach the team through the lead' : '');
      const roles = ROLES.includes(m.role) ? ROLES : [...ROLES, m.role];
      ctl.append(Deck.choice(roles.map(v => ({ v, label: v })), m.role, v => commit(sv, () => {
        // the lead is one slot: naming another the lead hands it over
        const slots = { [m.id]: { role: v, lead: v === 'Lead' || (m.lead && v !== 'Lead' ? false : m.lead) } };
        if (v === 'Lead') t.members.filter(x => x.lead && x !== m).forEach(x => { slots[x.id] = { lead: false, role: x.role === 'Lead' ? 'Builder' : x.role }; });
        return putTeam(t, { slots });
      }), { label: 'Role', alignStart: true }));
      body.append(r); }
    // A future start can change without changing the band. Refresh this glass from the saved slot
    // before another edit or a Start can use the old provider or pin.
    const saveNext = async (sv, change) => {
      body.inert = true;
      try {
        return await commit(sv, async () => {
          const res = await putTeam(t, { slots: { [m.id]: change } });
          if (res.ok) redrawn = true;
          return res;
        }, 'Saved');
      } finally { body.inert = false; }
    };
    { const { r, sv, ctl } = row('Model', 'For future starts only');
      ctl.append(modelPicker(m.slot, next => saveNext(sv, { ...next, account: pinOn(m.slot, next, m.slot.account) })));
      body.append(r); }
    const logins = loginsFor(m.slot);
    if (logins.length || m.slot.account) {
      const { r, sv, ctl } = row('Login', 'For future starts only');
      ctl.append(loginPicker(logins, m.slot.account, account => saveNext(sv, { account })));
      const lg = m.login;
      if (lg) {
        const cons = h('div', 'lr-cons');
        const name = m.state === 'stopped' ? lg.name : 'Running on ' + lg.name;
        cons.append(h('span', lg.weekPct >= 90 ? 'warn' : '', lg.weekPct == null ? name : `${name}: ${lg.weekPct}% of the week used`));
        if (lg.row) cons.append(h('span', '', Deck.count(loginUsers(lg), 'running member') + ' on this login'));
        r.append(cons);
      }
      body.append(r);
    }
    { const { r, sv, ctl } = row('Instructions', 'Sent with every request it starts');
      const ta = h('textarea', 'lr-in'); ta.value = m.instructions || ''; ta.rows = 3; ta.setAttribute('aria-label', 'Instructions');
      ta.addEventListener('keydown', e => e.stopPropagation());
      const save = btn('btn tm-save', 'Save', () => { if (ta.value === m.instructions) return; commit(sv, () => API.put(slotPath(t, m, 'instructions'), { instructions: ta.value.trim() || null }), 'Saved'); });
      ctl.append(ta, save); body.append(r); }
    if (m.session && m.state !== 'stopped') {
      const { r, sv, ctl } = row('Message', `To ${m.name}`);
      const i = h('input', 'lr-in'); i.placeholder = 'Message'; i.spellcheck = true;
      if (failed && failed.words) i.value = failed.words;
      const send = () => { const v = i.value.trim(); if (!v) return; commit(sv, async () => { const res = await API.post('/api/sessions/' + enc(m.session) + '/say', { text: v }); if (res.ok) { i.value = ''; unanswered = null; } return res; }, 'Sent'); };
      i.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); send(); } e.stopPropagation(); });
      ctl.append(i, btn('btn', 'Send', send)); body.append(r);
    }
    { const r = h('div', 'lr'), acts = h('div', 'lr-ctl'), sv = Deck.saveState({ rest: () => '' });
      if (m.session) { const link = h('a', 'btn quiet press', 'Open in Sessions'); link.href = `sessions.html#${enc(m.session)}`; acts.append(link); }
      const stopped = m.state === 'stopped';
      const ss = btn(stopped ? 'btn primary' : 'btn quiet', stopped ? (m.startError ? 'Retry start' : 'Start') : 'Stop', async () => {
        if (!stopped) { await commit(sv, () => API.post(slotPath(t, m, 'stop'), {}), 'Stopped'); return; }
        ss.disabled = true;
        try { await commit(sv, () => startSlots(t, [m]), 'Starting'); }
        finally { ss.disabled = false; }
      });
      if (!stopped) r.append(h('div', 'small faint', `Stop ends ${m.name}'s session · Remove keeps it running, on no team`));
      const rm = btn('btn tm-remove', 'Remove from team', () => commit(sv, async () => {
        const res = await putTeam(t, { drop: m.id, slots: m.lead && t.members.length > 1 ? { [t.members.find(x => x !== m).id]: { lead: true, role: 'Lead' } } : {} });
        if (res.ok) closeLens();
        return res;
      }));
      acts.append(ss, rm); r.append(acts, sv); body.append(r); }
  }

  /** One choice names both provider and model. Browsing never picks a provider's first model. */
  const modelOptions = () => SP.launchable().flatMap(p => p.models.map(m => ({
    v: SP.target(m), label: modelLabel(p, m[0], m[1]), color: p.color,
    capacity: p.status === 'quota_full' ? null : m[4],
    sub: p.status === 'quota_full' ? p.detail : '',
  })));
  function slotChoice(options, current, onPick, empty) {
    const pick = Deck.choice(options, current, async v => {
      const res = await onPick(v);
      if (res?.ok === false) pick.set(current);
    }, { max: 0, empty, alignStart: true });
    return pick;
  }
  function connectProvider() {
    const link = h('a', 'btn quiet press', 'Connect a provider for terminal sessions');
    link.href = 'providers.html';
    return link;
  }
  function modelPicker(slot, onPick) {
    const options = modelOptions();
    const current = slot && options.find(({ v }) => v.head === slot.head && v.model === slot.model)?.v;
    const missing = slot?.head === 'door' && slot.model && !current;
    const label = slot?.model ? targetName(slot) + (missing ? ' · not served' : '') : 'Choose a model';
    if (options.length) return slotChoice(options, current, onPick, label);
    if (!slot?.model) return connectProvider();
    const empty = h('div', 'lr-cons');
    empty.append(h('span', '', label), connectProvider());
    return empty;
  }
  function loginPicker(logins, account, onPick) {
    const options = logins.map(l => ({ v: l.label, label: l.name, sub: l.weekPct == null ? '' : `${l.weekPct}% of week` }));
    return slotChoice([{ v: null, label: 'No pin' }, ...options], account || null, onPick);
  }

  function repoName(path) {
    const project = T.projects.find(p => p.root === path || p.id === path);
    return project?.name || project?.label || baseName(path) || path;
  }
  function repoPicker(path, onPick) {
    const options = [...new Set([path, ...T.repos].filter(Boolean))].map(v => ({ v, label: repoName(v) }));
    // Only two repos with the same name need their parent directories to tell them apart.
    for (const o of options) if (options.some(x => x !== o && x.label === o.label)) o.sub = parentDir(o.v);
    const pick = Deck.choice(options, path || null, v => { pick.title = v; onPick(v); }, { max: 0, alignStart: true });
    pick.title = path;
    return pick;
  }

  function teamLens(body, { t }) {
    const text = (name, key, ph) => {
      const { r, sv, ctl } = row(name);
      const i = h('input', 'lr-in'); i.value = t[key] || ''; i.placeholder = ph;
      const go = () => { const v = i.value.trim(); if (!v || v === t[key]) return; i.blur(); commit(sv, () => putTeam(t, { [key]: v })); };
      i.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); go(); } e.stopPropagation(); }); i.addEventListener('change', go);
      ctl.append(i); body.append(r);
    };
    text('Name', 'name', 'Team name'); text('Goal', 'goal', 'What the team is building');
    { const { r, sv, ctl } = row('Repo', 'Where every member works');
      ctl.append(repoPicker(t.repo, v => commit(sv, () => putTeam(t, { repo: v })))); body.append(r); }
    { const lead = leadOf(t), { r, sv, ctl } = row('Members', `${t.members.length}${lead ? ' · lead ' + lead.name : ''}`);
      const addMember = (target, session) => commit(sv, async () => {
        const id = freeSlot(t, 'member');
        const res = await putTeam(t, { add: { id, role: 'Builder', ...target, lead: false } });
        if (!res.ok) return res;
        return session ? API.put('/api/teams/' + enc(t.id) + '/sessions', { bindings: { [id]: session } })
          : startSlots(t, [{ id }]);
      }, session ? 'Added' : 'Starting');
      const models = modelOptions();
      const add = btn('btn quiet', 'Add member', () => Deck.openMenu(add, [
        ...T.loose.map(s => ({ label: s.name + ' · ' + targetName(s), sub: s.project || '', run: () => addMember(capture(s.row), s.id) })),
        ...(T.loose.length && models.length ? ['-'] : []),
        ...models.map(({ label, color, v }) => ({ label: 'New session on ' + label, color, run: () => addMember(v) })),
      ], 'start'));
      if (T.loose.length || models.length) ctl.append(add);
      if (!models.length) ctl.append(connectProvider());
      body.append(r); }
    { const r = h('div', 'lr'), ctl = h('div', 'lr-ctl'), sv = Deck.saveState({ rest: () => '' }), running = t.members.filter(m => m.state !== 'stopped').length;
      ctl.append(btn('btn quiet', 'End team', () => commit(sv, async () => {
        const end = await API.post('/api/teams/' + enc(t.id) + '/end', { confirm: true });
        if (!end.ok) return end;
        const res = await API.post('/api/teams/' + enc(t.id) + '/archive', {});
        if (res.ok) closeLens();
        return res;
      }, 'Ended')));
      // one press ends it; the row says beforehand what that stops
      r.append(ctl, h('span', 'small faint', running ? `Stops ${Deck.count(running, 'session')}` : 'Nothing running'), sv); body.append(r); }
  }

  function messagesLens(body, { t, a, b }) {
    const lines = between(t, a, b).sort((x, y) => x.at - y.at);
    const r = h('div', 'lr'), fig = h('div', 'rows');
    [[a, b], [b, a]].forEach(([f, to]) => { const n = lines.filter(x => x.from_slot === f.id).length; if (!n) return; const d = h('div'); d.append(h('span', '', `${f.name} → ${to.name}`), h('b', '', String(n))); fig.append(d); });
    r.append(fig); body.append(r);
    const r2 = h('div', 'lr'), list = h('div', 'msgs'); list.classList.add('span-all');
    const name = slot => (slot === a.id ? a : b).name;
    lines.slice().reverse().forEach(x => {
      const d = h('div'), at = new Date(x.at).toLocaleTimeString('en-US', { hour: 'numeric', minute: '2-digit' });
      d.append(h('b', '', `${name(x.from_slot)} → ${name(x.to_slot)} · ${at}`), h('span', '', x.text != null ? x.text : 'Text not kept'));
      list.append(d);
    });
    r2.append(list); body.append(r2);
  }

  /** a new team from [ids], the first one leading, saved and its sessions sat in its slots */
  async function makeTeam(name, repo, ids, extra = []) {
    const slots = ids.map((sid, i) => ({ id: i ? 'member-' + i : 'lead', role: i ? 'Builder' : 'Lead', ...capture(sessions.get(sid)), lead: !i }));
    slots.push(...extra);
    // The save may have reached splice even when its reply didn't. A changed roster is a new intent.
    const body = { name, goal: '', repo, slots }, intent = JSON.stringify([body, ids]);
    if (!pendingCreates.has(intent)) pendingCreates.set(intent, once());
    const res = await API.put('/api/teams', body, { 'Idempotency-Key': pendingCreates.get(intent) });
    if (!res.ok) return res;
    fresh.add(res.body.id);
    if (ids.length) {
      const bindings = Object.fromEntries(ids.map((sid, i) => [slots[i].id, sid]));
      const bound = await API.put('/api/teams/' + enc(res.body.id) + '/sessions', { bindings });
      if (!bound.ok) return bound;
    }
    pendingCreates.delete(intent);
    return res;
  }
  function looseLens(body) {
    const picked = new Set();
    const { r, sv, ctl } = row('Make a team', 'Pick the sessions; the first one leads');
    const list = h('div', 'pick-list');
    T.loose.forEach(s => {
      const p = btn('pick', ''); p.setAttribute('aria-pressed', 'false');
      p.append(h('i'), h('span', '', s.name), h('b', '', [s.project, targetName(s)].filter(Boolean).join(' · ')));
      p.addEventListener('click', () => { picked.has(s) ? picked.delete(s) : picked.add(s); p.setAttribute('aria-pressed', String(picked.has(s))); make.disabled = !picked.size; make.textContent = picked.size ? `Make a team of ${picked.size}` : 'Make a team'; });
      list.append(p);
    });
    const name = h('input', 'lr-in'); name.placeholder = 'Team name'; name.addEventListener('keydown', e => e.stopPropagation());
    const make = btn('btn primary', 'Make a team', () => {
      const ss = [...picked];
      if (!ss.length) return;
      const first = ss[0].row, repo = (first.repo && first.repo.root) || first.cwd || '';
      commit(sv, async () => { const res = await makeTeam(name.value.trim() || ss[0].project || ss[0].name, repo, ss.map(s => s.id)); if (res.ok) closeLens(); return res; });
    });
    make.disabled = true;
    // the sessions to pick fill the row; the name and the act sit on their own line under them, never squeezed beside the list
    const go = h('div', 'lr-ctl'); go.append(name, make);
    ctl.append(list); r.append(go); body.append(r);
  }

  function newLens(body, what) {
    const draft = what.draft ??= { name: '', defaultName: `team-${T.teams.length + 1}`, repo: T.repos[0] || '', target: null, builders: DEFAULT_BUILDERS };
    const name = row('Name'), i = h('input', 'lr-in'); i.placeholder = 'Team name'; i.value = draft.name;
    i.setAttribute('aria-label', 'Team name');
    i.addEventListener('keydown', e => e.stopPropagation()); i.addEventListener('input', () => { draft.name = i.value.trim(); });
    name.ctl.append(i); name.sv.remove(); body.append(name.r);
    const repo = row('Repo'); repo.sv.remove();
    repo.ctl.append(T.repos.length ? repoPicker(draft.repo, v => { draft.repo = v; }) : h('span', 'faint', 'No repo read yet')); body.append(repo.r);
    const model = row('Model', 'For the lead and builders'), login = row('Login', 'Optional pin for the whole team');
    model.sv.remove(); login.sv.remove();
    const showLogins = () => {
      const logins = draft.target ? loginsFor(draft.target) : [];
      login.r.hidden = !logins.length;
      if (logins.length) login.ctl.replaceChildren(loginPicker(logins, draft.target.account, account => { draft.target.account = account; }));
    };
    model.ctl.append(modelPicker(draft.target, next => {
      draft.target = { ...next, account: pinOn(draft.target, next, draft.target?.account) };
      showLogins();
      whyDisabled.hidden = true;
      start.removeAttribute('aria-describedby');
      start.disabled = false;
    }));
    showLogins();
    body.append(model.r, login.r);
    const cnt = row('Builders'); cnt.sv.remove();
    previewLineup(draft.builders);
    cnt.ctl.append(Deck.choice([1, 2, 3, 4].map(v => ({ v, label: String(v) })), draft.builders, v => {
      draft.builders = v;
      previewLineup(v);
      cnt.ctl.querySelector('.draft-map').replaceWith(lineup(v));
    }, { label: 'Builders' }), lineup(draft.builders));
    body.append(cnt.r);
    const go = row(''); go.r.querySelector('.lr-nm').remove();
    const start = btn('btn primary', 'Create and start', () => commit(go.sv, async () => {
      body.inert = true;
      start.disabled = true;
      const slots = [{ id: 'lead', role: 'Lead', ...draft.target, lead: true },
        ...Array.from({ length: draft.builders }, (_, k) => ({ id: 'builder-' + (k + 1), role: 'Builder', ...draft.target, lead: false }))];
      const res = await makeTeam(draft.name || draft.defaultName, draft.repo, [], slots);
      if (!res.ok) { body.inert = false; start.disabled = false; return res; }
      start.textContent = 'Starting members';
      const result = await startSlots(res.body, slots);
      // Creation is complete even if a start failed. Retry from the saved member, never from this form.
      if (openKey === what) closeLens();
      return result;
    }, 'Starting'));
    const whyDisabled = h('span', 'tm-reason', SP.launchable().length ? 'Required to start' : 'Connect a provider to start');
    whyDisabled.prepend(Deck.lamp('next'));
    model.r.insertBefore(whyDisabled, model.ctl);
    whyDisabled.id = 'tmStartReason';
    start.disabled = !draft.target;
    if (start.disabled) start.setAttribute('aria-describedby', whyDisabled.id);
    whyDisabled.hidden = !start.disabled;
    go.ctl.append(start); body.append(go.r);
  }

  function endedLens(body) {
    if (!T.ended.length) { const r = h('div', 'lr'); r.append(h('div', 'lr-nm faint', 'None')); body.append(r); return; }
    T.ended.forEach(e => {
      const { r, sv, ctl } = row(e.name, `${Deck.count(e.members, 'member')}${e.endedMs ? ` · ended ${ago(Date.now() - e.endedMs)} ago` : ''}`);
      if (e.repo) { const f = h('div', 'rows'), d = h('div'), repo = h('b', '', repoName(e.repo)); repo.title = e.repo; d.append(h('span', '', 'Repo'), repo); f.append(d); ctl.append(f); }
      ctl.append(btn('btn quiet', 'Restore', () => commit(sv, async () => { const res = await API.post('/api/teams/' + enc(e.id) + '/restore', {}); if (res.ok) { fresh.add(e.id); closeLens(); } return res; })));
      body.append(r);
    });
  }

  /* ---------- pressing ---------- */
  tm.addEventListener('click', e => {
    const a = e.target.closest('[data-open]'); if (!a || a.tagName === 'A') return;
    if (ins.open === a) { closeLens(); return; }
    const t = T.teams.find(x => x.id === a.dataset.team);
    const kind = a.dataset.open;
    if (kind === 'member') show(a, { kind, t, m: t.members.find(m => m.id === a.dataset.member) });
    else if (kind === 'team') show(a, { kind, t });
    else if (kind === 'messages') show(a, { kind, t, a: t.members.find(m => m.id === a.dataset.a), b: t.members.find(m => m.id === a.dataset.b) });
    else show(a, { kind });
  });

  /* ---------- the reads on their own clock ---------- */
  setInterval(() => { const st = $('#tmStatus span:last-child'); if (st) st.textContent = clockNow(); }, 30000);
  let reading = false;
  const readNow = async () => {
    if (reading || document.hidden || document.body.classList.contains('locked') || busy()) return;
    reading = true;
    try { await read(); } finally { reading = false; }
  };
  paintHead();
  SP.ready.then(readNow);
  setInterval(readNow, READ_MS);
  addEventListener('splice:signed-in', readNow);
})();
