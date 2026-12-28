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
  const TIMELINE_KEY = 'splice.accounts.timeline';
  const desk = matchMedia('(min-width: 160rem)');
  const enc = encodeURIComponent;
  const why = res => (res.status === 0 ? 'splice is not answering' : (res.body && (res.body.error || res.body.reason)) || 'splice answered ' + res.status);
  const STATE = Deck.STATES;
  const lamp = st => Deck.lamp(st);
  const clockOf = d => d.toLocaleTimeString('en-US', { hour: 'numeric', minute: '2-digit' }).replace(':00', '');
  const whenOf = d => d.toLocaleDateString('en-US', { weekday: 'short' }) + ' ' + clockOf(d).replace(' ', '\u00a0');
  const stateWord = a => a.state === 'limit' ? (a.until ? 'back ' + whenOf(a.until) : 'at a limit') : STATE[a.state].word;
  const lim = (a, w) => a.limits.find(l => !l.model && l.window === w);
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
  let rows = [], sessions = [], keys = [], econ = [], econRead = null, pendingTimer = null, readOk = null, resetLabels = {};
  let pools = new Map();                 /* headKey -> { head, provider, accounts, order }: a pool is one command's logins */
  /** the heads whose login pools belong to [p] */
  const poolsOf = p => [...pools.keys()].filter(hd => pools.get(hd).provider.key === p.key);
  let timeline = { accounts: [], activeHeads: [], multiProvider: false, today: { requests: 0, dollars: 0, value: 0, hours: [] } };
  let byId = {}, order = [];
  /* the other providers' logins, by their place in the right rail, and the row each is drawn as */
  let railById = {};
  const railRefs = {};
  const acct = id => byId[id] || railById[id];
  const headOf = a => a.head;
  const adding = id => (id === 'add' ? { p: null } : typeof id === 'string' && id.startsWith('add:') ? { p: SPLICE.providers.find(x => x.key === id.slice(4)) || null } : null);
  const signKeyOf = id => { const ad = adding(id); if (ad) return id; const a = acct(id); return a ? a.key : id; };

  function windows(r) {
    const out = [], at = s => (s ? new Date(s * 1000) : null);
    if (r.five_hour_used_percent != null) out.push({ window: '5 hours', used: r.five_hour_used_percent / 100, reset: at(r.five_hour_reset_epoch_seconds), current: r.five_hour_current });
    if (r.seven_day_used_percent != null) out.push({ window: 'Week', used: r.seven_day_used_percent / 100, reset: at(r.seven_day_reset_epoch_seconds), current: r.seven_day_current });
    for (const m of r.seven_day_models || []) out.push({ window: m.model, used: m.used_percent / 100, reset: at(m.resets_at), model: true });
    return out;
  }
  function accountOf(r, hd, serving, next, poolSize, prov) {
    const rawId = rawIdOf(r), key = hd + '/' + rawId, id = 'lane:' + key, limits = windows(r);
    // A model's own week holds that model, not the login. Only current whole-login windows
    // contribute a return time; a separate availability refusal still stands on its own.
    const full = limits.filter(l => !l.model && l.current !== false && l.used >= 1 && l.reset && l.reset > new Date());
    const blocked = r.blocked_until_epoch_seconds ? new Date(r.blocked_until_epoch_seconds * 1000) : null;
    const signedOut = r.credential_present === false || (r.last_read_failure && r.last_read_failure.reason === 'signed_out');
    const until = full.length ? new Date(Math.max(...full.map(l => +l.reset))) : blocked && blocked > new Date() ? blocked : null;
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
    const present = accounts.length > 0 && accounts.every(a => a.state !== 'limit' && a.state !== 'out');
    timeline = { accounts, activeHeads, activeProvs, multiProvider: activeProvs.length > 1, today, econProvs, filter, mp, present };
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
    resetLabels = ac.body.head_pools || {};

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
      // where splice names no login to serve, the one serving is the first in its order with room
      if (!list.some(a => a.state === 'serving')) {
        const first = poolOrder.map(id => poolById[id]).find(a => a.state === 'ready' || a.state === 'next');
        if (first) first.state = 'serving';
      }
      nextPools.set(hd, { head: hd, provider: prov, accounts: list, byId: poolById, order: poolOrder });
    }
    pools = nextPools;
    computeTimeline();
    if (!drag && !editing) rebuild();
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
    const readAt = Date.now(), from = new Date(readAt); from.setHours(0, 0, 0, 0);
    const at = t => Math.floor((t - +from) / HOUR), upTo = at(readAt) + 1;
    const end = new Date(from); end.setDate(end.getDate() + 1);
    const hours = new Array(at(end)).fill(0), unread = new Set();
    const providers = new Set(econ.filter(hd => pick(hd.key)).map(hd => hd.key));
    const reported = providers.size > 0;
    let whole = reported;                            // no reading for this scope isn't a day with zero requests
    let requests = 0, dollars = 0, value = 0, unpriced = false, pending = false, notRead = false;
    for (const hd of econ) {
      if (!pick(hd.key)) continue;
      if (hd.read_pending) pending = true;
      else if (hd.unavailable || (hd.not_read_hours || []).some(t => t >= +from && t <= readAt)) notRead = true;
      if (hd.read_pending || hd.unavailable) whole = false;
      for (const t of hd.not_read_hours || []) unread.add(at(t));
      for (const b of hd.buckets || []) {
        if (b.hour < +from || b.hour > readAt) continue;
        hours[at(b.hour)] += b.turns || 0;
        requests += b.turns || 0; dollars += b.cost_usd || 0; value += b.plan_value_usd || 0;
        // An old, unpriced hour isn't a free hour. Plan value is never a charge.
        if (b.unpriced_turns || (b.turns && b.cost_usd == null && b.plan_turns !== b.turns)) unpriced = true;
      }
    }
    const known = i => whole && i < upTo && !unread.has(i), max = Math.max(1, ...hours.filter((_, i) => known(i)));
    // why today has no figure to show, in a sentence; empty when every hour of it was read
    const missing = pending ? 'Today’s usage is still loading' : notRead ? 'Part of today’s history could not be read' : '';
    return { requests, dollars, value, unpriced, missing, reported, providers, from: +from, readAt,
      peak: max, hours: hours.map((v, i) => (known(i) ? v / max : null)), upTo };
  }

  /* ---------- time: a shared origin for the day ticks, the end of each wait and the account lamps ---------- */
  const refs = {};
  const field = $('#field'), centre = $('#centre'), lanesEl = $('#lanes'), marks = $('#marks');
  const scaleEl = $('#scale'), mixerEl = $('#mixer'), starterEl = $('#starter'), addBtn = $('#addBtn');
  const undated = a => a.state === 'out' || (a.state === 'limit' && !a.until);
  let axisStart, axisEnd, timeShare;
  function axis() {
    axisStart = Date.now();
    const backs = timeline.accounts.filter(a => a.state === 'limit' && a.until).map(a => +a.until);
    axisEnd = new Date(Math.max(axisStart + 4 * DAY, ...backs));
    axisEnd.setHours(24, 0, 0, 0);
    // An unknown return isn't available now. Only make room outside the time scale when there is one.
    timeShare = timeline.accounts.some(undated) ? px('--ac-time-share') : 1;
  }
  const atTime = date => timeShare * Math.max(0, date - axisStart) / (axisEnd - axisStart);
  const tOf = a => undated(a) ? (1 + timeShare) / 2 : a.state === 'limit' ? atTime(a.until) : 0;

  function drawScale() {
    marks.replaceChildren();
    scaleEl.replaceChildren();
    if (scaleEl.hidden || !order.length || (desk.matches && timeline.present)) return;
    const put = (host, t, cls, text) => {
      const n = h('span', cls, text);
      n.style.setProperty('--t', t);
      host.append(n);
      return n;
    };
    const width = scaleEl.clientWidth, gap = px('--sp-3');
    const long = width >= px('--ac-dated-scale');
    const format = long ? { weekday: 'short', month: 'short', day: 'numeric' } : { weekday: 'short' };
    const now = put(scaleEl, 0, 'now', 'Now');
    let next = now.offsetWidth + gap;
    put(marks, 0, 'mk now');
    // Lines mark midnight. Centre each name over its day so a late-evening Now doesn't eclipse tomorrow.
    const day = new Date(axisStart);
    const step = Math.max(1, Math.ceil((axisEnd - axisStart) / DAY * px('--ac-tick-min') / (timeShare * width)));
    day.setHours(0, 0, 0, 0);
    for (; day < axisEnd; day.setDate(day.getDate() + step)) {
      if (day > axisStart) {
        put(marks, atTime(day), 'mk day');
        const noon = new Date(day); noon.setHours(12);
        const label = put(scaleEl, atTime(noon), 'day', day.toLocaleDateString('en-US', format));
        const middle = atTime(noon) * width, half = label.offsetWidth / 2;
        if (middle - half < next || middle + half > width * timeShare) label.remove();
        else next = middle + half + gap;
      }
      if (step === 1) {
        for (const hour of [6, 12, 18]) {
          const tick = new Date(day); tick.setHours(hour);
          if (tick > axisStart) put(marks, atTime(tick), 'mk');
        }
      }
    }
    if (timeShare < 1) {
      const unknown = timeline.accounts.some(a => a.state === 'limit' && !a.until);
      put(marks, timeShare, 'zone');
      const label = put(scaleEl, timeShare, 'zone-label', unknown ? 'No return time' : 'Needs sign-in');
      if (label.offsetWidth + gap > width * (1 - timeShare)) label.hidden = true;
    }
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
    $('#timeline').hidden = showStarter;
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
  function figure(label, l) {
    const f = h('div', 'fig' + (l.used >= 1 ? ' full' : ''));
    const row = h('div', 'row'), m = h('span', 'meter'), i = h('i');
    row.append(h('span', 'lbl', label));
    i.style.setProperty('--u', Math.min(1, l.used));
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
    lane.style.setProperty('--c', STATE[a.state].c);
    lane.style.setProperty('--t', tOf(a));
    lane.dataset.state = a.state;
    lane.classList.toggle('undated', undated(a));
    lane.setAttribute('aria-label', a.name + ', ' + stateWord(a));
    const mark = h('div', 'mark');
    const lp = lamp(a.state), who = h('div', 'who'), top = h('div', 'who-top'), sub = h('div', 'who-sub'), nm = h('span', 'nm', a.name), st = h('span', 'st', stateWord(a));
    lp.title = a.name + ' · ' + stateWord(a);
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
    mark.append(lp);
    if (order.length === 1 && a.state === 'serving') mark.append($('#accountGlyph').content.cloneNode(true));
    mark.append(who);
    if (canSignIn(a)) {
      const b = h('button', 'btn press', 'Sign in'); b.type = 'button'; b.dataset.act = 'signin';
      mark.append(b);
    } else {
      const figs = h('div', 'figs');
      const short = lim(a, '5 hours'), w = lim(a, 'Week');
      const model = a.limits.find(l => l.model && l.used >= 1) || a.limits.find(l => l.model);
      if (short) {
        const brief = figure('5 hours', short).el;
        if (w || model) brief.classList.add('wide-window');
        figs.append(brief);
      }
      if (w) { r.week = figure('Week', w); figs.append(r.week.el); }
      if (model) { r.model = figure(model.window, model); figs.append(r.model.el); }
      if (figs.childElementCount) mark.append(figs);
    }
    const tools = h('div', 'lane-tools');
    const inspect = h('button', 'btn press inspect', 'Inspect');
    inspect.type = 'button'; inspect.dataset.act = 'inspect';
    inspect.setAttribute('aria-label', 'Inspect limits and sessions for ' + a.name);
    const more = iconBtn('more', 'More for ' + a.name); more.dataset.act = 'menu';
    tools.append(inspect, more);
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
    lane.append(h('span', 'laneline'), mark);
    if (timeline.present && order.length > 1) {
      const current = h('div', 'current-reading'), live = h('span', 'session-reading mono');
      live.append(sockets(a.sessions, sessions.length, STATE.serving.c), h('span', '', fmt(a.sessions)));
      const next = a.limits.filter(l => l.current !== false && l.reset > axisStart).sort((x, y) => x.reset - y.reset)[0];
      current.append(live, next ? h('span', 'mono', next.window + ' · ' + whenOf(next.reset)) :
        unavailableReading('#limitsGlyph', a.limits.length ? 'Reset not reported' : 'Limits not reported'));
      lane.append(current);
    }
    refs[a.id] = r;
    return lane;
  }
  function placeFlips() {
    // A separate account column keeps the controls aligned on a wide screen. On a laptop they follow the lamp.
    if (lanesEl.hidden || desk.matches) return;
    const W = lanesEl.clientWidth, lampW = px('--lamp');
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
  function reading(text, state = 'idle') {
    const line = h('div', 'reading small quiet');
    const word = h('span'); word.append(SPLICE.sentence(text));
    line.append(lamp(state), word);
    return line;
  }
  // One socket per item for small counts; use the share of the real total for larger collections.
  function sockets(n, total, color) {
    const box = h('span', 'sockets');
    box.setAttribute('aria-hidden', 'true');
    if (!n) box.append(lamp('idle'));
    else if (n <= 12) {
      for (let i = 0; i < n; i++) box.append(Deck.lamp(null, color));
    } else if (total) {
      box.append(Deck.meter(n / total, color));
      box.title = fmt(n) + ' of ' + fmt(total);
    }
    return box;
  }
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
      const emptyMsg = readOk === false ? 'splice is not answering' : rows.length === 0 ? 'No account connected yet.' : sc ? 'No ' + sc + ' account is serving.' : 'No account is serving.';
      s.append(reading(emptyMsg));
      return;
    }
    const lede = h('div', 'lede'); lede.append(lamp('serving'), h('span', '', a.name)); s.append(lede);
    const where = whereOf(a, timeline.multiProvider);
    if (where) s.append(h('div', 'mono small quiet', where));
    for (const l of a.limits) {
      const box = h('div', 'lim' + (l.used >= 1 ? ' full' : ''));
      const top = h('div', 'top'); top.append(h('span', '', l.window + (l.reset ? ' · resets ' + whenOf(l.reset) : '')), h('span', 'mono', pct(l.used)));
      box.append(top, Deck.meter(l.used, 'var(--ink-quiet)')); s.append(box);
    }
    const kv = h('div', 'kv');
    kv.append(h('span', 'quiet', 'Live sessions'), sockets(a.sessions, sessions.length, STATE.serving.c), h('span', 'mono', fmt(a.sessions)));
    s.append(kv);
    if (!a.limits.length) {
      const limits = h('div', 'kv limits-unread');
      limits.append(h('span', 'quiet', 'Usage limits'), unavailableReading('#limitsGlyph', 'Not reported'));
      s.append(limits);
    }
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
  const price = dollars => dollars > 0 && dollars < 0.01 ? '<$0.01' : money(dollars);
  const spend = t => t.unpriced ? (t.dollars ? price(t.dollars) + ' known' : 'Not priced') : price(t.dollars);

  // Each column represents an hour, not an event at its midpoint. The bead on the ruler
  // below it is the actual reading time. Scrub with the pointer or the arrow keys.
  function dayChart(t) {
    const chart = h('div', 'day-chart'), bars = h('div', 'bars');
    const past = t.hours.slice(0, t.upTo), gaps = past.filter(v => v === null).length;
    bars.setAttribute('role', 'img');
    bars.setAttribute('aria-label', 'Requests by hour' + (!gaps ? '' : gaps === past.length ? ', none read yet' : `, ${Deck.count(gaps, 'hour')} not read`));
    chart.style.setProperty('--ac-hours', t.hours.length);
    chart.style.setProperty('--elapsed', (t.readAt - t.from) / (t.hours.length * HOUR));
    const hours = h('div', 'hour-labels mono'), hour = i => clockOf(new Date(t.from + i * HOUR));
    const caption = h('div', 'hour-peak small'), label = h('span', 'quiet'), selected = h('span', 'mono');
    caption.append(label, selected);
    const peak = past.indexOf(1);
    const dial = h('input', 'hour-dial');
    dial.type = 'range'; dial.min = 0; dial.max = t.upTo - 1;
    dial.setAttribute('aria-label', 'Read requests by hour');
    const value = i => t.hours[i] === null ? 'Not read' : Deck.count(t.hours[i] * t.peak, 'request');
    const period = i => hour(i) + ' – ' + (i === t.upTo - 1 ? 'now' : hour(i + 1));
    function show(i) {
      bars.querySelector('.is-reading')?.classList.remove('is-reading');
      bars.children[i].classList.add('is-reading');
      dial.value = i;
      label.textContent = period(i); selected.textContent = value(i);
      dial.setAttribute('aria-valuetext', label.textContent + ', ' + selected.textContent);
    }
    function rest() {
      show(peak < 0 ? t.upTo - 1 : peak);
      bars.querySelector('.is-reading').classList.remove('is-reading');
      label.textContent = gaps ? 'By hour' : peak < 0 ? 'No requests' : 'Peak hour';
      selected.textContent = peak < 0 || gaps ? '' : period(peak) + (t.requests === t.peak ? '' : ' · ' + value(peak));
    }
    t.hours.forEach((v, i) => {
      const slot = h('span', 'hour-slot'), b = h('i', v === null ? 'is-unread' : '');
      if (i === t.upTo - 1) slot.classList.add('this-hour');
      if (v !== null) b.style.setProperty('--v', v);
      if (i >= t.upTo) b.classList.add('future');
      else {
        slot.addEventListener('pointerenter', () => show(i));
        slot.addEventListener('click', () => { show(i); dial.focus({ preventScroll: true }); });
      }
      slot.append(b);
      bars.append(slot);
      if (i % 3 === 0 && t.hours.length - i >= 3) {
        const tick = h('span', i >= t.upTo ? 'future' : '', hour(i));
        tick.style.setProperty('--t', i / t.hours.length);
        hours.append(tick);
      }
    });
    dial.addEventListener('input', () => show(dial.valueAsNumber));
    dial.addEventListener('focus', () => show(dial.valueAsNumber));
    dial.addEventListener('blur', rest);
    bars.addEventListener('pointerleave', () => { if (document.activeElement !== dial) rest(); });
    chart.classList.toggle('is-empty', peak < 0);
    chart.append(caption);
    if (peak >= 0) {
      const scale = h('div', 'hour-scale mono quiet');
      scale.append(h('span', '', fmt(t.peak)), h('span', '', '0'));
      chart.append(scale);
    }
    chart.append(bars, dial, h('div', 'day-ruler'), hours);
    rest();
    return chart;
  }
  function renderToday() {
    const s = $('#today'), t = timeline.today, scope = timeline.econProvs;
    const sc = scope.size === 1 ? providerByKey([...scope][0]).name : null;
    const head = h('div', 'day-heading'), range = h('span', 'mono small quiet', 'Midnight – ' + Deck.clock(t.readAt));
    head.append(h('h2', 'eyebrow', sc ? 'Requests today on ' + sc : 'Requests today'), range);
    const missing = econRead === null ? 'Today’s usage is still loading' : !t.reported ? 'Today’s usage could not be read' : t.missing;
    const total = h('div', 'day-total');
    const figure = h('div', 'day-figure');
    figure.append(h('span', 'big', missing ? '—' : fmt(t.requests)));
    if (!missing) figure.append(h('span', '', t.requests === 1 ? 'request' : 'requests'));
    total.append(figure);
    if (missing) total.append(reading(missing));
    else {
      total.append(h('span', 'day-spend mono quiet', spend(t) + (t.unpriced ? '' : ' spent')));
      if (t.value) total.append(h('span', 'small quiet', 'Plan use at API prices: ' + price(t.value)));
      if (!sc) total.append(h('span', 'small quiet', fmt(t.providers.size) + ' of ' + Deck.count(scope.size, 'provider') + ' reporting'));
    }
    s.replaceChildren(head, total, dayChart(t));
  }
  function renderAvailability() {
    const counts = $('#accountCounts'), n = timeline.accounts.length;
    counts.replaceChildren();
    $('#availability').hidden = !n;
    if (!n) return;
    const atLim = timeline.accounts.filter(a => a.state === 'limit').length, out = timeline.accounts.filter(a => a.state === 'out').length;
    for (const [label, count, state] of [['Usable now', n - atLim - out, 'serving'], ['Logins at a limit', atLim, 'limit'], ['Signed out', out, 'out']]) {
      const row = h('div', 'account-count');
      const number = h('span', 'mono', fmt(count));
      number.append(h('span', 'out-of', ' of ' + fmt(n)));
      const glyph = state === 'serving' ? '#availabilityDial' : state === 'limit' ? '#limitLock' : '#accountGlyph';
      row.style.setProperty('--u', count / n);
      row.style.setProperty('--c', count ? STATE[state].c : 'var(--ink-faint)');
      const meter = Deck.meter(count / n, STATE[state].c);
      meter.classList.toggle('is-zero', !count);
      row.append($(glyph).content.cloneNode(true), h('span', 'quiet', label), meter, number);
      counts.append(row);
    }
  }
  function renderBack() {
    const ul = $('#backList'), heading = $('#comingBack');
    const pending = timeline.accounts.filter(a => a.state === 'limit' || a.state === 'out');
    ul.replaceChildren();
    ul.hidden = heading.hidden = !pending.length;
    heading.textContent = pending.some(undated) ? 'Needs attention' : 'Coming back';
    // Only a known return has a position in time. No login that is already usable belongs in this queue.
    const rank = a => undated(a) ? Infinity : +a.until;
    pending.sort((x, y) => rank(x) - rank(y)).forEach(a => {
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

  /* ---------- provider ledger at the desk, right rail on smaller screens ---------- */
  function unavailableReading(icon, label) {
    const line = h('div', 'reading unavailable-reading small quiet');
    line.append($(icon).content.cloneNode(true), h('span', '', label));
    return line;
  }
  function desktopLink(name = 'Desktop harnesses') {
    const link = h('a', 'quiet small', name);
    link.href = 'settings.html#harnesses';
    return link;
  }
  function renderProviders() {
    const rail = $('.rail-r'); rail.textContent = '';
    railById = {}; for (const k of Object.keys(railRefs)) delete railRefs[k];
    const others = SPLICE.providers.filter(p => p.family !== 'anthropic');
    // a provider whose Desktop sessions take the Antigravity harness carries that harness's switch in its own section
    const agyFam = DH.family('antigravity');
    const agyOwn = !!agyFam && others.some(p => { const dh = DH.of(p.key, p.family); return dh && dh.family === agyFam; });
    const agy = agyOwn ? null : antigravity();
    if (!others.length && !agy) { rail.append(reading('No other provider.')); return; }
    rail.classList.toggle('with-harness', !!DH.data);
    // The comparison bars share one visible maximum. An absent or incomplete read never contributes a zero.
    const totals = new Map(others.map(p => [p, todayOf(k => k === p.key)]));
    const busiest = Math.max(0, ...[...totals.values()].filter(t => t.reported && !t.missing).map(t => t.requests));
    const head = h('div', 'provider-head'), requests = h('h2', 'request-heading'), desktop = h('h2', '', 'Desktop sessions');
    requests.append(h('span', '', 'Requests today'));
    if (busiest) requests.append(h('span', 'traffic-scale mono', 'Scale: 0–' + fmt(busiest)));
    const harnesses = new Map(others.map(p => [p, DH.of(p.key, p.family)]));
    const first = harnesses.get(others[0]);
    const shared = !agy && others.length > 1 && first && [...harnesses.values()].every(dh =>
      dh.harness === first.harness && dh.enabled === first.enabled && !dh.family?.toggleable && !(dh.family?.choices.length > 1));
    if (shared) desktop.className = 'shared-heading';
    rail.classList.toggle('shared-harness', !!shared);
    const title = h('div', 'ledger-title');
    title.append(h('h2', '', 'Provider comparison'));
    head.append(h('h2', '', 'Provider'), h('h2', '', 'Models served'), h('h2', '', 'Accounts & keys'), requests, h('h2', 'spend-heading', 'Spend today'), desktop);
    rail.append(title, head);
    for (const p of others) {
      const s = h('section', 'sec prov'); s.style.setProperty('--pc', p.color);
      const served = p.unbuilt ? 'Could not start' : p.desktopOnly ? 'Desktop only' : p.served ? Deck.count(p.served, 'model') + ' served' : 'Not served';
      const identity = h('div', 'provider-name'), hd = h('div', 'hd'), cmd = h('span', 'cmd');
      const link = h('a', 'provider-link press');
      link.href = 'providers.html?provider=' + enc(p.key);
      link.setAttribute('aria-label', 'Open ' + SPLICE.label(p) + ' in Providers');
      const emblem = h('span', 'lamp emblem');
      emblem.dataset.initial = p.name.slice(0, 1).toLocaleUpperCase();
      emblem.setAttribute('aria-hidden', 'true');
      link.append(emblem, h('b', '', SPLICE.label(p)));
      link.insertAdjacentHTML('beforeend', Deck.ICON.open);
      const glyph = p.desktopOnly && !p.unbuilt ? '#desktopGlyph' : '#modelGlyph';
      cmd.append($(glyph).content.cloneNode(true));
      cmd.classList.toggle('not-served', !!p.unbuilt || !p.served);
      if (p.unbuilt) cmd.append(lamp('stalled'));
      else if (!p.desktopOnly && p.models.length === 1 && p.served === 1) {
        cmd.append(h('span', 'sole-model', p.models[0][0]));
      } else if (!p.desktopOnly && p.served) cmd.append(sockets(p.served, p.total, 'var(--ink-quiet)'));
      cmd.append(h('span', 'served-total', served));
      hd.append(link, cmd);
      identity.append(hd);
      const t = totals.get(p), traffic = h('div', 'provider-traffic');
      if (!t.reported || t.missing) {
        traffic.append(reading(t.missing || 'Usage not reported'));
        traffic.classList.add('no-report');
      } else {
        const line = h('div', 'traffic-total mono');
        line.append(h('b', '', fmt(t.requests)), h('span', 'traffic-unit', t.requests === 1 ? ' request today' : ' requests today'));
        const bar = Deck.meter(busiest ? t.requests / busiest : 0, 'var(--ink-quiet)');
        bar.classList.toggle('is-zero', !t.requests);
        bar.title = Deck.count(t.requests, 'request') + ' today' + (busiest ? ' · scale: 0 to ' + fmt(busiest) : '');
        const paid = h('span', 'traffic-spend mono', spend(t));
        if (t.value) paid.title = 'Plan use at API prices: ' + price(t.value);
        traffic.append(line, bar, paid);
      }
      const access = h('div', 'provider-access'), mine = rows.filter(r => providerOfRow(r) === p);
      s.append(identity, access, traffic);
      if (p.unbuilt) access.append(reading(p.unbuilt, 'stalled'));
      else if (!mine.length && p.status === 'needs_signin') access.append(reading('Not signed in' + (p.detail ? ' · ' + p.detail : ''), 'out'));
      else if (!mine.length && p.status === 'quota_full') access.append(reading(p.detail || 'At a limit', 'limit'));
      for (const r of mine) {
        const key = rowHead(r) + '/' + rawIdOf(r);
        const lane = pools.get(rowHead(r)).byId['lane:' + key];
        const a = { ...lane, id: 'rail:' + key }, row = h('div', 'acct');
        railById[a.id] = a;
        row.dataset.id = a.id; row.tabIndex = 0; row.setAttribute('role', 'button'); row.setAttribute('aria-label', 'Inspect ' + a.name);
        const st = h('span', 'st', a.state === 'serving' ? 'serving' : stateWord(a));
        st.prepend(lamp(a.state));
        const who = h('span', '', a.name + (r.plan ? ' · ' + r.plan : '')); who.title = who.textContent;
        row.append(who, $('#accountGlyph').content.cloneNode(true), st);
        row.insertAdjacentHTML('beforeend', Deck.ICON.chev);
        railRefs[a.id] = { row, nm: who, plan: r.plan ? ' · ' + r.plan : '' };
        if (openId === a.id) row.classList.add('is-open');
        const login = h('div', 'provider-login');
        login.append(row);
        if (!a.limits.length) {
          login.classList.toggle('in-summary', timeline.accounts.length === 1 && timeline.accounts[0].key === key);
          login.append(unavailableReading('#limitsGlyph', 'Limits not reported'));
        }
        for (const l of a.limits) {
          const box = h('div', 'lim' + (l.used >= 1 ? ' full' : ''));
          const top = h('div', 'top'); top.append(h('span', 'small quiet', l.window + (l.reset ? ' · ' + whenOf(l.reset) : '')), h('span', 'mono', pct(l.used)));
          box.append(top, Deck.meter(l.used, 'var(--ink-quiet)')); login.append(box);
        }
        access.append(login);
      }
      const own = [p.key, ...p.heads];
      for (const k of keys.filter(x => (x.heads || []).some(k2 => own.includes(k2)) || own.includes(x.head))) {
        const row = h('div', 'acct'), st = h('span', 'st', k.source === 'missing' ? 'no key' : 'key set');
        st.prepend(lamp(k.source === 'missing' ? 'out' : 'ready'));
        row.append(h('span', '', 'API key · ' + k.name), st);
        access.append(row);
      }
      if (!access.childElementCount) access.append(unavailableReading('#accountGlyph', 'Logins not reported'));
      const dh = harnesses.get(p);
      if (dh) s.append(harnessRow(dh, dh.family));
      // a provider that signs in with a login takes another one here; a key is added on Providers
      if (canLogin(p)) {
        const add = h('button', 'btn quiet press rail-add', p.accountLogin === 'add' ? 'Add login' : 'Sign in'); add.type = 'button'; add.dataset.add = p.key;
        add.setAttribute('aria-label', p.accountLogin === 'add' ? 'Add a ' + p.name + ' login' : 'Sign in to ' + p.name);
        railRefs['add:' + p.key] = { row: add };
        access.append(add);
      }
      rail.append(s);
    }
    if (agy) rail.append(agy);
    if (shared) {
      // One unchangeable harness for the entire comparison. Keep the narrow rail's
      // row-level links, but on the desk name the common setting just once.
      const common = h('div', 'common-harness'), link = desktopLink('Settings');
      const choice = h('span', 'desktop-choice');
      choice.append(h('span', 'quiet', 'Shared desktop harness'), h('span', '', first.enabled ? first.name : 'Off'));
      link.setAttribute('aria-label', 'Desktop harness settings');
      link.insertAdjacentHTML('beforeend', Deck.ICON.open);
      common.append($('#desktopGlyph').content.cloneNode(true), choice, link);
      title.append(common);
    }
  }

  /* ---------- a provider's Desktop harness (deck-desktop-harnesses.js) ---------- */
  let harnessSaving = false;
  function harnessRow(dh, fam) {
    const box = h('div', 'harness');
    const row = h('div', 'acct'), st = h('span', 'st', dh.enabled ? dh.name : 'Off');
    st.prepend(lamp(dh.enabled ? 'ready' : 'idle'));
    row.append(h('span', 'quiet small', 'Desktop sessions'), st);
    box.append(row);
    const acts = h('div', 'harness-acts');
    if (fam && fam.toggleable) acts.append(harnessBtn(fam.family, { enabled: !fam.enabled }, fam.enabled ? 'Turn off' : 'Turn on', fam.title));
    else if (fam && fam.choices.length > 1) {
      const other = fam.choices.find(id => id !== fam.harness);
      acts.append(harnessBtn(fam.family, { harness: other }, 'Use ' + DH.name(other), fam.title));
    }
    acts.append(desktopLink());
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
    const s = h('section', 'sec prov harness-only'); s.style.setProperty('--pc', 'var(--ink-faint)');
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
  const hasResets = a => !!(a && a.state !== 'out' && resetLabels[a.head]?.reset_labels?.includes(labelOn(a.row, a.head)));
  async function readResets(a, said, force, quiet) {
    const hd = headOf(a); if (!hd) return;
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
    const hd = headOf(a);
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
        const m = Deck.meter(l.used, 'var(--ink-quiet)'); m.classList.add('full-w');
        f.append(m, h('div', 'mono small faint', l.reset ? 'resets ' + whenOf(l.reset) : 'reset not reported'));
        two.append(f);
      }
      lens.append(two);
    } else lens.append(unavailableReading('#limitsGlyph', 'Limits not reported'));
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
    const hd = a ? headOf(a) : p.route;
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
    await said(id, () => API.post('/api/auth/' + enc(headOf(a)) + '/switch', { label: labelOn(a.row, headOf(a)) }));
    read();
  }
  async function saveOrder(id, before) {
    const a = byId[id]; if (!a) return;
    const hd = a.head;
    const headOrder = order.filter(x => byId[x]?.head === hd && byId[x].pool > 1).map(x => labelOn(byId[x].row, hd));
    const res = await said(id, () => API.put('/api/auth/' + enc(hd) + '/order', { order: headOrder }));
    if (!res.ok) { order = before; renderLanes(); placeFlips(); }
    read();
  }
  function moveTop(id) {
    const a = byId[id]; if (!a || a.pool <= 1) return;
    const { lo } = headBounds(a.head); if (lo < 0) return;
    const before = order.slice();
    order = order.filter(x => x !== id);
    order.splice(lo, 0, id);
    const pool = pools.get(a.head);
    if (pool) pool.order = order.filter(x => byId[x] && byId[x].head === a.head);
    rebuild();
    saveOrder(id, before);
  }
  let editing = false;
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
      const t = a.row.edit_target, hd = headOf(a);
      const path = '/api/auth/' + enc(hd) + '/accounts/' + enc(t ? t.id : a.row.label)
        + (t ? '?target_kind=' + enc(t.kind) + '&target_id=' + enc(t.id) : '');
      said(id, () => (a.row.ref ? API.put('/api/accounts/names/' + enc(a.row.ref), { name: v }) : API.patch(path, { name: v }))).then(res => {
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
    const a = acct(id), t = a.row.edit_target, hd = headOf(a);
    const path = '/api/auth/' + enc(hd) + '/accounts/' + enc(t ? t.id : a.row.label) + (t ? '?target_kind=' + enc(t.kind) + '&target_id=' + enc(t.id) : '');
    const res = await said(id, () => API.del(path));
    if (openId === id) { if (res.ok) closeLens(); else refill(); }
    read();
  }
  const copyLogin = id => navigator.clipboard && navigator.clipboard.writeText(acct(id).login).then(() => composer.note('idle', 'Copied ' + acct(id).login, 2500), () => composer.note('stalled', 'Could not copy here', 2500));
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
  const endDrag = () => {
    if (!drag) return;
    const { id, to, from, head: hd } = drag, before = order.slice();
    drag.lane.classList.remove('is-dragging');
    order = order.filter(x => x !== id); order.splice(to, 0, id);
    const pool = pools.get(hd);
    if (pool) pool.order = order.filter(x => byId[x] && byId[x].head === hd);
    for (const k of order) { refs[k].lane.style.setProperty('transition', 'none'); refs[k].lane.style.removeProperty('transform'); }
    order.forEach(k => lanesEl.append(refs[k].lane));
    void lanesEl.offsetWidth;
    for (const k of order) refs[k].lane.style.removeProperty('transition');
    drag = null;
    refs[id].lane.focus({ preventScroll: true });
    if (to !== from) saveOrder(id, before);
  };
  lanesEl.addEventListener('pointerup', endDrag);
  lanesEl.addEventListener('pointercancel', endDrag);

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
      if (k === 'inspect') return openId === id ? closeLens() : openLens(id);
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
      const before = order.slice();
      order.splice(i, 1); order.splice(j, 0, id); order.forEach(k => lanesEl.append(refs[k].lane)); lane.focus();
      if (j !== i) saveOrder(id, before);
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
    context: () => { const s = timeline.accounts.find(a => a.state === 'serving'); return { state: 'serving', text: 'To the manager' + (s ? ' · runs on ' + s.name + ' · ' + s.of.name : '') }; },
    placeholder: 'Ask the manager anything. @ accounts, / commands',
    workingText: 'Sending to the manager',
    onSend: msg => SPLICE.manager.say(msg.text.trim()),
  });
  $('#compWrap .comp').setAttribute('aria-label', 'Ask the manager');

  /* ---------- build, and the reads on their own clock ---------- */
  // With one usable account the lane is the serving account. Keep its details and
  // availability together; the adjacent clock is a day of provider traffic, not
  // a made-up history of this login. A wait restores the shared return calendar.
  function placeSummary() {
    const snapshot = desk.matches && timeline.accounts.length === 1 && timeline.accounts[0].state === 'serving';
    if (snapshot === document.body.classList.contains('account-snapshot')) return;
    document.body.classList.toggle('account-snapshot', snapshot);
    if (snapshot) {
      $('#timeline').prepend($('#availability'));
      $('.plot').append($('#serving'));
    } else {
      $('.rail-l').prepend($('#serving'));
      $('.rail-l').append($('#availability'));
    }
  }
  function paintHead() {
    const n = timeline.accounts.length, ah = timeline.activeProvs || [], filter = timeline.filter;
    const kickLamp = $('.kick-lamp'), heading = $('#heading'), sub = $('#sub');
    if (readOk === false) {
      sub.textContent = timeline.mp ? 'Showing the last account reading.' : 'The account list could not be read.';
    } else if (readOk === true && rows.length === 0) {
      $('#kick').textContent = 'Accounts';
      kickLamp.style.setProperty('--c', 'var(--ink-quiet)');
      heading.textContent = 'Set up your first account';
      sub.textContent = 'Connect a provider login or API key to get started with Splice.';
    } else if (ah.length === 1 || (filter && filter.size === 1)) {
      const p = ah.length === 1 ? ah[0] : providerByKey([...filter][0]);
      $('#kick').textContent = p.name + ' · ' + Deck.count(n, 'account');
      kickLamp.style.setProperty('--c', p.color);
      heading.textContent = timeline.present && desk.matches ? 'Account availability' : 'When each account is usable again';
      sub.textContent = timeline.accounts.some(a => a.pool > 1)
        ? 'Drag to reorder, or use Alt + Up or Down.'
        : desk.matches ? '' : 'Click an account to inspect its limits and sessions.';
    } else {
      const label = filter && filter.size === 2
        ? [...filter].map(k => providerByKey(k).name).join(' + ')
        : ah.length ? (filter ? ah.length + ' providers' : 'All providers') : 'Accounts';
      $('#kick').textContent = label + ' · ' + Deck.count(n, 'account');
      kickLamp.style.setProperty('--c', 'var(--ink-quiet)');
      heading.textContent = timeline.present && desk.matches ? 'Account availability' : 'When each account is usable again';
      sub.textContent = timeline.accounts.some(a => a.pool > 1)
        ? 'Drag a lane to reorder accounts within a provider.'
        : desk.matches ? '' : 'Click an account to inspect its limits and sessions.';
    }
    const status = $('.head .status');
    status.classList.toggle('is-off', readOk === false);
    status.firstElementChild.classList.remove('ring');
    status.firstElementChild.classList.toggle('live', readOk);
    status.children[1].textContent = readOk === false ? 'Not answering' : 'Live';
  }
  function rebuild() {
    const keep = openId;
    axis();
    renderMixer();
    renderStarter();
    $('#timeline').classList.toggle('is-present', timeline.present);
    placeSummary();
    renderLanes(); renderServing(); renderToday(); renderAvailability(); renderBack(); renderProviders(); paintHead(); paintNeed(); paintDim();
    composer.refresh && composer.refresh();
    drawScale(); placeFlips();
    const typing = lens.contains(document.activeElement) && document.activeElement.tagName === 'INPUT';
    if (adding(keep)) { if (!typing) fillAdd(adding(keep).p); }
    else if (keep && acct(keep) && marked(keep)) { mark(keep); if (!typing) fillLens(acct(keep)); }
    else if (keep) closeLens();
    if (openId) placeLens();
  }
  desk.addEventListener('change', () => { placeSummary(); paintHead(); drawScale(); placeFlips(); if (openId) placeLens(); });
  addEventListener('resize', () => { drawScale(); placeFlips(); if (openId) placeLens(); });
  const setClock = () => { const t = Deck.clock(), el = $('#clock'); if (el.textContent !== t) el.textContent = t; };
  setClock(); setInterval(setClock, 15000);
  let busy = false;
  const readNow = async () => { if (busy || harnessSaving || document.hidden || document.body.classList.contains('locked')) return; busy = true; try { await read(); } finally { busy = false; } };
  SPLICE.ready.then(readNow);
  setInterval(readNow, READ_MS);
  addEventListener('splice:signed-in', readNow);
})();
