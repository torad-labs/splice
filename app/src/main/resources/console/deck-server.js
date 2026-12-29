/* Server: Night Deck console page for Team Server Mode (docs/specs/server-mode.md, F16).
   Reads GET /api/server/status (always 200, even when off) to render either an interactive setup & launch flow
   or the full 6-panel operator dashboard (keys + foreign-shape import, people & teams, budgets, upstreams &
   external availability, 7d usage by person/team/model/command, and admin audit log). */
(() => {
  'use strict';
  const { $, h } = Deck, SP = window.SPLICE;
  const enc = encodeURIComponent;
  const READ_MS = 5000;
  const DEFAULT_LISTEN = '0.0.0.0:3443';
  const DEFAULT_DRAIN = 60;

  const why = res => (res.status === 0 ? 'splice is not answering' : (res.body && (res.body.error || res.body.reason)) || 'splice answered ' + res.status);
  const usd = n => n == null ? '—' : '$' + Number(n).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  const kfmt = n => n == null ? '0' : n >= 1e6 ? `${(n / 1e6).toFixed(1)}M` : n >= 1e3 ? `${(n / 1e3).toFixed(1)}k` : String(Math.round(n));
  const typing = () => { const a = document.activeElement; return a && /^(INPUT|TEXTAREA|SELECT)$/.test(a.tagName); };
  const shortTime = ts => {
    if (!ts) return '';
    const d = new Date(ts);
    return Number.isNaN(d.getTime()) ? String(ts) : d.toLocaleString('en-US', { month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit' });
  };
  const originOf = st => {
    const scheme = st && st.tls ? 'https' : 'http';
    const raw = (st && st.listen) || DEFAULT_LISTEN;
    const host = raw.startsWith('0.0.0.0:') ? 'localhost:' + raw.slice('0.0.0.0:'.length) : raw;
    return `${scheme}://${host}`;
  };
  /** the address as a teammate's own machine has to spell it: a server that listens everywhere has no name to give, and
   *  localhost there is theirs */
  const TEAM_HOST = 'YOUR-SERVER';
  const teamOrigin = st => originOf(st).replace('//localhost:', `//${TEAM_HOST}:`);

  let state = {
    status: null,
    enabled: null,
    running: null,
    offReason: '',
    keys: [],
    budgets: [],
    upstreams: [],
    upstreamState: null,
    usage: [],
    usageOf: '',  // what the usage rows are grouped by, which is what was asked for when they were
    audit: [],
    failed: {},  // why each dashboard read failed, by the name of what it reads
    readOk: null,
    answered: true,  // whether splice answered the last read at all, with a refusal or without
    readError: '',
    readAt: 0,
  };

  let setupDraft = {
    initialized: false,
    listen: DEFAULT_LISTEN,
    commands: [],
    admins: '',
    drainSeconds: String(DEFAULT_DRAIN),
    tlsCert: '',
    tlsKey: '',
    tlsOpen: false,
  };

  /** the keys minted here, [{ person, key }]: each is shown once, so each stays until it is dismissed */
  let minted = [];
  /** the person whose offboarding waits for a yes */
  let offboarding = '';
  let importOpen = false;
  let onboardOpen = false;
  let busy = false;
  let usageBy = 'person';
  let drawnDigest = '';
  let feedback = { lifecycle: '', lifecycleErr: false, findings: [], key: '', keyErr: false, person: '', personErr: false, budget: '', budgetErr: false, backup: '', backupErr: false };
  /** What a change to [name] came to, drawn beside it: [done], or [refused] with the server's reason. */
  function tell(name, res, done, refused) {
    feedback[name] = res.ok ? done : `${refused}: ${why(res)}`;
    feedback[name + 'Err'] = !res.ok;
  }
  /** Says under the form of [name] what [field] still needs, with everything typed left in place. */
  function ask(name, field, words) {
    feedback[name] = words;
    feedback[name + 'Err'] = true;
    drawIfChanged();
    field.focus();
  }
  const note = name => h('div', 'srv-note' + (feedback[name + 'Err'] ? ' is-err' : ' is-ok'), feedback[name]);
  /** What an empty list says: why its read failed, or [none] when there is nothing to list. */
  const blank = (name, what, none) => state.failed[name]
    ? h('div', 'srv-note is-err', `${what} could not be read: ${state.failed[name]}`)
    : h('div', 'srv-note', none);

  function seedDraft(st) {
    if (setupDraft.initialized || !st) return;
    setupDraft.initialized = true;
    setupDraft.listen = st.listen || DEFAULT_LISTEN;
    const eligible = (st.eligible_commands || []).map(c => c.name);
    const configured = (st.commands || []).filter(c => !eligible.length || eligible.includes(c));
    setupDraft.commands = configured.length ? configured.slice() : eligible.slice(0, 1);
    setupDraft.admins = (st.admins || []).join(', ');
    setupDraft.drainSeconds = String(st.drain_seconds != null && st.drain_seconds > 0 ? st.drain_seconds : DEFAULT_DRAIN);
    setupDraft.tlsCert = st.tls_cert || '';
    setupDraft.tlsKey = st.tls_key || '';
    setupDraft.tlsOpen = !!(st.tls_cert || st.tls_key);
  }

  function tomlPreview() {
    const lines = ['[server]'];
    const listen = (setupDraft.listen || '').trim() || DEFAULT_LISTEN;
    lines.push(`listen = ${JSON.stringify(listen)}`);
    lines.push(`commands = [${setupDraft.commands.map(c => JSON.stringify(c)).join(', ')}]`);
    const admins = setupDraft.admins.split(',').map(s => s.trim()).filter(Boolean);
    if (admins.length) lines.push(`admins = [${admins.map(a => JSON.stringify(a)).join(', ')}]`);
    const drain = Number(setupDraft.drainSeconds);
    if (Number.isInteger(drain) && drain > 0) lines.push(`drain_seconds = ${drain}`);
    if (setupDraft.tlsCert.trim()) lines.push(`tls_cert = ${JSON.stringify(setupDraft.tlsCert.trim())}`);
    if (setupDraft.tlsKey.trim()) lines.push(`tls_key = ${JSON.stringify(setupDraft.tlsKey.trim())}`);
    return lines.join('\n');
  }

  async function copyText(text, btn) {
    const orig = btn.textContent;
    try { await navigator.clipboard.writeText(text); btn.textContent = 'Copied'; }
    catch (err) { API.recordError('server.copyText', err); btn.textContent = 'Copy failed'; }
    setTimeout(() => { btn.textContent = orig; }, 1400);
  }

  async function loadRunningData() {
    const by = usageBy;
    const [kr, br, ur, us, ar] = await Promise.all([
      API.get('/api/server/keys'),
      API.get('/api/server/budgets'),
      API.get('/api/server/upstreams'),
      API.get('/api/server/usage?by=' + enc(by) + '&since=7d'),
      API.get('/api/server/audit?tail=50'),
    ]);
    if (!kr.ok && kr.status === 409) {
      state.running = false;
      state.offReason = why(kr);
      return;
    }
    const keep = (name, res, rows) => {
      state.failed[name] = res.ok ? '' : why(res);
      state[name] = res.ok ? rows(res.body) : [];
    };
    keep('keys', kr, body => body.keys);
    keep('budgets', br, body => body.budgets);
    keep('upstreams', ur, body => body.upstreams);
    state.upstreamState = (ur.ok && ur.body.state) || state.status.state || null;
    // another grouping was picked while this one was on its way: its own answer is the one to show
    if (by === usageBy) { keep('usage', us, body => body.groups); state.usageOf = by; }
    keep('audit', ar, body => body.entries);
  }

  async function read() {
    const sr = await API.get('/api/server/status');
    state.readOk = sr.ok;
    if (!sr.ok) {
      state.answered = sr.status !== 0;
      state.readError = why(sr);
      paintHead(); drawIfChanged(); return;
    }
    state.status = sr.body;
    state.enabled = !!sr.body.enabled;
    state.running = !!sr.body.running;
    state.offReason = sr.body.reason || '';
    seedDraft(sr.body);
    if (state.running) await loadRunningData();
    state.readAt = Date.now();
    paintHead(); drawIfChanged();
  }

  function say(el, v) { if (el.textContent !== v) el.textContent = v; }

  const liveKeys = () => state.keys.filter(k => !k.revoked_at).length;
  const healthyUpstreams = () => `${state.upstreams.filter(u => u.healthy).length}/${state.upstreams.length}`;

  function paintHead() {
    const ey = $('#srvEyebrow'), st = $('#srvStatus');
    const eyebrow = state.readOk === false && !state.readAt
      ? 'Team server'
      : state.running === false
        ? (state.enabled ? 'Team server stopped' : 'Team server setup')
        : state.running === true
          ? `${state.failed.keys ? 'Keys not read' : Deck.count(liveKeys(), 'live key')} · ${state.failed.upstreams ? 'upstreams not read' : healthyUpstreams() + ' upstreams'}`
          : 'Team server';
    say(ey, eyebrow);
    const lampState = state.readOk === false ? 'stalled' : state.running === false ? (state.enabled ? 'out' : 'idle') : state.running === true ? 'working' : 'idle';
    if (st._state !== lampState) { st._state = lampState; st.replaceChildren(Deck.lamp(lampState), h('span'), h('span', 'faint', '·'), h('span')); }
    const word = state.readOk === false ? (state.answered ? 'Not read' : 'Not answering') : state.running === true ? 'Serving' : state.enabled ? 'Stopped' : 'Not configured';
    say(st.children[1], word);
    say(st.lastElementChild, Deck.clock());
  }

  function drawIfChanged() {
    const digest = JSON.stringify({
      status: state.status, enabled: state.enabled, running: state.running, offReason: state.offReason, readOk: state.readOk,
      keys: state.keys, budgets: state.budgets, upstreams: state.upstreams, upstreamState: state.upstreamState,
      usage: state.usage, usageOf: state.usageOf, audit: state.audit, failed: state.failed, readError: state.readError, minted, offboarding, importOpen, onboardOpen, busy, feedback, usageBy,
    });
    if (digest === drawnDigest) return;
    drawnDigest = digest;
    // the forms are the same elements in every drawing, so a field being typed in is only put back in focus
    // and each list stays where it was scrolled to, so a row pressed in it is still under the pointer
    const at = document.activeElement, tops = Deck.$$('#srvBody .srv-list').map(list => list.scrollTop);
    draw();
    Deck.$$('#srvBody .srv-list').forEach((list, i) => { list.scrollTop = tops[i] ?? 0; });
    if (at !== document.activeElement && at.isConnected) at.focus({ preventScroll: true });
  }

  function draw() {
    const body = $('#srvBody');
    if (state.running === false) {
      body.replaceChildren(offHero(), readinessGrid(), setupCard());
      return;
    }
    if (state.running !== true) {
      body.replaceChildren(state.readOk === false
        ? h('div', 'srv-note is-err', `Server state could not be read: ${state.readError}`)
        : h('div', 'srv-note', 'Loading server state…'));
      return;
    }
    const grid = h('div', 'srv-grid');
    grid.append(keysPanel(), peoplePanel(), budgetsPanel(), upstreamsPanel(), usagePanel(), auditPanel());
    const nodes = [liveControlStrip()];
    if (onboardOpen) nodes.push(onboardingCard());
    nodes.push(summaryRow(), grid);
    body.replaceChildren(...nodes);
  }

  /* ---------- Off / Setup experience ---------- */
  /** what a start that serves still leaves to a restart, as splice says it */
  const afterRestart = body => (body.restart_required ? ' · ' + body.reason : '');
  async function startServerNow() {
    if (busy) return;
    busy = true;
    feedback.lifecycle = ''; feedback.lifecycleErr = false; feedback.findings = [];
    drawIfChanged();
    try {
      const res = await API.post('/api/server/start', {});
      if (res.ok && res.body && res.body.started) {
        feedback.lifecycle = `Serving on ${res.body.listen || setupDraft.listen}` + afterRestart(res.body);
        feedback.lifecycleErr = false;
      } else if (res.ok && res.body && res.body.restart_required) {
        feedback.lifecycle = res.body.reason || 'Restart splice to start team server mode.';
        feedback.lifecycleErr = false;
      } else {
        feedback.lifecycle = why(res);
        feedback.lifecycleErr = true;
        feedback.findings = (res.body && res.body.findings) || [];
      }
      await read();
    } finally {
      busy = false;
      drawIfChanged();
    }
  }

  async function configureServer(startAfter) {
    if (busy) return;
    busy = true;
    feedback.lifecycle = ''; feedback.lifecycleErr = false; feedback.findings = [];
    drawIfChanged();
    try {
      const admins = setupDraft.admins.split(',').map(s => s.trim()).filter(Boolean);
      const payload = {
        listen: setupDraft.listen.trim(),
        commands: setupDraft.commands.slice(),
        admins,
        tls_cert: setupDraft.tlsCert.trim() || null,
        tls_key: setupDraft.tlsKey.trim() || null,
        start: startAfter,
      };
      if (setupDraft.drainSeconds.trim() !== '') payload.drain_seconds = Number(setupDraft.drainSeconds.trim());
      const res = await API.post('/api/server/configure', payload);
      if (res.ok && res.body) {
        feedback.findings = [];
        if (res.body.started) {
          feedback.lifecycle = `Configured and serving on ${res.body.listen || payload.listen}` + afterRestart(res.body);
          feedback.lifecycleErr = false;
        } else if (res.body.restart_required) {
          feedback.lifecycle = res.body.reason || 'Configuration saved to splice.toml. Restart splice to start serving.';
          feedback.lifecycleErr = false;
        } else if (startAfter && !res.body.running) {
          feedback.lifecycle = res.body.reason || 'Configuration saved, but server mode did not start.';
          feedback.lifecycleErr = true;
        } else {
          feedback.lifecycle = 'Configuration saved to splice.toml.';
          feedback.lifecycleErr = false;
        }
        await read();
      } else {
        feedback.lifecycle = why(res);
        feedback.lifecycleErr = true;
        feedback.findings = (res.body && res.body.findings) || [];
      }
    } finally {
      busy = false;
      drawIfChanged();
    }
  }

  function offHero() {
    const st = state.status || {};
    const hero = h('section', 'srv-hero');
    const top = h('div', 'srv-hero-top');
    const copy = h('div', 'srv-hero-copy');
    copy.append(
      h('div', 'eyebrow', 'Team Server Mode'),
      h('h2', '', state.enabled ? 'Team server is configured and stopped' : 'Serve a team from one Splice gateway'),
      h('p', '', state.offReason || 'Turn this machine into a shared model gateway with personal keys, budgets, pooled upstreams, zero-cut restarts, and audit logs.'),
    );
    top.append(copy);

    if (state.enabled) {
      const acts = h('div', 'srv-actions');
      const startBtn = h('button', 'btn primary press', busy ? 'Starting…' : 'Start Server');
      startBtn.type = 'button';
      startBtn.disabled = busy || !!st.share_conflict;
      startBtn.addEventListener('click', startServerNow);
      acts.append(startBtn);
      top.append(acts);
    }
    hero.append(top);

    const caps = h('div', 'srv-caps');
    [
      ['Personal keys & OIDC', 'Mint or import per-person keys with team & device labels, or let laptops sign in with Google, Okta, or Entra ID.'],
      ['Budgets & usage ledger', 'Track 7d spend and tokens by person, team, model, or command, with daily/monthly blocking or warning budgets.'],
      ['Pooled upstreams & zero-cut restarts', 'Load-balance across model servers with health/completion probes, dynamic reloads, OTLP/Prometheus metrics, and backups.'],
    ].forEach(([title, desc]) => {
      const box = h('div', 'srv-cap');
      box.append(h('b', '', title), h('span', '', desc));
      caps.append(box);
    });
    hero.append(caps);
    return hero;
  }

  function readinessGrid() {
    const st = state.status || {};
    const grid = h('div', 'srv-ready-grid');

    // Card 1: Share conflict check
    const shareCard = h('section', 'srv-ready-card');
    const shareHead = h('div', 'srv-ready-title');
    shareHead.append(Deck.lamp(st.share_conflict ? 'stalled' : 'ready'), h('span', '', 'Share mode check'));
    shareCard.append(shareHead);
    if (st.share_conflict) {
      const p = h('p', 'srv-ready-body');
      p.append('LAN share mode (', h('code', '', '[share]'), ') is enabled. Share mode answers anyone on the LAN, while Team Server Mode requires personal keys. Run ', h('code', '', 'splice share off'), ' before starting.');
      shareCard.append(p);
    } else {
      const p = h('p', 'srv-ready-body', 'LAN share is off — no listener conflict. This daemon can bind a Team Server Mode listener.');
      shareCard.append(p);
    }
    if (st.config_path) {
      shareCard.append(h('div', 'srv-row-sub', `Config: ${st.config_path}`));
      if (st.config_error) shareCard.append(h('p', 'srv-ready-body', `splice.toml could not be read, so splice runs on what it read before: ${st.config_error}`));
    }
    grid.append(shareCard);

    // Card 2: Eligible & ineligible providers/commands
    const elig = st.eligible_commands || [];
    const inelig = st.ineligible_commands || [];
    const provCard = h('section', 'srv-ready-card');
    const provHead = h('div', 'srv-ready-title');
    provHead.append(Deck.lamp(elig.length ? 'ready' : 'out'), h('span', '', `Servable commands · ${elig.length} ready`));
    provCard.append(provHead);

    if (elig.length) {
      provCard.append(h('p', 'srv-ready-body', `Detected ${Deck.count(elig.length, 'API-key or self-hosted command')} in splice.toml that can be served to a team.`));
    } else {
      const p = h('p', 'srv-ready-body', 'No API-key or self-hosted providers were detected in splice.toml yet. Add one on the Providers page before serving a team.');
      const link = h('a', 'btn press', 'Open Providers');
      link.href = 'providers.html';
      provCard.append(p, h('div', 'srv-actions'));
      provCard.lastElementChild.append(link);
    }

    if (inelig.length) {
      const list = h('div', 'srv-list');
      inelig.forEach(item => {
        const r = h('div', 'srv-row'), main = h('div', 'srv-row-main');
        main.append(
          h('div', 'srv-row-title', `${item.name} · ${item.provider}`),
          h('div', 'srv-row-sub is-wrap', item.reason || 'Personal plan logins cannot be served to a team.'),
        );
        r.append(main, h('span', 'srv-badge', 'Personal plan'));
        list.append(r);
      });
      provCard.append(list);
    }
    grid.append(provCard);
    return grid;
  }

  function setupCard() {
    const st = state.status || {};
    const elig = st.eligible_commands || [];
    const drainMax = st.drain_max_seconds || 900;
    const card = h('section', 'srv-setup');

    const head = h('div', 'srv-panel-head');
    head.append(h('h2', '', state.enabled ? 'Server configuration' : 'Configure & start Team Server'));
    if (st.enabled && st.listen) head.append(h('span', 'srv-badge', `Configured: ${st.listen}`));
    card.append(head);

    const grid = h('div', 'srv-setup-grid');
    const left = h('div', 'srv-setup-col');
    const right = h('div', 'srv-setup-col');

    const pre = h('pre', 'srv-pre', tomlPreview());
    const refreshToml = () => { pre.textContent = tomlPreview(); };

    // Listen address + presets
    const listenField = h('div', 'srv-field');
    listenField.append(h('label', 'srv-label', 'Listen address'));
    const listenIn = h('input', 'srv-in');
    listenIn.value = setupDraft.listen;
    listenIn.placeholder = DEFAULT_LISTEN;
    listenIn.setAttribute('aria-label', 'Listen address');
    listenIn.addEventListener('input', () => { setupDraft.listen = listenIn.value; refreshToml(); });
    const presets = h('div', 'srv-presets');
    [
      ['0.0.0.0:3443', '0.0.0.0:3443 · LAN / proxy'],
      ['127.0.0.1:3443', '127.0.0.1:3443 · Loopback proxy'],
    ].forEach(([val, label]) => {
      const b = h('button', 'btn quiet press', label);
      b.type = 'button';
      b.addEventListener('click', () => { setupDraft.listen = val; listenIn.value = val; refreshToml(); });
      presets.append(b);
    });
    listenField.append(listenIn, presets);
    left.append(listenField);

    // Eligible commands checkboxes
    const cmdField = h('div', 'srv-field');
    cmdField.append(h('span', 'srv-label', 'Commands to serve'));
    if (elig.length) {
      const cmdGrid = h('div', 'srv-cmd-grid');
      elig.forEach(c => {
        const picked = setupDraft.commands.includes(c.name);
        const opt = h('label', 'srv-cmd-opt' + (picked ? ' is-picked' : ''));
        const cb = h('input'); cb.type = 'checkbox'; cb.checked = picked; cb.value = c.name;
        cb.setAttribute('aria-label', `Serve ${c.name}`);
        cb.addEventListener('change', () => {
          if (cb.checked) {
            if (!setupDraft.commands.includes(c.name)) setupDraft.commands.push(c.name);
          } else {
            setupDraft.commands = setupDraft.commands.filter(x => x !== c.name);
          }
          opt.classList.toggle('is-picked', cb.checked);
          refreshToml();
        });
        const meta = h('div', 'srv-cmd-meta');
        meta.append(
          h('span', 'srv-cmd-name', c.name),
          h('span', 'srv-cmd-sub', [c.provider, c.dialect, c.auth_kind || c.kind].filter(Boolean).join(' · ')),
        );
        opt.append(cb, meta);
        cmdGrid.append(opt);
      });
      cmdField.append(cmdGrid);
    } else {
      cmdField.append(h('p', 'srv-help', 'Add an API-key or self-hosted provider on Providers first, then choose it here.'));
    }
    left.append(cmdField);

    // Admins
    const adminsField = h('div', 'srv-field');
    adminsField.append(h('label', 'srv-label', 'Admin emails (optional)'));
    const adminsIn = h('input', 'srv-in');
    adminsIn.value = setupDraft.admins;
    adminsIn.placeholder = 'ops@team.example, lead@team.example';
    adminsIn.setAttribute('aria-label', 'Admin emails');
    adminsIn.addEventListener('input', () => { setupDraft.admins = adminsIn.value; refreshToml(); });
    adminsField.append(adminsIn, h('p', 'srv-help', 'Comma-separated emails allowed to call /server/api/* and scrape /server/metrics.'));
    left.append(adminsField);

    // Drain timeout
    const drainField = h('div', 'srv-field');
    drainField.append(h('label', 'srv-label', 'Drain timeout (seconds)'));
    const drainIn = h('input', 'srv-in');
    drainIn.type = 'number'; drainIn.min = '0'; drainIn.max = String(drainMax);
    drainIn.value = setupDraft.drainSeconds;
    drainIn.setAttribute('aria-label', 'Drain seconds');
    drainIn.addEventListener('input', () => { setupDraft.drainSeconds = drainIn.value; refreshToml(); });
    drainField.append(drainIn, h('p', 'srv-help', `0 to ${drainMax} s (default ${DEFAULT_DRAIN} s). Lets in-flight team turns finish cleanly during restarts.`));
    left.append(drainField);

    // Collapsible Direct TLS
    const tlsDetails = h('details', 'srv-details');
    tlsDetails.open = setupDraft.tlsOpen;
    tlsDetails.addEventListener('toggle', () => { setupDraft.tlsOpen = tlsDetails.open; });
    tlsDetails.append(h('summary', '', 'Direct TLS — optional if behind Caddy/nginx'));
    const tlsBody = h('div', 'srv-details-body');
    const certIn = h('input', 'srv-in');
    certIn.value = setupDraft.tlsCert; certIn.placeholder = '/etc/splice/tls/fullchain.pem'; certIn.setAttribute('aria-label', 'TLS certificate path');
    certIn.addEventListener('input', () => { setupDraft.tlsCert = certIn.value; refreshToml(); });
    const keyIn = h('input', 'srv-in');
    keyIn.value = setupDraft.tlsKey; keyIn.placeholder = '/etc/splice/tls/privkey.pem'; keyIn.setAttribute('aria-label', 'TLS key path');
    keyIn.addEventListener('input', () => { setupDraft.tlsKey = keyIn.value; refreshToml(); });
    tlsBody.append(h('span', 'srv-label', 'Certificate chain (PEM)'), certIn, h('span', 'srv-label', 'Private key (unencrypted PKCS#8 PEM)'), keyIn);
    tlsDetails.append(tlsBody);
    right.append(tlsDetails);

    // Live TOML preview
    const tomlBox = h('div', 'srv-toml-box');
    const tomlHead = h('div', 'srv-toml-head');
    tomlHead.append(h('span', 'srv-label', 'Live [server] TOML preview'));
    const copyToml = h('button', 'btn quiet press', 'Copy TOML');
    copyToml.type = 'button';
    copyToml.addEventListener('click', () => copyText(tomlPreview(), copyToml));
    tomlHead.append(copyToml);
    tomlBox.append(tomlHead, pre);
    right.append(tomlBox);

    grid.append(left, right);
    card.append(grid);

    // Action row
    const acts = h('div', 'srv-actions');
    const go = h('button', 'btn primary press', busy ? 'Configuring…' : 'Configure & Start Server');
    go.type = 'button';
    go.disabled = busy || !!st.share_conflict;
    go.addEventListener('click', () => configureServer(true));

    const saveOnly = h('button', 'btn quiet press', 'Save config only');
    saveOnly.type = 'button';
    saveOnly.disabled = busy;
    saveOnly.addEventListener('click', () => configureServer(false));
    acts.append(go, saveOnly);

    if (state.enabled) {
      const startOnly = h('button', 'btn press', 'Start Server');
      startOnly.type = 'button';
      startOnly.disabled = busy || !!st.share_conflict;
      startOnly.addEventListener('click', startServerNow);
      acts.append(startOnly);
    }
    card.append(acts);

    if (feedback.lifecycle) {
      card.append(h('div', 'srv-note' + (feedback.lifecycleErr ? ' is-err' : ' is-ok'), feedback.lifecycle));
    }
    if (feedback.findings && feedback.findings.length) {
      const box = h('div', 'srv-findings');
      feedback.findings.forEach(f => box.append(h('div', '', `${f.path}: ${f.message}`)));
      card.append(box);
    }

    return card;
  }

  /* ---------- Running Dashboard ---------- */
  function liveControlStrip() {
    const st = state.status || {};
    const bar = h('section', 'srv-live-bar');
    const info = h('div', 'srv-live-info');
    const url = originOf(st);

    info.append(Deck.lamp('serving'), h('span', 'srv-url', url));
    const copyUrl = h('button', 'btn quiet press', 'Copy URL');
    copyUrl.type = 'button';
    copyUrl.addEventListener('click', () => copyText(url, copyUrl));
    info.append(copyUrl);

    (st.commands || []).forEach(cmd => info.append(h('span', 'srv-pill is-ok', cmd)));
    info.append(h('span', 'srv-pill', st.tls ? 'Direct TLS' : 'HTTP / proxy TLS'));
    if (st.drain_seconds > 0) info.append(h('span', 'srv-pill', `Drain ${st.drain_seconds}s`));

    const acts = h('div', 'srv-row-acts');
    const onboardBtn = h('button', 'btn quiet press', onboardOpen ? 'Hide onboarding' : 'Team onboarding');
    onboardBtn.type = 'button';
    onboardBtn.addEventListener('click', () => { onboardOpen = !onboardOpen; drawIfChanged(); });

    const bk = h('button', 'btn quiet press', 'Backup now');
    bk.type = 'button';
    bk.addEventListener('click', async () => {
      const res = await API.post('/api/server/backup', {});
      tell('backup', res, `Backed up ${(res.body && res.body.files) || 0} files`, 'Backup failed');
      drawIfChanged();
    });

    const restartBtn = h('button', 'btn quiet press', 'Restart server');
    restartBtn.type = 'button';
    restartBtn.disabled = busy;
    restartBtn.addEventListener('click', startServerNow);

    const stopBtn = h('button', 'btn quiet press', 'Stop server');
    stopBtn.type = 'button';
    stopBtn.disabled = busy;
    stopBtn.addEventListener('click', async () => {
      if (busy) return;
      busy = true;
      feedback.lifecycle = ''; feedback.lifecycleErr = false;
      drawIfChanged();
      try {
        const res = await API.post('/api/server/stop', {});
        if (res.ok) {
          feedback.lifecycle = 'Server stopped.';
          feedback.lifecycleErr = false;
        } else {
          feedback.lifecycle = why(res);
          feedback.lifecycleErr = true;
        }
        await read();
      } finally {
        busy = false;
        drawIfChanged();
      }
    });

    acts.append(onboardBtn, bk, restartBtn, stopBtn);
    bar.append(info, acts);
    if (feedback.lifecycle) {
      bar.append(h('div', 'srv-note' + (feedback.lifecycleErr ? ' is-err' : ' is-ok'), feedback.lifecycle));
    }
    return bar;
  }

  function onboardingCard() {
    const st = state.status || {};
    const origin = teamOrigin(st);
    const cmd = (st.commands && st.commands[0]) || 'claude-team';
    const box = h('section', 'srv-onboard');
    const head = h('div', 'srv-panel-head');
    head.append(h('h2', '', 'Team onboarding snippets'));
    box.append(head);

    const grid = h('div', 'srv-snip-grid');
    [
      ['Splice CLI (recommended)', `splice login ${origin} --key-stdin\nsplice remote add ${origin}`],
      ['Claude Code direct', `ANTHROPIC_BASE_URL=${origin}/${cmd} ANTHROPIC_API_KEY=${st.key_prefix || 'spk_'}... claude`],
      ['OpenAI-compatible SDK', `OPENAI_BASE_URL=${origin}/${cmd}/v1\nOPENAI_API_KEY=${st.key_prefix || 'spk_'}...`],
    ].forEach(([title, snippet]) => {
      const s = h('div', 'srv-snip');
      const sh = h('div', 'srv-snip-head');
      const cp = h('button', 'btn quiet press', 'Copy');
      cp.type = 'button';
      cp.addEventListener('click', () => copyText(snippet, cp));
      sh.append(h('span', 'srv-label', title), cp);
      s.append(sh, h('code', '', snippet));
      grid.append(s);
    });
    if (origin.includes(TEAM_HOST)) box.append(h('div', 'srv-note', `Replace ${TEAM_HOST} with the name or address your team reaches this machine by.`));
    box.append(grid);
    return box;
  }

  function summaryRow() {
    const row = h('div', 'srv-summary');
    const over = state.budgets.filter(b => b.state === 'over' || b.over === true).length;
    const cost = state.usage.reduce((n, g) => n + (Number(g.cost_usd) || 0), 0);
    [
      ['keys', String(liveKeys()), 'Live keys'],
      ['upstreams', healthyUpstreams(), 'Healthy upstreams'],
      ['usage', usd(cost), '7d spend'],
      ['budgets', String(over), 'Budgets over'],
    ].forEach(([name, v, label]) => {
      const box = h('div', 'srv-stat');
      box.append(h('b', '', state.failed[name] ? '—' : v), h('span', '', label));
      row.append(box);
    });
    return row;
  }

  /* The forms are made once and placed again in every drawing: what is typed in one stays until splice took it. */
  function makeMintForm() {
    const form = h('form', 'srv-form');
    const email = h('input', 'srv-in'); email.placeholder = 'person@team.example'; email.setAttribute('aria-label', 'Person email');
    const label = h('input', 'srv-in'); label.placeholder = 'Key label (optional)'; label.setAttribute('aria-label', 'Key label');
    const expires = h('input', 'srv-in is-num'); expires.placeholder = 'Expires (90d)'; expires.setAttribute('aria-label', 'Key expiry');
    const create = h('button', 'btn primary press', 'Mint key'); create.type = 'submit';
    form.addEventListener('submit', async e => {
      e.preventDefault();
      if (!email.value.trim()) { ask('key', email, 'Enter who the key is for'); return; }
      const payload = { person: email.value.trim() };
      if (label.value.trim()) payload.name = label.value.trim();
      if (expires.value.trim()) payload.expires = expires.value.trim();
      // a disabled submit button also stops Enter, so a second press never mints a second key
      create.disabled = true;
      const res = await API.post('/api/server/keys', payload);
      create.disabled = false;
      if (res.ok) {
        minted = [...minted, { person: payload.person, key: res.body.key }];
        feedback.key = '';
        form.reset();
        await read();
      } else {
        feedback.key = why(res); feedback.keyErr = true; drawIfChanged();
      }
    });
    form.append(email, label, expires, create);
    return form;
  }

  function makeImportForm() {
    const form = h('form', 'srv-form');
    const person = h('input', 'srv-in'); person.placeholder = 'person@team.example'; person.setAttribute('aria-label', 'Import person email');
    const prefix = h('input', 'srv-in'); prefix.placeholder = 'Prefix (e.g. ri_Ab12Cd)'; prefix.setAttribute('aria-label', 'Import key prefix');
    const hash = h('input', 'srv-in'); hash.placeholder = 'SHA-256 hex (64 chars)'; hash.setAttribute('aria-label', 'Import SHA-256 hash');
    const team = h('input', 'srv-in is-num'); team.placeholder = 'Team'; team.setAttribute('aria-label', 'Import team');
    const device = h('input', 'srv-in is-num'); device.placeholder = 'Device'; device.setAttribute('aria-label', 'Import device');
    const submit = h('button', 'btn primary press', 'Import hash'); submit.type = 'submit';
    form.addEventListener('submit', async e => {
      e.preventDefault();
      for (const [field, words] of [[person, 'Enter who the key is for'], [prefix, 'Enter the key prefix'], [hash, 'Enter the SHA-256 hash']]) {
        if (!field.value.trim()) { ask('key', field, words); return; }
      }
      const payload = { person: person.value.trim(), prefix: prefix.value.trim(), hash: hash.value.trim() };
      if (team.value.trim()) payload.team = team.value.trim();
      if (device.value.trim()) payload.device = device.value.trim();
      const res = await API.post('/api/server/keys/import', payload);
      if (res.ok) {
        feedback.key = `Imported key ${payload.prefix} for ${payload.person}`;
        feedback.keyErr = false;
        importOpen = false;
        form.reset();
        await read();
      } else {
        feedback.key = why(res); feedback.keyErr = true; drawIfChanged();
      }
    });
    form.append(person, prefix, hash, team, device, submit);
    return form;
  }

  function makePersonForm() {
    const form = h('form', 'srv-form');
    const person = h('input', 'srv-in'); person.placeholder = 'person@team.example'; person.setAttribute('aria-label', 'Member email');
    const team = h('input', 'srv-in is-num'); team.placeholder = 'Team'; team.setAttribute('aria-label', 'Member team');
    const upstream = h('input', 'srv-in is-num'); upstream.placeholder = 'Upstream'; upstream.setAttribute('aria-label', 'Preferred upstream');
    const inflight = h('input', 'srv-in is-num'); inflight.placeholder = 'In-flight'; inflight.setAttribute('aria-label', 'In-flight cap');
    const rpm = h('input', 'srv-in is-num'); rpm.placeholder = 'RPM'; rpm.setAttribute('aria-label', 'RPM cap');
    const tpm = h('input', 'srv-in is-num'); tpm.placeholder = 'TPM'; tpm.setAttribute('aria-label', 'TPM cap');
    const save = h('button', 'btn press', 'Set person'); save.type = 'submit';
    form.addEventListener('submit', async e => {
      e.preventDefault();
      const who = person.value.trim();
      if (!who) { ask('person', person, 'Enter the person to set'); return; }
      const body = {};
      if (team.value.trim()) body.team = team.value.trim();
      if (upstream.value.trim()) body.upstream = upstream.value.trim();
      for (const [cap, field, least, word] of [['inflight', inflight, 0, 'In-flight'], ['rpm', rpm, 0, 'RPM'], ['tpm', tpm, 1, 'TPM']]) {
        const typed = field.value.trim();
        if (!typed) continue;
        const n = Number(typed);
        // sent as it is, a word would become null, which takes the cap away
        if (!Number.isInteger(n) || n < least) { ask('person', field, `${word} must be a whole number, ${least ? '1 or more' : '0 (no cap) or more'}`); return; }
        body[cap] = n;
      }
      const res = await API.put('/api/server/people/' + enc(who), body);
      tell('person', res, `Updated ${who}`, `${who} was not updated`);
      if (res.ok) form.reset();
      await read();
    });
    form.append(person, team, upstream, inflight, rpm, tpm, save);
    return form;
  }

  function makeTeamForm() {
    const form = h('form', 'srv-form');
    const name = h('input', 'srv-in'); name.placeholder = 'Team name'; name.setAttribute('aria-label', 'Team name');
    const cmds = h('input', 'srv-in'); cmds.placeholder = 'Commands (comma-separated)'; cmds.setAttribute('aria-label', 'Team commands');
    const save = h('button', 'btn quiet press', 'Set team'); save.type = 'submit';
    form.addEventListener('submit', async e => {
      e.preventDefault();
      const team = name.value.trim();
      if (!team) { ask('person', name, 'Enter the team name'); return; }
      const list = cmds.value.split(',').map(x => x.trim()).filter(Boolean);
      const res = await API.put('/api/server/teams/' + enc(team), { commands: list });
      tell('person', res, `Updated team ${team}`, `Team ${team} was not updated`);
      if (res.ok) form.reset();
      await read();
    });
    form.append(name, cmds, save);
    return form;
  }

  function makeBudgetForm() {
    const form = h('form', 'srv-form');
    const scope = h('select', 'srv-in is-num'); scope.setAttribute('aria-label', 'Budget scope');
    ['person', 'team'].forEach(v => { const o = h('option', '', v); o.value = v; scope.append(o); });
    const name = h('input', 'srv-in'); name.placeholder = 'Email or team'; name.setAttribute('aria-label', 'Budget target');
    const daily = h('input', 'srv-in is-num'); daily.placeholder = 'Daily USD'; daily.setAttribute('aria-label', 'Daily USD');
    const monthly = h('input', 'srv-in is-num'); monthly.placeholder = 'Monthly USD'; monthly.setAttribute('aria-label', 'Monthly USD');
    const action = h('select', 'srv-in is-num'); action.setAttribute('aria-label', 'Budget action');
    ['block', 'warn'].forEach(v => { const o = h('option', '', v); o.value = v; action.append(o); });
    const save = h('button', 'btn press', 'Set budget'); save.type = 'submit';
    form.addEventListener('submit', async e => {
      e.preventDefault();
      const target = name.value.trim();
      if (!target) { ask('budget', name, 'Enter the person or team the budget is for'); return; }
      if (!daily.value.trim() && !monthly.value.trim()) { ask('budget', daily, 'Enter a daily or a monthly amount'); return; }
      const payload = { scope: scope.value, name: target, action: action.value };
      for (const [limit, field, word] of [['daily_usd', daily, 'Daily'], ['monthly_usd', monthly, 'Monthly']]) {
        const typed = field.value.trim();
        if (!typed) continue;
        const n = Number(typed.replace(/^\$/, ''));
        // sent as it is, a word would become null, which takes the limit away
        if (!Number.isFinite(n) || n <= 0) { ask('budget', field, `${word} must be an amount in USD above 0, such as 5 or 12.50`); return; }
        payload[limit] = n;
      }
      const res = await API.put('/api/server/budgets', payload);
      tell('budget', res, `Saved budget for ${target}`, `The budget for ${target} was not saved`);
      if (res.ok) form.reset();
      await read();
    });
    form.append(scope, name, daily, monthly, action, save);
    return form;
  }
  const mintForm = makeMintForm(), importForm = makeImportForm(), personForm = makePersonForm(), teamForm = makeTeamForm(), budgetForm = makeBudgetForm();

  function keysPanel() {
    const p = h('section', 'srv-panel');
    const head = h('div', 'srv-panel-head');
    head.append(h('h2', '', 'Keys'));
    const acts = h('div', 'srv-row-acts');
    const impToggle = h('button', 'btn ' + (importOpen ? 'primary' : 'quiet') + ' press', importOpen ? 'Mint key form' : 'Import key');
    impToggle.type = 'button';
    impToggle.addEventListener('click', () => { importOpen = !importOpen; drawIfChanged(); });
    acts.append(impToggle);
    head.append(acts);
    p.append(head);
    if (feedback.backup) p.append(note('backup'));

    p.append(importOpen ? importForm : mintForm);

    minted.forEach(m => {
      const ban = h('div', 'srv-banner');
      const banActs = h('div', 'srv-row-acts');
      const cp = h('button', 'btn press', 'Copy'); cp.type = 'button';
      cp.addEventListener('click', () => copyText(m.key, cp));
      const dismiss = h('button', 'btn quiet press', 'Dismiss'); dismiss.type = 'button';
      dismiss.addEventListener('click', () => { minted = minted.filter(x => x !== m); drawIfChanged(); });
      banActs.append(cp, dismiss);
      ban.append(h('span', '', `New key for ${m.person} (shown once): ${m.key}`), banActs);
      p.append(ban);
    });
    if (feedback.key) p.append(note('key'));

    const list = h('div', 'srv-list');
    if (!state.keys.length) list.append(blank('keys', 'Keys', 'No keys minted yet'));
    state.keys.forEach(k => {
      const r = h('div', 'srv-row'), main = h('div', 'srv-row-main'), rowActs = h('div', 'srv-row-acts');
      const title = h('div', 'srv-row-title');
      title.append(Deck.lamp(k.revoked_at ? 'ended' : 'ready'), `${k.person} · ${k.prefix}`);
      const meta = [
        k.name,
        k.device ? `device ${k.device}` : '',
        k.source,
        k.last_used_at ? `used ${shortTime(k.last_used_at)}` : '',
        k.revoked_at ? 'revoked' : 'active',
      ].filter(Boolean).join(' · ');
      main.append(title, h('div', 'srv-row-sub', meta));
      if (!k.revoked_at) {
        const rev = h('button', 'btn quiet press', 'Revoke'); rev.type = 'button';
        rev.addEventListener('click', async () => {
          const res = await API.del('/api/server/keys/' + enc(k.prefix));
          tell('key', res, `Revoked ${k.prefix}`, `${k.prefix} was not revoked`);
          await read();
        });
        rowActs.append(rev);
      } else {
        rowActs.append(h('span', 'srv-badge', 'Revoked'));
      }
      r.append(main, rowActs);
      list.append(r);
    });
    p.append(list);
    return p;
  }

  function peoplePanel() {
    const p = h('section', 'srv-panel');
    const head = h('div', 'srv-panel-head'); head.append(h('h2', '', 'People & Teams')); p.append(head);

    p.append(personForm, teamForm);
    if (feedback.person) p.append(note('person'));

    const people = [...new Set(state.keys.map(k => k.person))].sort();
    const list = h('div', 'srv-list');
    if (!people.length) list.append(blank('keys', 'Members', 'No members yet'));
    people.forEach(email => {
      const active = state.keys.filter(k => k.person === email && !k.revoked_at);
      const r = h('div', 'srv-row'), main = h('div', 'srv-row-main'), acts = h('div', 'srv-row-acts');
      const asking = active.length > 0 && offboarding === email;
      main.append(h('div', 'srv-row-title', email), asking
        ? h('div', 'srv-row-sub is-wrap', `Revokes ${Deck.count(active.length, 'active key')}: ${active.map(k => k.prefix).join(', ')}. Every device using ${active.length === 1 ? 'it' : 'them'} loses access at once.`)
        : h('div', 'srv-row-sub', Deck.count(active.length, 'active key')));
      if (asking) {
        // Cancel stands where Offboard was pressed, so a double press never revokes
        const yes = h('button', 'btn primary press', 'Offboard'), no = h('button', 'btn quiet press', 'Cancel'); yes.type = no.type = 'button';
        yes.addEventListener('click', async () => {
          offboarding = '';
          const res = await API.del('/api/server/people/' + enc(email) + '/keys');
          tell('person', res, `Offboarded ${email}`, `${email} was not offboarded`);
          await read();
        });
        no.addEventListener('click', () => { offboarding = ''; drawIfChanged(); });
        acts.append(yes, no);
      } else if (active.length > 0) {
        const off = h('button', 'btn quiet press', 'Offboard'); off.type = 'button';
        off.addEventListener('click', () => { offboarding = email; drawIfChanged(); });
        acts.append(off);
      }
      r.append(main, acts);
      list.append(r);
    });
    p.append(list);
    return p;
  }

  function budgetsPanel() {
    const p = h('section', 'srv-panel');
    const head = h('div', 'srv-panel-head'); head.append(h('h2', '', 'Budgets')); p.append(head);
    p.append(budgetForm);
    if (feedback.budget) p.append(note('budget'));

    const list = h('div', 'srv-list');
    if (!state.budgets.length) list.append(blank('budgets', 'Budgets', 'No budgets configured'));
    state.budgets.forEach(b => {
      const isOver = b.state === 'over' || b.over === true;
      const dailyRatio = b.daily_usd > 0 ? (Number(b.spent_today_usd) || 0) / Number(b.daily_usd) : 0;
      const monthRatio = b.monthly_usd > 0 ? (Number(b.spent_month_usd) || 0) / Number(b.monthly_usd) : 0;
      const ratio = Math.max(dailyRatio, monthRatio);
      const r = h('div', 'srv-row'), main = h('div', 'srv-row-main');
      main.append(
        h('div', 'srv-row-title', `${b.scope} · ${b.name}`),
        h('div', 'srv-row-sub', `Today ${usd(b.spent_today_usd)} / ${usd(b.daily_usd)} · Month ${usd(b.spent_month_usd)} / ${usd(b.monthly_usd)} · ${b.action}`),
      );
      const meterWrap = h('div', 'srv-meter-wrap');
      meterWrap.append(Deck.meter(ratio, isOver ? 'var(--vermilion)' : 'var(--verdigris)'));
      main.append(meterWrap);
      const badge = h('span', 'srv-badge' + (isOver ? ' is-over' : ''), isOver ? 'Over' : 'Within');
      r.append(main, badge);
      list.append(r);
    });
    p.append(list);
    return p;
  }

  function upstreamsPanel() {
    const p = h('section', 'srv-panel');
    const head = h('div', 'srv-panel-head');
    head.append(h('h2', '', 'Upstreams & Availability'));
    const dyn = (state.status && state.status.dynamic_upstreams) || [];
    if (dyn.length) head.append(h('span', 'srv-badge', `Dynamic: ${dyn.join(', ')}`));
    p.append(head);

    const ext = state.upstreamState || (state.status && state.status.state);
    if (ext && ext.state) {
      const box = h('div', 'srv-state-box');
      const main = h('div', 'srv-state-main');
      const lampKey = ext.state === 'up' ? 'serving' : ext.state === 'starting' ? 'out' : 'stalled';
      main.append(Deck.lamp(lampKey), `External state: ${ext.state}`);
      if (ext.until) main.append(h('span', 'srv-badge', `until ${shortTime(ext.until)}`));
      box.append(main);
      if (ext.message || ext.last_error) {
        box.append(h('span', 'srv-row-sub', ext.last_error || ext.message));
      }
      p.append(box);
    }

    const list = h('div', 'srv-list');
    if (!state.upstreams.length) list.append(blank('upstreams', 'Upstreams', 'No pooled upstreams configured (serving single provider URLs directly).'));
    state.upstreams.forEach(u => {
      const r = h('div', 'srv-row'), main = h('div', 'srv-row-main');
      const title = h('div', 'srv-row-title');
      title.append(Deck.lamp(u.healthy ? 'serving' : 'stalled'), `${u.provider} / ${u.name}`);
      main.append(title, h('div', 'srv-row-sub', u.url || ''));
      r.append(main, h('span', 'srv-badge', `${u.inflight || 0} in flight`));
      list.append(r);
    });
    p.append(list);
    return p;
  }

  function usagePanel() {
    const p = h('section', 'srv-panel');
    const head = h('div', 'srv-panel-head'); head.append(h('h2', '', 'Usage · 7 d'));
    const sw = h('div', 'srv-row-acts');
    ['person', 'team', 'model', 'command'].forEach(by => {
      const b = h('button', 'btn ' + (usageBy === by ? 'primary' : 'quiet') + ' press', by); b.type = 'button';
      b.addEventListener('click', () => { usageBy = by; drawIfChanged(); read(); });
      sw.append(b);
    });
    head.append(sw); p.append(head);
    const list = h('div', 'srv-list');
    const rows = state.usageOf === usageBy ? state.usage : [];
    if (state.usageOf !== usageBy) list.append(h('div', 'srv-note', `Loading usage by ${usageBy}…`));
    else if (!rows.length) list.append(blank('usage', 'Usage', 'No usage recorded in the last 7 days'));
    rows.forEach(g => {
      const r = h('div', 'srv-row'), main = h('div', 'srv-row-main');
      const toks = (g.prompt_tokens || 0) + (g.completion_tokens || 0);
      const cached = g.cached_tokens ? ` (${kfmt(g.cached_tokens)} cached)` : '';
      main.append(
        h('div', 'srv-row-title', g.key || g.group || '—'),
        h('div', 'srv-row-sub', `${Deck.count(g.requests || 0, 'request')} · ${kfmt(toks)} tok${cached}`),
      );
      r.append(main, h('span', 'srv-badge', usd(g.cost_usd)));
      list.append(r);
    });
    p.append(list);
    return p;
  }

  function auditPanel() {
    const p = h('section', 'srv-panel');
    const head = h('div', 'srv-panel-head'); head.append(h('h2', '', 'Admin audit log')); p.append(head);
    const list = h('div', 'srv-list');
    if (!state.audit.length) list.append(blank('audit', 'The audit log', 'No admin actions recorded yet'));
    [...state.audit].reverse().forEach(a => {
      const r = h('div', 'srv-row'), main = h('div', 'srv-row-main');
      main.append(h('div', 'srv-row-title', `${a.action} · ${a.target}`), h('div', 'srv-row-sub', `${a.actor} · ${shortTime(a.ts)}`));
      r.append(main);
      list.append(r);
    });
    p.append(list);
    return p;
  }

  let reading = false;
  const tick = async () => {
    if (reading || typing() || document.hidden || document.body.classList.contains('locked')) return;
    reading = true;
    try { await read(); } finally { reading = false; }
  };
  SP.ready.then(tick);
  setInterval(tick, READ_MS);
  addEventListener('splice:signed-in', tick);
})();
