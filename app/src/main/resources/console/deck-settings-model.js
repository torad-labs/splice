/* Settings' live model (window.SETTINGS_LIVE), for deck-settings.js: every setting the page draws, read from splice and
   saved back to it at once. The words and the steps a value is picked from are the page's (prototype settings/m-machine,
   USER-LANGUAGE.md); every value, its source, whether it waits for a restart, and every figure are the daemon's.

   Reads: GET /api/config (effective values, layers, knobs with scope, disposition, editable), /api/heads (each command's
   gate), /api/alerts, /api/budgets, /api/upgrade, /api/sessions, /api/mcp and /api/mcp/memory, /api/kept/stores, /api/kept/labels,
   /api/kept/edges, /api/history, /api/projects, /api/topology, and per command one GET /api/perf/turns with its week's
   questions as asks (the counts Settings has always read) and one with peak=1 for today's peak.
   Writes: PATCH /api/config (?head=<key> for one command's own value), PUT /api/alerts, PUT /api/topology (MCP sharing),
   PUT /api/history (a shorter usage history, after the yes), POST /api/upgrade/check, POST /api/upgrade ({to} or
   {rollback}), POST /api/daemon/restart (?now=1 for Restart now). */
window.SETTINGS_LIVE = (() => {
  'use strict';
  const SEC = 1000, MIN = 60000, HR = 3600000, MB = 1048576, DAY = 864e5, ZONE = Intl.DateTimeFormat().resolvedOptions().timeZone;
  const enc = encodeURIComponent;
  const dur = ms => (ms == null ? '—' : ms >= HR ? `${+(ms / HR).toFixed(1)} h` : ms >= 2 * MIN || ms % MIN === 0 ? `${+(ms / MIN).toFixed(1)} min` : `${Math.round(ms / SEC)} s`);
  const exact = ms => { const m = Math.floor(ms / MIN), s = Math.round((ms % MIN) / SEC); return m ? `${m} min${s ? ` ${s} s` : ''}` : `${s} s`; };
  const bytes = b => (b == null ? '—' : b >= 1e9 ? `${(b / 1e9).toFixed(1)} GB` : b >= 1e6 ? `${Math.round(b / 1e6)} MB` : b >= 1e3 ? `${Math.round(b / 1e3)} KB` : `${b} B`);
  const steps = (vs, f) => vs.map(v => ({ v, label: f(v) }));
  const days = d => (d === 'forever' ? 'Forever' : d === 0 ? 'Today' : d === 1 ? '1 day' : d === 365 ? '1 year' : `${d} days`);

  /* Settings owns the selection and search order, not the defaults. Other knobs belong to Providers. */
  const SETTINGS = [
    'effort', 'summary', 'showReasoning', 'progressLine', 'leaveOutUnknownFields', 'replayReasoning', 'verbosity',
    'firstByteTimeoutMs', 'streamIdleMs', 'stallReanchorMs', 'upstreamTimeoutMs',
    'maxInflight', 'maxQueued', 'maxRequestBytes', 'requestReadTimeoutMs', 'ingressReadIdleMs', 'materializationHeapBytes',
    'usageWarnPct', 'budgetDefaultAction', 'quotaPoll', 'quotaPollIntervalMs', 'usageWarnTokens5h', 'sessionWake',
    'mcpMaxServers', 'mcpIdleTimeoutMs', 'mcpRequestTimeoutMs', 'mcpInitializeTimeoutMs',
    'projectsFolders', 'statuslineGitRoots',
    'transcriptView', 'historyRetentionDays', 'traceRetentionDays', 'keepTranscriptCopies', 'transcriptCopyDays', 'activityRetentionDays',
    'messageEdges', 'keepCompactionSummaries', 'keepCodeModeWork', 'traceMaxBodyChars', 'perfCollectionEnabled', 'perfArchiveRetentionDays',
    'debug', 'controlPort', 'supervisorUnit', 'mcpSlice', 'activityStoreHeads',
    'telemetryPrometheusEnabled', 'telemetryOtlpEndpoint', 'telemetryOtlpProtocol', 'telemetryOtlpSignals', 'telemetryOtlpHeaders',
  ];
  const OFF = { quotaPoll: 'off', keepTranscriptCopies: false, perfCollectionEnabled: false };
  const ON = { quotaPoll: 'auto', keepTranscriptCopies: true, perfCollectionEnabled: true };
  const PENDING_KEY = 'splice-settings-at-restart';

  const S = { configRead: false, budgetProblems: [], fmt: { dur, bytes, exact }, knobs: [], commands: [], week: {}, mcp: { shared: true, bytesNow: null, bytesIfShared: null, servers: [], sessions: null, harnesses: null },
    data: { stores: [] }, projects: { read: false, list: [], folders: [] }, alerts: { command: null, desktop: false, webhook: null }, version: { installed: null, previous: null, latest: null },
    // null: splice did not say
    paths: {}, running: { requests: null, cutRequests: null, sessions: null }, restartState: { status: 'idle', handsOver: false, drainMs: null, compactions: 0 }, upgradeRun: null, topology: null,
    // the modes splice carries, as GET /api/modes lists them (modes/README.md); null until read, or when splice did not answer
    modes: null,
    // one catalog: every extension GET /api/mods lists (TypeScript mods, modes, capabilities), each with how it runs and
    // where it is declared; null until read, or from a splice that does not answer it
    mods: null };
  let K = {};
  S.knob = key => K[key];
  const valueOf = (k, cmd) => (!k ? null : cmd && cmd in k.own ? k.own[cmd] : k.value);
  S.valueOf = (key, cmd) => valueOf(K[key], cmd);
  S.isDefault = (key, cmd) => (cmd ? !(cmd in K[key].own) : K[key].scope && K[key].scope === 'default');
  /** where a value comes from, at rest: nothing for splice's default */
  S.sourceWord = (key, cmd) => {
    const k = K[key]; if (!k) return '';
    const source = cmd && cmd in k.own ? k.sources[cmd] : k.scope;
    if (source === 'env') return k.envName ? `Your shell · ${k.envName}` : 'Your shell';
    return { file: 'Saved file', runtime: 'Runtime', toml: 'splice.toml', head: 'This command', provider: 'Provider' }[source] || '';
  };

  /* ---------- changes that wait for a restart, kept for this tab until splice restarts ---------- */
  let pending = [];
  try { pending = JSON.parse(sessionStorage.getItem(PENDING_KEY) || '[]'); } catch (err) { API.recordError('settings.loadPending', err); pending = []; }
  const keepPending = () => { try { sessionStorage.setItem(PENDING_KEY, JSON.stringify(pending)); } catch (err) { API.recordError('settings.savePending', err); } };
  S.pending = () => pending;
  // A refresh replaces the whole snapshot. Replay only writes acknowledged since that refresh began.
  let duringRead;
  function confirm(change) {
    apply(change);
    duringRead?.push(change);
  }
  const historyKnob = (value, def, scope) => ({ key: 'historyRetentionDays', def, value, scope, own: {}, restart: false, editable: true });
  function apply({ key, cmd, to, shared }) {
    // A successful history PUT confirms the window even if the inventory GET failed. It says nothing about bytes held.
    if (key === 'historyRetentionDays') { K[key] = historyKnob(to, K[key]?.def, 'file'); return; }
    const k = K[key];
    if (!k) return; // a failed or incomplete read removed this control
    if (!cmd) { k.value = to; k.scope = 'runtime'; return; }
    for (const { key: head, provider } of S.commands) {
      if (head !== cmd) {
        const member = shared && (shared.commands?.includes(head) ?? (provider && provider === shared.key));
        // A write clears the selected command's pin, never a sibling's. Unknown isn't inheritance.
        if (!member || (k.sources[head] !== 'provider' && k.sources[head] !== 'global')) continue;
      }
      if (to === null) { delete k.own[head]; k.sources[head] = 'global'; }
      else { k.own[head] = to; k.sources[head] = shared ? 'provider' : 'head'; }
    }
  }

  /** save one value, for one command when [cmd] is given (null clears that command's own). The daemon's answer:
   *  { state: 'applied' | 'restart' | 'refused', why? } */
  S.save = async (key, to, cmd = null) => {
    const needsRestart = K[key]?.restart;
    const res = await API.patch('/api/config' + (cmd ? '?head=' + enc(cmd) : ''), { [key]: to });
    if (!res.ok) return { state: 'refused', why: Deck.why(res) };
    const rejected = res.body && res.body.rejected && res.body.rejected[key];
    if (rejected) return { state: 'refused', why: typeof rejected === 'string' ? rejected : rejected.reason || 'Not saved' };
    const provider = res.body?.provider;
    const shared = cmd && provider?.knobs?.includes(key) ? provider : null;
    confirm({ key, cmd, to, shared });
    const restart = res.body?.restart_required?.includes(key) || needsRestart;
    if (restart) {
      pending = pending.filter(c => c.key !== key || (shared ? c.provider !== provider.key : c.cmd !== cmd));
      pending.push({ key, cmd, to, provider: shared ? provider.key : undefined }); keepPending();
    }
    if (restart) return { state: 'restart' };
    const word = cmd && provider ? (shared ? 'Provider' : 'Command') + (to === null ? ' reset' : ' saved') : undefined;
    return { state: 'applied', word };
  };
  /** a two-setting item (an on switch and its value) read as one value: 'off' or the value */
  S.comboValue = keys => (S.valueOf(keys[0]) === OFF[keys[0]] ? 'off' : S.valueOf(keys[1]));
  S.saveCombo = async (keys, v) => {
    if (v === 'off') return S.save(keys[0], OFF[keys[0]]);
    const a = S.valueOf(keys[0]) === OFF[keys[0]] ? await S.save(keys[0], ON[keys[0]]) : null;
    if (a && a.state === 'refused') return a;
    const b = await S.save(keys[1], v);
    return { state: b.state === 'refused' ? 'refused' : (a && a.state === 'restart') || b.state === 'restart' ? 'restart' : 'applied', why: b.why };
  };
  const listOf = key => String(S.valueOf(key) || '').split(':').filter(Boolean);
  S.folders = listOf;
  S.addFolder = (key, path) => (listOf(key).includes(path) ? Promise.resolve({ state: 'applied' }) : S.save(key, [...listOf(key), path].join(':')));
  S.removeFolder = (key, path) => S.save(key, listOf(key).filter(p => p !== path).join(':'));
  S.projectsUnder = path => S.projects.list.filter(p => p.root !== path && p.root.startsWith(path + '/')).length;
  const KNOWN_MOD_NAMES = {
    ccdsession: 'Claude Desktop Sessions',
    tableapp: 'Interactive Tables',
    visual: 'Visual Stage',
    gather: 'Context Gatherer',
    template: 'Door Mod Template',
    templateapp: 'MCP App Mod Template',
  };
  const TEMPLATE_MODS = new Set(['template', 'templateapp']);
  const MOD_ACRONYMS = { mcp: 'MCP', ui: 'UI', api: 'API', ccd: 'CCD', cli: 'CLI', id: 'ID', sql: 'SQL', url: 'URL', http: 'HTTP', sse: 'SSE' };
  const ALL_CALLERS = ['door', 'head', 'desktop'];

  /** Human-readable display name for a Splice Mod: backend display_name, known built-in map, or smart title-case. */
  S.modeDisplayName = m => {
    if (m && typeof m.display_name === 'string' && m.display_name.trim()) return m.display_name.trim();
    const slug = typeof m === 'string' ? m : (m && m.name) || '';
    if (KNOWN_MOD_NAMES[slug]) return KNOWN_MOD_NAMES[slug];
    return slug.replace(/([a-z0-9])([A-Z])/g, '$1 $2').split(/[_\-\s]+/).filter(Boolean)
      .map(w => { const lo = w.toLowerCase(); return MOD_ACRONYMS[lo] || lo[0].toUpperCase() + lo.slice(1); })
      .join(' ') || slug;
  };
  /** Whether a catalog entry is one of the modes GET /api/modes lists, which this page switches: a mode of the daemon's
   *  own, not a project's archive. */
  S.isDaemonMode = e => !!e && e.extension === 'mode' && !e.project;
  /** The catalog's entry for the mode [m] of GET /api/modes, or null from a splice that lists no catalog. */
  S.catalogEntry = m => (S.mods || []).find(e => S.isDaemonMode(e) && e.name === m.name) || null;
  /** Every catalog entry this page does not switch: TypeScript mods, projects' archives and capabilities. */
  S.otherExtensions = () => (S.mods || []).filter(e => e && e.id && !S.isDaemonMode(e));
  /** Whether a Splice Mod is developer starter scaffolding rather than an everyday capability. */
  S.isTemplateMode = m => (m && typeof m.is_template === 'boolean' ? m.is_template : TEMPLATE_MODS.has((m && m.name) || ''));
  /** Why a Splice Mod cannot be enabled right now (server_taken or all callers blocked), or null when eligible. */
  S.modeBlockedReason = m => {
    if (!m) return null;
    if (m.server_taken === true) return 'Server name taken by your MCP server';
    const off = Array.isArray(m.callers_off) ? m.callers_off : [];
    if (ALL_CALLERS.every(c => off.includes(c))) return 'Disabled for all callers ([callers] off)';
    const callers = m.callers && typeof m.callers === 'object' ? Object.values(m.callers) : [];
    if (callers.length && callers.every(st => st && st.from === 'never')) return 'Disabled for all callers ([callers] off)';
    const heads = m.heads && typeof m.heads === 'object' ? Object.values(m.heads) : [];
    if (heads.length && heads.every(st => st && st.from === 'never') && (off.includes('desktop') || (m.callers && m.callers.desktop && m.callers.desktop.from === 'never'))) {
      return 'Never offered on any provider or caller';
    }
    return null;
  };
  /** The callers a Splice Mod is on for while it is off for every command, as its manifest's on_for leaves it when
   *  splice.toml says nothing (GET /api/modes' callers; none from a splice that does not say). */
  S.modeOnlyFor = m => (m.on && m.on.value ? [] : Object.entries(m.callers || {}).filter(([, st]) => st && st.on).map(([c]) => c));
  /** Whether a Splice Mod is currently active for at least one provider or caller (and not blocked). */
  S.isModeOn = m => {
    if (!m || S.modeBlockedReason(m)) return false;
    const heads = Object.values(m.heads || {});
    return heads.some(st => st && st.on) || S.modeOnlyFor(m).length > 0 || (!heads.length && !!(m.on && m.on.value));
  };
  /** Whether an eligible Splice Mod is enabled across every session and every offerable provider. */
  S.isModeFullyOn = m => {
    if (!m || S.modeBlockedReason(m)) return false;
    if (!(m.on && m.on.value)) return false;
    const offerable = Object.values(m.heads || {}).filter(st => st && st.from !== 'never');
    return !offerable.length || offerable.every(st => st.on);
  };
  /** A Splice Mod turned on or off for one command: PUT /api/modes/<name> writes [modes.<name>] in splice.toml, and the
   *  next request follows it with no restart. A press back to the mod's own value for every command clears the command's
   *  entry instead of pinning it. The row splice answers replaces the one held, so the switch shows what holds. */
  S.setMode = async (name, cmd, on) => {
    const m = (S.modes || []).find(x => x.name === name);
    if (!m) return { state: 'refused', why: 'No such mod' };
    const res = await API.put('/api/modes/' + encodeURIComponent(name), { heads: { [cmd]: m.on && on === m.on.value ? null : on } });
    if (!res.ok || !res.body || res.body.name !== name) return { state: 'refused', why: Deck.why(res) };
    S.modes = S.modes.map(x => (x.name === name ? res.body : x));
    return { state: 'applied' };
  };
  /** A Splice Mod turned on (true) or off (false) for every session, Claude Desktop's included, or back to its manifest's
   *  default (null): PUT /api/modes/<name> writes or clears [modes.<name>] on, the daemon gives Claude Desktop the
   *  mod or takes it away in its configuration, and the row splice answers replaces the one held. When [clearHeadOverrides]
   *  is true, any explicit per-head overrides (from === 'head') are also cleared so every offerable provider follows [on]. */
  S.setModeEvery = async (name, on, clearHeadOverrides = false) => {
    const m = (S.modes || []).find(x => x.name === name);
    const body = { on };
    if (clearHeadOverrides && m && m.heads) {
      const clear = {};
      for (const [cmd, st] of Object.entries(m.heads)) if (st && st.from === 'head') clear[cmd] = null;
      if (Object.keys(clear).length) body.heads = clear;
    }
    const res = await API.put('/api/modes/' + encodeURIComponent(name), body);
    if (!res.ok || !res.body || res.body.name !== name) return { state: 'refused', why: Deck.why(res) };
    S.modes = S.modes.map(x => (x.name === name ? res.body : x));
    return { state: 'applied' };
  };
  /** Turn all eligible real Splice Mods on or off at once (skipping Starter Templates and blocked mods). Runs
   *  sequentially so splice.toml writes never race. */
  S.setAllRealModes = async on => {
    const eligible = (S.modes || []).filter(m => !S.isTemplateMode(m) && !S.modeBlockedReason(m));
    if (!eligible.length) return { state: 'refused', why: 'No eligible Splice Mods to update' };
    const want = !!on;
    const targets = eligible.filter(m => (want ? !S.isModeFullyOn(m) : (S.isModeOn(m) || !!(m.on && m.on.value))));
    if (!targets.length) return { state: 'applied', word: want ? 'All on' : 'All off' };
    const failures = [];
    for (const m of targets) {
      const res = await S.setModeEvery(m.name, want, true);
      if (res.state === 'refused') failures.push(`${S.modeDisplayName(m)}: ${res.why}`);
    }
    if (failures.length) return { state: 'refused', why: failures.join('; ') };
    return { state: 'applied', word: want ? 'All on' : 'All off' };
  };
  /** MCP servers shared (one instance for all sessions) or one per session: [daemon] mcp_share, mcp_hosting cleared when on.
   *  The PUT writes the whole of splice.toml, so it starts from the file as it is now, never from this page's last read. */
  S.setShare = async on => {
    const now = await API.get('/api/topology');
    if (!now.ok) return { state: 'refused', why: Deck.why(now) };
    const t = now.body.topology; t.daemon = { ...t.daemon, mcp_share: on }; if (on) delete t.daemon.mcp_hosting;
    const res = await API.put('/api/topology', { topology: t });
    if (!res.ok || (res.body && res.body.ok === false)) return { state: 'refused', why: (res.body && res.body.findings && res.body.findings.length) ? 'Config error' : Deck.why(res) };
    S.topology = t; S.mcp.shared = on;
    return { state: res.body && res.body.restart_required ? 'restart' : 'applied' };
  };
  /** Import discovered user MCP servers into Splice's opt-in registry (`POST /api/mcp/harnesses/import`). */
  S.importMcp = async (sources, servers) => {
    const body = {};
    if (Array.isArray(sources) && sources.length) body.sources = sources;
    if (Array.isArray(servers) && servers.length) body.servers = servers;
    const res = await API.post('/api/mcp/harnesses/import', body);
    if (!res.ok || !res.body || res.body.ok === false) return { state: 'refused', why: Deck.why(res) };
    if (res.body.state) S.mcp.harnesses = res.body.state;
    S.deck = deck();
    const n = res.body.imported || 0;
    return { state: 'applied', word: n ? `Imported ${n}` : 'Up to date' };
  };
  /** What moving everything to Splice would do now: the servers an app has and Splice does not, and the apps still on
   *  servers of their own. Claude Code needs no file written: every launch carries Splice's. */
  S.mcpToMove = () => {
    const d = S.mcp.harnesses || {}, list = x => (Array.isArray(x) ? x : []);
    // two apps with one server by the same name are one server to move, the first app's
    const servers = list(d.available).filter((x, i, all) => all.findIndex(y => y.name === x.name) === i), held = list(d.servers).length;
    const apps = list(d.harnesses).filter(x => x.detected);
    const open = apps.filter(x => !x.connected && x.id !== 'claude');
    return { servers, apps, open: held || servers.length ? open : [], held };
  };
  /** Every server of every app into Splice, and every app on this machine connected to it, in one request. */
  S.moveMcp = async () => {
    const { servers, apps } = S.mcpToMove();
    const res = await S.syncMcp(apps.map(x => x.id), true);
    if (res.state === 'refused') return res;
    const kept = res.kept.map(k => `${(apps.find(x => x.id === k.harness) || {}).label || k.harness} keeps its own ${k.names.join(', ')}`);
    return { state: 'applied', word: [servers.length ? `Moved ${servers.length}` : 'Connected', ...kept].join(' · ') };
  };
  /** Sync Splice MCP servers to one or more harnesses (`POST /api/mcp/harnesses/sync`). */
  S.syncMcp = async (harnesses, importFirst = false) => {
    const body = { import: !!importFirst };
    if (Array.isArray(harnesses) && harnesses.length) body.harnesses = harnesses;
    const res = await API.post('/api/mcp/harnesses/sync', body);
    if (res.body && res.body.state) { S.mcp.harnesses = res.body.state; S.deck = deck(); }
    if (!res.ok || !res.body || res.body.ok === false) {
      const bad = res.body && Array.isArray(res.body.outcomes) ? res.body.outcomes.find(o => !o.ok) : null;
      return { state: 'refused', why: (bad && bad.detail) || Deck.why(res) };
    }
    const outcomes = Array.isArray(res.body.outcomes) ? res.body.outcomes : [];
    const kept = outcomes.filter(o => Array.isArray(o.kept) && o.kept.length).map(o => ({ harness: o.harness, names: o.kept }));
    return { state: 'applied', word: outcomes.some(o => o.changed) ? 'Synced' : 'Up to date', kept };
  };
  /** alert outlets: desktop and a webhook address (PUT /api/alerts, the whole settings at once) */
  S.setAlert = async (outlet, value) => {
    const next = { desktop: outlet === 'desktop' ? !!value : !!S.alerts.desktop, webhook_url: outlet === 'webhook' ? value || null : S.alerts.webhook || null };
    const res = await API.put('/api/alerts', next);
    if (!res.ok) return { state: 'refused', why: Deck.why(res) };
    S.alerts.desktop = !!res.body.desktop; S.alerts.webhook = res.body.webhook_url || null;
    return { state: 'applied' };
  };
  S.testAlert = async () => { const res = await API.post('/api/alerts/test', {}); return res.ok ? { state: 'applied', word: 'Sent' } : { state: 'refused', why: Deck.why(res) }; };
  /** what a shorter keep deletes: usage history asks splice (GET /api/history?days=), the others are read from what the store holds */
  S.wouldDelete = async (key, v) => {
    if (key === 'historyRetentionDays') {
      const res = await API.get('/api/history?days=' + (v === 'forever' ? 'forever' : v));
      if (!res.ok || !res.body || !res.body.cut) return null;
      return { bytes: res.body.cut.bytes, items: res.body.cut.turns, word: 'requests', cutoff: res.body.cut.cutoff_epoch_ms };
    }
    const st = S.data.stores.find(s => s.knob === key);
    if (!st || v === 'forever' || !st.oldest || !st.bytes) return null;
    const held = (Date.now() - st.oldest) / DAY;
    if (!(v < held)) return { bytes: 0, items: 0 };
    const share = v === 0 ? 1 : 1 - v / held;
    return { bytes: Math.round(st.bytes * share), items: Math.round((st.items || 0) * share), word: st.itemWord, estimated: true };
  };
  /** usage history's window; a shorter one sends the cutoff splice named with it, after the yes */
  S.shortenHistory = async (v, cutoff) => {
    let res = await API.put('/api/history', cutoff == null ? { days: v } : { days: v, delete_before_epoch_ms: cutoff });
    // Only follow the original change. A repeated PUT could cut rows written after the confirmation.
    const receipt = res.body?.deletion;
    const other = res.status === 409 && receipt;
    if (receipt && (res.status === 202 || other)) {
      const path = '/api/history?deletion=' + encodeURIComponent(receipt);
      do { res = await API.get(path); } while (res.status === 202 && res.body?.deletion === receipt);
    }
    if (cutoff != null || receipt) await S.read();
    if (!res.ok || res.status === 202) return { state: 'refused', why: Deck.why(res) };
    if (other) return { state: 'refused', why: 'Another change finished. Review the refreshed count and confirm your window.' };
    if (res.body?.not_deleted) return { state: 'saved', word: 'Saved. Could not trim ' + res.body.not_deleted };
    confirm({ key: 'historyRetentionDays', to: v });
    S.knobs = Object.values(K);
    return { state: 'applied' };
  };
  S.checkVersion = async () => { const res = await API.post('/api/upgrade/check', {}); if (res.ok) readVersion(res.body); return res.ok ? { state: 'applied' } : { state: 'refused', why: Deck.why(res) }; };

  S.startUpgrade = async body => {
    const res = await API.post('/api/upgrade', body);
    return res.ok ? { state: 'applied', word: body.rollback ? 'Rolling back' : 'Upgrading' } : { state: 'refused', why: Deck.why(res) };
  };
  S.upgrade = () => S.startUpgrade({ to: S.version.latest });
  S.goBack = () => S.startUpgrade({ rollback: true });
  S.runAgain = run => {
    const args = run.args, pin = args.indexOf('--to');
    const body = args.includes('--rollback') ? { rollback: true } : pin >= 0 ? { to: args[pin + 1] } : {};
    if (run.choice) body.with = run.choice;
    return S.startUpgrade(body);
  };
  /** restart splice: default hands over at once under systemd (?wait=1 waits for all compactions; ?now=1 skips every wait). */
  S.restart = async (mode = 'default', leave = []) => {
    const query = new URLSearchParams();
    if (mode === 'wait') query.set('wait', '1');
    else if (mode === true || mode === 'now') query.set('now', '1');
    for (const name of leave) query.append('leave_out', name);
    const res = await API.post('/api/daemon/restart' + (query.size ? '?' + query : ''), {});
    if (!res.ok) return { state: 'refused', why: Deck.why(res), losing: res.body?.would_switch_off };
    if (res.body && typeof res.body.hands_over === 'boolean') S.restartState.handsOver = res.body.hands_over;
    for (let i = 0; i < 90; i++) {
      await new Promise(r => setTimeout(r, 2000));
      const st = await API.get('/api/daemon/restart');
      if (st.ok && st.body && st.body.status === 'idle') { pending = []; keepPending(); await S.read(); return { state: 'applied', word: 'Back' }; }
    }
    return { state: 'refused', why: 'Not back yet' };
  };

  /* ---------- the page's deck: every word it shows, and how settings group (prototype settings/deck.ts) ---------- */
  // the busiest first; a peak splice did not give stands before the commands that had no request
  const gateRank = r => r.peak ?? 0.5;
  function deck() {
    const wk = Object.values(S.week), sum = f => (wk.length && wk.every(w => f(w) != null) ? wk.reduce((n, w) => n + f(w), 0) : null);
    const longest = wk.length ? Math.max(0, ...wk.map(w => w.longestSilenceMs || 0)) : null;
    const busy = Object.entries(S.week).filter(([, w]) => w.peakToday > 0).sort((a, b) => b[1].peakToday - a[1].peakToday);
    const store = id => S.data.stores.find(s => s.id === id) || {};
    return [
      { id: 'models', title: 'Reasoning', items: [
        { id: 'effort', kind: 'pick', key: 'effort', label: 'Default effort', hint: 'Applies to new sessions', perCommand: true,
          options: (K.effort?.words || []).map(v => ({ v, label: v === 'xhigh' ? 'Extra high' : v[0].toUpperCase() + v.slice(1) })) },
        { id: 'reasoning', kind: 'pair', label: 'Reasoning display', perCommand: true, parts: [
          { key: 'summary', label: 'Detail', options: [{ v: 'detailed', label: 'Full' }, { v: 'concise', label: 'Short' }, { v: 'auto', label: 'Auto' }, { v: 'none', label: 'None' }] },
          { key: 'showReasoning', label: 'Show in', options: [{ v: 'thinking', label: 'Thinking block' }, { v: 'text', label: 'Reply' }, { v: 'off', label: 'Hidden' }] },
        ] },
        { id: 'progressLine', kind: 'toggle', key: 'progressLine', label: 'Thinking status line' },
        { id: 'leaveOutUnknownFields', kind: 'toggle', key: 'leaveOutUnknownFields', label: 'Leave out unknown request fields', hint: 'A turn runs without the fields splice does not know. Off refuses the turn' },
        { id: 'replayReasoning', kind: 'toggle', key: 'replayReasoning', label: 'Reuse previous reasoning', hint: 'Uses more tokens' },
        { id: 'verbosity', kind: 'pick', key: 'verbosity', label: 'ChatGPT response size', adv: true, perCommand: true,
          options: [{ v: null, label: 'Default' }, { v: 'low', label: 'Short' }, { v: 'medium', label: 'Medium' }, { v: 'high', label: 'Long' }] },
      ] },
      { id: 'stalls', title: 'Stalled responses', items: [
        { id: 'stallLine', kind: 'timeline', label: 'Stalled responses', longest, silent: sum(w => w.silentOverLimit), gaveUp: sum(w => w.gaveUp), rows: [
          { key: 'firstByteTimeoutMs', label: 'First response timeout', hint: "Checks the provider, doesn't cancel", stops: steps([30 * SEC, 60 * SEC, 90 * SEC, 2 * MIN, 5 * MIN], dur) },
          { key: 'streamIdleMs', label: 'Stalled stream timeout', hint: "Checks the provider, doesn't cancel", stops: steps([30 * SEC, 60 * SEC, 90 * SEC, 2 * MIN, 5 * MIN], dur) },
          { key: 'stallReanchorMs', label: 'Retry after', hint: 'Resumes the stalled response, on providers that support it', adv: true, stops: steps([10 * SEC, 20 * SEC, 30 * SEC, 60 * SEC], dur) },
          { key: 'upstreamTimeoutMs', label: 'Request timeout', hint: 'Cancels after no progress', stops: steps([10 * MIN, 15 * MIN, 20 * MIN, 30 * MIN, HR, 2 * HR], dur) },
        ] },
      ] },
      { id: 'capacity', title: 'Agent settings', items: [
        { id: 'maxInflight', kind: 'perCommandLimit', key: 'maxInflight', label: 'Concurrent requests',
          stops: steps([4, 8, 12, 16, 24, 32, 64, 100, 0], v => (v === 0 ? 'No limit' : String(v))),
          rows: S.commands.map(c => ({ cmd: c.key, peak: S.week[c.key]?.peakToday ?? null })).sort((a, b) => gateRank(b) - gateRank(a)), busy },
        { id: 'maxQueued', kind: 'steps', key: 'maxQueued', label: 'Queue size', hint: 'Requests waiting for a free slot; extra are rejected', stops: steps([128, 256, 512, 1024, 0], v => (v === 0 ? 'No limit' : String(v))) },
        { id: 'maxRequestBytes', kind: 'steps', key: 'maxRequestBytes', label: 'Max request size', stops: steps([8 * MB, 16 * MB, 32 * MB, 64 * MB], v => `${v / MB} MB`) },
        { id: 'requestReadTimeoutMs', kind: 'steps', key: 'requestReadTimeoutMs', label: 'Upload timeout', adv: true, stops: steps([10 * SEC, 30 * SEC, 60 * SEC, 2 * MIN, 5 * MIN], dur) },
        { id: 'ingressReadIdleMs', kind: 'steps', key: 'ingressReadIdleMs', label: 'Idle connection timeout', adv: true, stops: steps([10 * SEC, 30 * SEC, 60 * SEC, 2 * MIN], dur) },
        { id: 'materializationHeapBytes', kind: 'steps', key: 'materializationHeapBytes', label: 'Request memory', adv: true, stops: steps([0, 256 * MB, 512 * MB, 1024 * MB, 2048 * MB], v => (v === 0 ? 'Auto' : `${v / MB} MB`)) },
      ] },
      { id: 'limits', title: 'Usage alerts', items: [
        { id: 'planPoll', kind: 'combo', label: 'Plan usage refresh', keys: ['quotaPoll', 'quotaPollIntervalMs'], stops: [{ v: 'off', label: 'Off' }, ...steps([MIN, 2 * MIN, 5 * MIN, 10 * MIN, 15 * MIN], v => `Every ${dur(v)}`)] },
        { id: 'usageWarnPct', kind: 'steps', key: 'usageWarnPct', label: 'Alert threshold', stops: steps([50, 70, 80, 90, 95], v => `${v}%`) },
        { id: 'budgetDefaultAction', kind: 'pick', key: 'budgetDefaultAction', label: 'When a budget runs out', options: [{ v: 'warn', label: 'Alert only' }, { v: 'block', label: 'Block requests' }], problems: S.budgetProblems },
        { id: 'sessionWake', kind: 'pick', key: 'sessionWake', label: 'Sessions stopped by a limit', hint: 'They go on at a new login or their stated reset. Wake adds: another login has room', options: [{ v: 'list', label: 'Only list the rest' }, { v: 'on', label: 'Wake' }, { v: 'off', label: 'Off' }] },
        { id: 'alerts', kind: 'outlets', label: 'Send alerts to', outlets: [
          { id: 'command', label: 'Command', value: S.alerts.command ? 'On' : 'Not set', source: 'splice.toml', readOnly: true },
          { id: 'desktop', label: 'Desktop', kind: 'toggle' },
          { id: 'webhook', label: 'Webhook', kind: 'url' },
        ], events: ['Last available login over the threshold', 'No login available'], action: { id: 'testAlert', label: 'Send test' } },
        { id: 'usageWarnTokens5h', kind: 'steps', key: 'usageWarnTokens5h', label: '5-hour token alert', hint: 'For providers without plan limits', adv: true,
          stops: steps([0, 1e6, 5e6, 10e6, 25e6], v => (v === 0 ? 'Off' : `${v / 1e6}M tokens`)) },
      ] },
      { id: 'mcp', title: 'MCP servers', items: [
        { id: 'mcpShare', kind: 'share', label: 'Server instances', options: [{ v: true, label: 'Shared' }, { v: false, label: 'Per session' }] },
        { id: 'mcpMove', kind: 'mcpMove', label: 'One place for every MCP server' },
        { id: 'mcpHarnesses', kind: 'mcpHarnesses', label: 'Connected harnesses' },
        { id: 'mcpImport', kind: 'mcpImport', label: 'User MCP servers' },
        { id: 'mcpMaxServers', kind: 'steps', key: 'mcpMaxServers', label: 'Max running servers', adv: true, stops: steps([8, 16, 32, 64], String) },
        { id: 'mcpIdleTimeoutMs', kind: 'steps', key: 'mcpIdleTimeoutMs', label: 'Stop idle servers after', stops: steps([5 * MIN, 15 * MIN, 30 * MIN, HR], dur) },
        { id: 'mcpRequestTimeoutMs', kind: 'steps', key: 'mcpRequestTimeoutMs', label: 'Request timeout', adv: true, stops: steps([5 * MIN, 15 * MIN, 30 * MIN, HR], dur) },
        { id: 'mcpInitializeTimeoutMs', kind: 'steps', key: 'mcpInitializeTimeoutMs', label: 'Startup timeout', adv: true, stops: steps([30 * SEC, 60 * SEC, 2 * MIN], dur) },
        { id: 'mcpUnshared', kind: 'list', label: 'Not shareable', rows: S.mcp.servers.filter(s => !s.shared).map(s => ({ name: s.name, value: s.why })) },
      ] },
      { id: 'projects', title: 'Projects', items: [
        { id: 'projectsFolders', kind: 'folders', key: 'projectsFolders', label: 'Project folders', hint: 'Each subfolder is a project', empty: 'None', candidates: S.projects.candidates || [] },
        { id: 'statuslineGitRoots', kind: 'folders', key: 'statuslineGitRoots', label: 'Show git branch in status line', empty: 'None', candidates: S.projects.candidates || [] },
      ] },
      { id: 'storage', title: 'Storage', items: [
        { id: 'transcriptView', kind: 'toggle', key: 'transcriptView', label: 'Show conversations in Sessions' },
        { id: 'keep', kind: 'stores', label: 'Retention', rows: [
          { id: 'history', label: 'Usage history', size: store('history').bytes, key: 'historyRetentionDays', asks: true, stops: steps([0, 7, 14, 35, 90, 365, 'forever'], days) },
          { id: 'copies', label: 'Conversation backups', size: store('transcript_copies').bytes, combo: { keys: ['keepTranscriptCopies', 'transcriptCopyDays'] }, asks: true, stops: [{ v: 'off', label: 'Off' }, ...steps([7, 14, 30, 90, 365], days)] },
          { id: 'traces', label: 'Full prompts', size: null, key: 'traceRetentionDays', follows: 'Follows usage history', stops: steps([1, 3, 7, 14, 30], days) },
          { id: 'labels', label: 'Activity history', size: store('labels').bytes, key: 'activityRetentionDays', asks: true, stops: steps([7, 30, 90, 180, 365], days) },
          { id: 'edges', label: 'Agent messages', size: store('edges').bytes, toggle: 'messageEdges' },
          { id: 'codemode', label: 'Code mode journal', size: store('code_mode').bytes, toggle: 'keepCodeModeWork' },
          { id: 'compaction', label: 'Compaction summaries', size: store('compaction_summaries').bytes, toggle: 'keepCompactionSummaries' },
          { id: 'timings', label: 'Request timings', size: null, combo: { keys: ['perfCollectionEnabled', 'perfArchiveRetentionDays'] }, stops: [{ v: 'off', label: 'Off' }, ...steps([30, 90, 180, 365], days)] },
        ] },
        { id: 'traceMaxBodyChars', kind: 'steps', key: 'traceMaxBodyChars', label: 'Max saved prompt size', stops: steps([4 * MB, 8 * MB, 16 * MB, 32 * MB], v => `${v / MB}M chars`) },
      ] },
      { id: 'splice', title: 'Splice', items: [
        { id: 'version', kind: 'version', label: 'Version' },
        { id: 'restart', kind: 'restart', label: 'Restart' },
        { id: 'debug', kind: 'toggle', key: 'debug', label: 'Debug logs' },
        { id: 'files', kind: 'info', label: 'Files', rows: Object.entries(S.paths).map(([k, v]) => ({ label: k[0].toUpperCase() + k.slice(1), value: v })) },
        { id: 'fixed', kind: 'info', label: 'Service', rows: [['controlPort', 'Console port'], ['supervisorUnit', 'Unit'], ['mcpSlice', 'MCP slice'], ['activityStoreHeads', 'Activity kept for']]
          .filter(([k]) => K[k]).map(([k, label]) => ({ label, value: k === 'activityStoreHeads' && S.valueOf(k) === '*' ? 'All providers' : String(S.valueOf(k)) })) },
      ] },
      { id: 'metrics', title: 'Monitoring', items: [
        { id: 'telemetryPrometheusEnabled', kind: 'toggle', key: 'telemetryPrometheusEnabled', label: 'Prometheus metrics', adv: true },
        { id: 'otlp', kind: 'otlp', label: 'OpenTelemetry export', adv: true, keys: { endpoint: 'telemetryOtlpEndpoint', protocol: 'telemetryOtlpProtocol', signals: 'telemetryOtlpSignals', headers: 'telemetryOtlpHeaders' },
          placeholder: 'https://collector:4318', protocols: [{ v: 'http/protobuf', label: 'HTTP' }, { v: 'grpc', label: 'gRPC' }], signals: [{ v: 'metrics', label: 'Metrics' }, { v: 'traces', label: 'Traces' }, { v: 'logs', label: 'Logs' }] },
      ] },
    ];
  }
  S.deck = [];
  S.item = id => { for (const s of S.deck) { const i = s.items.find(x => x.id === id); if (i) return i; } return null; };

  /* ---------- the reads ---------- */
  const get = p => API.get(p).then(r => (r.ok ? r.body : null));
  function readVersion(u) { if (u) S.version = { installed: u.installed || null, previous: u.rollback_target || null, latest: u.latest || null, checkedAt: u.checked_at_epoch_millis || null }; }
  /** the week's questions of one command, asked in one read (as Settings has always read them), and today's peak */
  async function readWeek(head, cfgOf) {
    const week = Date.now() - 7 * DAY, day = (() => { const d = new Date(); d.setHours(0, 0, 0, 0); return +d; })();
    const tier = cfgOf('streamIdleMs', head.key);
    const asks = [['allweek', {}], ['restarted', { outcome: 'error:restarted' }], ['gaveup', { outcome: 'failed' }], ['queued', { queued_ms: '0' }]];
    if (Number.isFinite(tier)) asks.push(['waited', { silence_ms: String(Math.round(tier)) }]);
    const q = new URLSearchParams({ head: head.key, since: String(week), time_zone: ZONE, n: '1', local: '0', usage: '0' });
    asks.forEach(([, a]) => q.append('ask', new URLSearchParams({ n: '1', from: String(week), local: '0', usage: '0', ...a }).toString()));
    const peakQ = new URLSearchParams({ head: head.key, since: String(day), time_zone: ZONE, n: '1', local: '0', usage: '0', peak: '1' });
    const [w, p] = await Promise.all([
      API.perfRequest('perf:settings:week:' + head.key, 'GET', '/api/perf/turns?' + q).then(r => r || { ok: false }),
      API.perfRequest('perf:settings:peak:' + head.key, 'GET', '/api/perf/turns?' + peakQ).then(r => r || { ok: false }),
    ]);
    const hw = w.ok && w.body && (w.body.heads || []).find(x => x.key === head.key), got = hw && Array.isArray(hw.asks) ? hw.asks : [];
    const at = name => { const i = asks.findIndex(([n]) => n === name); return i >= 0 ? got[i] : null; };
    const n = name => { const a = at(name); return a && typeof a.count === 'number' ? a.count : null; };
    const hp = p.ok && p.body && (p.body.heads || []).find(x => x.key === head.key), held = hp && hp.at_once;
    return { requests: n('allweek'), cutByRestart: n('restarted'), gaveUp: n('gaveup'), waitedInLine: n('queued'), silentOverLimit: n('waited'),
      longestSilenceMs: (at('waited') || {}).longest_silence_ms ?? null, peakToday: held ? held.peak : null, peakAt: held ? held.at : null };
  }
  async function readKnobs(cfg, history, commands, topology) {
    const { effective, knobs, layers } = cfg || {};
    const { defaults, perHead } = layers || {};
    // perHead merges local and inherited values. Topology names their owners, even when values match.
    const overrides = await Promise.all((perHead ? commands : []).map(async ({ key: cmd, provider }) => {
      const values = perHead[cmd] || {}, sources = {};
      const local = topology?.heads?.[cmd]?.overrides, pool = topology?.providers?.[provider]?.overrides;
      const keys = Object.keys(values).filter(k => SETTINGS.includes(k));
      for (const k of keys) {
        if (local && Object.hasOwn(local, k)) sources[k] = 'head';
        else if (pool && Object.hasOwn(pool, k)) sources[k] = 'provider';
      }
      // A missing or stale topology may leave a merged value unexplained. Only an explicit source can resolve it.
      if (keys.some(k => !sources[k] && knobs?.[k]?.command_target != null)) {
        const view = await get('/api/config?head=' + enc(cmd));
        for (const k of keys) sources[k] ??= view?.knobs?.[k]?.source;
      }
      return { cmd, values, sources };
    }));
    const next = {};
    for (const key of SETTINGS) {
      const d = knobs?.[key], def = defaults?.[key], scope = d?.source ?? d?.scope;
      // The resolved window belongs to /api/history, even when the config knob is unset.
      if (key === 'historyRetentionDays') {
        const w = history?.window;
        if (w?.forever || Number.isFinite(w?.days)) {
          next[key] = historyKnob(w.forever ? 'forever' : w.days, def, scope);
        }
        continue;
      }
      // Null is an explicit choice. Only the daemon's default scope can fill an absent value.
      let value = d?.value;
      if (value === undefined) value = effective?.[key];
      if (value === undefined && effective && scope === 'default') value = def;
      if (value === undefined) continue;
      const own = {}, sources = {};
      for (const o of overrides) {
        if (!(key in o.values)) { sources[o.cmd] = 'global'; continue; }
        own[o.cmd] = o.values[key];
        sources[o.cmd] = o.sources[key];
      }
      next[key] = { key, def, value, scope, own, sources, words: d?.words, restart: d?.disposition === 'restart',
        editable: d?.editable !== false, readOnlyWhy: d?.read_only_reason, envName: d?.env_name, target: d?.command_target };
    }
    return next;
  }
  /** what is running now, from /api/heads and /api/daemon/restart: null where splice did not answer, never zero */
  function setRunning(hd, rst) {
    S.restartState = { status: (rst && rst.status) || 'idle', handsOver: !!(rst && rst.hands_over), drainMs: (rst && rst.drain_ms) ?? null, compactions: (rst && rst.compactions) || 0 };
    // A listener and a gateway route can share a key but have independent in-flight requests.
    const routes = hd && [...(hd.heads || []), ...(hd.providers || [])];
    const count = rows => rows.reduce((n, r) => n + (r.gate?.inflight || 0), 0);
    S.running.requests = routes && count(routes);
    S.running.cutRequests = routes && (S.restartState.handsOver ? count(routes.filter(r => r.hands_over === false)) : S.running.requests);
  }
  /** reads what is running again, for a question that is about this moment */
  S.readRunning = async () => setRunning(...await Promise.all(['/api/heads', '/api/daemon/restart'].map(get)));
  S.read = async () => {
    const changes = duringRead = [];
    const [cfg, hd, al, up, ss, mcp, mem, stores, labels, edges, hist, pr, topo, modes, rst, upr, bud, ext, hrRes] = await Promise.all([
      ...['/api/config', '/api/heads', '/api/alerts', '/api/upgrade', '/api/sessions',
        '/api/mcp', '/api/mcp/memory', '/api/kept/stores', '/api/kept/labels', '/api/kept/edges', '/api/history', '/api/projects', '/api/topology', '/api/modes', '/api/daemon/restart', '/api/upgrade/run', '/api/budgets', '/api/mods'].map(get),
      API.get('/api/mcp/harnesses'),
    ]);
    const topology = topo?.stale ? null : topo?.topology;
    const commands = (hd?.heads || []).map(x => ({ key: x.key, provider: topology?.heads?.[x.key]?.provider,
      label: x.label || x.key }));
    const next = await readKnobs(cfg, hist, commands, topology);
    if (duringRead !== changes) return false;
    duringRead = null;
    S.commands = commands;
    K = next;
    changes.forEach(apply);
    S.knobs = Object.values(K);
    S.configRead = cfg && S.knobs.some(k => k.key !== 'historyRetentionDays');
    const cfgOf = (key, cmd) => S.valueOf(key, cmd);
    S.upgradeRun = (upr && upr.run) || null;
    setRunning(hd, rst);
    S.running.sessions = ss && (ss.sessions || []).filter(s => s.availability === 'live').length;
    if (al) S.alerts = { command: S.alerts.command, desktop: !!al.desktop, webhook: al.webhook_url || null };
    // budgets.json as splice read it: that no budget applies (unreadable is the log's sentence, which doctor prints), or each row that is not in force
    if (bud) S.budgetProblems = [bud.unreadable && "splice can't read budgets.json, so no budget applies until the file is fixed. Run splice doctor to see why.", ...(bud.wrong_rows || []).map(w => `budgets.json, ${w.reason}`)].filter(Boolean);
    S.topology = topo && topo.topology ? topo.topology : S.topology;
    const daemon = (S.topology && S.topology.daemon) || {};
    S.alerts.command = daemon.alert_command ? true : null;
    readVersion(up);
    S.modes = modes && Array.isArray(modes.modes) ? modes.modes : null;
    S.mods = ext && Array.isArray(ext.mods) ? ext.mods : null;
    S.paths = (cfg?.paths && typeof cfg.paths === 'object') ? cfg.paths : {};
    const mcpShared = daemon.mcp_share !== false && daemon.mcp_hosting !== false && !(mcp && mcp.hosting === false);
    const nextHarnesses = hrRes && hrRes.ok && hrRes.body ? hrRes.body : hrRes && hrRes.status === 404 ? null : S.mcp.harnesses;
    if (mem) S.mcp = { shared: mcpShared, sessions: mem.sessions ?? null, bytesNow: mem.bytes_now ?? null, bytesIfShared: mem.bytes_if_shared ?? null,
      servers: (mem.servers || []).map(s => ({ name: s.name, shared: s.class === 'shared', why: s.why ? ({ variable: 'A different value in each session', relative_path: 'A different folder in each project', stateful: "Keeps one session's work", cwd: 'Starts in its own folder' })[s.why] || "Can't be shared" : null })),
      harnesses: nextHarnesses };
    else S.mcp = { ...S.mcp, shared: mcpShared, harnesses: nextHarnesses };
    const st = (stores && stores.stores) || {};
    S.data.stores = [
      hist && hist.held ? { id: 'history', bytes: hist.held.bytes, items: hist.held.turns, itemWord: 'requests', oldest: hist.held.oldest_epoch_ms, knob: 'historyRetentionDays' } : null,
      st.transcript_copies ? { id: 'transcript_copies', bytes: st.transcript_copies.bytes, items: st.transcript_copies.files, itemWord: 'backups', oldest: st.transcript_copies.oldest_epoch_ms, knob: 'transcriptCopyDays' } : null,
      edges ? { id: 'edges', bytes: edges.bytes, items: edges.rows, itemWord: 'messages', oldest: edges.oldest ? Date.parse(edges.oldest) : null, knob: 'messageEdges' } : null,
      st.code_mode ? { id: 'code_mode', bytes: st.code_mode.bytes, items: st.code_mode.files, itemWord: 'files', oldest: st.code_mode.oldest_epoch_ms, knob: 'keepCodeModeWork' } : null,
      labels ? { id: 'labels', bytes: labels.bytes, items: labels.rows, itemWord: 'labels', oldest: labels.oldest ? Date.parse(labels.oldest) : null, knob: 'activityRetentionDays' } : null,
      st.compaction_summaries ? { id: 'compaction_summaries', bytes: st.compaction_summaries.bytes, items: st.compaction_summaries.files, itemWord: 'summaries', knob: 'keepCompactionSummaries' } : null,
    ].filter(Boolean);
    const list = (pr && pr.projects) || [];
    // the folders a person would pick from: the parents of the projects splice found, never a path the page makes up
    const parents = [...new Set(list.map(p => String(p.root || '').replace(/\/[^/]+\/?$/, '')).filter(Boolean))];
    S.projects = { read: !!pr, list: list.map(p => ({ name: p.name, root: p.root })), folders: (pr && pr.folders) || [], candidates: parents };
    S.deck = deck();
    readWeekAll(cfgOf);
    return !!cfg;
  };
  let onWeek = () => {};
  S.onWeek = fn => { onWeek = fn; };
  let weekAsked = 0, weekShown = 0;
  async function readWeekAll(cfgOf) {
    // the commands as they were asked about: the list can change while the answers are on their way
    const ask = ++weekAsked, asked = S.commands;
    const got = await Promise.all(asked.map(c => readWeek(c, cfgOf)));
    if (ask < weekShown) return; // a later read has landed already
    weekShown = ask;
    S.week = Object.fromEntries(asked.map((c, i) => [c.key, got[i]]).filter(([key]) => S.commands.some(c => c.key === key)));
    S.deck = deck();
    onWeek();
  }
  return S;
})();
