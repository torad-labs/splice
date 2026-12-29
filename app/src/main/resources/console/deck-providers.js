/* Providers: the approved Night Deck page (prototype providers/final), on splice's live reads. Every provider the gateway
   knows is a part on the field, named by its key ([data-key="<provider>"]): its name, what the gateway serves of it, its
   status, requests by hour over 7 days, median response time, failure rate and API value; local model servers sit apart
   with their URL and whether they answer. Pressing a part grows its glass; Add provider and Compare models are parts of
   the same field.

   Reads, every 15 seconds while the page is shown and no glass is being typed in: /api/gateway and /api/topology
   (through SPLICE), /api/models, /api/models/local, /api/accounts, /api/claude-head, /api/add/profiles, and per
   provider, by its key, /api/perf/turns over the last 7 days twice through the console's performance queue: its folded
   totals (n=1: the week's requests, rate limits and API value) and its newest 2000 requests (the week by hour, and the
   last 24 hours' failures, response times and cache). A figure splice did not report reads as a dash. Writes: a provider that needs signing in takes its key (PUT /api/keys/{env},
   the variable splice.toml names for it) or its sign-in (api.js's SIGNIN on /api/auth/{route}/login, SPLICE's route); the plain claude command through POST /api/claude-head/wrap|unwrap; and a new provider through
   /api/add (POST, its key PUT /api/keys/{env}, its sign-in through api.js's SIGNIN, verify, save).

   Its address: providers.html?provider=<key> opens that provider's glass, ?open=compare Compare models, ?open=add Add
   provider. */
