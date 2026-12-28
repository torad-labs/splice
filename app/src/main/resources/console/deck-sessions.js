/* Sessions, Teams, then the work: the approved Night Deck board (prototype sessions/i-teams-reader), on splice's live
   reads. The board is the bird's-eye view: a column per team, its header carrying the team's health (one lamp in its
   worst state, the counts, an activity spark over the hour, a state strip). Columns reflow to the width and quiet
   teams fold to their headers. Opening a session puts its conversation between the session list and its instruments
   on a wide desk. The question waiting on him is a Deck.answer above the composer. Back returns to the board.

   Reads (polled as the old page polled them): /api/sessions, /api/heads and each provider's /api/heads/{key}/turns/live
   every 5 s; /api/teams every 5 s; each provider's /api/perf/turns over the last hour every 30 s (the activity and state
   history), both by the provider's key, which the gateway's turns are kept under;
   /api/accounts every 30 s; a waiting session's /screen; /api/sessions/history for a search. The open session's
   conversation is read by the shared session reader's connector (reply-view/connect.js: its /transcript pages and its
   /live feed). Writes go where the old console sent them. */
(() => {
  'use strict';
  const { $, h, iconBtn, ICON, ago, why, askedOf, askOf, stateWord, lastSaid } = Deck;
  const MIN = 60000, WIN = 60, LOOK_MS = 14 * MIN;
  const READ_MS = 5000, PERF_MS = 30000;
  const RANK = { needs: 0, stalled: 1, working: 2, idle: 3 };
  const PHASE = { connect: 'Sent, no output yet', streaming: 'Streaming' };
  const SPIN_FRAMES = ['⠋', '⠙', '⠹', '⠸', '⠼', '⠴', '⠦', '⠧', '⠇', '⠏'];
  // how a request that held a session back ended, in the console's words (the old kit's OUTCOME_WORD)
  const ENDING = {
    'error:auth-missing': ['signout', 'Signed out', 'Its login is signed out'], 'error:plan-limit': ['limit', 'At limit', 'Its plan is at a limit'],
    'error:all-accounts-exhausted': ['limit', 'At limit', 'Every account is at its limit'], 'error:upstream-failed': ['gaveup', 'Provider error', 'Splice stopped retrying'],
    'error:turn-cap': ['gaveup', 'Given up', 'No progress from the model'],
  };
  // a silence shows as stalled past this, unless splice will re-send it itself (the head's re-anchor)
  const STALL_SHOWN_MS = 30000, MAX_CONTINUATIONS = 5;
  const NAMES_KEY = 'splice.sessions.names';
  const ORDER_KEY = 'splice.sessions.team-order';
  const EXPANDED_KEY = 'splice.sessions.expanded';
  const FOLDED_KEY = 'splice.sessions.folded';

  /* ---------- small helpers ---------- */
  const setTxt = (el, v) => { if (el && el._t !== v) { el._t = v; el.textContent = v; } };
  /** hides or shows [el] only when that changes: a tick that sets what is already so writes nothing */
  const setHidden = (el, v) => { if (el && el.hidden !== v) el.hidden = v; };
  const agoText = ms => ms < 1000 ? 'now' : ago(ms) + ' ago';
  const fmtElapsed = ms => {
    const s = Math.max(0, Math.floor(ms / 1000));
    if (s < 60) return s + 's';
    const m = Math.floor(s / 60), rem = s % 60;
    return m + 'm ' + String(rem).padStart(2, '0') + 's';
  };
  const slug = t => t.name.trim().toLowerCase().replace(/\s+/g, '-');
  const enc = encodeURIComponent;
  // a session on a legacy head is its provider's by that head; one on the gateway's door by the model it runs
  const providerOf = s => SPLICE.sessionProvider(s.row);
  const onModel = (s, p, m) => s && !s.ended && providerOf(s)?.key === p.key && !!s.model && m.slice(1, 4).includes(s.model);
  const providerName = s => { const p = providerOf(s); return p ? p.name : s.row.door?.machine || 'Direct'; };
  const projAccent = key => (SPLICE.projectAccent ? SPLICE.projectAccent(key) : null);
  function colAccentKey(t, ms) {
    if (!t || t.kind === 'loose') return null;
    if (t.project) return t.project;
    if (t.repo) return t.repo;
    const firstProj = ms && ms.find(s => s && s.project);
    if (firstProj) return firstProj.project;
    return t.name || null;
  }
  const epoch = v => (typeof v === 'number' ? v : Date.parse(v || '')) || null;
  function modelLabel(s) {
    if (!s.model) return null;
    const n = SPLICE.modelName(s.model, providerOf(s)?.key);
    if (n !== s.model) return n;
    return s.model.replace(/^claude-/, '').replace(/-(\d)-(\d)$/, ' $1.$2').replace(/-/g, ' ').replace(/^\w/, c => c.toUpperCase());
  }
  /** what tells one question from another: every word of its prompt, so the same question over another command is another */
  const askKey = a => [a.question, a.what, ...a.choices].join('|');
  const isTyping = () => /INPUT|TEXTAREA/.test(document.activeElement && document.activeElement.tagName);
  const names = (() => { try { return new Map(Object.entries(JSON.parse(localStorage.getItem(NAMES_KEY) || '{}'))); } catch (err) { API.recordError('sessions.loadNames', err); return new Map(); } })();
  function keepName(id, name) {
    if (name) names.set(id, name); else names.delete(id);
    try { localStorage.setItem(NAMES_KEY, JSON.stringify(Object.fromEntries(names))); } catch (err) { API.recordError('sessions.saveNames', err); }
  }

  /* ---------- the live read: each session in the board's shape ---------- */
  const S = new Map(), GONE = new Map(), SCREEN = new Map(), seen = new Map();
  let heads = [], teamRows = [], accounts = [], perfRows = new Map(), readOk = null, readAt = 0, reading = true;
  let suggestedTasks = [], sessionChapters = [];
  let events = [];

  /** a session's state, as the console has always read it: waiting on him, working, stalled, idle */
  function stateOf(row, turn, head) {
    if (row.waiting_for) return { state: 'needs', stall: null };
    const working = Boolean(turn) || (row.availability !== 'stale' && (row.status === 'working' || row.status === 'busy'));
    const stall = stallOf(turn, head, row.ended_by);
    if (stall) return { state: 'stalled', stall };
    return { state: working ? 'working' : 'idle', stall: null };
  }
  function stallOf(turn, head, ended) {
    if (!turn) {
      const e = ended && ENDING[ended.outcome];
      if (!e) return null;
      if (e[0] === 'limit' && ended.reset_ms != null && ended.reset_ms <= Date.now()) return null;
      return { kind: e[0], word: e[1], detail: e[0] === 'limit' && ended.reset_ms ? 'resets in ' + ago(ended.reset_ms - Date.now()) : e[2] };
    }
    const idle = turn.idle_ms || 0;
    if (turn.retries > 0 && !turn.seen_output) return { kind: 'retries', word: 'Retrying', detail: turn.retries + (turn.retries === 1 ? ' retry' : ' retries') };
    const reanchor = head && head.gate ? head.gate.stall_reanchor_ms : null;
    const wontResume = turn.seen_output === true && turn.will_resume === false;
    if (reanchor && !wontResume && (turn.resumes || 0) < MAX_CONTINUATIONS) return null; // splice re-sends it itself
    const limit = Math.min(STALL_SHOWN_MS, (head && head.gate ? (turn.seen_output ? head.gate.stream_idle_ms : head.gate.first_byte_timeout_ms) : null) || STALL_SHOWN_MS);
    return idle >= limit ? { kind: 'silent', word: 'Silent', detail: ago(idle) + ' without output' } : null;
  }
  function workSummaryOf(row) {
    if (!reading || !row.last || row.last.tool || !row.last.text) return null;
    const first = String(row.last.text).split(/\r?\n/).map(x => x.trim()).find(Boolean);
    if (!first) return null;
    return first.length <= 80 ? first : first.slice(0, 79).trimEnd() + '…';
  }
  const movable = SPLICE.launchable;
  /** the keys a provider's requests are read by, one per provider the gateway knows */
  const routes = () => [...new Set(SPLICE.providers.map(p => p.route).filter(Boolean))];
  function sessionOf(row, lives, waits) {
    const id = row.session_id, turn = lives.get(id) || null, head = heads.find(x => x.key === row.head);
    const { state, stall } = stateOf(row, turn, head);
    const was = S.get(id) || {};
    const since = was.state === state && was.since ? was.since
      : state === 'working' && turn && turn.age_ms != null ? Date.now() - turn.age_ms : epoch(row.status_updated_at) || Date.now();
    const wt = row.repo && row.repo.worktree ? row.repo.worktree.split('/').filter(Boolean).pop() : null;
    const wait = waits.get(id);
    // A live turn names the actual provider; the last completed request may still be on the previous one.
    if (turn?.model && row.head === 'door') row = { ...row, model: turn.model, live_provider: turn.via };
    return Object.assign(was, {
      id, row, head: row.head, name: names.get(id) || row.name || row.title || workSummaryOf(row) || id.slice(0, 8),
      project: row.project ? row.project.name || row.project.label || null : null, worktree: wt, place: row.cwd || '',
      route: row.route,
      model: (turn && turn.model) || row.model || row.served_model || null, account: row.account || null,
      state, stall, stale: row.availability === 'stale', since: Math.min(since, Date.now()),
      startedAt: epoch(row.started_at), turns: row.turns == null ? null : row.turns,
      version: row.version || '', last: row.last ? { tool: row.last.tool || null, text: row.last.text || '' } : null,
      request: turn ? { phase: turn.phase || (wait ? 'queued' : null), compact: !!turn.compact, retries: turn.retries || 0, model: turn.model, startAbs: Date.now() - (turn.age_ms || 0), turn: turn.id, via: turn.via }
        : wait ? { phase: 'queued', compact: false, retries: 0, model: null, startAbs: Date.now() - (wait.waited_ms || 0) } : null,
      ask: row.waiting_for ? askOf(row, SCREEN.get(id)) : null,
      window: row.client_context_window || null,
      seenAt: was.seenAt || Date.now() - LOOK_MS,
    });
  }
  /** the hour of a session from its requests: per minute, working where splice served it a request */
  // a request row names its session by the first eight characters of its id, as the old Sessions page asked for it
  function ticksOf(id) { return perfRows.get(String(id).slice(0, 8)) || []; }
  // A last update is not a start time. Only a request or the known current state can colour a minute.
  function histOf(s) {
    const out = new Array(WIN).fill(null), now = Date.now();
    const bucket = time => WIN - 1 - Math.floor((now - time) / MIN);
    if (!s.ended) out.fill(s.state, Math.max(0, bucket(Math.max(s.startedAt || 0, s.since))));
    for (const k of ticksOf(s.id)) {
      const b = bucket(k.t);
      if (b >= 0 && b < WIN && k.t >= (s.startedAt || 0)) out[b] = 'working';
    }
    if (!s.ended) out[WIN - 1] = s.state;
    return out;
  }
  function historySegments(history) {
    const start = history.findIndex(Boolean);
    if (start < 0) return [];
    return history.slice(start).map(state => state ? { state, share: 1 } : { c: 'var(--track)', share: 1 });
  }

  async function read() {
    // Only the Mod revision shares this beat. Neither a hook nor its listing holds up the teams.
    readMods();
    const [sessions, hd, tm] = await Promise.all([API.get('/api/sessions'), API.get('/api/heads'), API.get('/api/teams'), readTasks()]);
    readOk = sessions.ok; if (sessions.ok) readAt = Date.now();
    if (hd.ok) heads = (hd.body && hd.body.heads) || [];
    if (tm.ok) teamRows = ((tm.body && tm.body.teams) || []).filter(t => !t.archived);
    if (!sessions.ok) { paint(); return; }
    reading = !(sessions.body && sessions.body.reading === false);
    if (!reading) forgetExchanges();
    const lives = new Map(), waits = new Map();
    // a running request is read, and stopped, by the key of the provider it runs on
    const keys = routes();
    const live = await Promise.all(keys.map(k => API.get('/api/heads/' + enc(k) + '/turns/live')));
    live.forEach((r, i) => {
      for (const t of (r.body && r.body.turns) || []) if (t.session && !t.stopped) lives.set(t.session, Object.assign({}, t, { via: keys[i] }));
      for (const w of (r.body && r.body.waiting) || []) if (w.session) waits.set(w.session, w);
    });
    const rows = ((sessions.body && sessions.body.sessions) || []).filter(r => r.session_id);
    const here = new Set();
    GONE.clear();
    for (const row of rows) {
      if (row.availability === 'gone') { GONE.set(row.session_id, row); continue; }
      here.add(row.session_id);
      const before = S.get(row.session_id), was = before && before.state;
      // A kept transcript is read-only until a live client actually returns with this ID.
      if (before?.ended) {
        if (openId === row.session_id) closeOpen();
        else S.delete(row.session_id);
      }
      const s = sessionOf(row, lives, waits);
      if (!S.has(s.id)) S.set(s.id, s);
      if (was && was !== s.state) {
        const kind = { idle: 'finished', working: 'started', needs: 'asked', stalled: 'stuck' }[s.state];
        if (kind) events.push({ t: Date.now(), kind });
      }
    }
    for (const [id, session] of S) {
      if (here.has(id) || session.ended) continue;
      const pending = pendingMoves.get(id);
      events.push({ t: Date.now(), kind: 'left', id });
      if (pending?.waiting) {
        pending.exchange = lastExchange(session, GONE.get(id));
        pending.last = ticksOf(id).at(-1) || pending.last;
        pending.disconnected = Date.now();
      }
      S.delete(id);
      rowEl.get(id)?.remove();
      rowEl.delete(id);
      if (openId === id) closeOpen();
    }
    for (const pending of pendingMoves.values()) {
      if (pending.exchange && here.has(pending.id)) { pending.exchange = null; paintMoves(); }
      else if (pending.openButton) setHidden(pending.openButton, !GONE.has(pending.id));
    }
    syncTeams();
    await readScreens();
    for (const request of pendingMoves.values()) {
      if (!request.waiting || request.sending) continue;
      const session = S.get(request.id);
      if (!here.has(request.id)) {
        // Waiting for a running client is not permission to start another one.
        request.waiting = false;
        request.detail = { owner: 'ended' };
        request.message = 'The session is no longer running here.';
        paintMoves();
      } else if (session.state === 'idle' && !session.ask) {
        sendMove(request, { owner: request.detail.owner });
      }
    }
    renderIfChanged();
    paint();
  }
  /** the open session's suggested tasks and chapters: the only ones the page shows */
  async function readTasks() {
    const id = openId;
    if (!id) return;
    const [st, ch] = await Promise.all([API.get('/api/suggested-tasks?session=' + enc(id)), API.get('/api/chapters?session=' + enc(id))]);
    if (openId !== id) return;
    if (st.ok) suggestedTasks = (st.body && st.body.tasks) || [];
    if (ch.ok) sessionChapters = (ch.body && ch.body.chapters) || [];
  }
  /** the screens of the sessions that wait on him: what each offers to press */
  async function readScreens() {
    const ids = [...S.values()].filter(s => s.state === 'needs' && !askedOf(s.row)).map(s => s.id);
    const wanted = new Set(ids);
    for (const id of [...SCREEN.keys()]) if (!wanted.has(id)) SCREEN.delete(id);
    const got = await Promise.all(ids.map(id => API.get('/api/sessions/' + enc(id) + '/screen')));
    ids.forEach((id, i) => {
      if (got[i].ok) SCREEN.set(id, got[i].body); else SCREEN.delete(id);
      const s = S.get(id); if (s && s.row.waiting_for) s.ask = askOf(s.row, SCREEN.get(id));
    });
  }
  /** each command's requests over the last hour, by session: the sparks, the strips and the band's ticks. They take the
   *  console's performance queue (api.js perfRequest), four at a time inside the daemon's admission, as every page's do. */
  async function readPerf() {
    const since = Date.now() - WIN * MIN;
    const got = await Promise.all(routes().map(k => API.perfRequest('perf:sessions:' + k, 'GET', '/api/perf/turns?' + new URLSearchParams({ head: k, since: String(since), n: '2000', usage: '0' })).then(r => r || { ok: false, body: null })));
    const next = new Map();
    got.forEach(r => {
      for (const hd of (r.body && r.body.heads) || []) for (const row of hd.rows || []) {
        const sid = String(row.session || row.session_id || '').slice(0, 8); if (!sid) continue;
        if (!next.has(sid)) next.set(sid, []);
        next.get(sid).push({
          t: epoch(row.ts) || 0, tokens: row.in_tokens, output: row.out_tokens, cached: row.cached_tokens,
          firstByte: row.first_byte, total: row.total,
        });
      }
    });
    for (const list of next.values()) list.sort((a, b) => a.t - b.t);
    if (got.some(r => r.ok)) perfRows = next;
  }
  async function readAccounts() {
    const r = await API.get('/api/accounts');
    if (r.ok) accounts = (r.body && r.body.accounts) || [];
  }

  /* ---------- teams: splice's own, each slot bound to a session ---------- */
  let teams = [];
  const order = (() => { try { return JSON.parse(localStorage.getItem(ORDER_KEY) || '[]'); } catch (err) { API.recordError('sessions.loadTeamOrder', err); return []; } })();
  function syncTeams() {
    const byId = new Map(teamRows.map(t => [t.id, t]));
    const ids = [...order.filter(id => byId.has(id)), ...teamRows.map(t => t.id).filter(id => !order.includes(id))];
    teams = ids.map(id => {
      const t = byId.get(id), slots = t.slots || [];
      const members = slots.map(sl => sl.session).filter(sid => sid && S.has(sid));
      const lead = (slots.find(sl => sl.lead && sl.session && S.has(sl.session)) || {}).session || null;
      return { id, name: t.name, goal: t.goal || '', repo: t.repo || '', project: t.project ? t.project.name : null, kind: 'team', members, lead, row: t };
    });
    teams.push(...groups(new Set(teams.flatMap(x => x.members))));
  }
  /** The groups the read itself shows among the sessions on no team, as the approved board draws them: the sessions that
   *  share a worktree (one branch's work), then the sessions that share a project, two or more each. They are columns
   *  of what is, never a team splice keeps: the first act on one (a rename, a session dropped on it) makes it a team. */
  function groups(teamed) {
    const free = liveList().filter(s => !teamed.has(s.id));
    const out = [], byTree = new Map(), byProject = new Map();
    for (const s of free) {
      const tree = s.row.repo && s.row.repo.worktree;
      if (tree) { if (!byTree.has(tree)) byTree.set(tree, []); byTree.get(tree).push(s.id); }
    }
    const inTree = new Set();
    for (const [tree, ids] of byTree) if (ids.length >= 2) {
      ids.forEach(i => inTree.add(i));
      const p = S.get(ids[0]).project;
      out.push({ id: 'wt:' + tree, name: tree.split('/').filter(Boolean).pop(), kind: 'worktree', project: p, members: ids, lead: leadOf(ids, p) });
    }
    for (const s of free) if (!inTree.has(s.id) && s.project) { if (!byProject.has(s.project)) byProject.set(s.project, []); byProject.get(s.project).push(s.id); }
    for (const [p, ids] of byProject) if (ids.length >= 2) out.push({ id: 'p:' + p, name: p, kind: 'project', project: p, members: ids, lead: leadOf(ids, p) });
    const urgency = g => Math.min(...g.members.map(rankOf));
    return out.map((g, i) => [g, i]).sort((a, b) => urgency(a[0]) - urgency(b[0]) || a[1] - b[1]).map(x => x[0]);
  }
  /** a group's lead, where its names say so: the session named for the project, or one whose name ends in -lead */
  function leadOf(ids, project) { return ids.find(id => S.get(id).name === project || /-lead$/.test(S.get(id).name)) || null; }
  const inferred = t => t && t.kind !== 'team' && t.kind !== 'loose';
  function teamOf(id) { return teams.find(t => t.members.includes(id)) || null; }
  /** the sessions running now: an ended one opened from history is read, never counted */
  const liveList = () => [...S.values()].filter(s => !s.ended);
  function looseIds() { return [...S.keys()].filter(id => !S.get(id).ended && !teamOf(id)); }
  function rawMembers(id) {
    if (id === 'loose') return looseIds();
    const t = teams.find(x => x.id === id);
    return t ? t.members.filter(i => S.has(i)) : [];
  }
  function rankOf(id) { const s = S.get(id); return s ? RANK[s.state] : 9; }
  function membersOf(id) { return rawMembers(id).slice().sort((a, b) => rankOf(a) - rankOf(b)); }
  function kindLabel(t) {
    const lead = t.lead && S.get(t.lead) ? ' · led by ' + S.get(t.lead).name : '';
    if (t.kind === 'loose') return 'Sessions with no team';
    if (t.kind === 'worktree') return 'Worktree · ' + (t.project || 'no project');
    if (t.kind === 'project') return 'Project' + lead;
    return 'Team you named' + lead;
  }
  function wordOf(s) {
    if (s.state === 'stalled' && s.stall) return s.stall.word + ' · ' + s.stall.detail;
    if (s.state === 'working' && s.request && s.request.phase === 'queued') return 'In line · ' + ago(Date.now() - s.request.startAbs);
    return stateWord(s.state, s.stale) + ' · ' + ago(Date.now() - s.since);
  }
  /** the row's corner holds one short figure, as the approved board does: its turns. What the live request is doing
   *  is the open session's (its rail's Live request), and the state line already says how long it has worked. */
  function ageOf(s) {
    return s.turns != null ? Deck.count(s.turns, 'turn') : '';
  }
  function sayOf(s) {
    if (!reading) return 'Reading conversations is off.';
    return lastSaid(s.last) || (s.state === 'needs' && s.ask ? s.ask.question : 'No output recorded yet.');
  }
  function worstOf(ms) { let w = null; for (const s of ms) if (!w || RANK[s.state] < RANK[w]) w = s.state; return w || 'idle'; }
  function doingOf(ms) {
    if (!ms.length) return '';
    const need = ms.find(s => s.state === 'needs' && s.ask);
    if (need) return 'Needs you: ' + need.ask.question;
    const stall = ms.find(s => s.state === 'stalled' && s.stall);
    if (stall) return stall.stall.word + ': ' + stall.name;
    const w = ms.find(s => s.state === 'working' && lastSaid(s.last));
    if (w) return lastSaid(w.last);
    if (ms.some(s => s.state === 'working')) return 'Working.';
    return 'Idle. Nothing running.';
  }
  function matches(s) {
    const t = (s.name + ' ' + (s.project || '') + ' ' + ((s.last && s.last.text) || '') + ' ' + ((s.ask && s.ask.question) || '')).toLowerCase();
    return t.includes(filterText);
  }
  /** a team's own vitals: its requests per minute over the hour, and its worst state per minute */
  function actOf(ids) {
    const out = new Array(WIN).fill(0), t = Date.now();
    for (const i of ids) for (const k of ticksOf(i)) { const b = WIN - 1 - Math.floor((t - k.t) / MIN); if (b >= 0 && b < WIN) out[b]++; }
    return out;
  }
  function segsOf(ids) {
    const hs = ids.map(i => S.get(i)).filter(Boolean).map(histOf), out = [];
    for (let i = 0; i < WIN; i++) {
      let w = null;
      for (const hist of hs) if (hist[i] && (!w || RANK[hist[i]] < RANK[w])) w = hist[i];
      out.push(w);
    }
    return historySegments(out);
  }

  /* ---------- the view state ---------- */
  let openId = null, openEnded = null, filterText = '';
  let boardY = 0, lookAt = Date.now();
  let F = {}, fleet = {}, lastNeeds = -1, needOnly = false, lastCtx = '', tickN = 0, peersKey = '', boardKey = '';
  const rowEl = new Map();
  const board = $('#board'), convEl = $('#conv'), endEl = $('#endview'), dockEl = $('#dock');
  const peersEl = $('#peers'), workEl = $('#cvWorking'), workSpinEl = $('#cvWorkSpin'), workVerbEl = $('#cvWorkVerb'), workSecsEl = $('#cvWorkSecs');
  const jumpBtn = $('#cvJump'), expandAllBtn = $('#expandAll'), foldGroupsBtn = $('#foldGroups');
  const qIn = $('#q'), qWrap = $('#qwrap'), backBtn = $('#back');
  const redir = $('#redir'), redirIn = $('#redirIn'), stRedir = $('#stRedir');
  const wide = matchMedia('(min-width: ' + Deck.css('--sessions-wide') + ')');
  const side = $('#sessionSide'), index = $('#cvIndex');
  const ins = Deck.inspector(side);
  side.prepend(ins.el);
  ins.el.classList.add('session-picker');

  function providerDot(p) {
    const dot = h('span', 'rl-pdot');
    dot.setAttribute('aria-hidden', 'true');
    if (p) dot.style.setProperty('--pc', p.color);
    return dot;
  }

  /* ---------- collapsed / expanded state for project & team columns (persisted across redraws and reloads) ---------- */
  const foldedCols = (() => {
    try {
      const raw = JSON.parse(localStorage.getItem(FOLDED_KEY) || '{}');
      return raw && typeof raw === 'object' ? new Map(Object.entries(raw).filter(([, v]) => typeof v === 'boolean')) : new Map();
    } catch (err) { API.recordError('sessions.loadFoldedCols', err); return new Map(); }
  })();
  function saveFolded() {
    try { localStorage.setItem(FOLDED_KEY, JSON.stringify(Object.fromEntries(foldedCols))); } catch (err) { API.recordError('sessions.saveFoldedCols', err); }
  }
  function isColFolded(id, quiet) {
    return foldedCols.has(id) ? foldedCols.get(id) : quiet;
  }
  function colMetaList() {
    const ids = ['loose', ...teams.map(t => t.id)];
    return ids.map(id => {
      const ms = rawMembers(id).map(i => S.get(i)).filter(Boolean);
      const quiet = !ms.some(s => s.state === 'needs' || s.state === 'stalled' || s.state === 'working');
      return { id, count: ms.length, quiet, folded: ms.length > 0 && isColFolded(id, quiet) };
    }).filter(x => x.count > 0);
  }
  const anyColFolded = () => colMetaList().some(x => x.folded);
  const allColsFolded = () => { const list = colMetaList(); return list.length > 0 && list.every(x => x.folded); };
  function toggleColFold(col) {
    const id = col && col.dataset.team; if (id === undefined) return;
    const next = !isColFolded(id, col.classList.contains('is-quiet'));
    foldedCols.set(id, next);
    saveFolded();
    paintTeam(col);
    paintHead(counts());
  }
  function toggleFoldGroups() {
    const list = colMetaList();
    if (!list.length) return;
    const collapse = !allColsFolded();
    for (const item of list) foldedCols.set(item.id, collapse);
    saveFolded();
    paint();
  }
  if (foldGroupsBtn) foldGroupsBtn.addEventListener('click', toggleFoldGroups);

  /* ---------- collapsed / expanded state for board rows (persisted across ticks and reloads) ---------- */
  const expandedSaved = (() => {
    try {
      const raw = JSON.parse(localStorage.getItem(EXPANDED_KEY) || '{}');
      return { all: !!raw.all, ids: Array.isArray(raw.ids) ? raw.ids.filter(x => typeof x === 'string') : [] };
    } catch (err) { API.recordError('sessions.loadExpanded', err); return { all: false, ids: [] }; }
  })();
  let expandAll = expandedSaved.all;
  const expandedIds = new Set(expandedSaved.ids);
  function saveExpanded() {
    try { localStorage.setItem(EXPANDED_KEY, JSON.stringify({ all: expandAll, ids: [...expandedIds] })); } catch (err) { API.recordError('sessions.saveExpanded', err); }
  }
  const isExpanded = id => expandAll || expandedIds.has(id);
  function allLiveExpanded() {
    if (anyColFolded()) return false;
    const live = liveList();
    return expandAll || (live.length > 0 && live.every(s => expandedIds.has(s.id)));
  }
  function toggleExpanded(id) {
    if (isExpanded(id)) {
      if (expandAll) {
        expandAll = false;
        expandedIds.clear();
        for (const s of liveList()) if (s.id !== id) expandedIds.add(s.id);
      } else {
        expandedIds.delete(id);
      }
    } else {
      expandedIds.add(id);
    }
    saveExpanded();
    paint();
  }
  function toggleExpandAll() {
    if (allLiveExpanded()) {
      expandAll = false;
      expandedIds.clear();
    } else {
      for (const item of colMetaList()) foldedCols.set(item.id, false);
      saveFolded();
      expandAll = true;
      for (const s of liveList()) expandedIds.add(s.id);
    }
    saveExpanded();
    paint();
  }
  if (expandAllBtn) expandAllBtn.addEventListener('click', toggleExpandAll);

  /* ---------- the moves on teams, each written to splice and said as it answered ---------- */
  function said(res, done, refused) {
    if (res.ok) composer.note('idle', done, 2500);
    else composer.note('stalled', refused + ': ' + why(res), 5000);
    return res.ok;
  }
  /** the team's body as PUT /api/teams/{id} takes it */
  const teamBody = (t, over = {}) => Object.assign({ id: t.row.id, name: t.row.name, goal: t.row.goal || '', repo: t.row.repo || '', slots: t.row.slots || [] }, over);
  async function leaveTeam(id) {
    for (const t of teams) {
      const slot = (t.row.slots || []).find(sl => sl.session === id);
      if (slot) { const r = await API.put('/api/teams/' + enc(t.id) + '/sessions', { bindings: { [slot.id]: null } }); if (!r.ok) return r; }
    }
    return { ok: true };
  }
  async function joinTeam(t, id) {
    const s = S.get(id);
    let slot = (t.row.slots || []).find(sl => !sl.session);
    if (!slot) {
      slot = { id: 'member-' + id.slice(0, 8), role: 'Member', ...SPLICE.slotTarget(s.row), lead: false };
      const put = await API.put('/api/teams/' + enc(t.id), teamBody(t, { slots: [...(t.row.slots || []), slot] }));
      if (!put.ok) return put;
    }
    return API.put('/api/teams/' + enc(t.id) + '/sessions', { bindings: { [slot.id]: id } });
  }
  /** makes a group a splice team named [name], with [extra] joining it, and answers the team splice saved */
  async function makeTeam(g, name, extra) {
    const ids = [...g.members, ...(extra ? [extra] : [])];
    const first = S.get(g.lead || ids[0]);
    const slots = ids.map((sid, i) => ({ id: 'm' + (i + 1), role: sid === g.lead ? 'Lead' : 'Member', ...SPLICE.slotTarget(S.get(sid).row), lead: sid === g.lead }));
    const body = { name, goal: '', repo: (first.row.repo && first.row.repo.root) || first.place, slots };
    const r = await API.put('/api/teams', body, { 'Idempotency-Key': 'console-' + Date.now().toString(36) + Math.random().toString(36).slice(2, 8) });
    if (!r.ok) return r;
    if (extra) { const left = await leaveTeam(extra); if (!left.ok) return left; }
    return API.put('/api/teams/' + enc(r.body.id) + '/sessions', { bindings: Object.fromEntries(ids.map((sid, i) => ['m' + (i + 1), sid])) });
  }
  async function moveSession(id, lane) {
    const g = teams.find(x => x.id === lane);
    if (inferred(g)) {
      said(await makeTeam(g, g.name, id), 'Moved to ' + g.name + ' · now a team', 'Not moved');
      return read();
    }
    if (lane === 'new') return createTeam(id, true);
    const cur = (teamOf(id) || { id: 'loose' }).id;
    if (cur === lane) return;
    let res = await leaveTeam(id);
    if (res.ok && lane !== 'loose') { const t = teams.find(x => x.id === lane); if (t) res = await joinTeam(t, id); }
    said(res, lane === 'loose' ? 'Moved out of its team' : 'Moved to ' + ((teams.find(x => x.id === lane) || {}).name || 'the team'), 'Not moved');
    await read();
  }
  async function createTeam(sid, inline) {
    const s = sid ? S.get(sid) : null;
    const repo = s ? (s.row.repo && s.row.repo.root) || s.place : '';
    const body = { name: 'New team', goal: '', repo, slots: s ? [{ id: 'lead', role: 'Lead', ...SPLICE.slotTarget(s.row), lead: true }] : [] };
    const r = await API.put('/api/teams', body, { 'Idempotency-Key': 'console-' + Date.now().toString(36) + Math.random().toString(36).slice(2, 8) });
    if (!said(r, 'Team made', 'No team made')) return;
    if (sid) { await leaveTeam(sid); await API.put('/api/teams/' + enc(r.body.id) + '/sessions', { bindings: { lead: sid } }); }
    await read();
    if (inline && r.body && r.body.id) nameInline(r.body.id);
  }
  async function disband(id) {
    const r = await API.post('/api/teams/' + enc(id) + '/archive');
    said(r, 'Team disbanded · its sessions stay live', 'Not disbanded');
    await read();
  }
  async function renameTeam(t, v) {
    if (inferred(t)) { said(await makeTeam(t, v), 'Named ' + v + ' · now a team', 'Not named'); return read(); }
    const r = await API.put('/api/teams/' + enc(t.id), teamBody(t, { name: v }));
    said(r, 'Renamed', 'Not renamed');
    await read();
  }
  function reorderTeam(id, x, y) {
    const others = [...board.querySelectorAll('.team[data-team]:not(.loose)')].filter(c => c.dataset.team !== id);
    let best = null, bd = Infinity;
    for (const c of others) {
      const r = c.getBoundingClientRect();
      const d = Math.hypot(x - (r.left + r.width / 2), y - (r.top + r.height / 2));
      if (d < bd) { bd = d; best = c; }
    }
    if (inferred(teams.find(x => x.id === id))) return;
    const ids = others.map(c => c.dataset.team).filter(x => !inferred(teams.find(y => y.id === x)));
    let idx = best && ids.includes(best.dataset.team) ? ids.indexOf(best.dataset.team) : ids.length;
    if (best && ids.includes(best.dataset.team)) { const r = best.getBoundingClientRect(); if (x > r.left + r.width / 2) idx++; }
    ids.splice(idx, 0, id);
    if (ids.join() === teams.filter(t => !inferred(t)).map(t => t.id).join()) return;
    order.splice(0, order.length, ...ids);
    try { localStorage.setItem(ORDER_KEY, JSON.stringify(order)); } catch (err) { API.recordError('sessions.saveTeamOrder', err); }
    syncTeams();
    renderBoard();
    paint();
  }
  function stepLane(id, dir) {
    const lanes = ['loose', ...teams.map(t => t.id)];
    const i = lanes.indexOf((teamOf(id) || { id: 'loose' }).id) + dir;
    if (i < 0 || i >= lanes.length) return;
    moveSession(id, lanes[i]).then(() => { const r = rowEl.get(id); if (r) r.focus({ preventScroll: true }); });
  }
  function colOf(id) { return board.querySelector('.team[data-lane="' + id + '"]'); }
  function nameInline(id) {
    const t = teams.find(x => x.id === id), col = colOf(id);
    if (!t || !col || !col._p) return;
    const inp = h('input', 'team-rename');
    inp.value = t.name; inp.setAttribute('aria-label', 'Team name');
    col._p.nm.replaceWith(inp);
    let done = false;
    const commit = keep => {
      if (done) return; done = true;
      const v = inp.value.trim();
      inp.replaceWith(col._p.nm);
      if (keep !== false && v && v !== t.name) renameTeam(t, v);
    };
    inp.addEventListener('keydown', e => {
      e.stopPropagation();
      if (e.key === 'Enter') { e.preventDefault(); commit(); }
      else if (e.key === 'Escape') { e.preventDefault(); commit(false); }
    });
    inp.addEventListener('blur', () => commit());
    requestAnimationFrame(() => { inp.focus(); inp.select(); });
  }

  /* ---------- an answer: Deck.answer, keyed by its question so it is built once ---------- */
  function waitText(s) { return 'waiting ' + ago(Date.now() - s.since); }
  /** draws what [s] waits on in [box], built again only when it is another question; true when it was built */
  function syncAsk(box, s, compact) {
    if (!s.ask || !s.ask.choices.length) { if (box._k) { box._k = ''; box.replaceChildren(); } return false; }
    const ask = s.ask, k = askKey(ask), built = box._k !== k;
    if (built) {
      box._k = k;
      box.replaceChildren(Deck.answer(ask, { compact: !!compact, waited: waitText(s), onAnswer: (i, label, typed) => answerSession(box, s.id, ask, i, typed) }));
    }
    const w = box.querySelector('.ask-wait'); if (w) setTxt(w, waitText(s));
    return built;
  }
  /** Answers [ask], the question [box] draws, with the choice he picked and the words he typed for it. Words that did
   *  not go are kept in the composer, and what the session waits on once this settles is drawn afresh. */
  async function answerSession(box, id, ask, i, typed) {
    const s = S.get(id); if (!s) return;
    const got = s.ask && askKey(s.ask) === askKey(ask)
      ? await Deck.sendAnswer('/api/sessions/' + enc(id) + '/answer', id, ask, i, typed)
      : { ok: false, said: 'Not answered: it asks something else now' };
    composer.note(got.ok ? 'idle' : 'stalled', got.said, got.ok ? 2500 : 5000);
    if (typed && !got.ok) { if (openId !== id) mention(s); composer.insert(typed); }
    await read();
    if (box._k === askKey(ask)) { box._k = 'answered'; paint(); }
  }

  /* ---------- the board: a column per team ---------- */
  function renderIfChanged() {
    const key = teams.map(t => t.id + ':' + t.name + ':' + t.members.join('.')).join('|') + '#' + looseIds().join('.');
    if (key !== boardKey) renderBoard();
  }
  function renderBoard() {
    boardKey = teams.map(t => t.id + ':' + t.name + ':' + t.members.join('.')).join('|') + '#' + looseIds().join('.');
    const lanes = [{ id: 'loose', name: 'Not in a team', kind: 'loose', project: null, members: [] }, ...teams];
    const cols = lanes.map(t => makeCol(t));
    board.replaceChildren(h('h2', 'board-heading', 'Teams'), ...cols, makeNewCol());
    cols.forEach((col, i) => { col._p.body.replaceChildren(...membersOf(lanes[i].id).map(rowFor)); col._p.key = membersOf(lanes[i].id).join(','); paintTeam(col); });
    fitBoard();
  }
  /* the number of columns that fit the width; the rest reflow onto the next row, never sideways */
  function fitBoard() {
    const n = board.querySelectorAll('.team').length;
    const W = board.clientWidth, minW = Deck.px('--team-min'), gap = Deck.px('--team-gap');
    if (!W || !n) return;
    const cols = Math.max(1, Math.min(n, Math.floor((W + gap) / (minW + gap))));
    board.style.setProperty('--cols', String(cols));
  }
  function makeCol(t) {
    const loose = t.id === 'loose';
    const col = h('section', 'team' + (loose ? ' loose' : ''));
    col.dataset.team = t.id; col.dataset.lane = t.id;
    const hd = h('header', 'team-hd');
    const top = h('div', 'team-top');
    const lamp = h('span', 'team-lamp');
    const idn = h('div', 'team-id');
    const kick = h('div', 'eyebrow team-kick');
    const projDot = h('span', 'team-proj-dot'); projDot.setAttribute('aria-hidden', 'true'); projDot.hidden = true;
    const kickTxt = h('span', 'team-kick-txt');
    kick.append(projDot, kickTxt);
    const nm = h('h2', 'team-name', t.name);
    idn.append(nm, kick);
    const acts = h('div', 'team-acts');
    const chev = h('button', 'team-chev press'); chev.type = 'button';
    chev.dataset.act = 'col-toggle';
    chev.setAttribute('aria-expanded', 'true');
    chev.setAttribute('aria-label', 'Collapse ' + t.name);
    chev.innerHTML = ICON.chev;
    chev.addEventListener('click', e => { e.stopPropagation(); toggleColFold(col); });
    acts.append(chev);
    top.append(lamp, idn, acts);
    if (!loose) {
      hd.dataset.drag = 'team';
      const more = iconBtn('more', 'Actions for ' + t.name);
      more.classList.add('team-more');
      more.addEventListener('click', e => { e.stopPropagation(); teamMenu(t.id, more); });
      acts.append(more);
      nm.title = 'Double-click to rename';
      nm.addEventListener('dblclick', () => nameInline(t.id));
    }
    const counts = h('div', 'team-counts mono');
    const vit = h('div', 'team-vitals');
    const spark = Deck.spark(new Array(WIN).fill(0));
    const stripSlot = h('div', 'team-stripslot rl-history');
    vit.append(spark.el, stripSlot);
    const doing = h('p', 'team-doing');
    const fold = h('button', 'team-fold press'); fold.type = 'button';
    const foldIco = h('span', 'team-fold-ico'); foldIco.setAttribute('aria-hidden', 'true'); foldIco.innerHTML = ICON.chev;
    const foldTxt = h('span', 'team-fold-txt');
    fold.append(foldIco, foldTxt);
    fold.addEventListener('click', e => { e.stopPropagation(); toggleColFold(col); });
    hd.addEventListener('click', e => {
      if (suppress || !col.classList.contains('is-folded')) return;
      if (e.target.closest('button, input')) return;
      toggleColFold(col);
    });
    hd.append(top, counts, vit, doing, fold);
    const body = h('div', 'team-rows');
    col.append(hd, body);
    col._p = { kick: kickTxt, projDot, nm, lamp, chev, counts, spark, stripSlot, doing, fold, foldTxt, body, key: null, n: 0 };
    setTxt(kickTxt, kindLabel(t));
    return col;
  }
  function makeNewCol() {
    const col = h('section', 'team new');
    col.dataset.lane = 'new';
    const b = h('button', 'btn quiet press newteam', 'New team');
    b.type = 'button';
    b.addEventListener('click', () => createTeam(null, true));
    b.insertAdjacentHTML('afterbegin', '<svg class="ico" aria-hidden="true" viewBox="0 0 24 24"><path d="M12 5v14M5 12h14"/></svg>');
    col.append(b);
    return col;
  }
  function paintTeam(col) {
    const id = col.dataset.team; if (id === undefined) return;
    const p = col._p, loose = id === 'loose';
    const t = loose ? null : teams.find(x => x.id === id);
    const ids = rawMembers(id), ms = ids.map(i => S.get(i)).filter(Boolean);
    const c = { working: 0, needs: 0, stalled: 0, idle: 0 };
    ms.forEach(s => { c[s.state]++; });
    const parts = [];
    if (c.needs) parts.push(c.needs + ' need you');
    if (c.stalled) parts.push(c.stalled + ' stalled');
    if (c.working) parts.push(c.working + ' working');
    if (c.idle) parts.push(c.idle + ' idle');
    setTxt(p.counts, parts.join(' · '));
    const worst = ms.length ? worstOf(ms) : 'empty';
    if (col._worst !== worst) {
      col._worst = worst;
      col.classList.toggle('is-empty', !ms.length);
      p.lamp.replaceChildren(ms.length ? Deck.lamp(worst) : h('span', 'team-zero mono', '0'));
    }
    const accent = projAccent(colAccentKey(t, ms));
    if (col._accent !== accent) {
      col._accent = accent;
      col.classList.toggle('has-proj', !!accent);
      if (accent) col.style.setProperty('--proj-accent', accent);
      else col.style.removeProperty('--proj-accent');
      setHidden(p.projDot, !accent);
    }
    const quiet = !c.needs && !c.stalled && !c.working;
    const folded = ms.length > 0 && isColFolded(id, quiet);
    col.classList.toggle('is-quiet', quiet);
    col.classList.toggle('is-folded', folded);
    col.classList.toggle('has-needs', c.needs > 0);
    setTxt(p.kick, ms.length ? kindLabel(t || { kind: 'loose' }) : '');
    setHidden(p.kick.parentElement, !ms.length);
    setHidden(p.body, folded);
    setHidden(p.fold, ms.length === 0);
    setHidden(p.chev, ms.length === 0);
    const expAttr = String(!folded);
    if (p.fold.getAttribute('aria-expanded') !== expAttr) p.fold.setAttribute('aria-expanded', expAttr);
    if (p.chev.getAttribute('aria-expanded') !== expAttr) p.chev.setAttribute('aria-expanded', expAttr);
    const colTitle = (t && t.name) || 'Not in a team';
    const chevLbl = (folded ? 'Expand ' : 'Collapse ') + colTitle;
    if (p.chev._lbl !== chevLbl) { p.chev._lbl = chevLbl; p.chev.setAttribute('aria-label', chevLbl); p.chev.title = chevLbl; }
    setTxt(p.foldTxt, folded ? 'Folded · ' + Deck.count(ms.length, 'session') + ' · show' : 'Collapse');
    setTxt(p.doing, doingOf(ms));
    const activity = actOf(ids);
    p.spark.update(activity);
    p.spark.el.classList.toggle('is-flat', !activity.some(Boolean));
    if (p.n % 5 === 0 || !p.stripped) { p.stripped = true; Deck.stripInto(p.stripSlot, segsOf(ids)); }
    p.n++;
    const key = membersOf(id).join(',');
    if (p.key !== key && !p.body.contains(document.activeElement)) {
      p.key = key;
      p.body.replaceChildren(...membersOf(id).map(rowFor));
    }
  }
  function teamMenu(id, btn) {
    const t = teams.find(x => x.id === id); if (!t) return;
    Deck.openMenu(btn, [
      { label: 'Message the team', sub: '@' + slug(t), run: () => composer.insert('@' + slug(t) + ' ', { team: t.id }) },
      { label: 'Rename', run: () => nameInline(id) },
      '-',
      { label: 'Stop all', sub: 'Working and needs you', run: () => stopMany(t.members) },
      { label: 'Move all to a model', sub: 'Continue on', run: () => pickModel(btn, (p, m) => Promise.all(t.members.map(i => setModelOf(i, p, m))), null) },
      '-',
      ...(inferred(t) ? [] : [{ label: 'Disband team', sub: 'Sessions stay live', danger: true, run: () => disband(id) }]),
    ], 'down');
  }

  /* ---------- a session row in its column: bird's-eye strip + expandable deep-dive ---------- */
  function rowFor(id) {
    let r = rowEl.get(id);
    if (!r) { r = makeRow(id); rowEl.set(id, r); }
    return r;
  }
  function makeRow(id) {
    const row = h('article', 'srow');
    row.tabIndex = 0; row.dataset.sid = id;
    const lampSlot = h('span', 'srow-lamp');
    const nm = h('div', 'srow-nm');
    const st = h('div', 'srow-st');
    const who = h('div', 'srow-who');
    who.append(nm, st);
    const pdot = h('span', 'srow-pdot'); pdot.setAttribute('aria-hidden', 'true');
    const urg = h('span', 'srow-urg', 'Needs input'); urg.hidden = true;
    const age = h('span', 'srow-age mono');
    const chev = h('button', 'srow-chev press'); chev.type = 'button';
    chev.dataset.act = 'toggle';
    chev.setAttribute('aria-expanded', 'false');
    chev.setAttribute('aria-label', 'Expand details');
    chev.innerHTML = ICON.chev;
    chev.addEventListener('click', e => { e.stopPropagation(); toggleExpanded(id); });
    const meta = h('div', 'srow-meta');
    meta.append(urg, pdot, age, chev);
    const top = h('div', 'srow-top');
    top.append(lampSlot, who, meta);

    const ask = h('div', 'srow-ask'); ask.hidden = true;

    const detail = h('div', 'srow-detail');
    detail.inert = true;
    const detailIn = h('div', 'srow-detail-in');
    const say = h('p', 'srow-say');
    const chips = h('div', 'srow-chips');
    const fix = h('button', 'srow-fix press'); fix.type = 'button'; fix.hidden = true;
    const fixNm = h('span', 'srow-fix-nm'), fixSub = h('span', 'srow-fix-sub');
    fix.append(fixNm, fixSub);
    fix.addEventListener('click', e => { e.stopPropagation(); applyFix(id, fix); });

    const acts = h('div', 'srow-acts');
    const actOpen = h('button', 'btn quiet press srow-act', 'Open chat'); actOpen.type = 'button'; actOpen.dataset.act = 'open';
    actOpen.addEventListener('click', e => { e.stopPropagation(); openSession(id); });
    const actMsg = h('button', 'btn quiet press srow-act', 'Message'); actMsg.type = 'button'; actMsg.dataset.act = 'msg';
    actMsg.addEventListener('click', e => { e.stopPropagation(); const s = S.get(id); if (s) mention(s); });
    const actStop = h('button', 'btn quiet press srow-act', 'Stop'); actStop.type = 'button'; actStop.dataset.act = 'stop'; actStop.hidden = true;
    actStop.addEventListener('click', e => { e.stopPropagation(); stopSession(id); });
    acts.append(actOpen, actMsg, actStop);

    detailIn.append(say, chips, fix, acts);
    detail.append(detailIn);
    row.append(top, ask, detail);
    row._p = { lampSlot, nm, st, pdot, urg, age, chev, detail, say, chips, ask, fix, fixNm, fixSub, actStop };
    return row;
  }
  function rowChipsOf(s) {
    const out = [];
    const pr = providerOf(s);
    const model = modelLabel(s);
    if (model) out.push({ k: 'model', text: model, dot: pr ? pr.color : null });
    if (pr) out.push({ k: 'prov', text: pr.name, dot: model ? null : pr.color });
    else out.push({ k: 'prov', text: 'Direct', dot: null });
    const acct = loginNameOf(s);
    if (acct) out.push({ k: 'acct', text: acct, dot: null });
    const proj = s.project && s.worktree ? s.project + ' / ' + s.worktree : (s.project || s.worktree);
    if (proj) out.push({ k: 'proj', text: proj, dot: null, projAccent: projAccent(s.project || (s.row.repo && s.row.repo.root) || s.worktree) });
    if (s.turns != null) out.push({ k: 'turns', text: Deck.count(s.turns, 'turn'), dot: null });
    if (s.request) {
      const r = s.request;
      const phase = r.compact ? 'Compacting' : r.phase === 'streaming' ? 'Streaming' : r.phase === 'queued' ? 'In line' : 'Sent';
      out.push({ k: 'req', text: phase + ' · ' + ago(Date.now() - r.startAbs), dot: null });
    }
    return out;
  }
  function paintRow(row) {
    const s = S.get(row.dataset.sid); if (!s) return;
    const p = row._p;
    if (row._st !== s.state) { row._st = s.state; p.lampSlot.replaceChildren(Deck.lamp(s.state)); }
    row.classList.toggle('is-needs', s.state === 'needs');
    row.classList.toggle('is-stalled', s.state === 'stalled');
    row.classList.toggle('is-open', openId === s.id);
    row.classList.toggle('is-dim', (!!filterText && !matches(s)) || (needOnly && s.state !== 'needs'));
    const exp = isExpanded(s.id);
    if (row._exp !== exp) {
      row._exp = exp;
      row.classList.toggle('is-expanded', exp);
      p.chev.setAttribute('aria-expanded', String(exp));
      p.chev.setAttribute('aria-label', exp ? 'Collapse details' : 'Expand details');
      p.detail.inert = !exp;
    }
    const pr = providerOf(s), pc = pr ? pr.color : 'var(--ink-faint)';
    if (row._pc !== pc) { row._pc = pc; p.pdot.style.setProperty('--pc', pc); }
    const pt = pr ? pr.name : 'Direct';
    if (p.pdot.title !== pt) p.pdot.title = pt;
    setHidden(p.urg, !(s.state === 'needs' && !exp));
    setTxt(p.nm, s.name);
    if (p.nm.title !== s.name) p.nm.title = s.name;
    setTxt(p.st, wordOf(s));
    setTxt(p.age, ageOf(s)); if (p.age.title !== p.age.textContent) p.age.title = p.age.textContent;
    setTxt(p.say, sayOf(s));
    const chips = rowChipsOf(s);
    const chipsSig = chips.map(c => c.k + ':' + c.text + ':' + (c.dot || '') + ':' + (c.projAccent || '')).join('|');
    if (row._chipsSig !== chipsSig) {
      row._chipsSig = chipsSig;
      p.chips.replaceChildren(...chips.map(c => {
        const chip = h('span', 'srow-chip' + (c.projAccent ? ' is-proj' : ''));
        if (c.projAccent) {
          chip.style.setProperty('--proj-accent', c.projAccent);
          const pd = h('span', 'proj-dot'); pd.setAttribute('aria-hidden', 'true'); chip.append(pd);
        } else if (c.dot) {
          const d = h('span', 'srow-pdot'); d.style.setProperty('--pc', c.dot); chip.append(d);
        }
        chip.append(c.text);
        return chip;
      }));
    }
    const need = s.state === 'needs' && !!s.ask && s.ask.choices.length > 0;
    setHidden(p.ask, !need);
    if (need) syncAsk(p.ask, s, true);
    else syncAsk(p.ask, { ask: null });
    /* a stalled session carries its one fix on its own row */
    const f = s.state === 'stalled' ? fixOf(s) : null;
    setHidden(p.fix, !f);
    if (f) { setTxt(p.fixNm, f.label); setTxt(p.fixSub, f.sub); }
    setHidden(p.actStop, s.state !== 'working' && s.state !== 'needs' && s.state !== 'stalled');
  }

  /* ---------- painting: every second, in place. A tick writes only what changed since the last one: the kit's
     sparks, strips and rolling numbers draw nothing when handed what they already show, so a board where nothing
     happened in a second draws nothing in it. ---------- */
  function paint() {
    const c = counts();
    board.classList.toggle('is-vacant', !c.total);
    if (c.needs !== lastNeeds) {
      lastNeeds = c.needs;
      // pressed, the float leaves standing only the sessions waiting on the person; pressed again, every row is back
      if (!c.needs && needOnly) { needOnly = false; $('#needBtn')?.setAttribute('aria-pressed', 'false'); }
      Deck.setNeed(c.needs, 'need you', on => { needOnly = on; if (on) jumpToNeed(); paint(); });
    }
    for (const row of rowEl.values()) paintRow(row);
    board.querySelectorAll('.team[data-lane]').forEach(col => paintTeam(col));
    paintHead(c);
    if (openId && S.has(openId)) { const s = S.get(openId); paintPeers(s); paintWorking(s); paintFacts(); syncDock(s); paintCompBar(s); }
    else { stopWorkSpin(); setHidden(workEl, true); setHidden(compBar, true); if (!openEnded) paintFleet(c); }
    const ctx = JSON.stringify(contextLine());
    if (ctx !== lastCtx) { lastCtx = ctx; composer.refresh(); }
  }
  function counts() {
    const c = { total: liveList().length, working: 0, needs: 0, stalled: 0, idle: 0, silent: 0 };
    for (const s of liveList()) { c[s.state] = (c[s.state] || 0) + 1; if (s.state === 'idle' && s.stale) c.silent++; }
    return c;
  }
  function paintHead(c) {
    const kick = $('#kick'), title = $('#title'), sub = $('#sub');
    const handoff = !openId && !openEnded && !c.total && !filterText && teams.length <= 2 &&
      pendingMoves.size === 1 && !!moveCards.querySelector('.move-exchange') && $('#mods').hidden && !$('#configOff');
    document.body.classList.toggle('is-handoff', handoff);
    if (openId && S.has(openId)) {
      const s = S.get(openId), t = teamOf(openId);
      const context = [...new Set([t?.name, s.project].filter(Boolean))].join(' · ');
      setHidden(kick, !context);
      setTxt(kick, context);
      setTxt(title, s.name);
      const model = h('span', 'head-model');
      model.append(providerDot(providerOf(s)), modelLabel(s) || 'Not through Splice');
      const state = h('span', 'head-state');
      state.append(Deck.lamp(s.ended ? 'ended' : s.state), s.ended ? 'Ended' : stateWord(s.state, s.stale));
      const login = loginNameOf(s);
      Deck.put(sub, login ? [model, h('span', '', login), state] : [model, state]);
    } else if (openEnded) {
      setHidden(kick, true);
      setTxt(title, openEnded);
      Deck.put(sub, [h('span', '', Deck.count(endedIn(openEnded).length, 'ended session'))]);
    } else {
      setHidden(kick, true);
      const waiting = SessionMods.waiting;
      const decisions = [...pendingMoves.values()].filter(move => !move.sending && !move.waiting).length;
      const totalNeed = c.needs + waiting + decisions;
      const attention = [
        c.needs && Deck.count(c.needs, 'session'),
        waiting && Deck.count(waiting, 'Mod item'),
        decisions && Deck.count(decisions, 'model change'),
      ].filter(Boolean).join(' · ') || 'Nothing';
      setTxt(title, attention + (totalNeed > 1 ? ' need you' : ' needs you'));
      const named = teams.filter(x => !inferred(x)).length, grouped = teams.length - named;
      const states = ['working', 'stalled', 'idle'].filter(st => c[st]).map(st => {
        const mark = h('span', 'head-state');
        mark.append(Deck.lamp(st), Deck.fmt(c[st]) + ' ' + st);
        return mark;
      });
      if (!c.total && !handoff) {
        const empty = h('span', 'head-state');
        empty.append(Deck.lamp('idle'), '0 live sessions');
        states.push(empty);
      }
      if (!handoff) states.push(h('span', '', Deck.count(named, 'team')));
      if (grouped) states.push(h('span', '', Deck.count(grouped, 'group')));
      Deck.put(sub, states);
    }
    setHidden(qWrap, !!(openId || openEnded));
    setHidden(backBtn, !(openId || openEnded));
    const reviewing = !!S.get(openId)?.ended && pendingMoves.has(openId);
    setTxt(backBtn, reviewing ? 'Back to model change' : 'Back to teams');
    setHidden(moveCards, !pendingMoves.size || reviewing && pendingMoves.size === 1);
    if (foldGroupsBtn) {
      const hasCols = colMetaList().length > 0;
      setHidden(foldGroupsBtn, !!(openId || openEnded) || !hasCols);
      const allFolded = allColsFolded();
      setTxt(foldGroupsBtn, allFolded ? 'Expand groups' : 'Collapse groups');
      if (foldGroupsBtn._ap !== allFolded) { foldGroupsBtn._ap = allFolded; foldGroupsBtn.setAttribute('aria-pressed', String(allFolded)); }
    }
    if (expandAllBtn) {
      setHidden(expandAllBtn, !!(openId || openEnded) || !c.total);
      const allOpen = allLiveExpanded();
      setTxt(expandAllBtn, allOpen ? 'Collapse all' : 'Expand all');
      if (expandAllBtn._ap !== allOpen) { expandAllBtn._ap = allOpen; expandAllBtn.setAttribute('aria-pressed', String(allOpen)); }
    }
    const status = $('.head .status');
    if (status) {
      const off = readOk === false;
      status.classList.toggle('is-off', off);
      setTxt(status.children[1], off ? 'Not answering' : 'Live');
    }
  }
  function jumpToNeed() {
    if (openId || openEnded) closeOpen();
    const row = board.querySelector('.srow.is-needs');
    if (row) { row.scrollIntoView({ block: 'center', behavior: 'smooth' }); row.focus({ preventScroll: true }); }
  }

  /* the one fix a stalled session gets: another login when signed out, another model at a limit or a failing provider */
  function fixOf(s) {
    if (!s.stall) return null;
    if (s.stall.kind === 'signout') {
      const a = accountList(s).find(x => x.label !== s.account);
      return a ? { label: 'Switch to ' + (a.display_name || a.label), sub: 'Its login is signed out', run: () => setAccountOf(s.id, a.label) } : null;
    }
    if (s.stall.kind !== 'limit' && s.stall.kind !== 'gaveup') return null;
    return { label: 'Continue on…', sub: s.stall.kind === 'limit' ? 'Its model is at a limit' : 'Its provider keeps failing',
      run: anchor => pickModel(anchor, (p, m) => setModelOf(s.id, p, m), s) };
  }
  function applyFix(id, anchor) {
    const s = S.get(id); if (!s) return;
    const f = fixOf(s); if (f) f.run(anchor);
  }

  /* ---------- the right rail with nothing open: the fleet as instruments ---------- */
  function inst(label, valueEl, body, cap) {
    const box = h('div', 'inst');
    const top = h('div', 'inst-top');
    top.append(h('span', 'eyebrow', label));
    if (valueEl) top.append(valueEl);
    box.append(top);
    if (body) box.append(body);
    if (cap) box.append(cap);
    return box;
  }
  function kvRow(label) {
    const row = h('div', 'rl-kv'), v = h('span', 'mono');
    row.append(h('span', 'quiet', label), v);
    return { el: row, v };
  }
  function buildFleet() {
    const R = $('#railR'); R.replaceChildren();
    index.replaceChildren($('#cvSessions'));
    $('#comparison').replaceChildren();
    convEl.prepend(peersEl);
    fleet = { provRows: new Map(), accRows: new Map(), sinceV: {} };
    const sec1 = h('section', 'sec');
    fleet.reqV = h('span', 'inst-v mono'); fleet.reqSpark = Deck.spark(new Array(WIN).fill(0));
    sec1.append(inst('Model calls a minute', fleet.reqV, fleet.reqSpark.el, h('p', 'inst-cap', 'Last hour · calls per minute')));
    const sec2 = h('section', 'sec');
    fleet.wV = h('span', 'inst-v mono'); fleet.wSpark = Deck.spark(new Array(WIN).fill(0));
    sec2.append(inst('Working now', fleet.wV, fleet.wSpark.el, h('p', 'inst-cap', 'Last hour · sessions working')));
    const sec3 = h('section', 'sec');
    fleet.stripSlot = h('div'); fleet.shareCap = h('p', 'inst-cap', 'Share of the last hour');
    sec3.append(inst('Fleet state', null, fleet.stripSlot, fleet.shareCap));
    const sec4 = h('section', 'sec');
    fleet.provBox = h('div', 'rl-prov-list');
    // which providers the live sessions run on; with none live the heading says so rather than standing over nothing
    fleet.provNone = h('p', 'rl-empty', 'No active provider');
    sec4.append(h('h2', 'eyebrow', 'Providers'), fleet.provBox, fleet.provNone);
    const sec5 = h('section', 'sec');
    fleet.accBox = h('div', 'rl-prov-list');
    fleet.accNone = h('div', 'rl-empty rl-no-limit');
    const unavailable = h('span', 'rl-unread-track');
    unavailable.setAttribute('aria-hidden', 'true');
    unavailable.append(glyph('M4 4l16 16M8 4h12v12M4 8v12h12M4 13h8'));
    const accountsLink = h('a', 'btn press', 'View accounts');
    accountsLink.href = 'accounts.html';
    accountsLink.insertAdjacentHTML('beforeend', ICON.open);
    fleet.weekLabel = h('span', 'rl-week-label');
    const weekTrack = h('span', 'rl-week-unknown');
    weekTrack.setAttribute('aria-hidden', 'true');
    weekTrack.append(glyph('M7 19 13 5m-2 14 6-14'));
    fleet.accNone.append(unavailable, fleet.weekLabel, accountsLink, weekTrack);
    sec5.append(h('h2', 'eyebrow', 'Weekly limits'), fleet.accBox, fleet.accNone);
    const sec6 = fleet.changes = h('section', 'sec');
    fleet.sinceCap = h('p', 'inst-cap');
    sec6.append(h('h2', 'eyebrow', 'Since you last looked'), fleet.sinceCap);
    [['finished', 'Finished'], ['started', 'Started'], ['asked', 'Asked you'], ['stuck', 'Got stuck'], ['left', 'Disconnected']].forEach(([k, label]) => {
      const kv = kvRow(label);
      kv.el.classList.add('rl-event');
      kv.track = Deck.meter(0, ['stuck', 'asked', 'left'].includes(k) ? 'var(--vermilion)' : 'var(--prussian)');
      kv.v.before(kv.track);
      fleet.sinceV[k] = kv;
      sec6.append(kv.el);
    });
    const sec7 = h('section', 'sec');
    const ended = h('h2', 'eyebrow');
    fleet.endH = h('span');
    ended.append(fleet.endH);
    fleet.endList = h('div', 'rl-ended');
    sec7.append(ended, fleet.endList);
    fleet.current = [sec1, sec2, sec3, sec4];
    fleet.idle = h('section', 'sec rl-idle');
    const idle = h('p', 'rl-empty', 'No live sessions');
    idle.prepend(glyph('M3 4h18v14H3zM8 21h8M12 18v3M7 9l3 2-3 2m6 0h4'));
    fleet.idle.append(h('h2', '', 'Sessions'), idle);
    for (const [section, path] of [
      [sec5, 'M3 17a9 9 0 1 1 18 0M12 15l5-6M5 21h14'],
      [sec6, 'M4 5v5h5M4 10a8 8 0 1 1 1 7M12 8v5l3 2'],
      [sec7, 'M3 4h18v4H3zm2 4v12h14V8M10 12h4'],
    ]) section.querySelector('h2').prepend(glyph(path));
    R.append(fleet.idle, ...fleet.current, sec5, sec6, sec7);
    fleet.stripDone = false; fleet.endKey = null;
  }
  function paintFleet(c) {
    if (!fleet.reqSpark) return;
    const all = liveList().map(s => s.id);
    setHidden(fleet.idle, !!all.length);
    for (const sec of fleet.current) setHidden(sec, !all.length);
    const reqs = actOf(all);
    fleet.reqSpark.update(reqs);
    fleet.reqSpark.el.classList.toggle('is-flat', !reqs.some(Boolean));
    Deck.roll(fleet.reqV, reqs[WIN - 1]);
    const working = new Array(WIN).fill(0);
    const hists = liveList().map(histOf);
    for (const hist of hists) for (let i = 0; i < WIN; i++) if (hist[i] === 'working') working[i]++;
    fleet.wSpark.update(working);
    fleet.wSpark.el.classList.toggle('is-flat', !working.some(Boolean));
    Deck.roll(fleet.wV, c.working);
    if (!fleet.stripDone || tickN % 5 === 0) {
      fleet.stripDone = true;
      const tot = { working: 0, needs: 0, stalled: 0, idle: 0 };
      for (const hist of hists) for (const st of hist) if (st) tot[st]++;
      const all2 = Object.values(tot).reduce((a, b) => a + b, 0);
      const segs = ['working', 'needs', 'stalled', 'idle'].filter(st => tot[st] > 0).map(st => ({ state: st, share: tot[st] / all2 }));
      Deck.stripInto(fleet.stripSlot, segs);
      setTxt(fleet.shareCap, segs.map(sg => sg.state + ' ' + Deck.pct(sg.share)).join(' · ') + ' · recorded minutes');
    }
    const provs = new Map();
    for (const s of liveList()) { const p = providerOf(s), k = p ? p.id : 'direct'; provs.set(k, { n: ((provs.get(k) || {}).n || 0) + 1, p }); }
    const total = liveList().length || 1;
    setHidden(fleet.provNone, provs.size > 0);
    for (const [k, row] of fleet.provRows) if (!provs.has(k)) { row.row.remove(); fleet.provRows.delete(k); }
    [...provs].sort((a, b) => b[1].n - a[1].n).forEach(([k, { n, p }]) => {
      let row = fleet.provRows.get(k);
      if (!row) {
        row = { ph: h('div', 'ph'), nm: h('span'), v: h('span', 'mono'), m: null, row: h('div', 'rl-prov') };
        const dot = h('span', 'rl-pdot');
        if (p) dot.style.setProperty('--pc', p.color);
        row.nm.append(dot, p ? SPLICE.label(p) : 'Direct');
        row.m = Deck.meter(0, p ? p.color : 'var(--ink-faint)');
        row.ph.append(row.nm, row.v);
        row.row.append(row.ph, row.m);
        fleet.provRows.set(k, row);
        fleet.provBox.append(row.row);
      }
      setTxt(row.v, n + ' · ' + Math.round((n / total) * 100) + '%');
      row.m.set(n / total);
    });
    // each plan login's week, as Accounts reads it: what is left of it, and when it resets
    const weekly = accounts.filter(a => a.seven_day_used_percent != null);
    setHidden(fleet.accNone, weekly.length > 0);
    const accountName = accounts.length === 1 && (accounts[0].display_name || accounts[0].label);
    setTxt(fleet.weekLabel, (accountName ? accountName + ' · ' : '') + 'Usage not reported');
    for (const a of weekly) {
      const key = (a.heads || []).join('+') + '/' + (a.selector_key || a.label);
      let x = fleet.accRows.get(key);
      if (!x) {
        x = { row: h('div', 'rl-prov'), ph: h('div', 'ph'), nm: h('span', 'quiet'), v: h('span', 'mono'), m: Deck.meter(0, 'var(--p-claude)'), sub: h('p', 'rl-sub') };
        x.ph.append(x.nm, x.v); x.row.append(x.ph, x.m, x.sub);
        fleet.accRows.set(key, x); fleet.accBox.append(x.row);
      }
      const left = Math.max(0, 1 - a.seven_day_used_percent / 100);
      setTxt(x.nm, a.display_name || a.label);
      setTxt(x.v, Math.round(left * 100) + '% left');
      x.v.classList.toggle('is-out', left === 0);
      x.m.set(left);
      const reset = a.seven_day_reset_epoch_seconds ? new Date(a.seven_day_reset_epoch_seconds * 1000) : null;
      setTxt(x.sub, reset ? 'Week limit, resets ' + reset.toLocaleString('en-US', { weekday: 'short', hour: 'numeric', minute: '2-digit' }) : 'Week limit');
    }
    // a caption counts no seconds: in its first minute it says so in words, and the page writes nothing for it
    const looked = Date.now() - lookAt;
    const recent = events.filter(e => e.t >= lookAt);
    // A lone departure already has both a decision and an archive link on the handoff board.
    fleet.changes.classList.toggle('is-repeated', recent.length === 1 && recent[0].kind === 'left' && pendingMoves.has(recent[0].id));
    const span = looked < MIN ? 'Under a minute' : ago(looked);
    setTxt(fleet.sinceCap, recent.length ? span : 'No changes · ' + span);
    fleet.sinceCap.classList.toggle('rl-empty', !recent.length);
    for (const [kind, kv] of Object.entries(fleet.sinceV)) {
      const n = recent.filter(e => e.kind === kind).length;
      setHidden(kv.el, !n);
      const share = recent.length ? n / recent.length : 0;
      if (kv.share !== share) { kv.share = share; kv.track.set(share); }
      setTxt(kv.v, Deck.fmt(n));
    }
    const byProj = new Map();
    for (const row of GONE.values()) {
      const project = row.project?.name || 'No project';
      const group = byProj.get(project);
      if (group) group.n++;
      else byProj.set(project, { n: 1, name: names.get(row.session_id) || row.name || row.title, at: epoch(row.updated_at) });
    }
    const endKey = [...byProj].map(([proj, g]) => [proj, g.n, g.n === 1 ? g.name : '', g.at].join(':')).join('|');
    if (endKey !== fleet.endKey) {
      fleet.endKey = endKey;
      setTxt(fleet.endH, 'Ended · ' + GONE.size.toLocaleString('en-US'));
      fleet.endList.replaceChildren(...[...byProj].sort((a, b) => b[1].n - a[1].n).map(([proj, { n, name, at }]) => {
        const b = h('button', 'rl-row press'); b.type = 'button';
        const nm = h('span');
        const accent = proj !== 'No project' ? projAccent(proj) : null;
        if (accent) {
          const dot = h('span', 'rl-proj-dot'); dot.setAttribute('aria-hidden', 'true');
          dot.style.setProperty('--proj-accent', accent);
          nm.append(dot);
        }
        if (!name || n > 1 || proj !== 'No project') nm.append(proj);
        if (n === 1 && name) nm.prepend(h('span', 'rl-last', name));
        b.append(nm);
        if (byProj.size > 1) b.append(Deck.meter(n / GONE.size, accent || 'var(--ink-faint)'), h('span', 'mono', Deck.fmt(n)));
        else {
          b.classList.add('rl-single');
          nm.prepend(glyph('M3 4h18v16H3zM3 9h18M8 14h8'));
          b.append(h('span', 'mono', n === 1 && at ? Deck.clock(at) : Deck.count(n, 'session')));
          b.insertAdjacentHTML('beforeend', ICON.open);
        }
        b.addEventListener('click', () => openEndedView(proj));
        return b;
      }));
    }
  }
  /* ---------- the ended sessions of one project: each opens its kept conversation ---------- */
  const endedIn = proj => [...GONE.values()].filter(r => ((r.project && r.project.name) || 'No project') === proj)
    .sort((a, b) => (epoch(b.updated_at) || 0) - (epoch(a.updated_at) || 0));
  function openEndedView(proj) {
    if (!openId && !openEnded) boardY = window.scrollY;
    openId = null; openEnded = proj;
    showView('ended');
    const rows = endedIn(proj);
    const back = h('button', 'btn press', 'Back to teams'); back.type = 'button';
    back.addEventListener('click', closeOpen);
    const list = h('div', 'rl-ended');
    for (const r of rows.slice(0, 200)) {
      const b = h('button', 'rl-row press'); b.type = 'button';
      b.append(h('span', '', names.get(r.session_id) || r.name || r.title || r.session_id.slice(0, 8)), h('span', 'mono', agoText(Date.now() - (epoch(r.updated_at) || Date.now()))));
      b.addEventListener('click', () => openGone(r));
      list.append(b);
    }
    endEl.replaceChildren(h('p', '', rows.length.toLocaleString('en-US') + ' ended sessions in ' + proj + '. Their conversations are kept.'), list, back);
    window.scrollTo(0, 0);
    paint();
  }
  /** an ended session opens read-only: its conversation, with nothing to steer */
  function openGone(row) {
    const s = sessionOf(Object.assign({}, row, { availability: 'stale', waiting_for: null, status: 'idle' }), new Map(), new Map());
    s.ended = true; s.state = 'idle';
    S.set(s.id, s);
    openSession(s.id);
  }

  /* ---------- the open session: a directory on the desk, teammate pills on smaller screens ---------- */
  function placeSessionTools() {
    if (wide.matches) {
      $('#cvSessions').append(peersEl);
      index.append(F.details, F.rename);
    } else {
      convEl.prepend(peersEl);
      F.actions.before(F.details);
      F.actions.after(F.rename);
    }
    peersEl.setAttribute('aria-label', wide.matches ? 'Sessions' : 'Teammates');
  }
  wide.addEventListener('change', () => {
    if (!openId) return;
    placeSessionTools();
    paintPeers(S.get(openId));
  });

  function paintPeers(s) {
    const t = teamOf(s.id);
    let ids = t ? membersOf(t.id) : [];
    if (wide.matches) {
      const live = liveList();
      setTxt($('#cvCount'), Deck.count(live.length, 'open session'));
      // Keep the open session in sight, then its teammates and the rest in order of urgency.
      ids = [...new Set([s.id, ...ids, ...live.map(x => x.id).sort((a, b) => rankOf(a) - rankOf(b))])];
    }
    setHidden(peersEl, !wide.matches && ids.length <= 1);
    const key = (wide.matches ? 'list:' : 'pills:') + ids.join(',');
    if (key !== peersKey) {
      peersKey = key;
      const rows = ids.map(id => {
        const b = h('button', 'cv-peer press'); b.type = 'button'; b.dataset.id = id;
        b.append(h('span', 'cv-peer-lamp'), h('span', 'cv-peer-nm'));
        if (wide.matches) b.append(h('span', 'cv-peer-model'), h('span', 'cv-peer-state mono'));
        b.addEventListener('click', () => { if (id !== openId) openSession(id); });
        return b;
      });
      if (wide.matches && rows.length > 6) {
        const more = h('details', 'cv-more');
        more.append(h('summary', '', Deck.count(rows.length - 6, 'more session')), ...rows.splice(6));
        rows.push(more);
      }
      peersEl.replaceChildren(...rows);
    }
    for (const pill of peersEl.querySelectorAll('.cv-peer')) {
      const x = S.get(pill.dataset.id); if (!x) continue;
      const cur = x.id === s.id;
      pill.classList.toggle('is-cur', cur);
      if (pill._cur !== cur) {
        pill._cur = cur;
        if (cur) pill.setAttribute('aria-current', 'true');
        else pill.removeAttribute('aria-current');
      }
      const state = x.ended ? 'ended' : x.state;
      if (pill._st !== state) { pill._st = state; pill.querySelector('.cv-peer-lamp').replaceChildren(Deck.lamp(state)); }
      setTxt(pill.querySelector('.cv-peer-nm'), x.name);
      const status = x.ended ? 'Ended' : wordOf(x);
      if (wide.matches) {
        const p = providerOf(x), label = modelLabel(x) || providerName(x);
        if (pill._model !== label || pill._color !== p?.color) {
          pill._model = label;
          pill._color = p?.color;
          pill.querySelector('.cv-peer-model').replaceChildren(providerDot(p), h('span', '', label));
        }
        setTxt(pill.querySelector('.cv-peer-state'), cur && !x.ended && !x.stall ? stateWord(x.state, x.stale) : status);
      }
      const tip = x.name + ' · ' + status;
      if (pill.title !== tip) pill.title = tip;
    }
  }

  let workTimer = 0, workFrame = 0;
  function stopWorkSpin() {
    if (workTimer) { clearInterval(workTimer); workTimer = 0; }
  }
  function startWorkSpin() {
    if (workTimer || REDUCE_MOTION()) return;
    workTimer = setInterval(() => {
      if (!openId || workEl.hidden) { stopWorkSpin(); return; }
      workFrame = (workFrame + 1) % SPIN_FRAMES.length;
      setTxt(workSpinEl, SPIN_FRAMES[workFrame]);
    }, 100);
  }
  function paintWorking(s) {
    const liveTurn = !!readerEl.querySelector('.rv-turn[data-state="live"]');
    const active = !!s && !s.ended && (s.state === 'working' || s.state === 'needs' || liveTurn);
    setHidden(workEl, !active);
    if (!active) { stopWorkSpin(); return; }
    const waiting = s.state === 'needs';
    workEl.classList.toggle('is-waiting', waiting);
    const thinking = !!readerEl.querySelector('.rv-turn[data-state="live"] .rv-thinking-live');
    const verb = waiting ? 'Waiting on you'
      : s.request && s.request.compact ? 'Compacting'
      : thinking ? 'Thinking'
      : s.request && s.request.phase === 'streaming' ? 'Streaming'
      : s.request && s.request.phase === 'queued' ? 'Waiting in line'
      : 'Working';
    setTxt(workVerbEl, verb);
    const since = (s.request && s.request.startAbs) || s.since || Date.now();
    setTxt(workSecsEl, fmtElapsed(Date.now() - since));
    if (!workSpinEl._t) setTxt(workSpinEl, SPIN_FRAMES[0]);
    if (REDUCE_MOTION()) stopWorkSpin(); else startWorkSpin();
  }

  /* the reader: the conversation drawn by the shared session reader (reply-view/, Nov 21, 2026) and read through its
     connector: the transcript's pages, and the reply as it is written (GET /api/sessions/{id}/live). The page keeps
     what is its own around it: its scroll with the newest line in view, the door to earlier messages, the mark of what
     is new since he last looked, the working line, the floating jump pill, and what to say where there is nothing to read. */
  function footTop() {
    let top = window.innerHeight;
    for (const el of [$('#compWrap'), document.querySelector('.switch'), document.querySelector('.need-float')]) {
      const r = el ? el.getBoundingClientRect() : null;
      if (r && r.height && r.top > window.innerHeight / 2) top = Math.min(top, r.top);
    }
    return top;
  }
  /** the room kept between the newest line and the foot: the height the page's lower edge fades over, so the line a
   *  person reads last is never dimmed */
  function footGap() { return Deck.px('--sp-6'); }
  /** the newest thing in the open session: the question it waits on, else the working line when shown, else the last line drawn */
  function newest() { return dockEl.childElementCount ? dockEl : (!workEl.hidden ? workEl : lastDrawn()); }
  /** how far below its resting place the newest line stands: none when it is in sight */
  function belowRest() {
    const last = newest();
    return last ? last.getBoundingClientRect().bottom - (footTop() - footGap()) : 0;
  }
  function nearEnd() { return belowRest() <= Deck.px('--sp-7') * 2; }
  function scrollToEnd(force) {
    if (!force && !nearEnd()) return;
    const dy = belowRest();
    if (dy > 0) { window.scrollBy(0, dy); lastScrollY = window.scrollY; }
  }
  const noteEl = $('#cvNote'), readerEl = $('#cvReader');
  let readerMods = null;
  // a load that failed is asked again by the next conversation opened: only a load that worked is kept
  const readerParts = () => readerMods || (readerMods = Promise.all([import('/reply-view/reply-view.js'), import('/reply-view/connect.js')])
    .then(([r, c]) => ({ mount: r.mount, connect: c.connect }), err => { readerMods = null; throw err; }));
  /** the open conversation: its view and connector, what splice said of its transcript, and whether older pages remain */
  let rd = null;
  /** whether the newest line was in view before the conversation last grew: a reply that streams in keeps it there */
  let atEnd = true, hasUnseen = false, lastScrollY = 0;
  function clearUnseen() { hasUnseen = false; setHidden(jumpBtn, true); }
  addEventListener('scroll', () => {
    if (!openId) return;
    lastScrollY = window.scrollY;
    atEnd = nearEnd();
    if (atEnd && hasUnseen) clearUnseen();
  }, { passive: true });
  if (jumpBtn) jumpBtn.addEventListener('click', () => {
    atEnd = true;
    lastScrollY = 0;
    clearUnseen();
    const dy = belowRest();
    if (dy > 0) window.scrollBy({ top: dy, behavior: REDUCE_MOTION() ? 'auto' : 'smooth' });
  });
  const NOTE = { off: 'Reading conversations is off. Turn it on in Settings', gone: 'No transcript', failed: 'Transcript did not load' };
  function markLine(text, cls) {
    const el = h('div', 'cv-mark' + (cls ? ' ' + cls : ''));
    el.append(h('span', 'rule'), h('span', 'mk-t', text), h('span', 'rule'));
    return el;
  }
  /** above the conversation: that it is being read, why there is none, or the door to earlier messages */
  function paintNote() {
    noteEl.replaceChildren();
    if (!rd) return;
    const st = !reading ? 'off' : rd.state;
    if (st === null) noteEl.append(markLine('Reading the conversation'));
    // a read that fails once the conversation is drawn leaves it standing: the connector asks again by itself
    else if (NOTE[st] && (st !== 'failed' || !rd.drawn)) noteEl.append(markLine(NOTE[st]));
    else if (rd.more) {
      const b = h('button', 'cv-door press'); b.type = 'button';
      b.append(h('span', 'sum-t', 'Earlier messages'), h('span', 'sum-x', 'Show'));
      b.addEventListener('click', async () => {
        const mine = rd;
        if (!mine || !mine.conn || b.disabled) return;
        b.disabled = true;
        // what he is reading stays where it is: the page grows above it
        const y = document.documentElement.scrollHeight - window.scrollY;
        mine.holding = true;
        await mine.conn.earlier();
        mine.holding = false;
        if (rd === mine) window.scrollTo(0, document.documentElement.scrollHeight - y);
        b.disabled = false;
      });
      noteEl.append(b);
    }
    readerEl.hidden = st === 'off' || st === 'gone';
  }
  /** the first messages handed on say which are new since he last looked: where some but not all are, a line stands
   *  above the first of them */
  function markNew(mine, messages) {
    if (mine.marked) return;
    mine.marked = true;
    const fresh = messages.filter(m => (epoch(m.ts) || 0) > mine.seenAt);
    if (!fresh.length || fresh.length === messages.length) return;
    mine.newFrom = Math.min(...fresh.map(m => m.index)); mine.newCount = fresh.length;
  }
  function placeNewMark(mine) {
    if (mine.newFrom == null || mine.newPlaced) return;
    let el = readerEl.querySelector('.rv-history [data-index="' + mine.newFrom + '"]');
    if (!el) return;
    // a chip sits in a tool strip: place the divider above the strip
    const strip = el.closest('.rv-tool-strip');
    if (strip) el = strip;
    // if this item starts its turn group, place the divider above the turn group
    const group = el.parentElement && el.parentElement.classList.contains('rv-turn-group') ? el.parentElement : null;
    if (group && group.firstElementChild === el) el = group;
    mine.newPlaced = true;
    el.before(markLine('New since you last looked · ' + mine.newCount, 'is-new'));
  }
  /** the newest thing drawn: the reply being written, else the last message */
  function lastDrawn() {
    const live = readerEl.querySelector('.rv-live'), hist = readerEl.querySelector('.rv-history');
    return (live && live.lastElementChild) || (hist && hist.lastElementChild) || null;
  }
  function closeReader() {
    stopWorkSpin();
    setHidden(workEl, true);
    clearUnseen();
    if (!rd) return;
    if (rd.conn) rd.conn.close();
    if (rd.view) rd.view.destroy();
    rd = null;
    readerEl.replaceChildren(); noteEl.replaceChildren();
  }
  /** opens [id]'s conversation in the reader; [none] is a session splice holds no transcript for, which is said at once */
  function openReader(id, none) {
    closeReader();
    const s = S.get(id);
    const mine = rd = { id, view: null, conn: null, state: none ? 'gone' : null, more: false, drawn: false, holding: false,
      marked: false, newFrom: null, newCount: 0, newPlaced: false, seenAt: s ? s.seenAt : 0 };
    atEnd = true;
    lastScrollY = 0;
    clearUnseen();
    paintNote();
    if (none || !reading) return;
    readerParts().then(({ mount, connect }) => {
      if (rd !== mine) return;
      mine.view = mount(readerEl, {});
      // Only the reader's display copy gets a name. The transcript and the gateway selector stay untouched.
      const named = m => m.model ? { ...m, model: SPLICE.modelName(m.model, m.head || providerOf(s)?.key) } : m;
      const feed = {
        addHistory: ms => {
          markNew(mine, ms);
          for (const m of ms) mine.lastAt = Math.max(mine.lastAt || 0, epoch(m.ts) || 0);
          mine.view.addHistory(ms.map(named));
        },
        addLive: ev => mine.view.addLive(ev.data?.model ? { ...ev, data: named(ev.data) } : ev),
      };
      mine.conn = connect(feed, {
        session: id,
        onLocked: () => { if (rd === mine) { mine.state = 'failed'; paintNote(); } },
        onEarlier: more => { if (rd === mine) { mine.more = more; paintNote(); } },
        // splice's own words for a read it refused go to the browser's log, never the page
        onState: (st, said) => {
          if (rd === mine) {
            if (st === 'off') forgetExchanges();
            if (st === 'failed' && said) console.warn('conversation ' + id + ': ' + said);
            mine.state = st; paintNote();
          }
        },
      });
    }, () => { if (rd === mine) { mine.state = 'failed'; paintNote(); } });
  }
  readerEl.addEventListener('replyview:change', () => {
    if (!rd) return;
    const first = !rd.drawn; rd.drawn = true;
    placeNewMark(rd);
    if (openId && S.has(openId)) paintWorking(S.get(openId));
    // Re-check scroll position before auto-scrolling: if the reader scrolled up before the async scroll event
    // fired, honour that scroll immediately instead of yanking the viewport back to the bottom.
    if (!first && atEnd && window.scrollY < lastScrollY - 4) { atEnd = nearEnd(); lastScrollY = window.scrollY; }
    if (first) { paintNote(); requestAnimationFrame(revealNewest); }
    else if (atEnd && !rd.holding) scrollToEnd(true);
    else if (!atEnd && !rd.holding && !nearEnd()) { hasUnseen = true; setHidden(jumpBtn, false); }
  });

  /* the question waiting on him: a Deck.answer just above the composer */
  function syncDock(s) {
    if (!syncAsk(dockEl, s, false)) return;
    if (!isTyping()) dockEl.firstElementChild.focus({ preventScroll: true });
    // a question that arrives while the newest line was in sight comes into sight itself
    if (atEnd) scrollToEnd(true);
  }

  /* the open session's facts and actions, as instruments on the right */
  function sessionFact(label, path) {
    const row = kvRow(label);
    row.el.firstChild.insertAdjacentHTML('afterbegin', '<svg class="ico" aria-hidden="true" viewBox="0 0 24 24"><path d="' + path + '"/></svg>');
    return row;
  }
  // With less than a five-minute bucket, show the request instants rather than a flat sparkline.
  function requestRail(ticks, start, now) {
    const rail = h('div', 'request-rail');
    const line = h('div', 'request-line');
    const duration = now - start;
    for (let step = 0; step <= 4; step++) {
      const mark = h('span');
      mark.title = Deck.clock(start + duration * step / 4, true);
      line.append(mark);
    }
    for (const tick of ticks) {
      const pin = h('i');
      pin.title = Deck.clock(tick.t, true);
      pin.style.setProperty('--x', String(duration ? (tick.t - start) / duration : 1));
      line.append(pin);
    }
    rail.append(line, h('span', '', '5 min ago'), h('span', '', 'Now'));
    return rail;
  }
  function buildFacts() {
    const R = $('#railR'); R.replaceChildren(); F = {};
    index.replaceChildren($('#cvSessions'));
    $('#comparison').replaceChildren();
    const s = S.get(openId);
    const sec1 = h('section', 'sec rl-identity');
    F.lede = h('div', 'lede'); F.ledeLamp = h('span', 'lede-lamp'); F.ledeT = h('span');
    F.lede.append(F.ledeLamp, F.ledeT);
    F.model = kvRow('Model'); F.provider = kvRow('Provider'); F.account = kvRow('Account');
    sec1.append(F.lede, F.model.el, F.provider.el, F.account.el);
    const sec2 = h('section', 'sec');
    sec2.hidden = !!s.ended;
    F.stateV = h('span', 'inst-v mono'); F.stateSlot = h('div', 'rl-history');
    F.stateCap = h('p', 'inst-cap');
    F.age = Deck.meter(0, 'var(--ink)');
    F.age.classList.add('rl-elapsed');
    sec2.append(inst('In this state', F.stateV, F.stateSlot, F.stateCap));
    F.stateSlot.after(F.age);
    const sec3 = F.request = h('section', 'sec');
    F.reqV = h('span', 'inst-v mono');
    F.reqBar = h('div', 'rl-reqbar'); F.reqI = h('i'); F.reqBar.append(F.reqI);
    F.reqCap = h('p', 'inst-cap');
    sec3.append(inst('Live request', F.reqV, F.reqBar, F.reqCap));
    const sec4 = h('section', 'sec');
    F.callsSpark = Deck.spark(new Array(12).fill(0)); F.callsV = h('span', 'inst-v mono');
    F.callsCap = h('p', 'inst-cap');
    F.callsRail = h('div', 'rl-short');
    sec4.append(inst('Activity', F.callsV, F.callsSpark.el, F.callsCap));
    F.callsSpark.el.after(F.callsRail);
    const sec5 = h('section', 'sec');
    F.ctx = Deck.meter(0, 'var(--ink)'); F.ctxV = h('span', 'inst-v mono');
    F.ctxCap = h('p', 'inst-cap');
    sec5.append(inst('Context', F.ctxV, F.ctx, F.ctxCap));
    const sec6 = h('section', 'sec rl-facts');
    F.turns = sessionFact('Turns', 'M3 5h15v10H9l-5 4v-4H3zM7 9h7');
    F.started = sessionFact('Started', 'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M12 7v5l4 2');
    F.team = sessionFact('Team', 'M14 8a4 4 0 1 1-8 0 4 4 0 1 1 8 0M3 20a7 6 0 0 1 14 0M17 5a4 4 0 0 1 0 7m1 3q4 1 4 5');
    F.worktree = sessionFact('Worktree', 'M6 3v18m0-5q12 0 12-8m3-3a3 3 0 1 1-6 0 3 3 0 1 1 6 0');
    F.place = sessionFact('Folder', 'M2 5h7l3 3h10v11H2z');
    F.turnMarks = h('span', 'rl-turns');
    F.turnMarks.setAttribute('aria-hidden', 'true');
    F.turns.el.insertBefore(F.turnMarks, F.turns.v);
    F.team.el.classList.add('rl-membership');
    sec6.append(h('h2', 'eyebrow', 'Session details'), F.turns.el, F.started.el, F.team.el, F.worktree.el, F.place.el);
    const sec7 = h('section', 'sec');
    sec7.append(h('h2', 'eyebrow', 'Actions'));
    const acts = h('div', 'rl-acts');
    F.endBtn = rowBtn('End this session', 'Its conversation is kept', () => endSession(openId), true);
    if (!s.ended) acts.append(
      rowBtn('Move to team…', 'A team, or a new one', e => pickTeam(e.currentTarget, openId)),
      rowBtn('Copy messaging command', 'For another session to reach this one', () => copyLine(openId)),
      F.endBtn,
    );
    else acts.append(h('p', 'faint small', 'Ended. Its conversation is kept.'));
    if (!s.ended) {
      const icons = ['M14 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0M3 20a7 6 0 0 1 14 0M19 7v6m-3-3h6',
        'M8 8h12v13H8zM4 16V4h11', 'M12 2v9M7 5a9 9 0 1 0 10 0'];
      Array.from(acts.children).forEach((action, i) => action.prepend(glyph(icons[i])));
    }
    sec7.append(acts);
    const sec8 = h('section', 'sec');
    sec8.append(h('h2', 'eyebrow', 'Name'));
    const rn = h('div', 'rl-rename');
    F.name = h('input'); F.name.id = 'rName'; F.name.setAttribute('aria-label', 'Session name');
    F.name.addEventListener('keydown', e => { e.stopPropagation(); if (e.key === 'Enter') { e.preventDefault(); renameSession(openId, F.name.value); } });
    const rnb = h('button', 'btn quiet press', 'Rename'); rnb.type = 'button';
    rnb.addEventListener('click', () => renameSession(openId, F.name.value));
    rn.append(F.name, rnb);
    F.sendline = h('p', 'rl-send');
    F.sendline.hidden = true;
    sec7.append(F.sendline);
    sec8.append(rn);
    F.tasksSec = h('section', 'sec');
    F.tasksSec.append(h('h2', 'eyebrow', 'Suggested tasks'));
    F.tasksList = h('div', 'rl-tasks');
    F.tasksSec.append(F.tasksList);
    F.tasksSec.hidden = true;
    F.chapsSec = h('section', 'sec');
    F.chapsSec.append(h('h2', 'eyebrow', 'Chapters'));
    F.chapsList = h('div', 'rl-chaps');
    F.chapsSec.append(F.chapsList);
    F.chapsSec.hidden = true;
    F.details = sec6; F.actions = sec7; F.rename = sec8;
    R.append(sec1, F.tasksSec, F.chapsSec, sec2, sec3, sec4, sec5, sec7);
    placeSessionTools();
    F.stripDone = false; F.lamp = null; F.provKey = null; F.tasksSig = ''; F.chapsSig = '';
    F.name.value = s.name;
  }
  /** Do it here sends the task to its session, Dismiss drops it: claimed first, so no other page does it too, then
   *  resolved as what came of it, or released when the session refused it */
  async function actSuggestedTask(task, mode) {
    const at = '/api/suggested-tasks/' + enc(task.task_id);
    if (mode === 'dismissed' && task.state === 'in_flight') {
      const result = await API.post(at + '/resolve', { outcome: 'withdraw' });
      const pending = result.body?.task?.dismiss_on_release;
      said(result, pending ? 'Dismissal saved. A task already sent keeps running.' : 'Suggestion dismissed', 'Check task status');
      await read();
      return;
    }
    const claim = await API.post(at + '/claim', { surface: 'console' });
    if (!claim.ok) { composer.note('stalled', why(claim), 3000); await read(); return; }
    const sent = mode === 'here' ? await API.post('/api/sessions/' + enc(task.session_id) + '/say', { text: task.prompt }) : claim;
    const kept = await API.post(at + '/resolve', { outcome: sent.ok ? mode : 'released' });
    if (!sent.ok) composer.note('stalled', 'Not sent: ' + why(sent), 3500);
    else if (!kept.ok) composer.note('stalled', (mode === 'here' ? 'Sent to this session, but its card stays: ' : 'Not dismissed: ') + why(kept), 5000);
    else composer.note('idle', mode === 'here' ? 'Sent to this session' : 'Dismissed ' + task.title, 2500);
    await read();
  }
  function paintTasksAndChapters(s) {
    if (!F.tasksSec || !F.chapsSec) return;
    const tasks = suggestedTasks.filter(t => t.state === 'pending' || t.state === 'in_flight');
    const tSig = tasks.map(t => t.task_id + ':' + t.state + ':' + !!t.dismiss_on_release).join('|');
    if (tSig !== F.tasksSig) {
      F.tasksSig = tSig;
      F.tasksList.replaceChildren();
      setHidden(F.tasksSec, tasks.length === 0);
      for (const task of tasks) {
        const card = h('div', 'rl-task'); card.dataset.taskId = task.task_id;
        card.append(h('div', 'rl-task-title', task.title || task.task_id));
        if (task.tldr) card.append(h('p', 'rl-task-tldr', task.tldr));
        const btns = h('div', 'rl-task-acts');
        const busy = task.state === 'in_flight';
        const mk = (lbl, mode, cls) => {
          const b = h('button', 'btn press ' + cls, lbl); b.type = 'button'; b.disabled = busy && mode === 'here';
          b.addEventListener('click', () => actSuggestedTask(task, mode));
          return b;
        };
        if (busy) card.append(h('p', 'rl-task-tldr', task.dismiss_on_release
          ? 'Dismissal saved. A task already sent keeps running.' : 'Sending… Dismiss if sending fails.'));
        if (!busy) btns.append(mk('Do it here', 'here', 'primary'));
        if (!task.dismiss_on_release) btns.append(mk(busy ? 'Dismiss if unsent' : 'Dismiss', 'dismissed', 'quiet'));
        card.append(btns);
        F.tasksList.append(card);
      }
    }
    const cSig = sessionChapters.map(c => c.created_at + ':' + c.title).join('|');
    if (cSig !== F.chapsSig) {
      F.chapsSig = cSig;
      F.chapsList.replaceChildren();
      setHidden(F.chapsSec, sessionChapters.length === 0);
      for (const ch of sessionChapters) {
        const row = h('div', 'rl-chap');
        row.append(h('span', 'rl-chap-title', ch.title));
        const ts = epoch(ch.created_at);
        if (ts) row.append(h('span', 'rl-chap-at mono', agoText(Math.max(0, Date.now() - ts))));
        if (ch.summary) row.title = ch.summary;
        F.chapsList.append(row);
      }
    }
  }
  function rowBtn(label, sub, run, danger) {
    const b = h('button', 'rl-row press' + (danger ? ' danger' : '')); b.type = 'button';
    b.append(h('span', 'rl-r-nm', label), h('span', 'rl-r-sub', sub));
    b.addEventListener('click', e => run(e));
    return b;
  }
  function paintFacts() {
    const s = S.get(openId);
    if (!s || !F.model) return;
    if (F.lamp !== s.state) { F.lamp = s.state; F.ledeLamp.replaceChildren(Deck.lamp(s.ended ? 'ended' : s.state)); }
    setTxt(F.ledeT, s.ended ? 'Ended' : s.stall ? wordOf(s) : stateWord(s.state, s.stale));
    setTxt(F.model.v, modelLabel(s) || 'Not through Splice');
    const pr = providerOf(s), pk = pr ? pr.id : s.row.door?.machine || 'none';
    if (F.provKey !== pk) {
      F.provKey = pk;
      F.provider.v.replaceChildren(providerDot(pr), pr ? SPLICE.label(pr) : providerName(s));
    }
    setTxt(F.account.v, loginNameOf(s) || 'Not reported');
    F.account.v.classList.toggle('rl-unknown', !s.account);
    const since = Math.max(s.since, s.startedAt || 0);
    const elapsed = Date.now() - since;
    setTxt(F.stateV, elapsed < 1000 ? 'Just now' : ago(elapsed));
    const firstMinute = elapsed < MIN;
    if (firstMinute && elapsed !== F.elapsed) F.age.set(elapsed / MIN);
    setHidden(F.age, !firstMinute);
    F.elapsed = elapsed;
    if (!F.stripDone || F.firstMinute !== firstMinute || tickN % 5 === 0) {
      F.firstMinute = firstMinute;
      F.stripDone = true;
      const history = historySegments(histOf(s));
      Deck.stripInto(F.stateSlot, history);
      setHidden(F.stateSlot, firstMinute || history.length < 2);
      setTxt(F.stateCap, firstMinute ? 'First minute · 0 to 60 seconds' : 'Since ' + Deck.clock(since) + (history.length < 2 ? '' : ' · minute marks · gaps unreported'));
    }
    setHidden(F.request, !s.request);
    if (s.request) {
      const r = s.request, age = Date.now() - r.startAbs;
      setTxt(F.reqV, ago(age));
      F.reqBar.classList.toggle('is-connect', r.phase !== 'streaming' && !r.compact);
      F.reqI.style.setProperty('--u', String(Math.min(1, age / MIN)));
      setTxt(F.reqCap, (r.compact ? 'Compacting' : r.phase === 'queued' ? 'Waiting in line' : PHASE[r.phase] || 'Sent') + (r.retries ? ' · ' + Deck.count(r.retries, 'retry', 'retries') : ''));
    }
    const t = Date.now();
    const ticks = ticksOf(s.id).filter(k => k.t >= (s.startedAt || 0) && t >= k.t && t - k.t < WIN * MIN);
    const span = Math.min(WIN * MIN, t - (s.startedAt || ticks[0]?.t || t));
    const blocks = new Array(Math.min(12, Math.max(1, Math.floor(span / (5 * MIN)) + 1))).fill(0);
    for (const k of ticks) blocks[blocks.length - 1 - Math.floor((t - k.t) / (5 * MIN))]++;
    const trace = blocks.length > 1 && ticks.length > 0;
    F.callsSpark.el.classList.toggle('is-flat', !trace);
    if (trace) F.callsSpark.update(blocks);
    const short = !trace && !!ticks.length;
    setHidden(F.callsRail, !short);
    if (short && wide.matches) {
      const key = [Math.floor(t / 5000), ...ticks.map(k => k.t)].join(':');
      if (key !== F.railKey) {
        F.railKey = key;
        F.callsRail.replaceChildren(requestRail(ticks, t - 5 * MIN, t));
      }
    }
    setTxt(F.callsV, ticks.length ? Deck.count(ticks.length, 'request') : '');
    F.callsCap.classList.toggle('rl-empty', !ticks.length);
    F.callsCap.classList.toggle('rl-recent', short);
    setTxt(F.callsCap, trace ? 'Requests per 5 min · ' + ago(span) : ticks.length ? 'Latest at ' + Deck.clock(ticks.at(-1).t, true) : 'No recent requests');
    // the room its last request took in its window: what splice was sent, against the window its client reported
    const last = ticksOf(s.id).at(-1), win = s.window || windowOf(s);
    const measured = last?.tokens != null && win;
    F.ctx.classList.toggle('is-missing', !measured);
    F.ctx.classList.toggle('has-input', !!measured && last.tokens > 0);
    if (measured) {
      const u = last.tokens / win;
      F.ctx.set(u);
      setTxt(F.ctxV, windowShare(u));
      setTxt(F.ctxCap, Deck.fmt(last.tokens) + ' of ' + Deck.count(win, 'token'));
    } else {
      F.ctx.set(0);
      setTxt(F.ctxV, '');
      setTxt(F.ctxCap, win ? 'No recent input' : 'Context window not reported');
    }
    setTxt(F.turns.v, s.turns == null ? 'Not reported' : Deck.fmt(s.turns) + (s.row.turns_partial ? '+' : ''));
    // One tick per turn in a short chat. For a longer one, mark whole groups and name the unit.
    if (s.turns !== F.drawnTurns) {
      F.drawnTurns = s.turns;
      const perTick = Math.max(1, Math.ceil(s.turns / 16));
      const marks = [];
      for (let n = 0; n < s.turns; n += perTick) {
        const mark = h('i');
        mark.style.setProperty('--share', Math.min(1, (s.turns - n) / perTick));
        marks.push(mark);
      }
      F.turnMarks.replaceChildren(...marks);
      F.turnMarks.title = Deck.count(perTick, 'turn') + ' per mark';
    }
    setTxt(F.started.v, s.startedAt ? agoText(Date.now() - s.startedAt) : 'Not reported');
    const t2 = teamOf(s.id);
    setTxt(F.team.v, t2 ? t2.name : 'Not in a team');
    F.team.el.classList.toggle('is-solo', !t2);
    setHidden(F.worktree.el, !s.worktree);
    setTxt(F.worktree.v, s.worktree || '');
    setHidden(F.place.el, !s.place);
    setTxt(F.place.v, s.place.split('/').filter(Boolean).pop() || s.place);
    if (F.place.v.title !== s.place) F.place.v.title = s.place;
    paintTasksAndChapters(s);
  }
  const windows = new Map();
  function windowOf(s) {
    const p = providerOf(s);
    return p?.models.find(m => onModel(s, p, m))?.[4] || windows.get(s.head + '/' + s.model) || null;
  }
  async function readWindows() {
    const r = await API.get('/api/models');
    for (const row of (r.body && r.body.heads) || []) for (const m of row.models || []) if (m.id && m.context_window) windows.set(row.head + '/' + m.id, m.context_window);
  }
  function renameSession(id, v) {
    const s = S.get(id), nv = (v || '').trim();
    if (!s || !nv) return;
    keepName(id, nv === (s.row.name || s.row.title) ? '' : nv);
    s.name = nv;
    F.sendline.hidden = true;
    composer.note('idle', 'Renamed in this browser', 2500);
    paint();
  }
  function copyLine(id) {
    const s = S.get(id); if (!s) return;
    F.sendline.hidden = true;
    copyText('SendMessage(to="' + s.name + '")', F.sendline);
  }
  function copyText(line, manual) {
    const fail = () => {
      if (manual) { setTxt(manual, line); manual.hidden = false; }
      composer.note('stalled', 'Could not copy here. Select the line instead', 3000);
    };
    if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(line).then(() => composer.note('idle', 'Copied ' + line, 2500), fail);
    else fail();
  }

  /* ---------- the inspect glass for pickers ---------- */
  let pickerVersion = 0;
  function openPicker(anchor, fill) {
    pickerVersion++;
    ins.openBeside(anchor, fill, document.body, { quiet: ins.open === anchor, keep: $('#comparison') });
    ins.el.querySelector('.pk-row')?.focus({ preventScroll: true });
  }
  function pickRow(label, sub, onClick, checked) {
    const b = h('button', 'pk-row press'); b.type = 'button';
    const left = h('span');
    left.append(h('span', 'nm', label), h('span', 'sub', sub || ''));
    const ck = h('span');
    if (checked) ck.innerHTML = ICON.check;
    b.append(left, ck);
    b.addEventListener('click', onClick);
    return b;
  }
  function glyph(path) {
    const icon = h('span', 'cv-glyph');
    icon.setAttribute('aria-hidden', 'true');
    icon.innerHTML = '<svg class="ico" viewBox="0 0 24 24"><path d="' + path + '"/></svg>';
    return icon;
  }

  // Compare tokens on one scale. Cache reads are part of input, not a third charge.
  // Only draw the last observation; nothing here estimates the next model's cache.
  function requestReading(last) {
    const detail = h('details', 'request-reading');
    detail.open = true;
    const title = h('summary');
    title.append(h('strong', '', 'Last request'), h('span', 'mono', Deck.clock(last.t, true)));
    title.insertAdjacentHTML('beforeend', ICON.chev);
    const figures = h('div', 'request-figures');
    const scale = Math.max(last.tokens || 0, last.output || 0);
    const countable = scale > 0 && scale <= 16;
    if (scale) figures.append(h('div', 'request-axis', countable ? 'One mark per token' : 'Tokens · 0 to ' + Deck.fmt(scale)));
    for (const [label, value] of [['Input', last.tokens], ['Output', last.output]]) {
      const line = h('div', 'request-volume');
      const track = Deck.meter(value && scale ? value / scale : 0, 'var(--ink)');
      track.classList.toggle('is-missing', value == null);
      track.title = value == null ? 'Not reported' : Deck.count(value, 'token');
      if (countable && value != null) {
        track.classList.add('request-marks');
        track.replaceChildren(...Array.from({ length: scale }, (_, i) => h('span', i < value ? 'used' : '')));
      }
      line.append(h('span', '', label), track, h('span', 'mono', value == null ? 'Not reported' : Deck.count(value, 'token')));
      figures.append(line);
    }
    const cache = h('div', 'request-cache');
    const measured = last.cached != null && last.tokens > 0 && last.cached <= last.tokens;
    const dial = shareDial(measured ? last.cached / last.tokens : null);
    if (!measured) {
      dial.append(glyph('M5 5l14 14M4 10a8 8 0 0 0 10 10m6-6A8 8 0 0 0 10 4'));
    }
    cache.append(dial, h('strong', '', 'Read from cache'));
    if (!measured || last.cached) cache.append(h('span', 'mono', last.cached == null ? 'Not reported' : Deck.count(last.cached, 'token')));
    figures.append(cache);
    detail.append(title, figures);
    if (last.total > 0 && last.firstByte != null && last.firstByte >= 0 && last.firstByte <= last.total) {
      const duration = h('div', 'request-duration');
      const track = Deck.meter(last.firstByte / last.total, 'var(--ink)');
      track.title = 'First byte at ' + elapsedLabel(last.firstByte) + ' of ' + elapsedLabel(last.total);
      for (const [label, ms] of [['First byte', last.firstByte], ['Total time', last.total]]) {
        const point = h('span', '', label);
        point.append(h('strong', 'mono', elapsedLabel(ms)));
        duration.append(point);
      }
      duration.append(track);
      detail.append(duration);
    }
    return detail;
  }

  function elapsedLabel(ms) {
    return ms < 1000 ? ms + ' ms' : ms < MIN ? (ms / 1000).toFixed(1) + ' s' : ago(ms);
  }
  function shareDial(share) {
    const dial = h('span', 'request-dial');
    if (share != null) {
      dial.innerHTML = '<svg aria-hidden="true" viewBox="0 0 48 48"><circle cx="24" cy="24"/><circle cx="24" cy="24" pathLength="100"/></svg>';
      dial.style.setProperty('--read-share', String(share * 100));
      dial.append(h('span', 'mono', windowShare(share)));
    }
    return dial;
  }

  function windowShare(ratio) {
    return ratio > 0 && ratio < 0.01 ? '<1%' : Deck.pct(ratio);
  }
  function inputLabel(tokens) {
    return 'Last input: ' + Deck.count(tokens, 'token');
  }
  // Keep a sub-percent input legible without inflating it to a visible fraction of the window.
  function showWindow(slot, tokens, capacity) {
    const ratio = tokens != null && capacity ? tokens / capacity : null;
    const text = capacity ? 'Capacity: ' + Deck.fmt(capacity) + ' context tokens' : 'Context unknown';
    const fit = ratio == null ? '' : ratio >= 1 ? ' · May need compaction' : ' · ' + windowShare(ratio) + ' of window';
    slot.append(h('span', 'sub', text + fit));
    if (ratio != null) {
      if (ratio < 0.01) {
        // A ring shares the true ratio; its label carries amounts smaller than a pixel.
        const comparison = h('span', 'window-share');
        const label = h('span', '', 'Destination window');
        label.append(h('strong', 'mono', Deck.count(capacity, 'token')));
        comparison.setAttribute('aria-label', text + fit);
        comparison.append(shareDial(ratio), label);
        comparison.title = inputLabel(tokens) + ' · ' + text;
        slot.append(comparison);
      }
      const track = Deck.meter(ratio, 'var(--ink)');
      track.classList.toggle('has-input', ratio > 0);
      track.classList.toggle('is-full', ratio >= 1);
      track.title = inputLabel(tokens) + ' · ' + text;
      const ruler = h('span', 'window-ruler');
      ruler.setAttribute('aria-hidden', 'true');
      for (const mark of ['0', '25%', '50%', '75%', '100%']) ruler.append(h('span', '', mark));
      slot.append(track, ruler);
    }
    return text + fit;
  }
  function switchWarning() {
    const warning = h('p', 'model-warning', 'Switching may reread this chat and use more of your plan.');
    warning.prepend(glyph('M12 3L2 21h20L12 3zm0 7v4m0 3v.1'));
    return warning;
  }
  function modelHeading(el, provider, back) {
    const heading = h('div', 'model-heading');
    const title = provider ? 'Continue on ' + SPLICE.label(provider) : 'Continue on';
    el.setAttribute('aria-label', title);
    const name = h('strong', '', title);
    if (provider) name.prepend(providerDot(provider));
    heading.append(name);
    if (back) heading.append(back);
    const close = iconBtn('close', 'Close model picker');
    close.addEventListener('click', () => ins.close());
    heading.append(close);
    el.append(heading);
  }
  async function pickModel(anchor, cb, cur) {
    const version = ++pickerVersion;
    const fresh = await SPLICE.refresh();
    if (version !== pickerVersion || !anchor.isConnected) return;
    const choices = movable();
    const showProviders = () => openPicker(anchor, el => {
      modelHeading(el);
      const list = h('div', 'pick-list');
      if (!fresh || !choices.length) {
        list.append(h('p', 'small', fresh ? 'No terminal models are listed.' : 'Could not read the gateway model list.'),
          pickRow('Refresh models', '', () => pickModel(anchor, cb, cur), false),
          pickRow('Open Gateway', 'Choose which models to serve', () => { location.href = 'gateway.html'; }, false));
      } else for (const p of choices) {
        const sub = p.status === 'quota_full' ? p.detail : Deck.count(p.models.length, 'model');
        const selected = cur && providerOf(cur)?.key === p.key;
        const row = pickRow(SPLICE.label(p), sub, () => showModels(p), selected);
        row.querySelector('.nm').prepend(providerDot(p));
        if (selected) row.classList.add('is-cur');
        list.append(row);
      }
      el.append(list);
    });
    const showModels = p => openPicker(anchor, el => {
      const back = h('button', 'btn quiet press', '← Providers');
      back.type = 'button';
      back.addEventListener('click', showProviders);
      modelHeading(el, p, back);
      const last = cur && ticksOf(cur.id).at(-1);
      const tokens = last?.tokens;
      const single = cur?.model && p.models.length === 1 && !onModel(cur, p, p.models[0]);
      el.append(switchWarning());
      if (cur?.model || tokens != null) {
        const from = h('div', 'model-source');
        if (cur?.model) {
          const name = h('span', single ? 'route-source' : '');
          name.append(providerDot(providerOf(cur)), 'From ' + modelLabel(cur));
          from.append(name);
        }
        if (!single && tokens != null) from.append(h('span', 'model-input mono', inputLabel(tokens)));
        el.append(from);
      }
      const list = h('div', 'pick-list model-choices');
      for (const m of p.models) {
        const same = onModel(cur, p, m);
        const { name } = SPLICE.choiceLabel(p, m[0], m[1]);
        const item = pickRow(name, same ? 'Current model · No change' : '', () => { ins.close(); cb(p, m); }, same);
        if (same) item.classList.add('is-cur');
        else {
          item.lastChild.className = 'model-choose';
          item.lastChild.append(h('span', '', 'Choose'));
          item.lastChild.insertAdjacentHTML('beforeend', '<svg class="ico" aria-hidden="true" viewBox="0 0 24 24"><path d="M4 12h16m-6-6 6 6-6 6"/></svg>');
        }
        if (single) {
          const route = modelRoute({ model: modelLabel(cur), provider: providerOf(cur) }, name, p);
          route.lastChild.querySelector('.move-model').classList.add('nm');
          item.firstChild.replaceChildren(route);
          if (tokens != null) item.firstChild.append(h('span', 'model-input mono', inputLabel(tokens)));
        }
        const fit = showWindow(item.firstChild, tokens, m[4]);
        item.title = m[1] + ' · ' + fit;
        list.append(item);
      }
      el.append(list);
      $('#comparison').replaceChildren(...(last ? [requestReading(last)] : []));
    });
    showProviders();
  }
  /** a session's login by the name /api/accounts gives it, as Accounts names it; its label where splice names no login */
  function loginNameOf(s) {
    if (!s.account) return null;
    const r = accountList(s).find(a => ((a.account_labels && a.account_labels[s.head]) || (a.gateway_labels && a.gateway_labels[s.row.account_provider]) || a.label) === s.account);
    return r ? r.display_name || r.email || r.label : s.account;
  }
  // a session on the gateway's door names no head, so its provider's logins are the ones it can switch between
  function accountList(s) { const p = providerOf(s); return accounts.filter(a => ((a.heads || []).includes(s.head) || (!!p && a.provider === p.key)) && a.credential_present !== false); }
  function pickAccount(anchor, cb, current) {
    const s = S.get(openId); if (!s) return;
    openPicker(anchor, el => {
      el.setAttribute('aria-label', 'Switch account');
      el.append(h('div', 'eyebrow', 'Switch account'));
      const list = h('div', 'pick-list');
      const mine = accountList(s);
      if (!mine.length) list.append(h('p', 'faint small', 'Its command has no other login.'));
      const display = a => a.display_name || a.email || a.label;
      for (const a of mine) {
        const shared = mine.some(other => other !== a && display(other) === display(a));
        const detail = shared ? a.label : '';
        list.append(pickRow(display(a), detail, () => { ins.close(); cb(a.label); }, a.label === current));
      }
      el.append(list);
    });
  }
  function pickTeam(anchor, id) {
    openPicker(anchor, el => {
      el.setAttribute('aria-label', 'Move to team');
      el.append(h('div', 'eyebrow', 'Move to team'));
      const list = h('div', 'pick-list');
      const cur = (teamOf(id) || { id: 'loose' }).id;
      list.append(pickRow('Not in a team', 'Loose', () => { ins.close(); moveSession(id, 'loose'); }, cur === 'loose'));
      teams.forEach(t => list.append(pickRow(t.name, t.members.length + (t.members.length === 1 ? ' session' : ' sessions'), () => { ins.close(); moveSession(id, t.id); }, cur === t.id)));
      list.append(pickRow('New team', 'Starts a team with this session', () => { ins.close(); createTeam(id, false); }, false));
      el.append(list);
    });
  }

  /* ---------- sessions: stop, end, change, each sent where the old console sent it ---------- */
  async function stopSession(id) {
    const s = S.get(id); if (!s) return false;
    const r = s.request && s.request.turn && !SCREEN.has(id)
      ? await API.post('/api/heads/' + enc(s.request.via || s.head) + '/turns/' + enc(s.request.turn) + '/stop')
      : await API.post('/api/sessions/' + enc(id) + '/stop');
    said(r, 'Stopped', 'Not stopped');
    await read();
    return r.ok;
  }
  async function stopMany(ids) {
    const live = ids.filter(i => { const s = S.get(i); return s && s.state !== 'idle'; });
    const got = await Promise.all(live.map(i => API.post('/api/sessions/' + enc(i) + '/stop')));
    const n = got.filter(r => r.ok).length;
    composer.note(n === live.length ? 'idle' : 'stalled', live.length ? 'Stopped ' + n + ' of ' + live.length : 'Nothing was running', 3000);
    await read();
  }
  async function redirectSession(id, text) {
    let r = await API.post('/api/sessions/' + enc(id) + '/stop');
    if (r.ok) r = await API.post('/api/sessions/' + enc(id) + '/say', { text });
    said(r, 'Redirected', 'Not redirected');
    await read();
  }
  // The tab keeps the destination. Only an explicit Wait retries, on the owner the service saw.
  // Stop and Clear are single-use choices. Never put draft text into persistent browser storage.
  const pendingMoves = new Map();
  const moveCards = h('section', 'pending-moves');
  moveCards.setAttribute('aria-label', 'Pending model changes');
  moveCards.setAttribute('aria-live', 'polite');
  moveCards.hidden = true;
  board.before(moveCards);

  // Snapshot only the visible prose of the last turn, just before this reader is torn down.
  // Nothing survives cancellation, a new live client, or turning off transcript reading.
  function lastExchange(session, gone) {
    if (!reading || document.body.classList.contains('locked') || rd?.state === 'off') return null;
    const clip = text => {
      const words = text?.trim() || '';
      return words.length > 320 ? words.slice(0, 319).trimEnd() + '…' : words;
    };
    const last = gone?.last || session.row.last;
    if (rd?.id === session.id && !readerEl.hidden) {
      const group = readerEl.querySelector('.rv-history')?.lastElementChild;
      const prompt = group?.querySelector('.rv-row-user:not(.rv-taken) .rv-user:not(.rv-command)');
      const replies = group?.querySelectorAll('.rv-row-assistant:not(.rv-taken) .rv-assistant .rv-md');
      const reply = replies?.[replies.length - 1];
      if ((prompt || reply) && !(epoch(last?.ts) > rd.lastAt && !last.tool && last.text !== reply?.innerText)) {
        return { user: clip(prompt?.innerText), assistant: clip(reply?.innerText) };
      }
    }
    if (last?.tool || !last?.text || last.kind === 'taken_back') return null;
    // SessionActivity supplies already-redacted, clipped text without a speaker or timestamp.
    if (last.role == null) return { excerpt: clip(last.text) };
    return ['user', 'assistant'].includes(last.role) ? { [last.role]: clip(last.text) } : null;
  }
  function forgetExchanges() {
    let changed = false;
    for (const request of pendingMoves.values()) {
      if (request.exchange) { request.exchange = null; changed = true; }
    }
    if (changed) paintMoves();
  }
  function exchangeView(request) {
    const { user, assistant, excerpt } = request.exchange;
    const box = h('section', 'move-exchange');
    const messages = h('div', 'move-messages');
    const head = h('div', 'cv-index-head');
    head.append(h('h2', '', user && assistant ? 'Last exchange' : 'Last message'));
    if (GONE.has(request.id)) {
      const read = request.openButton = h('button', 'btn quiet press', 'Open conversation');
      read.type = 'button';
      read.insertAdjacentHTML('beforeend', ICON.open);
      read.addEventListener('click', () => openGone(GONE.get(request.id)));
      head.append(read);
    }
    messages.append(head);
    if (excerpt) messages.append(h('blockquote', '', excerpt));
    for (const [label, text] of [['You', user], ['Reply', assistant]]) {
      if (!text) continue;
      const row = h('div', 'move-quote');
      const speaker = h('span', 'quiet', label);
      speaker.prepend(glyph(label === 'You' ? 'M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0M4 21a8 7 0 0 1 16 0' : 'M10 6 4 12l6 6M4 12h10q6 0 6 7'));
      row.append(speaker, h('blockquote', '', text));
      messages.append(row);
    }
    box.append(messages);
    if (request.last) box.append(requestReading(request.last));
    return box;
  }
  function moveEndpoint(model, provider, target) {
    const end = h('span', 'move-end');
    const who = h('span', 'move-provider');
    who.append(providerDot(provider), provider ? SPLICE.label(provider) : 'Direct');
    const direction = h('span', 'move-direction', target ? 'To' : 'From');
    direction.prepend(glyph(target ? 'M4 7l8-4 8 4v10l-8 4-8-4zM4 7l8 4 8-4M12 11v10' : 'M3 4h18v5H3zm2 5v11h14V9M10 13h4'));
    const name = h('span', 'move-model', model);
    // The same model name can be served by both providers. Only the destination is a choice.
    if (target) end.append(direction, name, who);
    else {
      name.prepend(direction, ' ');
      end.append(name, who);
    }
    return end;
  }
  function modelRoute(from, model, provider) {
    const route = h('span', 'move-route');
    if (from) route.append(moveEndpoint(from.model, from.provider, false), glyph('M3 12h18m-7-7 7 7-7 7'));
    route.append(moveEndpoint(model, provider, true));
    return route;
  }
  function paintMoves() {
    moveCards.replaceChildren();
    for (const request of pendingMoves.values()) {
      const { id, model, name, detail, waiting, sending } = request;
      request.openButton = null;
      const card = h('article', 'rl-task move');
      const title = h('h2', 'rl-task-title', name);
      title.prepend(Deck.lamp(sending ? 'working' : waiting ? 'next' : 'needs'));
      const status = waiting ? 'Waiting for this session to become idle. Keep this tab open.' : request.message;
      const interrupted = request.disconnected && detail.owner === 'ended' && !sending;
      const decision = interrupted ? h('div', 'move-decision') : card;
      const plan = interrupted ? h('div', 'move-plan') : card;
      if (interrupted) card.append(decision, plan);
      decision.append(title);
      if (interrupted) {
        const steps = h('ol', 'move-steps');
        const point = (path, label, value) => {
          const step = h('li');
          step.append(glyph(path), h('span', '', label), h('span', 'mono', value));
          return step;
        };
        const duration = request.disconnected - request.waitedAt;
        const start = point('M8 5v14M16 5v14', 'Wait until idle', Deck.clock(request.waitedAt, true));
        const elapsed = h('li', 'move-delay');
        const scale = duration < 1000 ? 1000 : duration < 10000 ? 10000 : Math.ceil(duration / MIN) * MIN;
        const age = Deck.meter(duration / scale, 'var(--ink)');
        age.title = 'Waited ' + elapsedLabel(duration) + ' · 0 to ' + elapsedLabel(scale);
        elapsed.append(h('span', '', 'Waited ' + elapsedLabel(duration)), age, h('span', 'mono', '0–' + elapsedLabel(scale)));
        steps.append(start, elapsed, point('M4 4l16 16M12 5h8v8M5 10v9h10', status, Deck.clock(request.disconnected, true)));
        decision.append(steps, switchWarning());
        plan.append(h('h3', 'move-change', 'Pending model change'));
      } else card.append(h('p', 'rl-task-tldr', sending ? 'Moving the session…' : status));
      plan.append(modelRoute(request.from, model, request.provider));
      if (request.last?.tokens != null) {
        const context = h('div', 'move-window');
        context.append(h('span', 'mono', inputLabel(request.last.tokens)));
        showWindow(context, request.last.tokens, request.capacity);
        plan.append(context);
      }
      if (!sending && !waiting && detail.draft) card.append(h('pre', 'rl-task-tldr move-draft', detail.draft));
      const actions = h('div', 'rl-task-acts');
      const button = (label, act, emphasis = 'quiet') => {
        const b = h('button', 'btn press ' + emphasis, label);
        b.type = 'button';
        if (label === 'Resume in new terminal') b.prepend(glyph('M3 5h18v14H3zM7 9l3 3-3 3m6 0h4'));
        b.addEventListener('click', () => { if (pendingMoves.get(id) === request && !request.sending) act(b); });
        actions.append(b);
      };
      if (!sending && !waiting) {
        if (detail.model_command) {
          card.append(h('pre', 'rl-task-tldr move-draft', detail.model_command));
          button('Copy model command', () => copyText(detail.model_command), 'primary');
        }
        if (detail.when_idle && detail.owner) {
          button('Wait until idle', () => { request.waiting = true; request.waitedAt = Date.now(); paintMoves(); }, detail.model_command ? '' : 'primary');
        }
        if (detail.stop_turn) button('Stop this turn and move', () => sendMove(request, {
          owner: detail.owner, stop_turn: detail.stop_turn
        }));
        if (detail.draft && detail.clear_with) button('Clear shown draft and move', () => sendMove(request, {
          owner: detail.owner, clear: true, draft: detail.draft
        }));
        const retry = detail.owner === 'ended' ? 'Resume in new terminal'
          : detail.reason === 'pane_taken' ? 'Move current session' : 'Retry move';
        button(retry, () => sendMove(request, detail.owner ? { owner: detail.owner } : {}), actions.childElementCount ? 'quiet' : 'primary');
        button('Choose another model', b => pickModel(b, (p, m) => setModelOf(id, p, m), S.get(id)), '');
      }
      if (!sending) button('Cancel move', () => { pendingMoves.delete(id); paintMoves(); });
      decision.append(actions);
      const handoff = h('div', 'move-item');
      handoff.append(card);
      if (reading && detail.owner === 'ended' && request.exchange) handoff.append(exchangeView(request));
      moveCards.append(handoff);
    }
    paintHead(counts());
  }
  async function sendMove(request, choices = {}) {
    if (request.sending || pendingMoves.get(request.id) !== request) return;
    request.sending = true;
    paintMoves();
    const r = await API.post('/api/sessions/' + enc(request.id) + '/continue', { ...request.target, ...choices });
    if (pendingMoves.get(request.id) !== request) return;
    request.sending = false;
    if (r.ok) {
      pendingMoves.delete(request.id);
      composer.note('idle', (r.body?.unchanged ? 'Already on ' : 'Ready on ') + request.model, 2500);
    } else {
      request.detail = r.body || {};
      request.message = why(r);
      request.waiting = request.waiting && !!request.detail.when_idle && request.detail.owner === choices.owner;
    }
    paintMoves();
    if (r.ok) await read();
    else if (!request.waiting) moveCards.scrollIntoView({ block: 'nearest' });
  }
  function setModelOf(id, p, m) {
    const previous = pendingMoves.get(id);
    if (previous?.sending) return;
    if (onModel(S.get(id), p, m)) {
      pendingMoves.delete(id);
      paintMoves();
      composer.note('idle', 'Already on ' + m[0], 2500);
      return;
    }
    // Keep the displayed handoff intelligible if the live row disappears while we wait.
    const source = S.get(id);
    const request = { id, model: m[0], name: source?.name || previous?.name || id, target: SPLICE.target(m),
      exchange: !source && reading ? previous?.exchange : null,
      from: source ? { model: modelLabel(source) || 'Not through Splice', provider: providerOf(source) } : previous?.from,
      provider: p, capacity: m[4], last: ticksOf(id).at(-1) || previous?.last,
      waiting: false, sending: false, detail: {} };
    pendingMoves.set(id, request);
    return sendMove(request, previous?.detail.owner === 'ended' ? { owner: 'ended' } : {});
  }
  async function setAccountOf(id, label) {
    const s = S.get(id); if (!s) return;
    // by the key of the provider the session runs on, which the auth routes answer for a provider with no head
    const p = providerOf(s), key = (p && p.route) || s.head;
    const r = await API.post('/api/auth/' + enc(key) + '/switch', { label, session: id });
    said(r, 'Switched to ' + label, 'Not switched');
    await read();
  }
  /** End acts on its one press: ending a session is the owner's act (Nov 19, 2026) */
  async function endSession(id) {
    const r = await API.post('/api/sessions/' + enc(id) + '/end', { confirm: true });
    said(r, 'Ended', 'Not ended');
    if (r.ok) closeOpen();
    await read();
  }
  function showView(mode) {
    // Keyboard navigation does not fire an outside pointerdown. Retire both an in-flight catalog
    // and the old buttons immediately, before the inspector's exit transition can dispatch a choice.
    pickerVersion++;
    ins.close();
    ins.el.replaceChildren();
    ins.el.hidden = true;
    board.hidden = mode !== 'board';
    SessionMods.show(!board.hidden);
    convEl.hidden = mode !== 'conv';
    endEl.hidden = mode !== 'ended';
    document.body.classList.toggle('is-conv', mode === 'conv');
    setHidden(compBar, mode !== 'conv');
    $('#steer').hidden = mode === 'conv' && S.get(openId) && S.get(openId).ended;
  }
  function revealNewest() {
    const last = newest();
    window.scrollTo(0, 0);
    if (!last) { lastScrollY = 0; return; }
    const gap = Deck.px('--sp-4');
    const r = last.getBoundingClientRect();
    const roof = Deck.px('--top-clear');
    const dy = Math.min(r.bottom - (footTop() - footGap()), r.top - (roof + gap));
    if (dy > 0) window.scrollTo(0, dy);
    lastScrollY = window.scrollY;
  }

  function openSession(id, held) {
    if (!S.has(id)) return;
    const fromBoard = !openId && !openEnded;
    if (fromBoard) { boardY = window.scrollY; lookAt = Date.now(); }
    if (openId && openId !== id && S.get(openId)) S.get(openId).seenAt = Date.now();
    openId = id; openEnded = null;
    doorDone = id;
    if (doorId() !== id) history.replaceState(history.state, '', '#' + enc(id));
    showView('conv');
    const s = S.get(id);
    dockEl._k = ''; dockEl.replaceChildren();
    openReader(id, !!held);
    suggestedTasks = []; sessionChapters = [];
    readTasks().then(paint);
    paintPeers(s);
    buildFacts();
    paint();
    requestAnimationFrame(revealNewest);
    if (!REDUCE_MOTION()) convEl.animate([{ opacity: 0, transform: 'translateY(' + Deck.px('--sp-4') + 'px)' }, { opacity: 1, transform: 'none' }], { duration: Deck.px('--dur') * 1.2, easing: 'cubic-bezier(0.2, 0.8, 0.2, 1)' });
  }
  const REDUCE_MOTION = () => matchMedia('(prefers-reduced-motion: reduce)').matches;
  function closeOpen() {
    if (!openId && !openEnded) return;
    if (openId && S.get(openId)) { S.get(openId).seenAt = Date.now(); if (S.get(openId).ended) S.delete(openId); }
    openId = null; openEnded = null; peersKey = '';
    closeReader();
    if (location.hash) history.replaceState(history.state, '', location.pathname + location.search);
    doorDone = '';
    showView('board');
    buildFleet();
    paint();
    window.scrollTo(0, boardY);
  }

  /* ---------- the composer: the open session, a @team or a @session; with nothing open, the manager ---------- */
  function contextLine() {
    if (openId && S.has(openId)) {
      const s = S.get(openId);
      return { state: s.state, text: ['To ' + s.name, modelLabel(s) || 'direct', loginNameOf(s)].filter(Boolean).join(' · ') };
    }
    if (document.body.classList.contains('is-handoff')) return { state: 'idle', text: 'To Splice Manager' };
    const c = counts();
    const named = teams.filter(x => !inferred(x)).length;
    return { state: c.total ? 'serving' : 'idle', text: 'To the manager · ' + Deck.count(c.total, 'live session') + (named ? ' in ' + Deck.count(named, 'team') : '') };
  }
  function mentionList() {
    const out = teams.filter(t => t.members.length).map(t => {
      const ms = t.members.map(i => S.get(i)).filter(Boolean);
      const st = ms.some(s => s.state === 'needs') ? 'needs' : ms.some(s => s.state === 'working') ? 'working' : 'idle';
      return { label: '@' + slug(t), sub: 'Team · ' + ms.length + (ms.length === 1 ? ' session' : ' sessions'), state: st, insert: '@' + slug(t) + ' ', target: { team: t.id } };
    });
    for (const s of S.values()) if (!s.ended) out.push({ label: '@' + s.name, sub: (s.project || 'no project') + ' · ' + s.state, state: s.state, insert: '@' + s.name + ' ', target: { session: s.id } });
    return out;
  }
  const mention = s => composer.insert('@' + s.name + ' ', { session: s.id });
  // what a mention may not run on into: @chart is no mention in @chart-lead, @chart/a.ts or @chart.ts
  const RUNS_ON = /^(?:[\p{L}\p{N}_/-]|\.[\p{L}\p{N}])/u;
  /** The sessions [text] goes to: at each @, the mention he picked there by its own id, else the longest name typed
   *  there, spaces and all; and the open session where the text names none. refused says why it can go to nobody: a
   *  picked mention that has ended since, a name several sessions share, or a message that opens on an unknown name. */
  function targetsOf(text, picked) {
    const ids = new Set(), longest = (a, b) => b.at.length - a.at.length;
    const live = list => list.filter(id => S.has(id) && !S.get(id).ended);
    const picks = picked.map(p => ({ at: p.text.toLowerCase(), to: p.target })).reverse().sort(longest);
    const named = new Map();
    for (const s of liveList()) { const at = '@' + s.name.toLowerCase(); named.set(at, [...(named.get(at) || []), s.id]); }
    const typed = [...teams.map(t => ({ at: '@' + slug(t), to: live(t.members) })), ...[...named].map(([at, to]) => ({ at, to, shared: to.length > 1 }))]
      .filter(x => x.to.length).sort(longest);
    // past: where the last mention ended, since a name can hold an @ of its own, which addresses nobody
    let refused = null, past = 0;
    const nobody = at => 'no running session or team is ' + at;
    for (const m of text.matchAll(/(^|\s)(?=@)/g)) {
      const start = m.index + m[1].length, said = text.slice(start), low = said.toLowerCase();
      if (start < past) continue;
      const fits = x => low.startsWith(x.at) && !RUNS_ON.test(low.slice(x.at.length));
      const i = picks.findIndex(fits);
      if (i >= 0) {
        const [{ at, to }] = picks.splice(i, 1), team = teams.find(t => t.id === to.team);
        past = start + at.length;
        const reached = live(team ? team.members : [to.session]);
        if (reached.length) reached.forEach(id => ids.add(id)); else refused = nobody(said.slice(0, at.length));
        continue;
      }
      const hit = typed.find(fits);
      if (hit && hit.shared) refused = hit.to.length + ' sessions are named ' + said.slice(1, hit.at.length) + '. Pick one from the @ list';
      else if (hit) hit.to.forEach(id => ids.add(id));
      if (hit) { past = start + hit.at.length; continue; }
      const word = /^@[\p{L}\p{N}_-]+/u.exec(said);
      if (word && !m.index && !m[1] && !RUNS_ON.test(said.slice(word[0].length))) refused = nobody(word[0]);
    }
    if (!ids.size && openId && !S.get(openId).ended) ids.add(openId);
    return { ids: [...ids], refused };
  }
  function runCommand(text) {
    const cmd = text.slice(1).trim().split(/\s+/)[0].toLowerCase();
    const refused = said => ({ state: 'stalled', said });
    if (cmd === 'help') { composer.note('serving', 'Commands: /stop, /end, /continue, /switch, /rename, /team', 6000); return null; }
    if (!openId) return refused('Open a session first, then /' + cmd);
    if (cmd === 'stop') stopSession(openId);
    else if (cmd === 'end') endSession(openId);
    else if (cmd === 'continue') $('#stModel').click();
    else if (cmd === 'switch') $('#stAcct').click();
    else if (cmd === 'rename') { const el = $('#rName'); if (el) el.focus(); }
    else if (cmd === 'team') pickTeam($('#stMsg'), openId);
    else return refused('No command /' + cmd);
    return null;
  }
  /** what he typed, whole, to each session it names (POST say), or to the manager's session with nothing open. Words
   *  only some of them took are not handed back as refused: sent again, they would reach the others twice. */
  async function sendTo(ids, text) {
    if (!ids.length) return SPLICE.manager.say(text);
    const to = ids.map(id => S.get(id).name);
    const got = await Promise.all(ids.map(id => API.post('/api/sessions/' + enc(id) + '/say', { text })));
    const bad = to.filter((_, i) => !got[i].ok);
    read();
    if (!bad.length) return { state: 'idle', said: ids.length === 1 ? 'Sent' : 'Sent to ' + ids.length + ' sessions' };
    const reason = why(got.find(r => !r.ok));
    if (bad.length === ids.length) return { state: 'stalled', said: 'Not sent: ' + reason };
    return { state: 'needs', said: 'Sent to ' + (ids.length - bad.length) + ' of ' + ids.length + ' sessions. Not sent to ' + bad.join(', ') + ': ' + reason };
  }
  function onSend({ text, picked }) {
    if (text.charAt(0) === '/') return runCommand(text);
    const { ids, refused } = targetsOf(text, picked);
    return refused ? { state: 'stalled', said: 'Not sent: ' + refused } : sendTo(ids, text);
  }
  const compWrap = $('#compWrap');
  const compBar = h('div', 'cv-comp-bar');
  compBar.id = 'cvCompBar';
  compBar.hidden = true;
  const compBarLamp = h('span', 'cv-comp-lamp');
  const compBarLbl = h('span', 'cv-comp-lbl', 'Replying to');
  const compBarName = h('span', 'cv-comp-name');
  const compBarProj = h('span', 'cv-comp-proj'); compBarProj.hidden = true;
  const compBarProjDot = h('span', 'proj-dot'); compBarProjDot.setAttribute('aria-hidden', 'true');
  const compBarProjTxt = h('span', 'cv-comp-proj-txt');
  compBarProj.append(compBarProjDot, compBarProjTxt);
  compBar.append(compBarLamp, compBarLbl, compBarName, compBarProj);
  if (compWrap) compWrap.prepend(compBar);
  function paintCompBar(s) {
    if (!compBar || !s) return;
    setHidden(compBar, false);
    const st = s.ended ? 'ended' : s.state;
    if (compBar._st !== st) { compBar._st = st; compBarLamp.replaceChildren(Deck.lamp(st)); }
    setTxt(compBarLbl, s.ended ? 'Viewing ended' : 'Replying to');
    setTxt(compBarName, s.name);
    const proj = s.project || s.worktree || '';
    const acc = projAccent(s.project || (s.row.repo && s.row.repo.root) || s.worktree);
    setHidden(compBarProj, !proj || !acc);
    if (proj && acc) {
      if (compBarProj._acc !== acc) { compBarProj._acc = acc; compBarProj.style.setProperty('--proj-accent', acc); }
      setTxt(compBarProjTxt, proj);
    }
  }
  const composer = Deck.composer(compWrap, {
    commands: [
      ['stop', 'Stop the open session'], ['end', 'End the open session'], ['continue', 'Continue it on another model'],
      ['switch', 'Switch its account'], ['rename', 'Rename it'], ['team', 'Move it to a team'], ['help', 'What these do'],
    ],
    mentions: mentionList,
    context: contextLine,
    placeholder: 'Write a message, @mention a session or use / for actions',
    workingText: 'Sending',
    onSend,
    onStop: () => { if (openId) stopSession(openId); },
  });

  /* ---------- the steering row: message, redirect, continue on another model, switch account, stop ---------- */
  $('#stMsg').addEventListener('click', () => composer.focus());
  stRedir.addEventListener('click', () => {
    const open = redir.hidden;
    redir.hidden = !open;
    stRedir.setAttribute('aria-expanded', String(open));
    if (open) redirIn.focus();
  });
  redir.addEventListener('submit', e => {
    e.preventDefault();
    const text = redirIn.value.trim();
    if (!text || !openId) return;
    redirectSession(openId, text);
    redirIn.value = '';
    redir.hidden = true;
    stRedir.setAttribute('aria-expanded', 'false');
  });
  $('#stModel').addEventListener('click', e => { const s = S.get(openId); if (s) pickModel(e.currentTarget, (p, m) => setModelOf(s.id, p, m), s); });
  $('#stAcct').addEventListener('click', e => { const s = S.get(openId); if (s) pickAccount(e.currentTarget, a => setAccountOf(openId, a), s.account); });
  $('#stStop').addEventListener('click', () => { if (openId) stopSession(openId); });

  /* ---------- drag: a session between teams, a team along the header ---------- */
  let drag = null, suppress = false, scrollTimer = 0, lastY = 0;
  function laneAt(x, y) { const el = document.elementFromPoint(x, y); return el ? el.closest('.team[data-lane]') : null; }
  function hoverLane(x, y) {
    const col = laneAt(x, y);
    board.querySelectorAll('.team.is-over').forEach(c => { if (c !== col) c.classList.remove('is-over'); });
    if (col) col.classList.add('is-over');
  }
  function startGhost(e) {
    const base = drag.kind === 'row' ? drag.src : drag.src.querySelector('.team-hd');
    const r = base.getBoundingClientRect();
    const g = base.cloneNode(true);
    g.classList.add('drag-ghost');
    g.removeAttribute('tabindex');
    g.style.setProperty('width', r.width + 'px');
    document.body.append(g);
    drag.ghost = g;
    drag.ox = e.clientX - r.left;
    drag.oy = e.clientY - r.top;
    drag.src.classList.add('is-dragsrc');
  }
  function dragMove(e) {
    if (!drag) return;
    lastY = e.clientY;
    if (!drag.on) {
      if (Math.hypot(e.clientX - drag.x0, e.clientY - drag.y0) < Deck.px('--sp-2')) return;
      drag.on = true;
      startGhost(e);
      document.body.classList.add('is-dragging');
      scrollTimer = setInterval(autoScroll, 30);
    }
    drag.ghost.style.setProperty('left', (e.clientX - drag.ox) + 'px');
    drag.ghost.style.setProperty('top', (e.clientY - drag.oy) + 'px');
    if (drag.kind === 'row') hoverLane(e.clientX, e.clientY);
  }
  function dragEnd(e) {
    window.removeEventListener('pointermove', dragMove);
    window.removeEventListener('pointerup', dragEnd);
    window.removeEventListener('pointercancel', dragEnd);
    clearInterval(scrollTimer);
    const d = drag; drag = null;
    document.body.classList.remove('is-dragging');
    board.querySelectorAll('.is-over').forEach(c => c.classList.remove('is-over'));
    if (!d || !d.on) return;
    if (d.ghost) d.ghost.remove();
    d.src.classList.remove('is-dragsrc');
    suppress = true; setTimeout(() => { suppress = false; }, 80);
    if (e.type === 'pointercancel') return;
    if (d.kind === 'row') {
      const col = laneAt(e.clientX, e.clientY);
      if (!col) return;
      const lane = col.dataset.lane;
      if (lane === 'new') createTeam(d.id, true);
      else if (lane !== (teamOf(d.id) || { id: 'loose' }).id) moveSession(d.id, lane);
    } else reorderTeam(d.id, e.clientX, e.clientY);
  }
  function autoScroll() {
    if (!drag || !drag.on) return;
    const edge = Deck.px('--top-clear'), vh = window.innerHeight, step = Deck.px('--sp-4');
    if (lastY < edge) window.scrollBy(0, -step);
    else if (lastY > vh - edge) window.scrollBy(0, step);
  }
  board.addEventListener('pointerdown', e => {
    if (e.button !== 0 || e.target.closest('button, input, form, .ask')) return;
    const row = e.target.closest('.srow'), hd = e.target.closest('.team-hd');
    if (row) drag = { kind: 'row', id: row.dataset.sid, src: row, x0: e.clientX, y0: e.clientY, on: false };
    else if (hd && hd.dataset.drag === 'team') drag = { kind: 'team', id: hd.closest('.team').dataset.team, src: hd.closest('.team'), x0: e.clientX, y0: e.clientY, on: false };
    else return;
    lastY = e.clientY;
    window.addEventListener('pointermove', dragMove);
    window.addEventListener('pointerup', dragEnd);
    window.addEventListener('pointercancel', dragEnd);
  });
  board.addEventListener('click', e => {
    if (suppress) return;
    const row = e.target.closest('.srow');
    if (!row || e.target.closest('button, input, form, .ask')) return;
    openSession(row.dataset.sid);
  });
  board.addEventListener('keydown', e => {
    const row = e.target.closest && e.target.closest('.srow');
    if (!row || e.target !== row) return;
    if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); openSession(row.dataset.sid); }
    else if (e.altKey && (e.key === 'ArrowLeft' || e.key === 'ArrowRight')) { e.preventDefault(); stepLane(row.dataset.sid, e.key === 'ArrowLeft' ? -1 : 1); }
  });
  document.addEventListener('keydown', e => {
    const typing = isTyping();
    if (e.key === 'Escape' && !e.defaultPrevented && !typing && (openId || openEnded)) closeOpen();
    if (e.key === '/' && !openId && !openEnded && !typing) { e.preventDefault(); qIn.focus(); }
    if (/^[1-9]$/.test(e.key) && openId && !typing) {
      const box = dockEl.firstElementChild;
      if (box && box.classList.contains('ask')) { e.preventDefault(); box.dispatchEvent(new KeyboardEvent('keydown', { key: e.key, bubbles: false })); }
    }
  });

  /* ---------- search: names, projects, what they are on; ended sessions through splice's history ---------- */
  let searchTimer = 0;
  qIn.addEventListener('input', () => {
    filterText = qIn.value.trim().toLowerCase();
    paint();
    clearTimeout(searchTimer);
    searchTimer = setTimeout(searchPast, 400);
  });
  async function searchPast() {
    const q = filterText;
    const box = $('#pastHits') || (() => { const el = h('section', 'team loose past'); el.id = 'pastHits'; return el; })();
    if (!q) { box.remove(); return; }
    const r = await API.get('/api/sessions/history?limit=50&query=' + enc(q));
    if (q !== filterText) return;
    const rows = r.ok && r.body && Array.isArray(r.body.sessions) ? r.body.sessions.filter(x => x.session_id && !S.has(x.session_id)) : [];
    const hd = h('header', 'team-hd'), top = h('div', 'team-top'), idn = h('div', 'team-id');
    idn.append(h('div', 'eyebrow team-kick', 'Ended · matching ' + q), h('h2', 'team-name', rows.length + (rows.length === 1 ? ' session' : ' sessions')));
    top.append(h('span', 'team-lamp'), idn); hd.append(top);
    const body = h('div', 'team-rows');
    for (const row of rows) {
      const b = h('button', 'rl-row press'); b.type = 'button';
      b.append(h('span', 'rl-r-nm', names.get(row.session_id) || row.name || row.title || row.session_id.slice(0, 8)),
        h('span', 'rl-r-sub', ((row.project && row.project.name) || 'No project') + ' · ' + agoText(Date.now() - (epoch(row.updated_at) || Date.now()))));
      b.addEventListener('click', () => openGone(row));
      body.append(b);
    }
    if (!r.ok) body.append(h('p', 'faint small', 'History not read: ' + why(r)));
    box.replaceChildren(hd, body);
    if (!box.isConnected) board.append(box);
  }
  backBtn.addEventListener('click', closeOpen);
  new ResizeObserver(() => fitBoard()).observe(board);
  // The last line rests on the actual footer, including any wrapped target or growing draft.
  new ResizeObserver(([entry]) => {
    $('#field').style.setProperty('--cv-footprint', entry.borderBoxSize[0].blockSize + 'px');
  }).observe(compWrap);

  /* ---------- the clock, and the reads on their own clocks ---------- */
  function setClock() { setTxt($('#clock'), readOk === false && readAt ? 'last read ' + agoText(Date.now() - readAt) : Deck.clock()); }
  const once = (fn) => { let busy = false; return async () => { if (busy || document.hidden || document.body.classList.contains('locked')) return; busy = true; try { await fn(); } finally { busy = false; } }; };
  const readNow = once(read), readMods = once(SessionMods.read);
  const perfNow = once(async () => { await readPerf(); await readAccounts(); });
  function tick() {
    tickN++;
    if (tickN % 60 === 0) events = events.filter(e => e.t > Date.now() - 130 * MIN);
    paint();
    setClock();
  }

  /* ---------- a door to one session by its address (sessions.html#<id>, as Teams and Activity link it) ---------- */
  const doorId = () => decodeURIComponent(location.hash.replace(/^#/, ''));
  let doorDone = '';
  async function openDoor() {
    const id = doorId();
    if (!id || id === doorDone || readOk === null) return;
    doorDone = id;
    if (S.has(id)) return openSession(id);
    const past = GONE.get(id) || (await (async () => {
      const r = await API.get('/api/sessions/history?limit=5&query=' + enc(id));
      return r.ok && r.body && Array.isArray(r.body.sessions) ? r.body.sessions.find(x => x.session_id === id) : null;
    })());
    if (past) return openGone(past);
    // splice knows no session by this id: the conversation's place says so, and Back leads to the board
    const s = sessionOf({ session_id: id, name: null, title: null, availability: 'stale', status: 'idle' }, new Map(), new Map());
    s.ended = true; s.name = id.slice(0, 8);
    S.set(id, s);
    openSession(id, true);
  }
  addEventListener('hashchange', () => { doorDone = ''; openDoor(); });

  /* ---------- start ---------- */
  SessionMods.onChange(() => paintHead(counts()));
  buildFleet();
  renderBoard();
  paint();
  setClock();
  (async () => { await SPLICE.ready; await readNow(); openDoor(); await perfNow(); readWindows(); paint(); })();
  setInterval(tick, 1000);
  setInterval(readNow, READ_MS);
  setInterval(perfNow, PERF_MS);
  addEventListener('splice:signed-in', () => { readNow(); perfNow(); });
})();
