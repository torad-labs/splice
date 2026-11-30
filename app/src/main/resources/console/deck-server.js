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
    audit: [],
    readOk: null,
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

  let mintedSecret = '';
  let importOpen = false;
  let onboardOpen = false;
  let busy = false;
  let usageBy = 'person';
  let drawnDigest = '';
  let feedback = { lifecycle: '', lifecycleErr: false, findings: [], key: '', keyErr: false, person: '', budget: '', backup: '' };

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
    const [kr, br, ur, us, ar] = await Promise.all([
      API.get('/api/server/keys'),
      API.get('/api/server/budgets'),
      API.get('/api/server/upstreams'),
      API.get('/api/server/usage?by=' + enc(usageBy) + '&since=7d'),
      API.get('/api/server/audit?tail=50'),
    ]);
    if (!kr.ok && kr.status === 409) {
      state.running = false;
      state.offReason = why(kr);
      return;
    }
    state.keys = (kr.ok && kr.body && Array.isArray(kr.body.keys) && kr.body.keys) || [];
    state.budgets = (br.ok && br.body && Array.isArray(br.body.budgets) && br.body.budgets) || [];
    state.upstreams = (ur.ok && ur.body && Array.isArray(ur.body.upstreams) && ur.body.upstreams) || [];
    state.upstreamState = (ur.ok && ur.body && ur.body.state) || (state.status && state.status.state) || null;
    state.usage = (us.ok && us.body && Array.isArray(us.body.groups) && us.body.groups) || [];
    state.audit = (ar.ok && ar.body && Array.isArray(ar.body.entries) && ar.body.entries) || [];
  }

  async function read() {
    const sr = await API.get('/api/server/status');
    if (sr.status === 0) {
      state.readOk = false;
      paintHead(); drawIfChanged(); return;
    }
    if (sr.ok && sr.body && typeof sr.body.running === 'boolean') {
      state.readOk = true;
      state.status = sr.body;
      state.enabled = !!sr.body.enabled;
      state.running = !!sr.body.running;
      state.offReason = sr.body.reason || '';
      seedDraft(sr.body);
      if (state.running) await loadRunningData();
      state.readAt = Date.now();
      paintHead(); drawIfChanged(); return;
    }
    // Compatibility fallback when a minimal stub does not mock /api/server/status
    const kr = await API.get('/api/server/keys');
    state.readOk = kr.ok || kr.status === 409;
    if (kr.ok && kr.body && Array.isArray(kr.body.keys)) {
      state.enabled = true;
      state.running = true;
      state.status = { enabled: true, running: true, listen: DEFAULT_LISTEN, tls: false, commands: [], admins: [], drain_seconds: 0, drain_max_seconds: 900, share_conflict: false, eligible_commands: [], ineligible_commands: [], dynamic_upstreams: [] };
      state.keys = kr.body.keys;
      const [br, ur, us, ar] = await Promise.all([
        API.get('/api/server/budgets'),
        API.get('/api/server/upstreams'),
        API.get('/api/server/usage?by=' + enc(usageBy) + '&since=7d'),
        API.get('/api/server/audit?tail=50'),
      ]);
      state.budgets = (br.ok && br.body && Array.isArray(br.body.budgets) && br.body.budgets) || [];
      state.upstreams = (ur.ok && ur.body && Array.isArray(ur.body.upstreams) && ur.body.upstreams) || [];
      state.upstreamState = (ur.ok && ur.body && ur.body.state) || null;
      state.usage = (us.ok && us.body && Array.isArray(us.body.groups) && us.body.groups) || [];
      state.audit = (ar.ok && ar.body && Array.isArray(ar.body.entries) && ar.body.entries) || [];
    } else {
      state.enabled = false;
      state.running = false;
      state.offReason = kr.status === 409 ? why(kr) : '';
      state.status = { enabled: false, running: false, reason: state.offReason, listen: null, tls: false, commands: [], admins: [], drain_seconds: 0, drain_max_seconds: 900, share_conflict: false, eligible_commands: [], ineligible_commands: [], dynamic_upstreams: [] };
      seedDraft(state.status);
    }
    state.readAt = Date.now();
    paintHead(); drawIfChanged();
  }

  function say(el, v) { if (el.textContent !== v) el.textContent = v; }

  function paintHead() {
    const ey = $('#srvEyebrow'), st = $('#srvStatus');
    const liveKeys = state.keys.filter(k => !k.revoked_at).length;
    const healthy = state.upstreams.filter(u => u.healthy).length;
    const eyebrow = state.readOk === false && !state.readAt
      ? 'splice is not answering'
      : state.running === false
        ? (state.enabled ? 'Team server stopped' : 'Team server setup')
        : state.running === true
          ? `${Deck.count(liveKeys, 'live key')} · ${healthy}/${state.upstreams.length} upstreams`
          : 'Team server';
    say(ey, eyebrow);
    const lampState = state.readOk === false ? 'stalled' : state.running === false ? (state.enabled ? 'out' : 'idle') : state.running === true ? 'working' : 'idle';
    if (st._state !== lampState) { st._state = lampState; st.replaceChildren(Deck.lamp(lampState), h('span'), h('span', 'faint', '·'), h('span')); }
    const word = state.readOk === false ? 'Not answering' : state.running === true ? 'Serving' : state.enabled ? 'Stopped' : 'Not configured';
    say(st.children[1], word);
    say(st.lastElementChild, Deck.clock());
  }

  function drawIfChanged() {
    const digest = JSON.stringify({
      status: state.status, enabled: state.enabled, running: state.running, offReason: state.offReason, readOk: state.readOk,
      keys: state.keys, budgets: state.budgets, upstreams: state.upstreams, upstreamState: state.upstreamState,
      usage: state.usage, audit: state.audit, mintedSecret, importOpen, onboardOpen, busy, feedback, usageBy,
    });
    if (digest === drawnDigest) return;
    drawnDigest = digest;
    draw();
  }

  function draw() {
    const body = $('#srvBody');
    if (state.running === false) {
      body.replaceChildren(offHero(), readinessGrid(), setupCard());
      return;
    }
    if (state.running !== true) {
      body.replaceChildren(h('p', 'faint', state.readOk === false ? 'splice is not answering' : 'Loading server state…'));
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
  async function startServerNow() {
    if (busy) return;
    busy = true;
    feedback.lifecycle = ''; feedback.lifecycleErr = false; feedback.findings = [];
    drawIfChanged();
    try {
      const res = await API.post('/api/server/start', {});
      if (res.ok && res.body && res.body.started) {
        feedback.lifecycle = `Serving on ${res.body.listen || setupDraft.listen}`;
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
          feedback.lifecycle = `Configured and serving on ${res.body.listen || payload.listen}`;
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
      feedback.backup = res.ok ? `Backed up ${(res.body && res.body.files) || 0} files` : why(res);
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
    const origin = originOf(st);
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
    box.append(grid);
    return box;
  }

  function summaryRow() {
    const row = h('div', 'srv-summary');
    const liveKeys = state.keys.filter(k => !k.revoked_at).length;
    const healthy = state.upstreams.filter(u => u.healthy).length;
    const over = state.budgets.filter(b => b.state === 'over' || b.over === true).length;
    const cost = state.usage.reduce((n, g) => n + (Number(g.cost_usd) || 0), 0);
    [
      [String(liveKeys), 'Live keys'],
      [`${healthy}/${state.upstreams.length}`, 'Healthy upstreams'],
      [usd(cost), '7d spend'],
      [String(over), 'Budgets over'],
    ].forEach(([v, label]) => {
      const box = h('div', 'srv-stat');
      box.append(h('b', '', v), h('span', '', label));
      row.append(box);
    });
    return row;
  }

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
    if (feedback.backup) p.append(h('div', 'srv-note is-ok', feedback.backup));

    if (!importOpen) {
      const form = h('form', 'srv-form');
      const email = h('input', 'srv-in'); email.placeholder = 'person@team.example'; email.setAttribute('aria-label', 'Person email');
      const label = h('input', 'srv-in'); label.placeholder = 'Key label (optional)'; label.setAttribute('aria-label', 'Key label');
      const expires = h('input', 'srv-in is-num'); expires.placeholder = 'Expires (90d)'; expires.setAttribute('aria-label', 'Key expiry');
      const create = h('button', 'btn primary press', 'Mint key'); create.type = 'submit';
      form.addEventListener('submit', async e => {
        e.preventDefault();
        if (!email.value.trim()) return;
        const payload = { person: email.value.trim() };
        if (label.value.trim()) payload.name = label.value.trim();
        if (expires.value.trim()) payload.expires = expires.value.trim();
        const res = await API.post('/api/server/keys', payload);
        if (res.ok && res.body && res.body.key) {
          mintedSecret = res.body.key;
          feedback.key = ''; feedback.keyErr = false;
          await read();
        } else {
          feedback.key = why(res); feedback.keyErr = true; drawIfChanged();
        }
      });
      form.append(email, label, expires, create);
      p.append(form);
    } else {
      const impForm = h('form', 'srv-form');
      const person = h('input', 'srv-in'); person.placeholder = 'person@team.example'; person.setAttribute('aria-label', 'Import person email');
      const prefix = h('input', 'srv-in'); prefix.placeholder = 'Prefix (e.g. ri_Ab12Cd)'; prefix.setAttribute('aria-label', 'Import key prefix');
      const hash = h('input', 'srv-in'); hash.placeholder = 'SHA-256 hex (64 chars)'; hash.setAttribute('aria-label', 'Import SHA-256 hash');
      const team = h('input', 'srv-in is-num'); team.placeholder = 'Team'; team.setAttribute('aria-label', 'Import team');
      const device = h('input', 'srv-in is-num'); device.placeholder = 'Device'; device.setAttribute('aria-label', 'Import device');
      const submit = h('button', 'btn primary press', 'Import hash'); submit.type = 'submit';
      impForm.addEventListener('submit', async e => {
        e.preventDefault();
        if (!person.value.trim() || !prefix.value.trim() || !hash.value.trim()) return;
        const payload = { person: person.value.trim(), prefix: prefix.value.trim(), hash: hash.value.trim() };
        if (team.value.trim()) payload.team = team.value.trim();
        if (device.value.trim()) payload.device = device.value.trim();
        const res = await API.post('/api/server/keys/import', payload);
        if (res.ok) {
          feedback.key = `Imported key ${prefix.value.trim()} for ${person.value.trim()}`;
          feedback.keyErr = false;
          importOpen = false;
          await read();
        } else {
          feedback.key = why(res); feedback.keyErr = true; drawIfChanged();
        }
      });
      impForm.append(person, prefix, hash, team, device, submit);
      p.append(impForm);
    }

    if (mintedSecret) {
      const ban = h('div', 'srv-banner');
      const banActs = h('div', 'srv-row-acts');
      const cp = h('button', 'btn press', 'Copy'); cp.type = 'button';
      cp.addEventListener('click', () => copyText(mintedSecret, cp));
      const dismiss = h('button', 'btn quiet press', 'Dismiss'); dismiss.type = 'button';
      dismiss.addEventListener('click', () => { mintedSecret = ''; drawIfChanged(); });
      banActs.append(cp, dismiss);
      ban.append(h('span', '', `New key (shown once): ${mintedSecret}`), banActs);
      p.append(ban);
    }
    if (feedback.key) p.append(h('div', 'srv-note' + (feedback.keyErr ? ' is-err' : ' is-ok'), feedback.key));

    const list = h('div', 'srv-list');
    if (!state.keys.length) list.append(h('p', 'faint', 'No keys minted yet'));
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
        rev.addEventListener('click', async () => { await API.del('/api/server/keys/' + enc(k.prefix)); await read(); });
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

    const pf = h('form', 'srv-form');
    const person = h('input', 'srv-in'); person.placeholder = 'person@team.example'; person.setAttribute('aria-label', 'Member email');
    const team = h('input', 'srv-in is-num'); team.placeholder = 'Team'; team.setAttribute('aria-label', 'Member team');
    const upstream = h('input', 'srv-in is-num'); upstream.placeholder = 'Upstream'; upstream.setAttribute('aria-label', 'Preferred upstream');
    const inflight = h('input', 'srv-in is-num'); inflight.placeholder = 'In-flight'; inflight.setAttribute('aria-label', 'In-flight cap');
    const rpm = h('input', 'srv-in is-num'); rpm.placeholder = 'RPM'; rpm.setAttribute('aria-label', 'RPM cap');
    const tpm = h('input', 'srv-in is-num'); tpm.placeholder = 'TPM'; tpm.setAttribute('aria-label', 'TPM cap');
    const saveP = h('button', 'btn press', 'Set person'); saveP.type = 'submit';
    pf.addEventListener('submit', async e => {
      e.preventDefault();
      if (!person.value.trim()) return;
      const body = {};
      if (team.value.trim()) body.team = team.value.trim();
      if (upstream.value.trim()) body.upstream = upstream.value.trim();
      if (inflight.value.trim()) body.inflight = Number(inflight.value.trim());
      if (rpm.value.trim()) body.rpm = Number(rpm.value.trim());
      if (tpm.value.trim()) body.tpm = Number(tpm.value.trim());
      const res = await API.put('/api/server/people/' + enc(person.value.trim()), body);
      feedback.person = res.ok ? `Updated ${person.value.trim()}` : why(res);
      await read();
    });
    pf.append(person, team, upstream, inflight, rpm, tpm, saveP);
    p.append(pf);

    const tf = h('form', 'srv-form');
    const tName = h('input', 'srv-in'); tName.placeholder = 'Team name'; tName.setAttribute('aria-label', 'Team name');
    const cmds = h('input', 'srv-in'); cmds.placeholder = 'Commands (comma-separated)'; cmds.setAttribute('aria-label', 'Team commands');
    const saveT = h('button', 'btn quiet press', 'Set team'); saveT.type = 'submit';
    tf.addEventListener('submit', async e => {
      e.preventDefault();
      if (!tName.value.trim()) return;
      const list = cmds.value.split(',').map(x => x.trim()).filter(Boolean);
      const res = await API.put('/api/server/teams/' + enc(tName.value.trim()), { commands: list });
      feedback.person = res.ok ? `Updated team ${tName.value.trim()}` : why(res);
      await read();
    });
    tf.append(tName, cmds, saveT);
    p.append(tf);
    if (feedback.person) p.append(h('div', 'srv-note', feedback.person));

    const people = [...new Set(state.keys.map(k => k.person))].sort();
    const list = h('div', 'srv-list');
    if (!people.length) list.append(h('p', 'faint', 'No members yet'));
    people.forEach(email => {
      const active = state.keys.filter(k => k.person === email && !k.revoked_at).length;
      const r = h('div', 'srv-row'), main = h('div', 'srv-row-main'), acts = h('div', 'srv-row-acts');
      main.append(h('div', 'srv-row-title', email), h('div', 'srv-row-sub', Deck.count(active, 'active key')));
      if (active > 0) {
        const off = h('button', 'btn quiet press', 'Offboard'); off.type = 'button';
        off.addEventListener('click', async () => { await API.del('/api/server/people/' + enc(email) + '/keys'); await read(); });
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
      if (!name.value.trim() || (!daily.value.trim() && !monthly.value.trim())) return;
      const payload = { scope: scope.value, name: name.value.trim(), action: action.value };
      if (daily.value.trim()) payload.daily_usd = Number(daily.value.trim());
      if (monthly.value.trim()) payload.monthly_usd = Number(monthly.value.trim());
      const res = await API.put('/api/server/budgets', payload);
      feedback.budget = res.ok ? `Saved budget for ${name.value.trim()}` : why(res);
      await read();
    });
    form.append(scope, name, daily, monthly, action, save);
    p.append(form);
    if (feedback.budget) p.append(h('div', 'srv-note', feedback.budget));

    const list = h('div', 'srv-list');
    if (!state.budgets.length) list.append(h('p', 'faint', 'No budgets configured'));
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
    if (!state.upstreams.length) list.append(h('p', 'faint', 'No pooled upstreams configured (serving single provider URLs directly).'));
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
      b.addEventListener('click', () => { usageBy = by; read(); });
      sw.append(b);
    });
    head.append(sw); p.append(head);
    const list = h('div', 'srv-list');
    if (!state.usage.length) list.append(h('p', 'faint', 'No usage recorded in the last 7 days'));
    state.usage.forEach(g => {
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
    if (!state.audit.length) list.append(h('p', 'faint', 'No admin actions recorded yet'));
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
