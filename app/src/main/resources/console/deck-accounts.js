/* Accounts: the Night Deck multi-provider timeline, on splice's live reads. The field is a time axis:
   each account is a lane sitting where it becomes usable again (now, the days ahead, or needs sign-in). Drag a
   lane within its provider pool to change the order splice moves through them; press its name to inspect it in glass.
   The provider mixer bar lets you view all providers together or mix and match any subset. The left rail holds who is
   serving now, today's activity across active providers and who comes back next; the right rail keeps the other
   providers and their Desktop harness controls. The composer asks the manager.

   Reads, every minute and again after each act: /api/accounts, /api/auth/{head}/order (per multi-login head),
   /api/sessions (who is on which account, and the moves onto it), /api/keys, /api/economics (today by hour, per provider), and
   proactive /api/auth/{head}/resets for eligible logins. Writes go to: order (PUT …/order), Use now
   (POST …/switch), rename (PUT /api/accounts/names/{ref}, or PATCH …/accounts/{label}), Sign out
   (DELETE …/accounts/{label}), limit resets (POST …/reset), and sign-in through api.js's SIGNIN steps (POST …/login). */
(() => {
  'use strict';
  const { $, h, fmt, money, pct, px, iconBtn } = Deck, DH = window.DESKTOP_HARNESSES;
  const READ_MS = 60000, PENDING_MS = 2000, HOUR = 3600000, DAY = 24 * HOUR;
  const AXIS_T = 0.8;                                 /* share of the centre given to time; the rest is "needs sign-in" */
  const TIMELINE_KEY = 'splice.accounts.timeline';
  const enc = encodeURIComponent;
  const why = res => (res.status === 0 ? 'splice is not answering' : (res.body && (res.body.error || res.body.reason)) || 'splice answered ' + res.status);
  const STATE = Deck.STATES;
  const lamp = st => Deck.lamp(st);
  const clockOf = d => d.toLocaleTimeString('en-US', { hour: 'numeric', minute: '2-digit' }).replace(':00', '');
  const whenOf = d => d.toLocaleDateString('en-US', { weekday: 'short' }) + ' ' + clockOf(d);
  const stateWord = a => a.state === 'limit' ? (a.until ? 'back ' + whenOf(a.until) : 'at a limit') : STATE[a.state].word;
  const lim = (a, w) => (a.limits || []).find(l => l.window === w) || null;
  const rawIdOf = r => r.selector_key || r.label;
  const canLogin = p => !!(p && p.route && p.accountLogin);
  const loginProviders = () => SPLICE.providers.filter(canLogin);
  /** the provider a login pool's head runs; a head the gateway names no provider for stands as its own */
  const providerOfHead = hd => SPLICE.providerOf(hd) || { id: 'local', key: hd, name: 'Another provider', head: hd, heads: [hd], family: null, auth: null, color: 'var(--p-local)', models: [] };
  const rowHead = r => (r.heads || [])[0] || r.provider;
  /** the provider a login row belongs to: its head's, else the one it names */
  const providerOfRow = r => ((r.heads || []).length ? providerOfHead(r.heads[0]) : SPLICE.providers.find(p => p.key === r.provider) || providerOfHead(rowHead(r)));
  /** a provider by its key, as the mixer and its filter hold it */
  const providerByKey = k => SPLICE.providers.find(p => p.key === k) || [...pools.values()].map(x => x.provider).find(p => p.key === k) || providerOfHead(k);
  const labelOn = (r, hd) => (r.account_labels && r.account_labels[hd]) || r.selector_key || r.label;
  /** where a session's login is listed: its provider for a door session, else its head */
  const loginKey = x => x.account_provider || x.head;
  /** whether [r] is the login [label] names under [key], a head or a provider */
  const isLogin = (r, key, label) => [(r.heads || []).includes(key) && labelOn(r, key), (r.gateway_labels || {})[key], r.provider === key && (r.selector_key || r.label)]
    .filter(Boolean).includes(label);
  const editable = a => !!(a.row.can_rename && (a.row.ref || a.row.edit_target));
  const removable = a => !!(a.row.can_remove && a.row.edit_target);
  const canSignIn = a => a.state === 'out' && canLogin(a.of);
  const canSwitch = a => a.pool > 1 && (a.state === 'ready' || a.state === 'next');

  /* ---------- persisted timeline filter: null = All providers, Set<providerKey> = custom mix ---------- */
  function loadFilter() {
    try {
      const raw = localStorage.getItem(TIMELINE_KEY);
      if (!raw || raw === 'all') return null;
      const arr = JSON.parse(raw);
      if (Array.isArray(arr) && arr.length) return new Set(arr.filter(x => typeof x === 'string' && x));
    } catch (err) { API.recordError('accounts.loadTimelineFilter', err); }
    return null;
  }
  function saveFilter(set) {
    try { localStorage.setItem(TIMELINE_KEY, set && set.size ? JSON.stringify([...set]) : 'all'); } catch (err) { API.recordError('accounts.saveTimelineFilter', err); }
  }
  let timelineFilter = loadFilter();

  /* ---------- live state: all accounts grouped by head, active timeline, and right rail ---------- */
  let rows = [], sessions = [], keys = [], econ = [], econRead = null, pendingTimer = null, readOk = null, headPools = {};
  let pools = new Map();                 /* headKey -> { head, provider, accounts, order }: a pool is one command's logins */
  /** the heads whose login pools belong to [p] */
  const poolsOf = p => [...pools.keys()].filter(hd => pools.get(hd).provider.key === p.key);
  let timeline = { accounts: [], activeHeads: [], multiProvider: false, today: { requests: 0, dollars: 0, value: 0, hours: [] } };
  let byId = {}, order = [];
  /* the other providers' logins, by their place in the right rail, and the row each is drawn as */
  let railById = {};
  const railRefs = {};
  const acct = id => byId[id] || railById[id];
  const adding = id => (id === 'add' ? { p: null } : typeof id === 'string' && id.startsWith('add:') ? { p: SPLICE.providers.find(x => x.key === id.slice(4)) || null } : null);
  const signKeyOf = id => { const ad = adding(id); if (ad) return id; const a = acct(id); return a ? a.key : id; };

  function windows(r) {
    const out = [], at = s => (s ? new Date(s * 1000) : null);
    if (r.five_hour_used_percent != null) out.push({ window: '5 hours', used: r.five_hour_used_percent / 100, reset: at(r.five_hour_reset_epoch_seconds) });
    if (r.seven_day_used_percent != null) out.push({ window: 'Week', used: r.seven_day_used_percent / 100, reset: at(r.seven_day_reset_epoch_seconds) });
    for (const m of r.seven_day_models || []) out.push({ window: m.model, used: m.used_percent / 100, reset: at(m.resets_at) });
    return out;
  }
  function accountOf(r, hd, serving, next, poolSize, prov) {
    const rawId = rawIdOf(r), key = hd + '/' + rawId, id = 'lane:' + key, limits = windows(r);
    const full = limits.filter(l => l.used >= 1 && l.reset && l.reset > new Date());
    // how long the pool holds this login out, which its own row does not say
    const held = (headPools[hd]?.account_pool?.accounts || []).find(x => x.label === labelOn(r, hd))?.blocked_until_epoch_seconds;
    const backs = full.map(l => +l.reset);
    if (held * 1000 > Date.now()) backs.push(held * 1000);
    const signedOut = r.credential_present === false || (r.last_read_failure && r.last_read_failure.reason === 'signed_out');
    const until = backs.length ? new Date(Math.max(...backs)) : null;
    const state = signedOut ? 'out' : until || r.available === false ? 'limit' : rawId === serving ? 'serving' : rawId === next ? 'next' : 'ready';
    const on = sessions.filter(x => isLogin(r, loginKey(x), x.account));
    const today = new Date(); today.setHours(0, 0, 0, 0);
    const moves = sessions.filter(x => x.account_switch && isLogin(r, loginKey(x), x.account_switch.to) && (x.account_switch.at_epoch_millis || 0) >= +today)
      .map(x => [clockOf(new Date(x.account_switch.at_epoch_millis)), x.name || x.title || x.session_id.slice(0, 8), 'from ' + nameOfLabel(loginKey(x), x.account_switch.from)]);
    return { id, key, rawId, head: hd, pool: poolSize, of: prov, row: r, name: nameOf(r), login: r.email || r.label || '', state, until, limits,
      sessions: on.length, sessionNames: on.map(x => x.name || x.title || x.session_id.slice(0, 8)), moves: moves.length ? moves : null };
  }
  /** who a login is, for the line under its name: its provider where several show, then the login itself */
  const whereOf = (a, withProvider) => [withProvider ? a.of.name : null, a.login].filter(Boolean).join(' · ');
  /** a login as /api/accounts names it; logins nobody named, when there are two or more of them anywhere in the list, are
   *  told apart by one ordinal in the list's order (Account 1, Account 2), the same on every page */
  function nameOf(r) {
    const base = r.display_name || r.email || r.label;
    if (r.label_default !== true) return base;
    const unnamed = rows.filter(x => x.label_default === true);
    return unnamed.length > 1 ? base + ' ' + (unnamed.indexOf(r) + 1) : base;
  }
  function nameOfLabel(hd, label) {
    const r = rows.find(x => isLogin(x, hd, label));
    return r ? nameOf(r) : String(label || '').startsWith('native:') ? "Claude Code's own sign-in" : 'another login';
  }
  /** providers eligible for the timeline mixer: any provider with logins or login capability, and a pool whose head the
   *  gateway names no provider for */
  function mixerProviders() {
    const out = [], seen = new Set();
    for (const p of SPLICE.providers) {
      if (poolsOf(p).length || canLogin(p)) { out.push(p); seen.add(p.key); }
    }
    for (const pool of pools.values()) {
      if (!seen.has(pool.provider.key)) { out.push(pool.provider); seen.add(pool.provider.key); }
    }
    return out;
  }
  function effectiveFilter(mp) {
    if (!timelineFilter) return null;
    const valid = new Set(mp.map(p => p.key));
    const kept = [...timelineFilter].filter(k => valid.has(k));
    if (!kept.length) return null;
    return new Set(kept);
  }
  function computeTimeline() {
    const mp = mixerProviders(), filter = effectiveFilter(mp);
    const activeProvs = mp.filter(p => poolsOf(p).length && (!filter || filter.has(p.key)));
    const activeHeads = activeProvs.flatMap(poolsOf);
    const accounts = [];
    const nextOrder = [];
    for (const hd of activeHeads) {
      const pool = pools.get(hd);
      for (const id of pool.order) {
        const a = pool.byId[id];
        if (a) { accounts.push(a); nextOrder.push(id); }
      }
    }
    // today's requests on the active providers, or on every provider where none is active
    const econProvs = new Set((filter ? mp.filter(p => filter.has(p.key)) : activeProvs.length ? activeProvs : SPLICE.providers).map(p => p.key));
    const today = todayOf(k => econProvs.has(k));
    timeline = { accounts, activeHeads, activeProvs, multiProvider: activeProvs.length > 1, today, filter, mp };
    byId = Object.fromEntries(accounts.map(a => [a.id, a]));
    order = nextOrder;
  }

  async function read() {
    const [ac, ss, ks, ec] = await Promise.all([API.get('/api/accounts'), API.get('/api/sessions'), API.get('/api/keys'), hourlyTotals(), DH.read()]);
    readOk = ac.ok;
    if (!ac.ok) { paintHead(); return; }
    rows = (ac.body && ac.body.accounts) || [];
    if (ss.ok) sessions = ((ss.body && ss.body.sessions) || []).filter(x => x.availability === 'live' && x.account && x.head);
    if (ks.ok) keys = (ks.body && ks.body.keys) || [];
    econ = ec; econRead = true;

    const byHead = new Map();
    for (const r of rows) {
      const hd = rowHead(r);
      if (!byHead.has(hd)) byHead.set(hd, []);
      byHead.get(hd).push(r);
    }
    headPools = ac.body.head_pools || {};

    // a command with one login has no pool to order, and its order route refuses that with a 409
    const multiHeads = [...byHead.entries()].filter(([, list]) => list.length > 1).map(([hd]) => hd);
    const orderEntries = await Promise.all(multiHeads.map(async hd => {
      const o = await API.get('/api/auth/' + enc(hd) + '/order');
      return [hd, o.ok ? o.body : null];
    }));
    const orderByHead = new Map(orderEntries);

    const nextPools = new Map();
    for (const [hd, hRows] of byHead) {
      const prov = providerOfHead(hd);
      const oRead = orderByHead.get(hd) || null;
      const rawByLabel = label => { const r = hRows.find(x => labelOn(x, hd) === label); return r ? rawIdOf(r) : null; };
      const sel = hRows.find(r => r.selected === true);
      const picked = oRead && rawByLabel(oRead.next_target), after = oRead && rawByLabel(oRead.following_target);
      const serving = sel ? rawIdOf(sel) : picked;
      const next = sel && picked !== serving ? picked : after;
      // A login place may be visible without belonging to the selectable pool.
      const selectors = new Set(oRead?.effective_order || []);
      const members = hRows.filter(r => selectors.has(labelOn(r, hd)));
      const list = hRows.map(r => accountOf(r, hd, serving, next, members.includes(r) ? members.length : 0, prov));
      const poolById = Object.fromEntries(list.map(a => [a.id, a]));
      const ranked = ((oRead && oRead.effective_order) || []).map(rawByLabel).filter(Boolean).map(rid => 'lane:' + hd + '/' + rid).filter(id => poolById[id]);
      const poolOrder = [...new Set(ranked), ...list.map(a => a.id).filter(id => !ranked.includes(id))];
      // where splice names no login to serve, the one serving is the first in splice's own order with room, or the only
      // login there is; with several and no order, the page does not guess
      if (!list.some(a => a.state === 'serving')) {
        const first = (list.length === 1 ? poolOrder : ranked).map(id => poolById[id]).find(a => a.state === 'ready' || a.state === 'next');
        if (first) first.state = 'serving';
      }
      const unsaid = !list.some(a => a.state === 'serving') && list.some(a => a.state === 'ready');
      nextPools.set(hd, { head: hd, provider: prov, accounts: list, byId: poolById, order: poolOrder, unsaid });
    }
    const publish = () => {
      pools = nextPools;
      computeTimeline();
      if (!editing) rebuild();
    };
    // a lane being dragged moves among the lanes as they are drawn: what was read shows once it is let go
    if (drag) drag.publish = publish; else publish();
    prefetchResets();
    // a daemon still reading its history answers at once without it: ask again shortly, not at the next minute
    clearTimeout(pendingTimer);
    if (econ.some(hd => hd.read_pending)) pendingTimer = setTimeout(readNow, PENDING_MS);
  }
  /** the daemon's hourly totals per provider, by its key (/api/economics): sums over every request, however many there
   *  were, with the hours it could not read in not_read_hours. Empty when splice did not answer. */
  async function hourlyTotals() {
    const res = await API.getReady('/api/economics');
    const heads = (res.ok && res.body && res.body.heads) || [];
    return SPLICE.providers.flatMap(p => heads.filter(hd => hd.key === p.route).map(hd => ({ ...hd, key: p.key })));
  }
  /** today since this browser's midnight, by hour, on the providers [pick] chooses: requests, what they cost, their value.
   *  hours holds each hour's share of the busiest, or null where there is no reading: an hour splice has not read on
   *  every one of those providers, or one still to come. */
  function todayOf(pick) {
    const from = new Date(); from.setHours(0, 0, 0, 0);
    const upTo = Math.floor((Date.now() - +from) / HOUR) + 1, at = t => Math.floor((t - +from) / HOUR);
    // a day the clocks change on has 23 hours or 25
    const next = new Date(from); next.setDate(next.getDate() + 1);
    const hours = new Array(at(+next)).fill(0), unread = new Set();
    let whole = econ.length > 0;                      // splice answered with the day, not with a part still loading
    let requests = 0, dollars = 0, value = 0, pending = false, notRead = false;
    for (const hd of econ) {
      if (!pick(hd.key)) continue;
      if (hd.read_pending) pending = true;
      else if (hd.unavailable || (hd.not_read_hours || []).some(t => t >= +from)) notRead = true;
      if (hd.read_pending || hd.unavailable) whole = false;
      for (const t of hd.not_read_hours || []) unread.add(at(t));
      for (const b of hd.buckets || []) {
        if (b.hour < +from) continue;
        const i = at(b.hour);
        if (i < hours.length) hours[i] += b.turns || 0;
        requests += b.turns || 0; dollars += b.cost_usd || 0; value += b.plan_value_usd || 0;
      }
    }
    const known = i => whole && i < upTo && !unread.has(i), max = Math.max(1, ...hours.filter((_, i) => known(i)));
    // why today has no figure to show, in a sentence; empty when every hour of it was read
    const missing = pending ? 'Today’s usage is still loading' : notRead ? 'Part of today’s history could not be read' : '';
    return { requests, dollars, value, missing, hours: hours.map((v, i) => (known(i) ? v / max : null)), upTo };
  }

  /* ---------- time: the field is a time axis, from now to the end of the furthest day an account comes back ---------- */
  let AXIS_H = 96;
  function axis() {
    const now = Date.now(), backs = timeline.accounts.filter(a => a.state === 'limit' && a.until).map(a => +a.until);
    const end = new Date(Math.max(now + 4 * DAY, ...backs)); end.setHours(23, 59, 0, 0);
    AXIS_H = (end - now) / HOUR;
  }
  const hoursUntil = d => (d - Date.now()) / HOUR;
  const tOfHours = hr => (hr / AXIS_H) * AXIS_T;
  const tOf = a => a.state === 'out' ? AXIS_T + 0.025 : a.state === 'limit' && a.until ? tOfHours(hoursUntil(a.until)) : 0;
  const nowHour = () => { const d = new Date(); return d.getHours() + d.getMinutes() / 60; };

  const refs = {};
  const field = $('#field'), centre = $('#centre'), lanesEl = $('#lanes'), marks = $('#marks');
  const scaleEl = $('#scale'), mixerEl = $('#mixer'), starterEl = $('#starter'), addBtn = $('#addBtn');

  /* ---------- the field's marks: what the glass bends ---------- */
  function drawMarks() {
    marks.textContent = '';
    if (scaleEl.hidden || !order.length) return;
    const f = field.getBoundingClientRect(), c = centre.getBoundingClientRect();
    if (!c.width) return;
    const x0 = c.left - f.left, W = c.width, NOWH = nowHour();
    const pph = (AXIS_T * W) / AXIS_H;
    const xAt = hrs => x0 + hrs * pph;
    const add = (cls, x, text) => { const n = h('span', cls, text); n.style.setProperty('--x', x + 'px'); marks.append(n); return n; };
    const first = Math.ceil((-x0 / pph + NOWH) / 6) * 6 - NOWH, last = (f.width - x0) / pph;
    for (let hr = first; hr < last; hr += 6) {
      const clock = Math.round(NOWH + hr) % 24;
      const x = xAt(hr);
      if (hr > AXIS_H && x < x0 + W) continue;          /* the sign-in zone carries no time */
      add(clock === 0 ? 'mk day' : 'mk', x);
    }
    /* the past, left of now: today's requests by hour, drawn on the field under the rail's edge */
    const base = lanesEl.offsetTop + centre.offsetTop + lanesEl.offsetHeight;
    const done = timeline.today.hours.slice(0, timeline.today.upTo);
    done.forEach((v, i, all) => {
      if (v === null) return;
      const hr = i - all.length + (NOWH % 1), b = h('span', 'past');
      b.style.setProperty('--x', (xAt(hr) + 1) + 'px'); b.style.setProperty('--w', Math.max(1, pph - 2) + 'px');
      b.style.setProperty('--y', base + 'px'); b.style.setProperty('--v', v); marks.append(b);
    });
    add('mk now', x0);
    add('zone', x0 + AXIS_T * W);
    const lt = lanesEl.offsetTop + centre.offsetTop, lh = px('--lane-h');
    order.forEach((id, i) => { const n = h('span', 'laneline'); n.style.setProperty('--y', (lt + i * lh + lh / 2) + 'px'); marks.append(n); });
    /* the lines matter only where the accounts are read: fade them above and below, and soften them under the rails */
    const sc = scaleEl.offsetTop + centre.offsetTop;
    marks.style.setProperty('--fade-top', sc + 'px');
    marks.style.setProperty('--fade-bot', (lt + order.length * lh) + 'px');
    marks.style.setProperty('--c-left', x0 + 'px');
    marks.style.setProperty('--c-right', (x0 + W) + 'px');
  }
  function drawScale() {
    scaleEl.textContent = '';
    if (scaleEl.hidden) return;
    const put = (t, text, cls) => { const n = h('span', cls || '', text); n.style.setProperty('--t', t); scaleEl.append(n); };
    put(0, 'now');
    const day = new Date(); day.setHours(24, 0, 0, 0);
    for (; hoursUntil(day) < AXIS_H; day.setDate(day.getDate() + 1)) put(tOfHours(hoursUntil(day)), day.toLocaleDateString('en-US', { weekday: 'short' }));
    put(AXIS_T, 'needs sign-in', 'zone-label');
  }

  /* ---------- provider mixer bar ---------- */
  function renderMixer() {
    const mp = timeline.mp || [], filter = timeline.filter;
    const show = readOk !== false && rows.length > 0 && mp.length > 1;
    mixerEl.hidden = !show;
    mixerEl.textContent = '';
    if (!show) return;
    const allBtn = h('button', 'pm-pill press' + (!filter ? ' is-on' : ''));
    allBtn.type = 'button'; allBtn.dataset.prov = 'all'; allBtn.setAttribute('aria-pressed', String(!filter));
    allBtn.append(h('span', '', 'All'), h('span', 'pm-n', String(rows.length)));
    mixerEl.append(allBtn);
    for (const p of mp) {
      const cnt = poolsOf(p).reduce((s, hd) => s + pools.get(hd).accounts.length, 0);
      const on = !!(filter && filter.has(p.key));
      const b = h('button', 'pm-pill press' + (on ? ' is-on' : ''));
      b.type = 'button'; b.dataset.prov = p.key; b.setAttribute('aria-pressed', String(on));
      b.style.setProperty('--pc', p.color);
      b.append(h('i', 'pdot'), h('span', '', p.name), h('span', 'pm-n', String(cnt)));
      mixerEl.append(b);
    }
  }
  function toggleProviderFilter(key) {
    const mp = timeline.mp || [];
    if (key === 'all') {
      timelineFilter = null;
    } else {
      const cur = effectiveFilter(mp);
      if (!cur) {
        timelineFilter = new Set([key]);
      } else if (cur.has(key)) {
        cur.delete(key);
        timelineFilter = cur.size ? cur : null;
      } else {
        cur.add(key);
        timelineFilter = mp.every(p => cur.has(p.key)) ? null : cur;
      }
    }
    saveFilter(timelineFilter);
    computeTimeline();
    rebuild();
  }

  /* ---------- starter onboarding & filter-empty views ---------- */
  function renderStarter() {
    const isFirstRun = readOk === true && rows.length === 0;
    const isFilterEmpty = readOk !== false && rows.length > 0 && timeline.accounts.length === 0;
    const showStarter = isFirstRun || isFilterEmpty;
    scaleEl.hidden = showStarter;
    lanesEl.hidden = showStarter;
    starterEl.hidden = !showStarter;
    starterEl.textContent = '';
    if (!showStarter) return;

    if (isFilterEmpty) {
      const filter = timeline.filter;
      const onlyKey = filter && filter.size === 1 ? [...filter][0] : null;
      const onlyProv = onlyKey ? providerByKey(onlyKey) : null;
      const box = h('div', 'filter-empty');
      box.append(
        h('h2', '', onlyProv ? 'No ' + onlyProv.name + ' accounts yet' : 'No accounts in selected providers'),
        h('p', '', onlyProv ? 'Sign in to connect a ' + onlyProv.name + ' account, or view all connected providers.' : 'Switch back to all providers to see your connected accounts.')
      );
      const acts = h('div', 'filter-empty-acts');
      if (onlyProv && canLogin(onlyProv)) {
        const add = h('button', 'btn primary press', 'Add ' + onlyProv.name + ' account');
        add.type = 'button'; add.dataset.emptyAdd = onlyProv.key;
        acts.append(add);
      }
      const all = h('button', 'btn press', 'Show all providers');
      all.type = 'button'; all.dataset.act = 'show-all';
      acts.append(all);
      box.append(acts);
      starterEl.append(box);
      return;
    }

    const intro = h('div', 'st-intro');
    intro.append(
      h('div', 'eyebrow', 'Getting started'),
      h('h2', '', 'Welcome to Splice'),
      h('p', '', 'Connect your first provider account to track usage limits, rotate logins automatically, and route your coding tools.')
    );

    const step1 = h('div', 'st-step');
    const h1 = h('div', 'st-step-h');
    h1.append(h('span', 'st-num', '01'), h('h3', '', 'Sign in to a provider'));
    step1.append(h1);
    const grid = h('div', 'st-grid');
    const lp = loginProviders();
    for (const p of lp) {
      const card = h('button', 'st-card press'); card.type = 'button'; card.dataset.startAdd = p.key;
      card.style.setProperty('--pc', p.color);
      const top = h('div', 'st-card-top'); top.append(h('i'), h('b', '', p.name));
      card.append(top, h('span', 'st-card-go', 'Sign in'));
      grid.append(card);
    }
    const apiCard = h('a', 'st-card press'); apiCard.href = 'providers.html';
    apiCard.style.setProperty('--pc', 'var(--prussian)');
    const apiTop = h('div', 'st-card-top'); apiTop.append(h('i'), h('b', '', 'API keys & local models'));
    apiCard.append(apiTop, h('span', 'st-card-cmd', 'Keys, Ollama, custom endpoints'), h('span', 'st-card-go', 'Open Providers'));
    grid.append(apiCard);
    step1.append(grid);

    const step2 = h('div', 'st-step');
    const h2 = h('div', 'st-step-h');
    h2.append(h('span', 'st-num', '02'), h('h3', '', 'Connect your coding tools'));
    step2.append(h2);
    const tools = h('div', 'st-tools');

    const term = h('div', 'st-tool');
    const termP = h('p');
    termP.append('Run ', h('code', '', 'claude'), ' (or ', h('code', '', 'splice setup'), ') in your terminal to route sessions through Splice.');
    term.append(h('b', '', 'Terminal'), termP);

    const desk = h('div', 'st-tool');
    const deskP = h('p');
    deskP.append('Run ', h('code', '', 'splice desktop on'), ' to connect Claude Desktop’s Code tab to your gateway.');
    desk.append(h('b', '', 'Claude Desktop'), deskP);

    const cfg = h('div', 'st-tool');
    const links = h('div', 'st-links');
    const lProv = h('a', '', 'Providers'); lProv.href = 'providers.html';
    const lSet = h('a', '', 'Settings'); lSet.href = 'settings.html';
    links.append(lProv, lSet);
    cfg.append(h('b', '', 'Routing & policies'), h('p', '', 'Configure model routing, fallback order, and desktop harnesses.'), links);

    tools.append(term, desk, cfg);
    step2.append(tools);
    starterEl.append(intro, step1, step2);
  }

  /* ---------- lanes ---------- */
  function figure(label, l, pc) {
    const f = h('div', 'fig' + (l.used >= 1 ? ' full' : ''));
    const row = h('div', 'row'), m = h('span', 'meter'), i = h('i');
    row.append(h('span', 'lbl', label));
    i.style.setProperty('--u', Math.min(1, l.used)); if (pc) m.style.setProperty('--pc', pc);
    m.append(i); row.append(m, h('span', 'pct', pct(l.used)));
    f.append(row);
    return { el: f, fill: i, pct: row.lastChild };
  }
  function resetSummary(a) {
    if (!hasResets(a)) return null;
    const r = resetsOf.get(a.key);
    if (!r || r.state !== 'read' || !r.login) return null;
    const kinds = (r.login.kinds || []).filter(k => k.left > 0);
    if (!kinds.length) return null;
    const usable = kinds.filter(k => k.usable_now).reduce((n, k) => n + k.left, 0);
    const total = kinds.reduce((n, k) => n + k.left, 0);
    return { usable, total };
  }
  function resetSummaryKey(a) {
    const rs = resetSummary(a);
    return rs ? rs.usable + '/' + rs.total : '';
  }
  function resetBadgeEl(a) {
    const rs = resetSummary(a);
    if (!rs) return null;
    const usable = rs.usable > 0;
    const n = usable ? rs.usable : rs.total;
    const b = h('button', 'reset-badge press' + (usable ? ' is-usable' : ''));
    b.type = 'button'; b.dataset.act = 'resets'; b.dataset.usable = String(usable);
    const detail = usable
      ? Deck.count(rs.usable, 'limit reset') + ' usable now' + (rs.total > rs.usable ? ' (' + rs.total + ' total)' : '') + ' — inspect'
      : Deck.count(rs.total, 'limit reset') + ' available (not usable yet) — inspect';
    b.title = detail;
    b.setAttribute('aria-label', a.name + ': ' + detail);
    b.append(h('i'), h('span', '', Deck.count(n, 'reset')));
    return b;
  }
  function buildLane(a) {
    const lane = h('div', 'lane'); lane.dataset.id = a.id; lane.dataset.head = a.head; lane.tabIndex = 0; lane.setAttribute('role', 'listitem');
    lane.style.setProperty('--pc', a.of.color);
    lane.setAttribute('aria-label', a.name + ', ' + stateWord(a));
    const mark = h('div', 'mark'); mark.style.setProperty('--t', tOf(a));
    const lp = lamp(a.state), who = h('div', 'who'), top = h('div', 'who-top'), sub = h('div', 'who-sub'), nm = h('span', 'nm', a.name), st = h('span', 'st', stateWord(a));
    st.style.setProperty('--c', STATE[a.state].c);
    top.append(nm);
    if (timeline.multiProvider) {
      const tag = h('span', 'prov-tag'); tag.style.setProperty('--pc', a.of.color);
      tag.append(h('i'), h('span', '', a.of.name));
      top.append(tag);
    }
    sub.append(st);
    const r = { lane, mark, nm, st, sub, lamp: lp, resetSlot: null };
    if (a.state !== 'out') {
      const badge = resetBadgeEl(a);
      if (badge) { r.resetSlot = badge; sub.append(badge); }
    }
    who.append(top, sub);
    mark.append(lp, who);
    if (canSignIn(a)) {
      const b = h('button', 'btn press', 'Sign in'); b.type = 'button'; b.dataset.act = 'signin';
      mark.append(b);
    } else {
      const figs = h('div', 'figs');
      const w = lim(a, 'Week'), model = a.limits.find(l => l.window !== 'Week' && l.window !== '5 hours');
      if (w) { r.week = figure('Week', w, a.of.color); figs.append(r.week.el); }
      if (model) { r.model = figure(model.window, model, a.of.color); figs.append(r.model.el); }
      if (figs.childElementCount) mark.append(figs);
    }
    const tools = h('div', 'lane-tools');
    const more = iconBtn('more', 'More for ' + a.name); more.dataset.act = 'menu';
    tools.append(more);
    if (a.pool > 1) {
      const grip = iconBtn('grip', 'Drag to reorder'); grip.classList.add('grip'); grip.dataset.act = 'grip';
      tools.append(grip);
    }
    if (canSwitch(a)) { const u = h('button', 'btn press', 'Use now'); u.type = 'button'; u.dataset.act = 'use'; tools.append(u); }
    /* what a change on this lane did: Saving, then what splice answered, in the kit's one place for it */
    r.sv = Deck.saveState({ rest: () => '' }); r.sv.classList.add('lane-sv');
    const told = TOLD.get(a.key);
    if (told && (!told.until || told.until > Date.now())) { r.sv.set(told.state, told.word); lane.classList.add('is-saving'); }
    tools.append(r.sv);
    mark.append(tools);
    lane.append(mark);
    refs[a.id] = r;
    return lane;
  }
  function placeFlips() {
    if (lanesEl.hidden) return;
    const W = centre.clientWidth, lampW = px('--lamp');
    for (const id of order) {
      const r = refs[id]; if (!r) continue;
      r.mark.classList.remove('flip');
      r.mark.style.removeProperty('--mark-dx');
      const x = tOf(byId[id]) * W, w = r.mark.getBoundingClientRect().width;
      const flip = x + w > W && x > W - x;
      if (flip) {
        r.mark.classList.add('flip');
        const overLeft = (w - lampW) - x;
        if (overLeft > 0) r.mark.style.setProperty('--mark-dx', Math.ceil(overLeft) + 'px');
      } else if (x + w > W) {
        r.mark.style.setProperty('--mark-dx', -Math.ceil(Math.min(x, x + w - W)) + 'px');
      }
    }
  }
  function renderLanes() {
    for (const k of Object.keys(refs)) delete refs[k];
    lanesEl.textContent = '';
    if (lanesEl.hidden) return;
    order.forEach(id => lanesEl.append(buildLane(byId[id])));
  }
  /** surgically updates inline reset badges on the lane and left rail when a background reset read lands */
  function paintResetIndicators(aKey) {
    const id = 'lane:' + aKey, a = byId[id], r = refs[id];
    if (a && r && a.state !== 'out') {
      if (r.resetSlot) { r.resetSlot.remove(); r.resetSlot = null; }
      const badge = resetBadgeEl(a);
      if (badge) { r.resetSlot = badge; r.sub.append(badge); }
      placeFlips();
    }
    renderServing();
    renderBack();
  }
  /** a change on a lane says what splice answered: Saving, then Applied, or Not saved with why */
  // what splice last answered for each account key, kept across redraws until read
  const TOLD = new Map();
  async function said(id, send) {
    const a = acct(id), key = a ? a.key : id;
    const r = refs[id] || (a && refs['lane:' + a.key]);
    TOLD.set(key, { state: 'saving' });
    if (r) { r.lane.classList.add('is-saving'); r.sv.set('saving'); }
    const res = await send();
    const ms = px('--dur') * (res.ok ? 8 : 24);
    TOLD.set(key, res.ok ? { state: 'applied', until: Date.now() + ms } : { state: 'refused', word: why(res), until: Date.now() + ms });
    const now = refs[id] || (a && refs['lane:' + a.key]) || r;
    if (now && now.sv) {
      if (res.ok) now.sv.set('applied'); else now.sv.set('refused', why(res));
      setTimeout(() => { const l = refs[id] || (a && refs['lane:' + a.key]); l && l.lane.classList.remove('is-saving'); }, ms);
    }
    if (railById[id]) {
      // a login in the right rail also reports its result on the composer line
      composer.note(res.ok ? 'idle' : 'stalled', res.ok ? 'Applied to ' + railById[id].name : 'Not saved: ' + why(res), ms);
    }
    return res;
  }

  /* ---------- left rail ---------- */
  const left = {};
  function scopeLabel() {
    const ap = timeline.activeProvs || [], filter = timeline.filter;
    if (ap.length === 1) return ap[0].name;
    if (filter && filter.size === 1) return providerByKey([...filter][0]).name;
    return null;
  }
  function renderServing() {
    const servingAll = timeline.accounts.filter(x => x.state === 'serving');
    const a = servingAll.slice().sort((x, y) => y.sessions - x.sessions)[0] || null;
    const s = $('#serving');
    s.textContent = '';
    s.append(h('h2', 'eyebrow', 'Serving now'));
    if (!a) {
      const sc = scopeLabel();
      const emptyMsg = readOk === false ? 'splice is not answering' : rows.length === 0 ? 'No account connected yet.'
        : timeline.activeHeads.some(hd => pools.get(hd).unsaid) ? 'Splice did not say which account is serving.' : sc ? 'No ' + sc + ' account is serving.' : 'No account is serving.';
      s.append(h('p', 'faint small', emptyMsg));
      return;
    }
    const lede = h('div', 'lede'); lede.append(lamp('serving'), h('span', '', a.name)); s.append(lede);
    const where = whereOf(a, timeline.multiProvider);
    if (where) s.append(h('div', 'mono small quiet', where));
    for (const l of a.limits) {
      const box = h('div', 'lim' + (l.used >= 1 ? ' full' : ''));
      const top = h('div', 'top'); top.append(h('span', '', l.window + (l.reset ? ' · resets ' + whenOf(l.reset) : '')), h('span', 'mono', pct(l.used)));
      const m = h('span', 'meter'), i = h('i'); i.style.setProperty('--u', Math.min(1, l.used)); m.style.setProperty('--pc', a.of.color); m.append(i);
      box.append(top, m); s.append(box);
    }
    const kv = h('div', 'kv'); kv.append(h('span', 'quiet', 'Sessions on it'), h('span', 'mono', String(a.sessions)));
    s.append(kv);
    const rs = resetSummary(a);
    if (rs) {
      const rkv = h('div', 'kv');
      const rb = h('button', 'serving-rs' + (rs.usable > 0 ? ' is-usable' : ''), Deck.count(rs.usable > 0 ? rs.usable : rs.total, 'reset'));
      rb.type = 'button'; rb.dataset.openAcct = a.id;
      rkv.append(h('span', 'quiet', 'Limit resets'), rb);
      s.append(rkv);
    }
    const others = servingAll.filter(x => x.id !== a.id);
    if (others.length) {
      const box = h('div', 'serving-others');
      for (const o of others) {
        const b = h('button', 'serving-other'); b.type = 'button'; b.dataset.openAcct = o.id;
        b.style.setProperty('--pc', o.of.color);
        b.append(h('i'), h('span', 'so-nm', o.name), h('span', 'so-prov', o.of.name));
        box.append(b);
      }
      s.append(box);
    }
  }
  function renderToday() {
    const s = $('#today'), t = timeline.today, n = timeline.accounts.length;
    const sc = scopeLabel();
    s.textContent = '';
    s.append(h('h2', 'eyebrow', sc ? 'Requests today on ' + sc : 'Requests today'));
    const shown = econ.length && !t.missing;
    left.req = h('div', 'big', shown ? fmt(t.requests) : '—');
    left.spend = h('div', 'mono small quiet', econRead === null ? 'Today’s usage is still loading' : !econ.length ? 'Today’s usage could not be read' : t.missing || money(t.dollars) + ' spent' + (t.value ? ' · ' + money(t.value) + ' at API prices' : ''));
    const bars = h('div', 'bars'); bars.setAttribute('role', 'img'); bars.style.setProperty('--hours', t.hours.length);
    const past = t.hours.slice(0, t.upTo), gaps = past.filter(v => v === null).length;
    bars.setAttribute('aria-label', 'Requests by hour' + (!gaps ? '' : gaps === past.length ? ', none read yet' : `, ${Deck.count(gaps, 'hour')} not read`));
    for (const v of t.hours) { const b = h('i', v === null ? 'is-unread' : ''); if (v !== null) b.style.setProperty('--v', v); bars.append(b); }
    const atLim = timeline.accounts.filter(a => a.state === 'limit').length, out = timeline.accounts.filter(a => a.state === 'out').length;
    const k1 = h('div', 'kv'); k1.append(h('span', 'quiet', 'Logins at a limit'), h('span', 'mono', atLim + ' of ' + n));
    const k2 = h('div', 'kv'); k2.append(h('span', 'quiet', 'Signed out'), h('span', 'mono', out + ' of ' + n));
    s.append(left.req, left.spend, bars, h('div'), k1, k2);
  }
  function renderBack() {
    const ul = $('#backList'); ul.textContent = '';
    const rank = a => a.state === 'serving' ? -2 : a.state === 'next' ? -1 : a.state === 'ready' ? 0 : a.state === 'limit' ? (a.until ? hoursUntil(a.until) : 1e8) : 1e9;
    [...timeline.accounts].sort((x, y) => rank(x) - rank(y)).forEach(a => {
      const li = h('li'); li.dataset.id = a.id; li.tabIndex = 0;
      const nmWrap = h('span', 'back-nm');
      if (timeline.multiProvider) {
        const dot = h('i', 'back-pdot'); dot.style.setProperty('--pc', a.of.color); dot.title = a.of.name;
        nmWrap.append(dot);
      }
      nmWrap.append(h('span', '', a.name));
      const end = h('span', 'back-end');
      const rs = resetSummary(a);
      if (rs) {
        const rEl = h('span', 'back-rs' + (rs.usable > 0 ? ' is-usable' : ''), Deck.count(rs.usable > 0 ? rs.usable : rs.total, 'reset'));
        rEl.title = rs.usable > 0 ? Deck.count(rs.usable, 'limit reset') + ' usable now' : Deck.count(rs.total, 'limit reset') + ' available';
        end.append(rEl);
      }
      end.append(h('span', 'when', a.state === 'limit' && a.until ? whenOf(a.until) : STATE[a.state].word));
      li.append(lamp(a.state), nmWrap, end);
      ul.append(li);
    });
  }

  /* ---------- right rail: other providers ---------- */
  function renderProviders() {
    const rail = $('.rail-r'); rail.textContent = '';
    railById = {}; for (const k of Object.keys(railRefs)) delete railRefs[k];
    const others = SPLICE.providers.filter(p => p.family !== 'anthropic');
    // a provider whose Desktop sessions take the Antigravity harness carries that harness's switch in its own section
    const agyFam = DH.family('antigravity');
    const agyOwn = !!agyFam && others.some(p => { const dh = DH.of(p.key, p.family); return dh && dh.family === agyFam; });
    const agy = agyOwn ? null : antigravity();
    if (!others.length && !agy) { const s = h('section', 'sec'); s.append(h('p', 'faint small', 'No other provider.')); rail.append(s); return; }
    for (const p of others) {
      const s = h('section', 'sec prov'); s.style.setProperty('--pc', p.color);
      // what the gateway serves of it
      const served = p.unbuilt ? 'Could not start' : p.desktopOnly ? 'Desktop only' : p.served ? Deck.count(p.served, 'model') + ' served' : 'Not served';
      const hd = h('div', 'hd'); hd.append(h('span', 'lamp'), h('b', '', SPLICE.label(p)), h('span', 'cmd', served));
      s.append(hd);
      const mine = rows.filter(r => providerOfRow(r) === p);
      if (econ.some(x => x.key === p.key)) {
        const t = todayOf(k => k === p.key);
        s.append(h('div', 'mono small quiet', t.missing || Deck.count(t.requests, 'request') + ' today' + (t.dollars ? ' · ' + money(t.dollars) : '')));
      }
      // /api/accounts lists logins only under a legacy head's key; until it lists them by provider, the rail says so
      if (p.unbuilt) s.append(h('div', 'small faint', 'Splice could not start it · ' + p.unbuilt));
      else if (!mine.length && !p.heads.length) { const d = h('div', 'small faint'); d.append(SPLICE.sentence(p.status === 'needs_signin' ? 'Not signed in' + (p.detail ? ' · ' + p.detail : '') : 'Logins not reported')); s.append(d); }
      for (const r of mine) {
        const key = rowHead(r) + '/' + rawIdOf(r);
        const lane = pools.get(rowHead(r)).byId['lane:' + key];
        const a = { ...lane, id: 'rail:' + key }, row = h('div', 'acct');
        railById[a.id] = a;
        row.dataset.id = a.id; row.tabIndex = 0; row.setAttribute('role', 'button'); row.setAttribute('aria-label', 'Inspect ' + a.name);
        const word = a.state === 'serving' ? 'serving' : a.state === 'next' ? 'ready' : stateWord(a);
        const st = h('span', 'st', word); st.style.setProperty('--c', STATE[a.state === 'ready' || a.state === 'next' ? 'ready' : a.state].c);
        const who = h('span', '', a.name + (r.plan ? ' · ' + r.plan : '')); who.title = who.textContent; row.append(who, st);
        railRefs[a.id] = { row, nm: who, plan: r.plan ? ' · ' + r.plan : '' };
        if (openId === a.id) row.classList.add('is-open');
        s.append(row);
        if (!a.limits.length) s.append(h('div', 'small faint', 'No limits reported'));
        for (const l of a.limits) {
          const box = h('div', 'lim' + (l.used >= 1 ? ' full' : ''));
          const top = h('div', 'top'); top.append(h('span', 'small quiet', l.window + (l.reset ? ' · ' + whenOf(l.reset) : '')), h('span', 'mono', pct(l.used)));
          const m = h('span', 'meter'), i = h('i'); i.style.setProperty('--u', Math.min(1, l.used)); m.append(i);
          box.append(top, m); s.append(box);
        }
      }
      const own = [p.key, ...p.heads];
      for (const k of keys.filter(x => (x.heads || []).some(k2 => own.includes(k2)) || own.includes(x.head))) {
        const row = h('div', 'acct'), st = h('span', 'st', k.source === 'missing' ? 'no key' : 'key set');
        st.style.setProperty('--c', STATE[k.source === 'missing' ? 'out' : 'ready'].c);
        row.append(h('span', '', 'API key · ' + k.name), st);
        s.append(row);
      }
      const dh = DH.of(p.key, p.family);
      if (dh) s.append(harnessRow(dh, dh.family));
      // a provider that signs in with a login takes another one here; a key is added on Providers
      if (canLogin(p)) {
        const add = h('button', 'btn quiet press rail-add', p.accountLogin === 'add' ? 'Add login' : 'Sign in'); add.type = 'button'; add.dataset.add = p.key;
        add.setAttribute('aria-label', p.accountLogin === 'add' ? 'Add a ' + p.name + ' login' : 'Sign in to ' + p.name);
        railRefs['add:' + p.key] = { row: add };
        s.append(add);
      }
      rail.append(s);
    }
    if (agy) rail.append(agy);
  }

  /* ---------- a provider's Desktop harness (deck-desktop-harnesses.js) ---------- */
  let harnessSaving = false;
  function harnessRow(dh, fam) {
    const box = h('div', 'harness');
    const row = h('div', 'acct'), st = h('span', 'st', dh.enabled ? dh.name : 'Off');
    st.style.setProperty('--c', dh.enabled ? 'var(--ink-quiet)' : STATE.out.c);
    row.append(h('span', 'quiet small', 'Desktop sessions'), st);
    box.append(row);
    const acts = h('div', 'harness-acts');
    if (fam && fam.toggleable) acts.append(harnessBtn(fam.family, { enabled: !fam.enabled }, fam.enabled ? 'Turn off' : 'Turn on', fam.title));
    else if (fam && fam.choices.length > 1) {
      const other = fam.choices.find(id => id !== fam.harness);
      acts.append(harnessBtn(fam.family, { harness: other }, 'Use ' + DH.name(other), fam.title));
    }
    const go = h('a', 'quiet small', 'Desktop harnesses'); go.href = 'settings.html#harnesses';
    acts.append(go);
    box.append(acts);
    const said = fam && DH.error(fam.family);
    if (said) box.append(h('div', 'small harness-why', said));
    else if (fam && fam.toggleable && DH.data && DH.data.restart_required) box.append(h('div', 'small faint', 'Restart splice to apply, then reopen Claude Desktop'));
    return box;
  }
  function harnessBtn(family, change, word, title) {
    const b = h('button', 'btn quiet press', harnessSaving ? 'Saving…' : word); b.type = 'button';
    b.dataset.harness = family; b.dataset.change = JSON.stringify(change);
    b.setAttribute('aria-label', word + ' · ' + title + ' in Claude Desktop');
    b.disabled = harnessSaving || DH.busy();
    return b;
  }
  function antigravity() {
    const fam = DH.family('antigravity');
    const held = (DH.data && DH.data.restart_required) || DH.error(fam ? fam.family : 'antigravity');
    if (!fam || !(fam.configured === true || !fam.enabled || held)) return null;
    const s = h('section', 'sec prov'); s.style.setProperty('--pc', 'var(--ink-faint)');
    const hd = h('div', 'hd'); hd.append(h('span', 'lamp'), h('b', '', fam.title), h('span', 'cmd', 'Desktop only'));
    s.append(hd, harnessRow({ harness: fam.harness, name: DH.name(fam.harness), enabled: fam.enabled }, fam));
    return s;
  }
  async function pressHarness(b) {
    if (harnessSaving || DH.busy()) return;
    harnessSaving = true; rebuild();
    try { await DH.save({ [b.dataset.harness]: JSON.parse(b.dataset.change) }); } finally { harnessSaving = false; rebuild(); }
  }

  /* ---------- inspection lens: the kit's glass, placed beside the account it opened from ---------- */
  const lens = Deck.glass('lens', field); lens.setAttribute('aria-label', 'Account'); lens.setAttribute('role', 'dialog');
  let openId = null, lensOff = null, addPick = null, addAnchor = null;
  const signs = new Map();             /* canonical key -> SIGNIN state */

  /* ---------- limit resets offered by the active pool ---------- */
  const RESET_REASK_MS = 10 * 60000, RESET_RETRY_MS = 60000, RESET_CONCURRENCY = 3;
  const resetsOf = new Map();          /* account key -> { state, login, why, arm, spending, said, again } */
  const hasResets = a => !!(a && a.state !== 'out' && headPools[a.head]?.reset_labels?.includes(labelOn(a.row, a.head)));
  async function readResets(a, said, force, quiet) {
    const hd = a.head; if (!hd) return;
    const seen = resetsOf.get(a.key);
    if (seen && (seen.state === 'reading' || seen.spending || (!force && Date.now() < seen.again))) return;
    const prevSummary = resetSummaryKey(a);
    resetsOf.set(a.key, { state: 'reading' });
    const res = await API.get('/api/auth/' + enc(hd) + '/resets?label=' + enc(labelOn(a.row, hd)));
    const now = Date.now();
    // a daemon that answers and lists nothing for this login (or lacks the resets route during prefetch) has no resets to show
    const unsupported = quiet && !res.ok && (res.status === 404 || res.status === 405 || res.status === 501);
    const login = res.ok ? (res.body && (res.body.logins || [])[0]) || { kinds: [] } : unsupported ? { kinds: [] } : null;
    resetsOf.set(a.key, login ? { state: 'read', login, said, again: now + (login.refusal ? RESET_RETRY_MS : RESET_REASK_MS) }
      : { state: 'failed', why: why(res), said, again: now + RESET_RETRY_MS });
    const openAcct = openId && acct(openId);
    if (openAcct && openAcct.key === a.key) refill();
    if (resetSummaryKey(a) !== prevSummary) paintResetIndicators(a.key);
  }
  let prefetchRunning = false;
  function prefetchResets() {
    if (prefetchRunning) return;
    const queue = [];
    for (const pool of pools.values()) {
      for (const a of pool.accounts) {
        if (!hasResets(a)) continue;
        const seen = resetsOf.get(a.key);
        if (seen && (seen.state === 'reading' || seen.spending || Date.now() < seen.again)) continue;
        queue.push(a);
      }
    }
    if (!queue.length) return;
    prefetchRunning = true;
    const workers = Array.from({ length: Math.min(RESET_CONCURRENCY, queue.length) }, async () => {
      while (queue.length) {
        const next = queue.shift();
        if (next) await readResets(next, undefined, false, true);
      }
    });
    Promise.all(workers).finally(() => { prefetchRunning = false; });
  }
  function resetsPart(a) {
    const r = resetsOf.get(a.key), part = h('div', 'resets');
    part.append(h('div', 'eyebrow', 'Limit resets'));
    if (!r || r.state === 'reading') { part.append(h('div', 'mono small faint', 'Reading')); return part; }
    if (r.said) part.append(h('div', r.said.ok ? 'rs-said' : 'lr-why', r.said.text));
    if (r.state === 'failed') { part.append(h('div', 'lr-why', 'Not read: ' + r.why)); return part; }
    const kinds = r.login.kinds || [];
    if (!kinds.length) part.append(h('div', 'mono small faint', r.login.refusal || r.login.not_offered || 'None on this login'));
    for (const k of kinds) {
      // splice names a kind "Fable reset", "weekly reset", "full reset" or "5-hour reset" (ResetKinds.name)
      const row = h('div', 'rs');
      row.append(h('span', 'rs-nm', k.name.charAt(0).toUpperCase() + k.name.slice(1)), h('span', 'rs-left', k.left > 0 ? k.left + ' of ' + k.total + ' left' : 'None left'));
      const can = k.left > 0 && k.usable_now, spending = r.spending === k.kind, asking = can && r.arm === k.kind && !spending;
      if (can && !asking) {
        const b = h('button', 'btn press', spending ? 'Resetting' : 'Use one'); b.type = 'button'; b.dataset.act = 'reset-arm'; b.dataset.k = k.kind;
        b.disabled = !!r.spending; row.append(b);
      } else if (k.left > 0 && !can) row.append(h('div', 'rs-why', k.not_now || 'Not usable now'));
      if (asking) {
        const ask = h('div', 'lr-ask'), limit = k.kind === 'full' ? 'every limit' : 'the ' + k.name.replace(/ reset$/i, '') + ' limit';
        ask.append(h('span', '', 'Clears ' + limit + ' now, ' + (k.left - 1) + ' left after. It cannot be undone.'));
        const no = h('button', 'btn quiet press', 'Cancel'), yes = h('button', 'btn primary press', 'Reset now');
        no.type = yes.type = 'button'; no.dataset.act = 'reset-keep'; yes.dataset.act = 'reset-use'; yes.dataset.k = k.kind;
        ask.append(no, yes); row.append(ask);
      }
      part.append(row);
    }
    return part;
  }
  async function useReset(id, kind) {
    const a = acct(id), r = a && resetsOf.get(a.key);
    if (!a || !r || r.state !== 'read' || r.spending || r.arm !== kind) return;
    const hd = a.head;
    r.spending = kind; refill();
    const res = await API.post('/api/auth/' + enc(hd) + '/reset', { label: labelOn(a.row, hd), kind });
    const text = res.body && typeof res.body.said === 'string' && res.body.said ? res.body.said : res.ok ? 'Reset' : 'Not reset: ' + why(res);
    r.spending = null;
    await readResets(acct(id) || a, { text, ok: res.ok }, true, false);
    if (res.ok) read();
  }

  const isClaudeLogin = a => a.row.kind === 'claude-account' || a.row.edit_target.kind === 'native';
  const removalLabel = a => isClaudeLogin(a) ? 'Remove from Splice' : 'Sign out';
  let removing = null;
  function editActions(a, acts, mk) {
    if (editable(a)) acts.append(mk('Rename', 'rename'));
    if (a.login) acts.append(mk('Copy login', 'copy'));
    if (removable(a)) acts.append(mk(removalLabel(a), 'signout', 'quiet'));
  }
  function fillLens(a) {
    lens.textContent = '';
    const hd = h('div', 'hd'), title = h('div');
    title.append(h('h3', '', a.name));
    const st = h('div', 'mono small', stateWord(a)); st.style.setProperty('color', STATE[a.state].c); title.append(st);
    const x = iconBtn('close', 'Close'); x.dataset.act = 'close';
    hd.append(lamp(a.state), title, x);
    lens.append(hd);
    if (whereOf(a, false)) lens.append(h('div', 'login', whereOf(a, false)));
    if (removing && removing.key === a.key && removing.row.ref === a.row.ref && removable(a) &&
        removing.row.edit_target.kind === a.row.edit_target.kind && removing.row.edit_target.id === a.row.edit_target.id) {
      const native = a.row.edit_target.kind === 'native';
      lens.append(h('p', '', native
        ? 'Splice will stop using this login. Claude Code stays signed in.'
        : 'This deletes the copy of this login saved by Splice. To use it again, add the account again.'));
      const acts = h('div', 'acts');
      const cancel = h('button', 'btn quiet press', 'Cancel'), remove = h('button', 'btn primary press', 'Remove');
      cancel.dataset.act = 'cancel-remove'; remove.dataset.act = 'remove';
      acts.append(cancel, remove); lens.append(acts);
      return;
    }
    removing = null;
    // while splice signs the login in, its glass holds the sign-in's steps and nothing to press twice
    const s = signs.get(a.key), signing = !!s && s.state !== 'left' && s.state !== 'done';
    if (signing) {
      lens.append(Deck.signRows(s));
      const acts = h('div', 'acts');
      const mk = (t, act) => { const b = h('button', 'btn press', t); b.type = 'button'; b.dataset.act = act; return b; };
      editActions(a, acts, mk);
      lens.append(acts);
      return;
    }
    if (a.limits.length) {
      const two = h('div', 'two');
      for (const l of a.limits) {
        const f = h('div', 'fig2' + (l.used >= 1 ? ' full' : ''));
        f.append(h('div', 'eyebrow', l.window), h('div', 'v', pct(l.used)));
        const m = h('span', 'meter'), i = h('i'); i.style.setProperty('--u', Math.min(1, l.used)); m.style.setProperty('--pc', a.of.color); m.append(i); m.classList.add('full-w');
        f.append(m, h('div', 'mono small faint', l.reset ? 'resets ' + whenOf(l.reset) : 'reset not reported'));
        two.append(f);
      }
      lens.append(two);
    }
    if (hasResets(a)) lens.append(resetsPart(a));
    const ses = h('div'); ses.append(h('div', 'eyebrow', 'Sessions on it · ' + a.sessions));
    const ul = h('ul');
    a.sessionNames.slice(0, 5).forEach(n => { const li = h('li'); li.append(h('span', '', n)); ul.append(li); });
    if (!a.sessions) ul.append(h('li', '', 'None running'));
    else if (a.sessionNames.length > 5) { const li = h('li'); li.append(h('span', 'faint', '+ ' + (a.sessionNames.length - 5) + ' more')); ul.append(li); }
    ses.append(ul); lens.append(ses);
    if (a.moves) {
      const mv = h('div'); mv.append(h('div', 'eyebrow', 'Moved onto it today'));
      const ul2 = h('ul');
      a.moves.forEach(m => { const li = h('li'); li.append(h('span', '', m[1] + ' ' + m[2]), h('span', 'faint', m[0])); ul2.append(li); });
      mv.append(ul2); lens.append(mv);
    }
    const acts = h('div', 'acts');
    const mk = (t, act, cls) => { const b = h('button', 'btn press' + (cls ? ' ' + cls : ''), t); b.type = 'button'; b.dataset.act = act; return b; };
    if (canSignIn(a)) acts.append(mk('Sign in', 'signin', 'primary'));
    else if (canSwitch(a)) acts.append(mk('Use now', 'use', 'primary'));
    editActions(a, acts, mk);
    lens.append(acts);
  }
  function openLens(id) {
    const a = acct(id); if (!a) return;
    unmark();
    removing = null; openId = id; addAnchor = null; lens.dataset.id = id;
    mark(id);
    if (hasResets(a)) readResets(a, undefined, false, false);
    fillLens(a);
    lens.hidden = false;
    Deck.show(lens, placeLens());
    lensOff && lensOff();
    lensOff = Deck.layer(lens, closeLens, [id.startsWith('rail:') ? $('.rail-r') : lanesEl]);
  }
  /** the open glass's anchor: its account's mark, its row in the right rail, or the Add control it opened from */
  const anchorOf = () => {
    if (openId === 'add') return (addAnchor && addAnchor.isConnected) ? addAnchor : addBtn;
    if (openId && openId.startsWith('add:')) return (addAnchor && addAnchor.isConnected) ? addAnchor : (railRefs[openId] && railRefs[openId].row) || addBtn;
    return refs[openId] ? refs[openId].mark : railRefs[openId] && railRefs[openId].row;
  };
  /** the lane or the rail row the glass is open for says so, and stops saying so */
  const marked = id => (refs[id] ? refs[id].lane : railRefs[id] && railRefs[id].row);
  function mark(id) { const el = marked(id); el && el.classList.add('is-open'); }
  function unmark() { const el = openId && marked(openId); el && el.classList.remove('is-open'); }
  /** places the glass by what it opened from, and answers the point it grows out of */
  function placeLens() {
    const an = anchorOf(); if (!an) return [0, 0];
    const bottom = innerHeight - px('--comp-clear');
    const floor = () => Math.max(px('--top-clear'), scaleEl.hidden ? 0 : scaleEl.getBoundingClientRect().top);
    lens.style.setProperty('--lens-room', (bottom - px('--top-clear')) + 'px');
    const need = lens.offsetHeight - (bottom - floor());
    if (need > 0) scrollBy({ top: Math.min(need, Math.max(0, document.documentElement.scrollHeight - innerHeight - scrollY)), behavior: 'instant' });
    lens.style.setProperty('--lens-room', (bottom - floor()) + 'px');
    const f = field.getBoundingClientRect(), c = centre.getBoundingClientRect(), m = an.getBoundingClientRect();
    const lw = lens.offsetWidth, lh = lens.offsetHeight, gap = px('--gap');
    const right = m.right + gap, left = m.left - gap - lw, top = floor();
    const inView = v => Math.max(top, Math.min(v, bottom - lh));
    let x, y, from;
    if (right + lw <= c.right || left >= c.left) {
      x = right + lw <= c.right ? right : left;
      y = inView(m.top + m.height / 2 - lh / 2);
      from = [x > m.left ? m.right - x : m.left - x, m.top + m.height / 2 - y];
    } else {
      x = Math.min(c.right - lw, Math.max(c.left, m.left));
      y = m.top - gap - lh >= top ? m.top - gap - lh : m.bottom + gap + lh <= bottom ? m.bottom + gap : inView(m.top - gap - lh);
      from = [m.left + m.width / 2 - x, (y > m.top ? m.bottom : m.top) - y];
    }
    lens.style.setProperty('left', (x - f.left) + 'px'); lens.style.setProperty('top', (y - f.top) + 'px');
    return from;
  }
  function closeLens() {
    if (!openId) return;
    unmark();
    removing = null;
    const id = openId, sKey = signKeyOf(id); openId = null; addAnchor = null;
    if (signs.get(sKey)?.state === 'done') signs.delete(sKey);
    lensOff && lensOff(); lensOff = null;
    Deck.hide(lens).then(() => { const el = marked(id); el && el.isConnected && el.focus({ preventScroll: true }); });
  }

  /** starts splice's sign-in for [a] (or a new login for [p] under [openKey]), held in the glass while it runs */
  function signIn(a, p, openKey) {
    const account = a || null;
    const key = a ? a.key : openKey || (p ? 'add:' + p.key : 'add');
    const viewId = a ? openId : key;
    const s = signs.get(key) || {};
    const hd = a ? a.head : p.route;
    const place = a?.row.login_place;
    const start = place?.route ? enc(place.route) + '/' + enc(place.id) : 'auth/' + enc(hd);
    const body = a ? (place?.route ? {} : { label: labelOn(a.row, hd) }) : p.accountLogin === 'add' ? { intent: 'add' } : {};
    s.how = { start: '/api/' + start + '/login', body, poll: hd };
    s.on = {
      held: () => signs.get(key) === s,
      draw: () => { if (openId && signKeyOf(openId) === key) refill(); },
      // an added login that came back through a restart closes the Add glass onto its row;
      // a sign-in that landed directly keeps "Signed in as <label>" visible without a reload
      done: () => {
        if (!account && s.back) {
          signs.delete(key);
          read().then(() => (openId === viewId ? closeLens() : refill()));
          return;
        }
        read().then(() => refill());
      },
      failed: () => refill(),
    };
    signs.set(key, s);
    SIGNIN.start(s, s.on);
  }
  function refill() { if (openId && acct(openId)) fillLens(acct(openId)); else if (adding(openId)) fillAdd(adding(openId).p); else return; placeLens(); }
  function chosenAddProvider() {
    const lp = loginProviders();
    if (!lp.length) return null;
    return lp.find(x => x.key === addPick) || lp[0];
  }
  /** the add glass: a new login for [p], or for any login-capable provider via the inline provider picker */
  function fillAdd(p) {
    lens.textContent = '';
    const lp = loginProviders();
    const target = p || chosenAddProvider();
    const sKey = p ? 'add:' + p.key : 'add';
    const s = signs.get(sKey);
    const activeSign = !!(s && s.state !== 'left');
    const hd = h('div', 'hd'), title = h('div'), x = iconBtn('close', 'Close'); x.dataset.act = 'close';
    const forOf = x => 'A ' + x.name + ' login';
    const sub = target ? forOf(target) : 'Connect a provider first';
    title.append(h('h3', '', p ? (p.accountLogin === 'add' ? 'Add login' : 'Sign in') : 'Add account'), h('div', 'mono small quiet', sub));
    hd.append(lamp('out', target ? target.color : undefined), title, x);
    lens.append(hd);
    if (!p && lp.length > 1 && !activeSign) {
      const pick = h('div', 'add-pick'); pick.setAttribute('role', 'group'); pick.setAttribute('aria-label', 'Provider');
      const nameCounts = {};
      for (const prov of lp) nameCounts[prov.name] = (nameCounts[prov.name] || 0) + 1;
      for (const prov of lp) {
        const b = h('button', 'add-pill press'); b.type = 'button'; b.dataset.act = 'add-pick'; b.dataset.key = prov.key;
        b.setAttribute('aria-pressed', String(target && prov.key === target.key));
        b.style.setProperty('--pc', prov.color);
        const lbl = nameCounts[prov.name] > 1 ? prov.name + ' · ' + prov.key : prov.name;
        b.append(h('i'), h('span', '', lbl));
        pick.append(b);
      }
      lens.append(pick);
    }
    if (activeSign) {
      lens.append(Deck.signRows(s));
    } else {
      const acts = h('div', 'acts'), b = h('button', 'btn press primary', 'Sign in');
      b.type = 'button'; b.dataset.act = 'signin';
      if (target) acts.append(b);
      lens.append(acts);
      if (!p) {
        const foot = h('div', 'add-foot');
        const go = h('a', '', 'Providers'); go.href = 'providers.html';
        foot.append(h('span', '', 'Need an API key or local model?'), go);
        lens.append(foot);
      }
    }
  }
  function openAdd(p, anchorEl) {
    unmark();
    if (!p) {
      const lp = loginProviders();
      const filter = timeline.filter;
      const single = filter && filter.size === 1 ? [...filter][0] : null;
      if (single && lp.some(x => x.key === single)) addPick = single;
      else if (!addPick || !lp.some(x => x.key === addPick)) addPick = lp[0]?.key || null;
    }
    openId = p ? 'add:' + p.key : 'add';
    addAnchor = anchorEl || (p ? (railRefs['add:' + p.key] && railRefs['add:' + p.key].row) : addBtn) || addBtn;
    lens.dataset.id = openId;
    fillAdd(p); lens.hidden = false;
    Deck.show(lens, placeLens());
    lensOff && lensOff();
    lensOff = Deck.layer(lens, closeLens, [addAnchor, addBtn, $('.rail-r'), starterEl]);
  }

  /* ---------- actions, each written to splice and said on its lane ---------- */
  function headBounds(hd) {
    let lo = -1, hi = -1;
    order.forEach((id, i) => {
      if (byId[id]?.head === hd && byId[id].pool > 1) {
        if (lo < 0) lo = i;
        hi = i;
      }
    });
    return { lo, hi };
  }
  async function setServing(id) {
    const a = acct(id); if (!a || a.state === 'serving' || a.state === 'limit' || a.state === 'out') return;
    await said(id, () => API.post('/api/auth/' + enc(a.head) + '/switch', { label: labelOn(a.row, a.head) }));
    read();
  }
  /** moves the login [id] to the place [to] in the order the lanes stand in and in its pool's own; answers what puts the
   *  pool's order back */
  function reorder(id, to) {
    const pool = pools.get(byId[id].head), before = pool.order;
    order = order.filter(x => x !== id); order.splice(to, 0, id);
    pool.order = order.filter(x => byId[x].head === pool.head);
    return () => { pool.order = before; };
  }
  async function saveOrder(id, undo) {
    const hd = byId[id].head;
    const headOrder = order.filter(x => byId[x]?.head === hd && byId[x].pool > 1).map(x => labelOn(byId[x].row, hd));
    const res = await said(id, () => API.put('/api/auth/' + enc(hd) + '/order', { order: headOrder }));
    if (!res.ok) { undo(); computeTimeline(); renderLanes(); placeFlips(); drawMarks(); }
    read();
  }
  function moveTop(id) {
    const a = byId[id]; if (!a || a.pool <= 1) return;
    const { lo } = headBounds(a.head); if (lo < 0) return;
    const undo = reorder(id, lo);
    rebuild();
    saveOrder(id, undo);
  }
  let editing = false;
  /** where a login is kept: the path its name and its removal go to */
  const accountPath = a => {
    const t = a.row.edit_target;
    return '/api/auth/' + enc(a.head) + '/accounts/' + enc(t ? t.id : a.row.label) + (t ? '?target_kind=' + enc(t.kind) + '&target_id=' + enc(t.id) : '');
  };
  function rename(id) {
    const original = acct(id);
    const r = refs[id] || railRefs[id]; if (!r) return;
    // a rail row shows the login's plan after its name: the name alone is what is typed over
    if (r.plan != null) r.nm.textContent = acct(id).name;
    editing = true;
    r.nm.contentEditable = 'true'; r.nm.focus();
    document.getSelection().selectAllChildren(r.nm);
    const done = e => {
      if (e.type === 'keydown' && e.key !== 'Enter' && e.key !== 'Escape') return;
      if (e.type === 'keydown') { e.preventDefault(); e.stopPropagation(); }
      r.nm.removeEventListener('keydown', done); r.nm.removeEventListener('blur', done);
      r.nm.contentEditable = 'false';
      editing = false;
      const a = pools.get(original.head)?.byId['lane:' + original.key], v = r.nm.textContent.trim();
      // A background read may have removed or replaced the login while the editor retained focus.
      if (!a || !editable(a) || a.row.ref !== original.row.ref || a.row.edit_target?.kind !== original.row.edit_target?.kind ||
          a.row.edit_target?.id !== original.row.edit_target?.id || a.row.credential_present !== original.row.credential_present) {
        rebuild();
        return;
      }
      if (e.key === 'Escape' || !v || v === original.name) { rebuild(); return; }
      said(id, () => (a.row.ref ? API.put('/api/accounts/names/' + enc(a.row.ref), { name: v }) : API.patch(accountPath(a), { name: v }))).then(res => {
        if (!res.ok) r.nm.textContent = a.name + (r.plan || '');
        read();
      });
    };
    r.nm.addEventListener('keydown', done); r.nm.addEventListener('blur', done);
  }
  function requestRemoval(id) {
    const a = acct(id);
    if (!isClaudeLogin(a)) return signOut(id);
    removing = a;
    refill();
    lens.querySelector('[data-act="cancel-remove"]').focus();
  }
  async function signOut(id) {
    const path = accountPath(acct(id)), res = await said(id, () => API.del(path));
    if (openId === id) { if (res.ok) closeLens(); else refill(); }
    read();
  }
  async function copyLogin(id) {
    const login = acct(id).login;
    try {
      await navigator.clipboard.writeText(login);
      composer.note('idle', 'Copied ' + login, 2500);
    } catch (err) {
      // the browser refused, or gives a page no clipboard at all (a console opened over plain http from another machine)
      API.recordError('accounts.copyLogin', err);
      if (openId !== id) openLens(id);
      getSelection().selectAllChildren(lens.querySelector('.login'));
      composer.note('stalled', 'Could not copy. The login is selected, copy it from there', 5000);
    }
  }
  function laneMenu(btn, id) {
    const a = byId[id]; if (!a) return;
    const items = [];
    if (canSignIn(a)) items.push({ label: 'Sign in', run: () => { openLens(id); signIn(a); } });
    else if (canSwitch(a)) items.push({ label: 'Use now', run: () => setServing(id) });
    items.push({ label: 'Inspect', run: () => openLens(id) });
    if (editable(a)) items.push({ label: 'Rename', run: () => rename(id) });
    if (a.pool > 1) items.push({ label: 'Move to the top', run: () => moveTop(id) });
    if (a.login) items.push({ label: 'Copy login', run: () => copyLogin(id) });
    if (removable(a)) items.push('-',
      { label: removalLabel(a), danger: true, run: () => { openLens(id); requestRemoval(id); } });
    Deck.openMenu(btn, items);
  }

  /* ---------- drag to reorder (within a provider's own pool along the vertical) ---------- */
  let drag = null;
  lanesEl.addEventListener('pointerdown', e => {
    const g = e.target.closest('[data-act="grip"]'); if (!g || e.button !== 0) return;
    const lane = g.closest('.lane'), id = lane.dataset.id, a = byId[id];
    if (!a || a.pool <= 1) return;
    const { lo, hi } = headBounds(a.head);
    if (lo < 0 || hi <= lo) return;
    e.preventDefault();
    closeLens(); Deck.closeMenu();
    drag = { lane, id, head: a.head, lo, hi, y0: e.clientY, from: order.indexOf(id), to: order.indexOf(id), lh: lane.offsetHeight };
    lane.classList.add('is-dragging'); g.setPointerCapture(e.pointerId);
  });
  lanesEl.addEventListener('pointermove', e => {
    if (!drag) return;
    const dy = e.clientY - drag.y0;
    drag.lane.style.setProperty('transform', 'translateY(' + dy + 'px)');
    drag.to = Math.max(drag.lo, Math.min(drag.hi, drag.from + Math.round(dy / drag.lh)));
    order.forEach((id, i) => {
      if (id === drag.id) return;
      let s = 0;
      if (drag.from < drag.to && i > drag.from && i <= drag.to) s = -1;
      if (drag.from > drag.to && i < drag.from && i >= drag.to) s = 1;
      refs[id].lane.style.setProperty('transform', s ? 'translateY(' + s * drag.lh + 'px)' : '');
    });
  });
  /** lets the lane go: where it was [dropped], or back where it was when the browser took the pointer away */
  const endDrag = dropped => {
    if (!drag) return;
    const { id, from, publish } = drag, to = dropped ? drag.to : from;
    drag.lane.classList.remove('is-dragging');
    const undo = reorder(id, to);
    for (const k of order) { refs[k].lane.style.setProperty('transition', 'none'); refs[k].lane.style.removeProperty('transform'); }
    order.forEach(k => lanesEl.append(refs[k].lane));
    void lanesEl.offsetWidth;
    for (const k of order) refs[k].lane.style.removeProperty('transition');
    drag = null;
    refs[id].lane.focus({ preventScroll: true });
    // a new order is saved and read again; without one, what was read during the drag shows now
    if (to !== from) saveOrder(id, undo); else if (publish) publish();
  };
  lanesEl.addEventListener('pointerup', () => endDrag(true));
  lanesEl.addEventListener('pointercancel', () => endDrag(false));

  /* ---------- events ---------- */
  addBtn.addEventListener('click', () => (openId === 'add' ? closeLens() : openAdd(null, addBtn)));
  mixerEl.addEventListener('click', e => {
    const b = e.target.closest('button[data-prov]'); if (!b) return;
    closeLens();
    toggleProviderFilter(b.dataset.prov);
  });
  starterEl.addEventListener('click', e => {
    const all = e.target.closest('[data-act="show-all"]');
    if (all) { toggleProviderFilter('all'); return; }
    const em = e.target.closest('[data-empty-add]');
    if (em) {
      const p = SPLICE.providers.find(x => x.key === em.dataset.emptyAdd) || null;
      openAdd(p, em);
      return;
    }
    const st = e.target.closest('[data-start-add]');
    if (st) {
      const k = st.dataset.startAdd;
      const p = k ? SPLICE.providers.find(x => x.key === k) || null : null;
      openAdd(p, st);
    }
  });
  lanesEl.addEventListener('click', e => {
    const lane = e.target.closest('.lane'); if (!lane) return;
    const id = lane.dataset.id, act = e.target.closest('[data-act]');
    if (act) {
      const k = act.dataset.act;
      if (k === 'menu') return laneMenu(act, id);
      if (k === 'use') return setServing(id);
      if (k === 'signin') { openLens(id); return signIn(byId[id]); }
      if (k === 'resets') { e.stopPropagation(); return openLens(id); }
      if (k === 'grip') return;
    }
    if (e.target.closest('.lane-tools')) return;
    if (refs[id].nm.isContentEditable) return;
    if (e.target.closest('.mark')) openId === id ? closeLens() : openLens(id);
  });
  lanesEl.addEventListener('keydown', e => {
    const lane = e.target.closest('.lane'); if (!lane || e.target !== lane) return;
    const id = lane.dataset.id, i = order.indexOf(id), a = byId[id];
    if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); openLens(id); }
    if (e.altKey && (e.key === 'ArrowUp' || e.key === 'ArrowDown')) {
      e.preventDefault();
      if (!a || a.pool <= 1) return;
      const { lo, hi } = headBounds(a.head);
      const j = Math.max(lo, Math.min(hi, i + (e.key === 'ArrowUp' ? -1 : 1)));
      const undo = reorder(id, j);
      order.forEach(k => lanesEl.append(refs[k].lane)); lane.focus();
      if (j !== i) saveOrder(id, undo);
    } else if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      e.preventDefault(); const n = refs[order[i + (e.key === 'ArrowUp' ? -1 : 1)]]; n && n.lane.focus();
    }
  });
  lens.addEventListener('click', e => {
    const act = e.target.closest('[data-act]'); if (!act) return;
    const k = act.dataset.act, id = lens.dataset.id;
    if (k === 'close') closeLens();
    if (k === 'use') { closeLens(); setServing(id); }
    if (k === 'rename') rename(id);
    if (k === 'copy') copyLogin(id);
    if (k === 'signout') requestRemoval(id);
    if (k === 'cancel-remove') { removing = null; refill(); }
    if (k === 'remove') { act.disabled = true; removing = null; signOut(id); }
    if (k === 'add-pick') {
      addPick = act.dataset.key;
      if (signs.get('add')?.state === 'done') signs.delete('add');
      refill();
    }
    if (k === 'signin') {
      const add = adding(id);
      if (add) signIn(null, add.p || chosenAddProvider(), id);
      else signIn(acct(id));
    }
    if (k === 'reset-arm' || k === 'reset-keep') {
      const a = acct(id), r = a && resetsOf.get(a.key);
      if (r && r.state === 'read' && !r.spending) { r.arm = k === 'reset-arm' ? act.dataset.k : null; r.said = null; refill(); const yes = lens.querySelector('[data-act="reset-use"]'); yes && yes.focus(); }
    }
    if (k === 'reset-use') useReset(id, act.dataset.k);
    if (k === 'reopen-signin') { const s = signs.get(signKeyOf(id)); if (s) SIGNIN.reopen(s, s.on); }
    if (k === 'cancel-signin') { const sk = signKeyOf(id), s = signs.get(sk); if (s) SIGNIN.cancel(s, s.on).then(over => { if (over) signs.delete(sk); refill(); }); }
  });
  $('#serving').addEventListener('click', e => {
    const b = e.target.closest('[data-open-acct]');
    if (b && refs[b.dataset.openAcct]) openLens(b.dataset.openAcct);
  });
  $('#backList').addEventListener('click', e => { const li = e.target.closest('li'); if (li && refs[li.dataset.id]) { refs[li.dataset.id].lane.scrollIntoView({ block: 'center', behavior: 'smooth' }); setTimeout(() => openLens(li.dataset.id), 350); } });
  $('#backList').addEventListener('keydown', e => { if (e.key === 'Enter') { const li = e.target.closest('li'); li && openLens(li.dataset.id); } });

  /* the right rail: a login opens its glass, and Add login starts a sign-in for that provider's command */
  const railEl = $('.rail-r');
  const railPress = e => {
    const hb = e.target.closest('button[data-harness]');
    if (hb) { if (!hb.disabled) pressHarness(hb); return true; }
    const add = e.target.closest('[data-add]');
    if (add) { const p = SPLICE.providers.find(x => x.key === add.dataset.add); if (p) openId === 'add:' + p.key ? closeLens() : openAdd(p, add); return true; }
    const row = e.target.closest('.acct[data-id]'); if (!row) return false;
    if (railRefs[row.dataset.id] && railRefs[row.dataset.id].nm.isContentEditable) return false;
    openId === row.dataset.id ? closeLens() : openLens(row.dataset.id);
    return true;
  };
  railEl.addEventListener('click', railPress);
  railEl.addEventListener('keydown', e => { if ((e.key === 'Enter' || e.key === ' ') && e.target.matches('.acct[data-id]') && railPress(e)) e.preventDefault(); });

  /* the floating alert: the accounts that need attention; pressing it dims the lanes that don't */
  let dimmed = false;
  function paintNeed() {
    const need = a => ['limit', 'out'].includes(a.state);
    Deck.setNeed(timeline.accounts.filter(need).length, 'need you', on => { dimmed = on; paintDim(); });
  }
  function paintDim() { for (const id of order) if (refs[id]) refs[id].lane.classList.toggle('is-dim', dimmed && !['limit', 'out'].includes(byId[id].state)); }

  /* ---------- composer: the kit's, asking the manager ---------- */
  const CMDS = [['use', 'Serve from an account'], ['move', 'Move sessions between accounts'], ['signin', 'Sign an account back in'], ['rename', 'Rename an account'], ['order', 'Change the rotation order'], ['limits', 'Explain the current limits']];
  const composer = Deck.composer($('#compWrap'), {
    commands: CMDS,
    mentions: () => timeline.accounts.map(a => ({ label: a.name, sub: (timeline.multiProvider ? a.of.name + ' · ' : '') + stateWord(a), state: a.state, insert: '@' + a.name + ' ' }))
      .concat(SPLICE.providers.filter(p => !(timeline.activeProvs || []).includes(p)).map(p => ({ label: p.name, sub: 'provider', color: p.color, insert: '@' + p.name + ' ' }))),
    context: () => ({ state: 'serving', text: 'To the manager' }),
    placeholder: 'Ask the manager anything. @ accounts, / commands',
    workingText: 'Sending to the manager',
    onSend: msg => SPLICE.manager.say(msg.text.trim()),
  });
  $('#compWrap .comp').setAttribute('aria-label', 'Ask the manager');

  /* ---------- build, and the reads on their own clock ---------- */
  function paintHead() {
    const n = timeline.accounts.length, ah = timeline.activeProvs || [], filter = timeline.filter;
    const kickLamp = $('.kick-lamp'), heading = $('#heading'), sub = $('#sub');
    if (readOk === true && rows.length === 0) {
      $('#kick').textContent = 'Accounts';
      kickLamp.style.setProperty('--c', 'var(--verdigris)');
      heading.textContent = 'Set up your first account';
      sub.textContent = 'Connect a provider login or API key to get started with Splice.';
    } else if (ah.length === 1 || (filter && filter.size === 1)) {
      const p = ah.length === 1 ? ah[0] : providerByKey([...filter][0]);
      $('#kick').textContent = p.name + ' · ' + Deck.count(n, 'account');
      kickLamp.style.setProperty('--c', p.color);
      heading.textContent = 'When each account is usable again';
      sub.textContent = timeline.accounts.some(a => a.pool > 1)
        ? 'Drag a lane to change the order Splice moves through them.'
        : 'Click an account to inspect its limits and sessions.';
    } else {
      const label = filter && filter.size === 2
        ? [...filter].map(k => providerByKey(k).name).join(' + ')
        : ah.length ? (filter ? ah.length + ' providers' : 'All providers') : 'Accounts';
      $('#kick').textContent = label + ' · ' + Deck.count(n, 'account');
      kickLamp.style.setProperty('--c', 'var(--verdigris)');
      heading.textContent = 'When each account is usable again';
      sub.textContent = timeline.accounts.some(a => a.pool > 1)
        ? 'Drag a lane within its provider to change the order Splice moves through them.'
        : 'Click an account to inspect its limits and sessions.';
    }
    const status = $('.head .status');
    status.classList.toggle('is-off', readOk === false);
    status.children[1].textContent = readOk === false ? 'Not answering' : 'Live';
  }
  function rebuild() {
    const keep = openId;
    axis();
    renderMixer();
    renderStarter();
    renderLanes(); renderServing(); renderToday(); renderBack(); renderProviders(); paintHead(); paintNeed(); paintDim();
    composer.refresh && composer.refresh();
    drawScale(); placeFlips(); drawMarks();
    const typing = lens.contains(document.activeElement) && document.activeElement.tagName === 'INPUT';
    if (adding(keep)) { if (!typing) fillAdd(adding(keep).p); }
    else if (keep && acct(keep) && marked(keep)) { mark(keep); if (!typing) fillLens(acct(keep)); }
    else if (keep) closeLens();
    if (openId) placeLens();
  }
  addEventListener('resize', () => { placeFlips(); drawMarks(); });
  const setClock = () => { const t = Deck.clock(), el = $('#clock'); if (el.textContent !== t) el.textContent = t; };
  setClock(); setInterval(setClock, 15000);
  let busy = false;
  const readNow = async () => { if (busy || harnessSaving || document.hidden || document.body.classList.contains('locked')) return; busy = true; try { await read(); } finally { busy = false; } };
  SPLICE.ready.then(readNow);
  setInterval(readNow, READ_MS);
  addEventListener('splice:signed-in', readNow);
})();