(() => {
  'use strict';
  const { $, $$, h, px } = Deck, SP = window.SPLICE, CMP = window.PROVIDER_COMPARE;
  const pv = $('#pv'), ins = Deck.inspector(pv);
  const enc = encodeURIComponent;
  const READ_MS = 15000, HOUR = 3600000, WEEK_MS = 7 * 24 * HOUR;
  const why = res => (res.status === 0 ? 'splice is not answering' : (res.body && (res.body.error || res.body.reason)) || 'splice answered ' + res.status);
  const n = v => v == null ? '—' : Math.round(v).toLocaleString('en-US');
  const money = v => v == null ? '—' : v > 0 && v < 0.01 ? '<$0.01' : v > 0 && v < 1 ? `$${v.toFixed(2)}` : v >= 10000 ? `$${(v / 1000).toFixed(1)}k` : `$${n(v)}`;
  const secs = ms => ms == null ? '—' : ms >= 60000 ? `${(ms / 60000).toFixed(1)} min` : `${(ms / 1000).toFixed(1)} s`;
  const pct = u => u == null ? '—' : u > 0 && u < 0.01 ? `${(u * 100).toFixed(1)}%` : `${Math.round(u * 100)}%`;
  const ctx = c => c == null ? '' : c >= 1e6 ? `${+(c / 1e6).toFixed(1)}M` : `${Math.round(c / 1000)}k`;
  const GO = '<svg class="ico" viewBox="0 0 24 24"><path d="M8 16L16 8M10 8h6v6"/></svg>';
  // the words for why a request failed, by the outcome tag splice records (OutcomeTags)
  const CAUSE = { 'failure:api_error': 'provider error', 'error:auth-missing': 'not signed in', 'error:plan-limit': 'plan limit', 'error:restarted': 'splice restarted', 'error:upstream-failed': 'provider failed', 'failure:overloaded_error': 'overloaded', 'error:rate-limited': 'rate limited' };
  const ADD_NAME = { codex: 'ChatGPT', grok: 'Grok', kimi: 'Kimi', muse: 'Muse', deepseek: 'DeepSeek', openrouter: 'OpenRouter', claude: 'Claude', local: 'Local server', 'api-key': 'Other API' };

  /* ---------- the live read, in the page's shape ----------
     A part is a provider the gateway knows (SPLICE, GET /api/gateway). */
  let P = { providers: [], totals: {}, add: [], claude: null }, envs = {}, readOk = null, readAt = 0;
  const local = fam => fam === 'local' || fam === 'vast';
  const DAY_MS = 24 * HOUR, QUIET = new Set(['ok', 'client_abort', 'error:stopped']);
  /** one provider's week, by its key: the daemon's folded totals and its newest requests; null where it did not answer */
  async function usage(key, since) {
    const q = extra => '/api/perf/turns?' + new URLSearchParams({ head: key, since: String(since), local: '0', ...extra });
    const [t, r] = await Promise.all([
      API.perfRequest('perf:providers:totals:' + key, 'GET', q({ n: '1' }), undefined, () => true, { ready: true }),
      API.perfRequest('perf:providers:rows:' + key, 'GET', q({ n: '2000', usage: '0' })),
    ]);
    const one = res => (res && res.ok && res.body && (res.body.heads || [])[0]) || null;
    const tot = one(t), got = one(r);
    return {
      totals: (tot && tot.usage && tot.usage.totals) || null,
      rows: got ? { whole: !got.truncated, list: (got.rows || []).filter(x => Number.isFinite(x.ts)) } : null,
    };
  }
  const p50 = xs => { const v = xs.filter(Number.isFinite).sort((a, b) => a - b); return v.length ? { p50: v[Math.floor((v.length - 1) / 2)] } : null; };
  /** what a set of requests says: how many, the share that failed and why, the median times and the cache's share */
  // cached tokens are part of the input ones (PerfKeys.kt CACHED_TOKENS)
  function fold(rows) {
    const failed = rows.filter(r => !QUIET.has(r.outcome)), by = new Map();
    for (const r of failed) { const k = String(r.outcome || 'failed'); by.set(k, (by.get(k) || 0) + 1); }
    const input = rows.reduce((a, r) => a + (r.in_tokens || 0), 0), cached = rows.reduce((a, r) => a + (r.cached_tokens || 0), 0);
    return {
      count: rows.length, failure: rows.length ? failed.length / rows.length : null,
      causes: [...by].map(([k, n]) => ({ cause: CAUSE[k] || k.replace(/^(failure|error):/, '').replace(/[_-]/g, ' '), n })).sort((a, b) => b.n - a.n),
      time: p50(rows.map(r => r.total)), firstToken: p50(rows.map(r => r.first_byte)), cache: input ? cached / input : null,
    };
  }
  async function read() {
    const [ok, ...got] = await Promise.all([SP.refresh(), ...['/api/models', '/api/models/local', '/api/accounts', '/api/claude-head', '/api/add/profiles', '/api/topology'].map(p => API.get(p))]);
    const [md, lo, ac, ch, pf, tp] = got.map(r => (r.ok ? r.body : null));
    // the variable each provider's key is read from, which a missing key is saved under
    if (tp && tp.topology) envs = Object.fromEntries(Object.entries(tp.topology.providers || {}).map(([k, v]) => [k, v && v.auth && v.auth.env]).filter(([, e]) => e));
    readOk = ok;
    // the providers as this read found them: another refill of SP.providers while the figures load never mixes two up
    const list = SP.providers.slice();
    if (!ok && !list.length) { paintHead(); return; }
    // prices are read only under a provider's own key: rows kept under a legacy head's key priced that head's own port
    const mods = Object.fromEntries(((md && md.heads) || []).filter(x => list.some(p => p.key === x.head)).map(x => [x.head, x]));
    const week0 = Date.now() - WEEK_MS;
    const used = await Promise.all(list.map(g => (g.route ? usage(g.route, week0) : { totals: null, rows: null })));
    const srvs = Object.fromEntries(((lo && lo.providers) || []).map(x => [x.provider, x]));
    const accounts = (ac && ac.accounts) || [];
    P.providers = list.map((g, gi) => {
      const { totals: t, rows } = used[gi], m = mods[g.key] || { models: [] }, srv = srvs[g.key];
      // the last 24 hours, from the newest requests, while they reach back that far
      const day0 = Date.now() - DAY_MS, day = rows && (rows.whole || rows.list.some(r => r.ts < day0)) ? rows.list.filter(r => r.ts >= day0) : null;
      const s = day ? fold(day) : null;
      // 168 whole hours that end now, not on the clock's hour; one that came in while this was read counts in the last
      const hourly = Array.from({ length: 168 }, () => 0);
      for (const r of (rows && rows.list) || []) hourly[Math.min(167, Math.floor((r.ts - week0) / HOUR))]++;
      const rated = Object.fromEntries((m.models || []).map(x => [x.id, x]));
      const models = g.models.map(([name, id, , , context]) => {
        const x = rated[id] || {}, u = day ? fold(day.filter(r => r.model === id)) : null;
        return { id, name, context: context || x.context_window || null, maxContext: x.max_context_window || null,
          rates: x.rates ? { input: x.rates.input, output: x.rates.output, cached: x.rates.cache_read ?? null } : null,
          used: u && u.count ? { requests: u.count, failure: u.failure, time: u.time } : null };
      });
      const planValue = t ? t.plan_value_usd : null, cost = t ? t.cost_usd : null;
      return {
        key: g.key, provider: SP.label(g), color: g.color, pid: g.family, gw: g, local: local(g.family) || !!srv, models,
        // its logins: the rows that name it, or that sit on a head of its own
        accounts: accounts.filter(a => a.provider === g.key || (a.heads || []).some(k => g.heads.includes(k)))
          .map(a => ({ name: a.display_name || a.email || a.label, email: a.email || null, plan: a.plan || null }))
          // one login listed under two of its heads is said once
          .filter((a, i, all) => all.findIndex(x => x.name === a.name && x.email === a.email && x.plan === a.plan) === i),
        day: { requests: s ? s.count : null, failure: s ? s.failure : null, causes: s ? s.causes : [], times: day ? day.map(r => r.total) : null, time: s && s.time, firstToken: s && s.firstToken, cache: s ? s.cache : null },
        week: { requests: t ? t.requests || 0 : null, rateLimited: t ? t.rate_limited_requests || 0 : null, apiValue: t ? (planValue || 0) + (cost || 0) : null, onPlan: (planValue || 0) > 0, hourly },
        // a test request goes through splice's playground on the provider's route
        canSend: !!g.route && g.status !== 'needs_signin' && g.auth !== 'client',
        cantSend: !g.route ? 'Only Claude Desktop sends to it' : g.auth === 'client' ? 'It uses Claude Code’s own sign-in, which splice holds no key for' : 'It is not signed in',
        server: srv ? { url: String(srv.url || '').replace(/^https?:\/\//, ''), reachable: !!srv.models, runtime: srv.runtime || null, version: srv.version || null,
          tools: Object.fromEntries((srv.models || []).filter(x => typeof x.tools === 'boolean').map(x => [x.id, x.tools])) } : null,
      };
    });
    const all = P.providers, day = all.reduce((a, p) => a + (p.day.requests || 0), 0);
    const median = p50(all.flatMap(p => p.day.times || [])), uncounted = all.filter(p => p.gw.route && !p.day.times);
    const kept = used.some(u => u.totals);
    P.totals = {
      week: kept ? all.reduce((a, p) => a + (p.week.requests || 0), 0) : null,
      apiValue: kept ? all.reduce((a, p) => a + (p.week.apiValue || 0), 0) : null,
      dayFailure: day ? all.reduce((a, p) => a + (p.day.failure || 0) * (p.day.requests || 0), 0) / day : null,
      dayMedianMs: median && median.p50,
      // the day's figures leave out a provider whose day was not read whole, and say so
      dayWithout: !day || !uncounted.length ? '' : ', without ' + (uncounted.length === 1 ? uncounted[0].provider : uncounted.length + ' providers'),
    };
    P.claude = ch;
    P.add = ((pf && pf.profiles) || []).filter(p => p.name !== 'nvidia').map(p => ({
      id: p.name, profile: p, name: ADD_NAME[p.name] || p.name,
      method: (p.asks || []).length ? 'server' : p.requires_key ? 'key' : 'signin',
      installed: SP.providers.some(g => g.key === p.head_key || g.heads.includes(p.head_key) || (ADD_NAME[p.name] && g.name === ADD_NAME[p.name])),
    }));
    readAt = Date.now();
    draw();
  }

  /* ---------- status in words ---------- */
  /** a provider's state, as the gateway says it */
  function status(p) {
    const g = p.gw;
    if (g.unbuilt) return { word: g.off ? 'Off' : 'Could not start', c: 'var(--vermilion)', ring: true };
    if (g.status === 'needs_signin') return { word: 'Needs sign-in', c: 'var(--vermilion)', ring: true };
    if (!g.served && !g.desktopOnly) return { word: g.total ? 'Models hidden' : 'Not served', c: 'var(--ink-faint)', ring: true };
    if (p.server && !p.server.reachable) return { word: 'Server not reachable', c: 'var(--ormolu)', ring: true };
    if (g.status === 'quota_full') return { word: g.detail || 'Plan window full', c: 'var(--ormolu)', ring: true };
    return { word: 'Ready', c: 'var(--verdigris)' };
  }
  const stateEl = p => { const s = status(p), e = h('span', 'pt-state'), l = h('span', 'lamp' + (s.ring ? ' ring' : '') + (s.live ? ' live' : '')); l.style.setProperty('--c', s.c); e.append(l, s.word); return e; };
  const fours = hrs => { const o = []; for (let i = 0; i < hrs.length; i += 4) o.push(hrs.slice(i, i + 4).reduce((a, b) => a + b, 0)); return o; };

  /* ---------- the field ---------- */
  function paintHead() {
    const say = (el, v) => { if (el.textContent !== v) el.textContent = v; };
    say($('#pvEyebrow'), readOk === false && !readAt ? 'splice is not answering' : `${Deck.count(P.providers.length, 'provider')} · last 7 days`);
    say($('#pvRunning'), readOk === false ? 'Not answering' : `${P.providers.filter(p => p.gw.served).length} served`);
  }
  function draw() {
    const T = P.totals, cloud = P.providers.filter(p => !p.local).sort((a, b) => (b.week.requests || 0) - (a.week.requests || 0)), loc = P.providers.filter(p => p.local);
    paintHead();
    // every part below is built on each read and placed only when it differs from what stands there (Deck.put)
    const hero = [];
    const figs = h('div', 'pv-figs');
    [[n(T.week), 'Requests'], [money(T.apiValue), 'At API prices'], [pct(T.dayFailure), 'Failure rate, 24 h' + (T.dayWithout || '')], [secs(T.dayMedianMs), 'Median response time, 24 h' + (T.dayWithout || '')]].forEach(([v, w]) => { const f = h('div', 'pv-fig'); f.append(h('b', '', v), h('span', '', w)); figs.append(f); });
    hero.push(figs);
    const used = cloud.filter(p => p.week.requests > 0);
    if (used.length && T.week) {
      const share = h('div', 'pv-share'), strip = Deck.strip(used.map(p => ({ share: p.week.requests / T.week })));
      [...strip.children].forEach((seg, i) => seg.style.setProperty('--c', used[i].color));
      const key = h('div', 'pv-key');
      used.forEach(p => { const k = h('span'), d = h('i'); d.style.setProperty('--pc', p.color); const u = p.week.requests / T.week; k.append(d, p.provider, h('b', '', u < 0.01 ? '<1%' : pct(u))); key.append(k); });
      share.append(strip, key); hero.push(share);
    }
    Deck.put($('#hero'), hero);
    Deck.put($('#cloud'), cloud.map(card));
    Deck.put($('#local'), loc.map(localCard));
    if ($('#localSec').hidden !== !loc.length) $('#localSec').hidden = !loc.length;
    tool($('[data-part="add"]'), 'Add provider', `${P.add.filter(a => !a.installed).length}`, 'not added yet', P.add.filter(a => !a.installed).map(a => a.name).join(', ') || 'Every provider splice knows is added');
    const models = P.providers.reduce((a, p) => a + p.models.length, 0);
    tool($('[data-part="compare"]'), 'Compare models', String(models), models === 1 ? 'model' : 'models', 'Price, context window, response time');
    if (openKey) { const a = pv.querySelector(`[data-key="${CSS.escape(openKey)}"], [data-part="${CSS.escape(openKey)}"]`); if (a && a.getAttribute('aria-expanded') !== 'true') a.setAttribute('aria-expanded', 'true'); }
  }
  function head(el, p) {
    const go = h('span', 'pt-go'); go.innerHTML = GO;
    const nm = h('div', 'pt-name'), dot = h('i'); dot.style.setProperty('--pc', p.color); nm.append(dot, h('b', '', p.provider));
    el.append(go, nm);
  }
  /** what the gateway serves of a provider, in a few words */
  const servedLine = p => { const g = p.gw, m = Deck.count(g.served, 'model'); return g.desktopOnly ? `Desktop only · ${m}` : g.served ? `${m} served` : 'No model served'; };
  function card(p) {
    const el = h('button', 'pt press' + ((p.week.requests || 0) < 100 ? ' is-quiet' : '')); el.type = 'button'; el.dataset.key = p.key; el.style.setProperty('--pc', p.color);
    head(el, p);
    const r1 = h('div', 'pt-row'); r1.append(h('span', 'pt-cmd', servedLine(p)), stateEl(p)); el.append(r1);
    // a provider splice keeps no requests for yet reads a dash, never a zero
    const f = h('span', 'pt-fig', n(p.week.requests)); f.append(' ', h('small', '', p.week.requests === 1 ? 'request' : 'requests')); el.append(f);
    el.append(Deck.spark(fours(p.week.hourly)).el);
    const st = h('div', 'pt-stats');
    const fig = (v, w) => { const s = h('span'); s.append(h('b', '', v), ' ' + w); st.append(s); };
    if (p.day.time && p.day.requests >= 10) fig(secs(p.day.time.p50), 'median');
    if (p.day.requests) fig(pct(p.day.failure), 'failed');
    if (p.week.apiValue) fig(money(p.week.apiValue), 'at API prices');
    el.append(st);
    return el;
  }
  function localCard(p) {
    const el = h('button', 'pt pt-local press'); el.type = 'button'; el.dataset.key = p.key; el.style.setProperty('--pc', 'var(--ink-faint)');
    head(el, p);
    el.append(h('span', 'pt-cmd', servedLine(p)), h('span', 'pt-cap', (p.models[0] || {}).name || ''), h('span', 'pt-cmd', p.server ? p.server.url : ''), stateEl(p));
    return el;
  }
  function tool(el, name, fig, unit, cap) {
    const go = h('span', 'pt-go'); go.innerHTML = GO;
    const nm = h('div', 'pt-name'); nm.append(h('b', '', name));
    const f = h('span', 'pt-fig', fig); f.append(' ', h('small', '', unit));
    Deck.put(el, [go, nm, f, h('span', 'pt-cap', cap)]);
  }

  /* ---------- the lens ---------- */
  let openKey = null, saving = 0;
  // a glass is left as it stands while a save runs or a field in it is being typed in: a read redrawing it would lose either
  const busy = () => saving > 0 || (!ins.el.hidden && ins.el.contains(document.activeElement) && /^(INPUT|TEXTAREA)$/.test(document.activeElement.tagName));
  function open(p) {
    const anchor = pv.querySelector(`[data-key="${CSS.escape(p.key)}"]`);
    if (!anchor) return;
    openWith(anchor, el => providerLens(el, p), p.key);
  }
  /** the open provider's glass drawn again in place, with what is in it now: it does not grow out of its part again */
  function refill() {
    const p = openKey && P.providers.find(x => x.key === openKey);
    if (!p || ins.el.hidden) return;
    ins.el.textContent = ''; providerLens(ins.el, p);
  }
  function openWith(anchor, fillBody, key) {
    drop();
    $$('[aria-expanded="true"]', pv).forEach(x => x.setAttribute('aria-expanded', 'false'));
    anchor.setAttribute('aria-expanded', 'true'); openKey = key;
    ins.openBeside(anchor, el => { el.classList.remove('cmp-wide'); el.classList.add('wide'); fillBody(el); }, pv);
  }
  /** closes the glass and forgets it at once, so a read landing while it fades never opens it again */
  function closeLens() { openKey = null; ins.close(); }
  new MutationObserver(() => { if (ins.el.hidden && openKey) { $$('[aria-expanded="true"]', pv).forEach(x => x.setAttribute('aria-expanded', 'false')); openKey = null; } }).observe(ins.el, { attributes: true, attributeFilter: ['hidden'] });
  /** after a read, a provider's glass again with the new figures; Add provider and Compare models keep what is typed */
  function reopen() {
    if (!openKey || busy()) return;
    const p = P.providers.find(x => x.key === openKey);
    if (p) refill(); else if (openKey !== 'add' && openKey !== 'compare') closeLens();
  }
  const lensHead = (el, title, dotColor, sub) => {
    const hd = h('div', 'hd');
    if (dotColor) hd.append(Deck.lamp('ready', dotColor));
    hd.append(h('h3', '', title));
    const x = Deck.iconBtn('close', 'Close'); x.addEventListener('click', () => closeLens()); hd.append(x);
    el.append(hd);
    if (sub) el.append(sub);
  };
  function row(id, name, sub) {
    const r = h('div', 'lr'); r.dataset.item = id;
    const nm = h('div', 'lr-nm'); nm.append(h('span', '', name)); if (sub) nm.append(h('small', '', sub));
    const sv = Deck.saveState({ rest: () => '' });
    const ctl = h('div', 'lr-ctl');
    r.append(nm, sv, ctl);
    return { r, sv, ctl };
  }
  const figsRow = (id, name, pairs) => { const r = h('div', 'lr'); r.dataset.item = id; r.append(h('div', 'lr-nm', name), h('span')); const g = h('div', 'lr-figs'); pairs.filter(Boolean).forEach(([v, w]) => { const d = h('div'); d.append(h('b', '', v), h('span', '', w)); g.append(d); }); r.append(g); return r; };
  /** a write, said where it was made: Saving, then Applied, At restart, or Not saved with why (the old value back) */
  async function commit(sv, run, revert) {
    sv.set('saving'); saving++;
    let res;
    try { res = await run(); } finally { saving--; }
    if (!res.ok) { sv.set('refused', res.why || why(res)); if (revert) revert(); return res; }
    sv.set(res.restart ? 'restart' : 'applied', res.word);
    return res;
  }
  /* ---------- a provider that needs signing in: its key, or its sign-in ---------- */
  const signs = new Map(), keyed = g => /key/i.test(g.auth || '');
  function signIn(p) {
    const s = signs.get(p.key) || {};
    s.how = { start: '/api/auth/' + enc(p.gw.route) + '/login', body: {}, poll: p.gw.route };
    s.on = { held: () => signs.get(p.key) === s, draw: () => refill(), done: async () => { await read(); refill(); }, failed: () => refill() };
    signs.set(p.key, s);
    SIGNIN.start(s, s.on);
    refill();
  }
  function needRow(el, p) {
    const g = p.gw, s = signs.get(p.key), env = envs[p.key];
    // a key is saved under the variable splice.toml reads it from; a sign-in runs on the provider's route, so a provider
    // with neither has no fix to offer here
    if (g.status === 'needs_signin' && (keyed(g) ? env : g.route)) fixRow(el, p, s, env);
    if (s && s.state !== 'left') {
      const box = Deck.signRows(s);
      box.addEventListener('click', e => {
        const a = e.target.closest('[data-act]'); if (!a) return;
        if (a.dataset.act === 'signin') signIn(p);
        if (a.dataset.act === 'reopen-signin') SIGNIN.reopen(s, s.on);
        if (a.dataset.act === 'cancel-signin') SIGNIN.cancel(s, s.on).then(over => { if (over) signs.delete(p.key); refill(); });
      });
      el.append(box);
    }
  }
  function fixRow(el, p, s, env) {
    const g = p.gw;
    const { r, sv, ctl } = row('fix', keyed(g) ? 'No key' : 'Signed out', keyed(g) ? `Read from ${env}` : 'Sign in to the provider');
    if (keyed(g)) {
      const i = h('input', 'lr-in'); i.type = 'password'; i.placeholder = 'API key'; i.autocomplete = 'off'; i.spellcheck = false;
      const go = h('button', 'btn primary press', 'Save key'); go.type = 'button';
      const send = () => commit(sv, async () => {
        if (!i.value.trim()) return { ok: false, why: 'Enter the key' };
        const res = await API.put('/api/keys/' + enc(env), { value: i.value.trim() });
        if (res.ok) { i.value = ''; await read(); }
        return Object.assign(res, { word: 'Saved' });
      });
      go.addEventListener('click', send);
      i.addEventListener('keydown', e => { e.stopPropagation(); if (e.key === 'Enter') { e.preventDefault(); send(); } });
      ctl.append(i, go); r.append(h('div', 'faint small', 'Stored in the keyring, never shown again'));
    } else if (!s || s.state === 'left') {
      const b = h('button', 'btn primary press', 'Sign in'); b.type = 'button'; b.addEventListener('click', () => signIn(p)); ctl.append(b);
    }
    el.append(r);
  }
  /** a provider's glass: what it needs, what the gateway serves of it, its logins, and its figures where splice keeps them */
  function providerLens(el, p) {
    const g = p.gw;
    lensHead(el, p.provider, p.color, stateEl(p));
    needRow(el, p);
    {
      const r = h('div', 'lr'); r.dataset.item = 'gateway';
      const nm = h('div', 'lr-nm'); nm.append(h('span', '', 'Through the gateway'), h('small', '', g.desktopOnly ? 'Claude Desktop runs it' : g.unbuilt ? 'The gateway could not start it' : g.served ? 'claude reaches it with /model' : g.status === 'needs_signin' ? 'Not served until it is signed in' : g.total ? 'Every model is hidden in Gateway' : 'It lists no models'));
      const go = h('a', 'btn quiet press', 'Open Gateway'); go.href = 'gateway.html';
      r.append(nm, go);
      const k = h('div', 'kvs'), kv = (a, b) => { const d = h('div'); d.append(h('span', '', a), h('b', '', b)); k.append(d); };
      kv('Models', g.total ? `${g.served} of ${g.total} served` : 'None listed');
      // a provider the gateway could not start has no account state to read
      if (!g.unbuilt) kv('Account', g.status === 'needs_signin' ? 'Needs sign-in' : g.status === 'quota_full' ? 'Plan window full' : 'Ready');
      const names = g.models.map(m => m[0]);
      if (names.length) kv(names.length > 6 ? `${names.slice(0, 6).join(', ')} and ${names.length - 6} more` : names.join(', '), '');
      r.append(k);
      // why it is not ready, in the gateway's own words
      // the gateway builds its providers as splice starts, so for one it could not start a fix takes effect on the next start
      if ((g.unbuilt || (g.status && g.status !== 'ready')) && g.detail) { const d = h('div', 'faint small'); d.append(SP.sentence(g.unbuilt ? `Why: ${g.detail}. Splice tries it again when it restarts (\`splice restart\`).` : g.detail)); r.append(d); }
      el.append(r);
    }
    // what its turns ran without, and the setting that refuses them instead
    if (g.leftOut.length) {
      const r = h('div', 'lr'); r.dataset.item = 'left-out';
      const nm = h('div', 'lr-nm'); nm.append(h('span', '', 'Left out of requests'), h('small', '', 'Splice does not know these fields or their values, so turns ran without them'));
      const go = h('a', 'btn quiet press', 'Open Settings'); go.href = 'settings.html#sessions';
      const k = h('div', 'kvs');
      g.leftOut.forEach(({ field, turns }) => { const d = h('div'); d.append(h('span', '', field), h('b', '', turns === 1 ? '1 turn' : `${n(turns)} turns`)); k.append(d); });
      r.append(nm, go, k, h('div', 'lr-sub faint small', 'Counted since splice started. To refuse such turns instead, turn off "Leave out unknown request fields" (leaveOutUnknownFields)'));
      el.append(r);
    }
    // accounts
    {
      const r = h('div', 'lr'); r.dataset.item = 'accounts'; r.append(h('div', 'lr-nm', p.accounts.length ? `Accounts · ${p.accounts.length}` : 'Accounts'));
      const go = h('a', 'btn quiet press', 'Open Accounts'); go.href = 'accounts.html'; r.append(go);
      const k = h('div', 'kvs'); p.accounts.slice(0, 5).forEach(a => { const d = h('div'); d.append(h('span', '', a.name), h('b', '', [a.plan, a.email].filter(Boolean).join(' · '))); k.append(d); });
      if (p.accounts.length > 5) { const d = h('div'); d.append(h('span', '', `${p.accounts.length - 5} more`), h('b')); k.append(d); }
      // splice lists a provider's logins only where it keeps them; with none listed, the glass says so rather than count
      if (!p.accounts.length) { const d = h('div'); d.append(h('span', 'faint', 'Logins not reported'), h('b')); k.append(d); }
      r.append(k); el.append(r);
    }
    // the plain claude command, where splice has a launcher for it
    if (p.pid === 'anthropic' && P.claude && P.claude.shim_path) {
      const on = P.claude.mode === 'wrapped';
      const { r, sv, ctl } = row('route', 'Send the claude command through splice', 'Off: claude goes straight to Anthropic');
      let c; c = Deck.choice([{ v: false, label: 'Off' }, { v: true, label: 'On' }], on, v => commit(sv, async () => {
        const res = await API.post('/api/claude-head/' + (v ? 'wrap' : 'unwrap'), {});
        const again = await API.get('/api/claude-head'); if (again.ok) { P.claude = again.body; showProgram(); }
        return res;
      }, () => c.set(P.claude.mode === 'wrapped')));
      ctl.append(c);
      const details = h('div', 'kvs');
      function showProgram() {
        details.replaceChildren();
        for (const text of [P.claude.settings_problem, P.claude.problem, P.claude.real_path]) {
          if (text) details.append(h('div', '', text));
        }
        for (const path of P.claude.found || []) {
          const button = h('button', 'btn quiet press', 'Use ' + path);
          button.onclick = () => commit(sv, async () => {
            const res = await API.post('/api/claude-head/use', { path });
            if (res.ok) { P.claude = res.body; showProgram(); }
            return res;
          }, showProgram);
          details.append(button);
        }
      }
      showProgram();
      r.append(details); el.append(r);
    }
    // last 24 h and last 7 days, where splice keeps them under this provider
    if (p.day.requests) {
      const c = p.day.causes, failed = c.length ? `Failed · ${c.slice(0, 2).map(x => `${x.n} ${x.cause}`).join(', ')}${c.length > 2 ? `, ${c.slice(2).reduce((a, x) => a + x.n, 0)} other` : ''}` : 'Failed';
      el.append(figsRow('day', 'Last 24 h', [[n(p.day.requests), 'Requests'], [pct(p.day.failure), failed], p.day.firstToken ? [secs(p.day.firstToken.p50), 'Time to first token'] : null, p.day.cache != null ? [pct(p.day.cache), 'Cache hit rate'] : null]));
    }
    {
      const r = figsRow('week', 'Last 7 days', [[n(p.week.requests), 'Requests'], [n(p.week.rateLimited), 'Rate limits (429)'], p.week.apiValue ? [money(p.week.apiValue), p.week.onPlan ? 'At API prices, on a plan' : 'Spent'] : null]);
      if (p.week.requests) r.append(Deck.spark(fours(p.week.hourly)).el);
      el.append(r);
    }
    if (p.server) el.append(figsRow('server', 'Model server', [[p.server.url, 'URL'], [p.server.reachable ? 'Answering' : 'Not answering', 'Status']]));
  }

  /* ---------- add a provider ---------- */
  let adding = null;
  function addLens(el) {
    lensHead(el, 'Add provider');
    const body = h('div'); el.append(body);
    const list = () => {
      body.replaceChildren();
      const r = h('div', 'lr'); r.dataset.item = 'types'; r.append(h('div', 'lr-nm', 'Provider type'), h('span'));
      const l = h('div', 'addl');
      if (!P.add.length) l.append(h('span', 'faint', readOk === false ? 'splice is not answering' : 'splice lists no provider types'));
      P.add.forEach(a => {
        const b = h('button'); b.type = 'button';
        b.append(h('span', '', a.name), h('span', 'add-how', a.installed ? 'Added' : a.method === 'signin' ? 'Sign in' : a.method === 'key' ? 'API key' : 'URL and model'));
        b.addEventListener('click', () => step(a)); l.append(b);
      });
      r.append(l); body.append(r);
    };
    const step = a => {
      body.replaceChildren();
      const p = a.profile, asks = p.asks || [];
      const back = h('button', 'btn quiet press', 'Back'); back.type = 'button'; back.addEventListener('click', () => { drop(); list(); });
      const { r, sv, ctl } = row('add-' + a.id, a.name, a.installed ? 'Adds another one under a name of its own' : 'Adds this provider');
      const field = (ph, type) => { const i = h('input', 'lr-in'); i.placeholder = ph; if (type) i.type = type; i.autocomplete = 'off'; i.spellcheck = false; i.addEventListener('keydown', e => e.stopPropagation()); ctl.append(i); return i; };
      // a second one of a provider already added needs a name of its own
      const named = asks.includes('name') || a.installed ? field(a.installed ? 'Name, e.g. work' : 'Name, e.g. local') : null;
      const url = asks.includes('base_url') ? field('http://127.0.0.1:8099/v1') : null;
      const model = asks.includes('models') ? field('Model id') : null;
      const key = a.method === 'key' ? field('API key', 'password') : null;
      const go = h('button', 'btn primary press', a.method === 'signin' ? 'Sign in' : 'Verify and add'); go.type = 'button';
      const say = word => { r.querySelector('.lr-why')?.remove(); r.append(h('div', 'lr-why', word)); };
      go.addEventListener('click', () => {
        r.querySelector('.lr-why')?.remove();
        const missing = [named, url, model, key].filter(Boolean).filter(f => !f.value.trim());
        if (missing.length) { sv.set('refused'); say(key && missing.includes(key) ? 'Enter the API key' : 'Enter every field'); return; }
        if (url && !/^https?:\/\/\S+/.test(url.value.trim())) { sv.set('refused'); say('Not a URL'); return; }
        const body = { profile: p.name };
        if (named) { if (a.installed && p.command) { body.name = named.value.trim(); body.command = `${p.command}-${named.value.trim()}`; } else body.name = named.value.trim(); }
        if (url) body.base_url = url.value.trim();
        if (model) body.models = [{ id: model.value.trim() }];
        runAdd(body, key && key.value.trim(), sv, say, () => { [named, url, model, key].filter(Boolean).forEach(f => { f.value = ''; }); });
      });
      ctl.append(go);
      if (key) r.append(h('div', 'faint small', 'Stored in the keyring, never shown again'));
      body.append(r);
      const b2 = h('div', 'lr'); b2.append(back); body.append(b2);
    };
    list();
  }
  const discard = a => { if (a.id && !a.saved) API.del('/api/add/' + enc(a.id)); };
  /** an add left open is ended on splice, so none waits there with nobody to finish it; one whose save is sent goes on */
  function drop() {
    if (!adding) return;
    const a = adding;
    adding = null;
    discard(a); a.left();
  }
  async function runAdd(body, key, sv, say, clear) {
    drop();
    // left ends the wait for a sign-in when the add is dropped, which can happen while any answer below is on its way
    const a = adding = { id: null, saved: false, left: () => {} };
    sv.set('saving', 'Adding'); saving++;
    try {
      const res = await API.post('/api/add', body);
      if (adding !== a) { if (res.ok) { a.id = res.body.id; discard(a); } return; }
      if (!res.ok) { sv.set('refused', res.status === 409 ? 'Already added' : 'Not added'); say(why(res)); return; }
      a.id = res.body.id;
      if (res.body.sign_in_by === 'key' && key) {
        const put = await API.put('/api/keys/' + enc(res.body.key_env), { value: key });
        if (adding !== a) return;
        if (!put.ok) { sv.set('refused', 'Key not saved'); say(why(put)); return; }
      }
      if (res.body.sign_in_by === 'login') {
        const add = '/api/add/' + enc(a.id), sg = { how: { start: `${add}/login`, body: {}, watch: add, end: `${add}/login` } };
        const steps = h('div');
        sv.closest('.lr').after(steps);
        sv.set('saving', 'Signing in');
        const done = await new Promise(resolve => {
          a.left = () => resolve(false);
          sg.on = {
            held: () => adding === a, draw: () => steps.replaceChildren(Deck.signRows(sg)),
            done: () => resolve(true), failed: () => resolve(false),
          };
          steps.addEventListener('click', e => {
            const act = e.target.closest('[data-act]')?.dataset.act;
            if (act === 'reopen-signin') SIGNIN.reopen(sg, sg.on);
            if (act === 'cancel-signin') SIGNIN.cancel(sg, sg.on).then(over => { if (over) resolve('cancelled'); });
          });
          SIGNIN.start(sg, sg.on);
        });
        steps.remove();
        if (adding !== a) return;
        if (done !== true) { sv.set('refused', sg.fail ? sg.fail.word : done ? 'Cancelled' : 'Not completed'); say(sg.why || ''); return; }
      }
      sv.set('saving', 'Verifying');
      const v = await API.post('/api/add/' + enc(a.id) + '/verify', {});
      if (adding !== a) return;
      const failed = ((v.body && v.body.checks) || []).filter(c => !c.ok && c.name !== 'models');
      if (!v.ok || failed.length) { sv.set('refused', 'Not added'); say(failed.length ? failed.map(c => c.name + (c.detail ? ': ' + c.detail : '')).join(', ') : why(v)); return; }
      a.saved = true;
      const s = await API.post('/api/add/' + enc(a.id) + '/save', {});
      if (!s.ok) { a.saved = false; if (adding !== a) discard(a); sv.set('refused', 'Not added'); say(why(s)); return; }
      if (adding === a) adding = null;
      clear();
      sv.set('applied', 'Added');
      await read();
    } finally { saving--; }
  }

  /* ---------- compare models ---------- */
  let picked = null;
  function compareLens(el) {
    lensHead(el, 'Compare models');
    // every model the gateway serves; a test request goes through splice's playground on the provider's route
    const ALL = P.providers.flatMap(p => p.models.map(m => ({ ...m, key: `${p.key}|${m.id}`,
      p: { key: p.gw.route, provider: p.provider, color: p.color, canSend: p.canSend, cantSend: p.cantSend } })));
    // the three most used models, the first time it opens
    if (!picked && CMP.kept().some(k => ALL.some(m => m.key === k))) picked = CMP.kept();
    if (!picked) picked = ALL.slice().sort((a, b) => ((b.used && b.used.requests) || 0) - ((a.used && a.used.requests) || 0)).filter((m, i, all) => all.findIndex(x => x.id === m.id) === i).slice(0, 3).map(m => m.key);
    picked = picked.filter(k => ALL.some(m => m.key === k));
    const body = h('div'); el.append(body);
    const keepPicks = () => CMP.keep(picked);
    let active = Math.max(0, picked.length - 1), q = '';
    const paint = () => {
      body.replaceChildren();
      const r = h('div', 'lr'); r.dataset.item = 'compare'; const nm0 = h('div', 'lr-nm', 'Up to three models'); nm0.append(h('small', '', 'Press a column, then pick its model below')); r.append(nm0, h('span'));
      const g = h('div', 'cmp'); g.style.setProperty('--n', Math.max(1, picked.length));
      g.append(h('span'));
      const ms = picked.map(k => ALL.find(m => m.key === k));
      ms.forEach((m, i) => {
        const b = h('button', 'cmp-h press' + (i === active ? ' is-on' : '')); b.type = 'button';
        const dot = h('i'); dot.style.setProperty('--pc', m.p.color); b.append(dot, h('span', '', m.name));
        b.addEventListener('click', () => { active = i; paint(); body.querySelector('.lr-in')?.focus(); });
        g.append(b);
      });
      const rowOf = (label, get, fmt, lowIsBest) => {
        g.append(h('span', '', label));
        const vals = ms.map(get), real = vals.filter(v => v != null && typeof v === 'number');
        const best = real.length > 1 && lowIsBest !== undefined ? (lowIsBest ? Math.min(...real) : Math.max(...real)) : null;
        vals.forEach(v => g.append(h('b', v == null ? 'none' : v === best ? 'best' : '', v == null ? 'None' : fmt(v))));
      };
      rowOf('Provider', m => m.p.provider, v => v);
      rowOf('Input, per 1M tokens', m => (m.rates ? m.rates.input ?? null : null), v => `$${v}`, true);
      rowOf('Output, per 1M tokens', m => (m.rates ? m.rates.output ?? null : null), v => `$${v}`, true);
      rowOf('Cached input, per 1M', m => (m.rates ? m.rates.cached ?? null : null), v => `$${v}`, true);
      rowOf('Context window', m => m.maxContext || m.context, ctx, false);
      rowOf('Median response, 24 h', m => (m.used && m.used.time ? m.used.time.p50 ?? null : null), secs, true);
      rowOf('Failure rate, 24 h', m => (m.used ? m.used.failure : null), pct, true);
      rowOf('Requests, 24 h', m => (m.used ? m.used.requests : null), n, false);
      r.append(g); body.append(r);
      const f = h('div', 'lr'); f.dataset.item = 'find';
      const i = h('input', 'lr-in'); i.placeholder = `Find a model for column ${active + 1}`; i.value = q; i.spellcheck = false;
      const list = h('div', 'cmp-find');
      const fill = () => {
        q = i.value; const s = q.trim().toLowerCase();
        const hits = ALL.filter(m => !picked.includes(m.key) && (!s || `${m.name} ${m.id} ${m.p.provider}`.toLowerCase().includes(s)))
          .sort((a, b) => ((b.used && b.used.requests) || 0) - ((a.used && a.used.requests) || 0)).slice(0, 6);
        list.replaceChildren(...hits.map(m => { const b = h('button', 'press'); b.type = 'button'; const d = h('i'); d.style.setProperty('--pc', m.p.color); b.append(d, h('span', '', m.name), h('b', '', m.p.canSend ? m.p.provider : `${m.p.provider} · can’t send`)); b.addEventListener('click', () => { picked[active] = m.key; q = ''; keepPicks(); paint(); }); return b; }));
      };
      i.addEventListener('input', fill); i.addEventListener('keydown', e => e.stopPropagation());
      const acts = h('div', 'lr-ctl'); acts.append(i);
      if (picked.length < 3 && ALL.some(m => !picked.includes(m.key))) { const b = h('button', 'btn quiet press', 'Add a column'); b.type = 'button'; b.addEventListener('click', () => { picked.push(ALL.find(m => !picked.includes(m.key)).key); active = picked.length - 1; keepPicks(); paint(); }); acts.append(b); }
      if (picked.length > 2) { const b = h('button', 'btn quiet press', 'Remove a column'); b.type = 'button'; b.addEventListener('click', () => { picked.splice(active, 1); active = Math.min(active, picked.length - 1); keepPicks(); paint(); }); acts.append(b); }
      f.append(acts, list); body.append(f); fill();
      CMP.rows(body, ms.map((m, j) => ({ key: picked[j], id: m.id, name: m.name, p: m.p })), paint);
    };
    paint();
  }
  const openTool = (t, kind) => (kind === 'add' ? openWith(t, addLens, 'add') : openWith(t, el => { el.classList.add('cmp-wide'); compareLens(el); }, 'compare'));

  /* ---------- pressing a part ---------- */
  pv.addEventListener('click', e => {
    const t = e.target.closest('.pt'); if (!t) return;
    if (ins.open === t) { closeLens(); return; }
    if (t.dataset.key) { const p = P.providers.find(x => x.key === t.dataset.key); if (p) open(p); return; }
    if (t.dataset.part) openTool(t, t.dataset.part);
  });
  new MutationObserver(() => { if (ins.el.hidden) drop(); }).observe(ins.el, { attributes: true, attributeFilter: ['hidden'] });

  /* ---------- the address: ?provider=, ?open=compare|add, opened once the first read lands ---------- */
  function openAddress() {
    const q = new URLSearchParams(location.search), key = q.get('provider'), what = q.get('open');
    if (key) { const p = P.providers.find(x => x.key === key); if (p) open(p); }
    else if (what === 'compare' || what === 'add') openTool($(`[data-part="${what}"]`), what);
  }

  const clock = () => { $('#pvClock').textContent = Deck.clock(); };
  clock(); setInterval(clock, 30000);
  let reading = false;
  const readNow = async () => {
    if (reading || document.hidden || document.body.classList.contains('locked') || busy()) return;
    reading = true;
    try { await read(); reopen(); } finally { reading = false; }
  };
  paintHead();
  SP.ready.then(async () => { await readNow(); openAddress(); });
  setInterval(readNow, READ_MS);
  addEventListener('splice:signed-in', readNow);
})();
