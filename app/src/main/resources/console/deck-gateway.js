/* Gateway: Night Deck console page for the Splice gateway (`/door`), per-subscription model serving filters
   (`Latest only` · `All` · `Off` with per-model overrides that never block new API-discovered models),
   terminal and Desktop starting models, and live gateway behavior defaults.
   Reads GET /api/gateway; writes PATCH /api/gateway/models, POST /api/gateway/refresh, and PATCH /api/gateway/defaults. */
(() => {
  'use strict';
  const { $, h } = Deck;
  const READ_MS = 5000;
  const AUTO_EXPAND_LIMIT = 12;
  const why = res => (res.status === 0 ? 'splice is not answering' : (res.body && (res.body.error || res.body.reason)) || 'splice answered ' + res.status);
  const typing = () => { const a = document.activeElement; return a && /^(INPUT|TEXTAREA|SELECT)$/.test(a.tagName); };

  let state = { data: null, readOk: null, error: '' };
  let search = '', filterMode = 'all', previewOpen = false, copyFeedback = '', refreshing = false;
  // A model save carries its provider's whole filter and every save answers with the whole page, so one runs at a time:
  // its controls are disabled until it answers. saves counts their starts and answers, so a read can tell it is older.
  let saving = false, saves = 0;
  // Reads can answer out of order; one asked before the newest that has answered is dropped.
  let asked = 0, answered = 0;
  // banner.again: Claude Desktop folders still hold the model list from before the save, so the note offers another try
  let banner = { tone: '', text: '' }, drawnDigest = '';
  const expanded = new Map();
  // a search opens every provider it finds; these he closed since he typed it
  const closedInSearch = new Set();

  function say(el, v) { if (el && el.textContent !== v) el.textContent = v; }
  function fmtCtx(n) {
    if (!n || n <= 0) return '';
    if (n >= 1000000) return `${(n / 1000000).toFixed(n % 1000000 === 0 ? 0 : 1)}M`;
    if (n >= 1000) return `${Math.round(n / 1000)}k`;
    return String(n);
  }
  function authLabel(kind, desktopOnly) {
    if (desktopOnly) return 'Desktop only';
    if (!kind) return '';
    if (kind === 'client') return 'Claude login';
    if (kind === 'api-key') return 'API key';
    if (kind.includes('oauth') || kind.includes('session')) return 'Subscription';
    return kind;
  }
  function wrapperBadge(status) {
    if (status === 'current') return { cls: 'is-ok', text: 'Wrapper current', fallbackTitle: 'Code-tab wrapper is current' };
    if (status === 'partial') return { cls: 'is-warn', text: 'Wrapper partial', fallbackTitle: 'Code-tab wrapper needs updating (`splice desktop wrapper --install`)' };
    if (status === 'other_wrapper') return { cls: 'is-warn', text: 'Other wrapper', fallbackTitle: 'Another Code-tab wrapper is configured (`splice desktop wrapper --install`)' };
    if (status === 'unreadable') return { cls: 'is-bad', text: 'Wrapper unreadable', fallbackTitle: 'Code-tab wrapper settings could not be read' };
    return { cls: 'is-warn', text: 'Wrapper not installed', fallbackTitle: 'Code-tab wrapper is not installed (`splice desktop wrapper --install`)' };
  }
  function seatdBadge(desk) {
    if (!desk.seatd_installed) {
      return { cls: 'is-warn', text: 'without seatd', title: desk.seatd_detail || 'Run splice setup --update to add seatd' };
    }
    const text = desk.seatd_version
      ? `seatd ${desk.seatd_version}`
      : desk.seatd_source === 'system' ? 'seatd on PATH' : 'seatd installed';
    const title = desk.seatd_path ? `seatd at ${desk.seatd_path}` : '';
    return { cls: 'is-ok', text, title };
  }
  function accountBadge(provider) {
    if (provider.account_status === 'ready') return { cls: 'is-ok', text: 'Ready' };
    if (provider.account_status === 'quota_full') return { cls: 'is-warn', text: provider.account_detail || 'Quota full' };
    return { cls: 'is-bad', text: 'Needs sign-in' };
  }
  function isExpanded(provider) {
    if (search.trim()) return !closedInSearch.has(provider.key);
    if (expanded.has(provider.key)) return expanded.get(provider.key);
    const hasOverrides = (provider.enabled_ids || []).length > 0 || (provider.disabled_ids || []).length > 0;
    return hasOverrides || (provider.models || []).length <= AUTO_EXPAND_LIMIT;
  }

  async function read() {
    const before = saves, mine = ++asked, res = await API.get('/api/gateway');
    if (saves !== before || mine < answered) return;
    answered = mine;
    state.readOk = res.ok && Array.isArray(res.body?.providers);
    if (state.readOk) {
      state.data = res.body;
      state.error = '';
    } else {
      state.error = res.ok ? 'splice sent an answer this page could not read' : why(res);
    }
    paintHead();
    drawIfChanged();
  }

  async function refreshModelsNow() {
    if (refreshing) return;
    refreshing = true;
    banner = { tone: '', text: 'Refreshing models from provider APIs…' };
    drawIfChanged();
    try {
      const res = await API.post('/api/gateway/refresh', {});
      banner = res.ok ? { tone: 'is-ok', text: 'Refreshed live models from provider APIs' } : { tone: 'is-err', text: why(res) };
      if (res.ok) await read();
    } finally {
      refreshing = false;
      paintHead();
      drawIfChanged();
    }
  }

  /** Saves [payload] and draws the page its answer carries, with the banner [done] makes of that answer. */
  async function save(path, payload, text, done) {
    saving = true;
    saves++;
    banner = { tone: '', text };
    drawIfChanged();
    const res = await API.patch(path, payload);
    saving = false;
    saves++;
    if (res.ok) {
      state.data = res.body;
      state.readOk = true;
      state.error = '';
    }
    banner = res.ok ? done(res.body) : { tone: 'is-err', text: why(res) };
    paintHead();
    drawIfChanged();
  }
  const patchModels = (payload, okText) => save('/api/gateway/models', payload, 'Saving model filter…', body => (body.not_published?.length
    ? { tone: 'is-warn', text: `${okText}. Saved, but Claude Desktop was not updated: ${body.not_published.join('; ')}`, again: true }
    : { tone: 'is-ok', text: okText }));
  /** Writes the saved model list into the Claude Desktop folders again. */
  async function publishAgain() {
    banner = { tone: '', text: 'Updating Claude Desktop…' };
    drawIfChanged();
    const res = await API.post('/api/desktop/publish', {});
    banner = res.ok ? { tone: 'is-ok', text: 'Claude Desktop has the saved model list' } : { tone: 'is-err', text: `Claude Desktop was not updated: ${why(res)}`, again: true };
    drawIfChanged();
  }
  const patchDefaults = (payload, label) => save('/api/gateway/defaults', payload, `Saving ${label}…`, body => ((body.restart_required || []).length
    ? { tone: 'is-warn', text: `${label} saved — takes effect after splice restarts` }
    : { tone: 'is-ok', text: `${label} applied live` }));

  function paintHead() {
    const ey = $('#gwEyebrow'), st = $('#gwStatus'), d = state.data;
    if (d) {
      const nProv = (d.providers || []).length;
      const nOut = (d.unbuilt_providers || []).length;
      say(ey, `${d.total_served_models} of ${d.total_discovered_models} models served · ${Deck.count(nProv, 'provider')}${nOut ? ' · ' + nOut + ' could not start' : ''}`);
    } else {
      say(ey, state.readOk === false ? (state.error || 'splice is not answering') : 'Gateway configuration');
    }
    const serving = d && d.total_served_models > 0;
    const lampState = state.readOk === false ? 'stalled' : serving ? 'working' : 'idle';
    if (st._state !== lampState) {
      st._state = lampState;
      st.replaceChildren(Deck.lamp(lampState), h('span'), h('span', 'faint', '·'), h('span'));
    }
    say(st.children[1], state.readOk === false ? 'Not answering' : !d ? 'Loading' : serving ? 'Serving' : 'No models served');
    say(st.lastElementChild, Deck.clock());
  }

  function drawIfChanged() {
    const digest = JSON.stringify({
      data: state.data, readOk: state.readOk, error: state.error,
      search, filterMode, previewOpen, copyFeedback, banner, saving, refreshing,
      expanded: [...expanded.entries()], closed: [...closedInSearch],
    });
    if (digest === drawnDigest) return;
    drawnDigest = digest;
    draw();
  }

  function draw() {
    const body = $('#gwBody'), d = state.data;
    if (!d) {
      const msg = state.readOk === false ? (state.error || 'splice is not answering') : 'Loading gateway configuration…';
      body.replaceChildren(h('p', 'faint', msg));
      return;
    }
    // a refresh that finishes while the filter is being typed in draws a new box, which takes the cursor over
    const typed = document.activeElement, at = typed && typed.classList.contains('gw-search') ? [typed.selectionStart, typed.selectionEnd] : null;
    body.replaceChildren(overviewStrip(d), catalogPanel(d), defaultsPanel(d));
    const box = at && body.querySelector('.gw-search');
    if (box) { box.focus({ preventScroll: true }); box.setSelectionRange(...at); }
  }

  function overviewStrip(d) {
    const strip = h('section', 'gw-summary');
    strip.setAttribute('aria-label', 'Gateway overview');

    // 1. Door endpoint
    const sDoor = h('div', 'gw-stat');
    sDoor.append(h('span', 'gw-stat-label', 'Door endpoint'));
    const urlRow = h('div', 'gw-stat-url');
    urlRow.append(h('code', '', d.door_url || '—'));
    const copyBtn = h('button', 'btn quiet press', copyFeedback || 'Copy');
    copyBtn.type = 'button';
    copyBtn.setAttribute('aria-label', 'Copy door endpoint');
    copyBtn.addEventListener('click', async () => {
      try { await navigator.clipboard.writeText(d.door_url || ''); copyFeedback = 'Copied'; }
      catch (err) { API.recordError('gateway.copyDoorUrl', err); copyFeedback = 'Copy failed'; }
      drawIfChanged();
      setTimeout(() => { copyFeedback = ''; drawIfChanged(); }, 1800);
    });
    urlRow.append(copyBtn);
    sDoor.append(urlRow, h('div', 'gw-stat-sub', `Control port ${d.control_port || '—'}`));

    // 2. Models served
    const sModels = h('div', 'gw-stat');
    const providers = d.providers || [];
    const allLatest = providers.length > 0 && providers.every(p =>
      (p.mode || 'latest') === 'latest' && !(p.enabled_ids || []).length && !(p.disabled_ids || []).length
    );
    const servedSub = !d.total_discovered_models ? 'No models discovered'
      : d.total_served_models === d.total_discovered_models
      ? 'All discovered models'
      : allLatest ? 'Latest per family (default)' : 'Filtered live on /door/v1/models';
    sModels.append(
      h('span', 'gw-stat-label', 'Models served'),
      h('div', 'gw-stat-val', `${d.total_served_models} / ${d.total_discovered_models}`),
      h('div', 'gw-stat-sub', servedSub),
    );

    // 3. Terminal claude lane
    const term = d.terminal || {};
    const sTerm = h('div', 'gw-stat');
    const termSub = h('div', 'gw-stat-sub');
    termSub.append(h('span', 'gw-pill ' + (term.lane === 'door' ? 'is-ok' : 'is-warn'), term.lane === 'door' ? 'Door' : 'Head'));
    if (term.starting_model_label || term.starting_model) {
      termSub.append(h('span', '', term.starting_model_label || term.starting_model));
    }
    sTerm.append(
      h('span', 'gw-stat-label', 'Terminal claude'),
      h('div', 'gw-stat-val', term.lane === 'door' ? 'Gateway door' : 'Legacy head'),
      termSub,
    );

    // 4. Claude Desktop
    const desk = d.desktop || {};
    const sDesk = h('div', 'gw-stat');
    const deskSub = h('div', 'gw-stat-sub');
    const sb = seatdBadge(desk);
    const sPill = h('span', 'gw-pill ' + sb.cls, sb.text);
    if (sb.title) sPill.title = sb.title;
    deskSub.append(sPill);
    if (desk.enabled) {
      const wb = wrapperBadge(desk.managed_policy_status);
      const wPill = h('span', 'gw-pill ' + wb.cls, wb.text);
      wPill.title = desk.managed_policy_detail || wb.fallbackTitle;
      deskSub.append(wPill);
    }
    sDesk.append(
      h('span', 'gw-stat-label', 'Claude Desktop'),
      h('div', 'gw-stat-val', desk.enabled ? 'On' : 'Off'),
      deskSub,
    );

    if (desk.enabled && desk.seatd_detail) sDesk.append(h('div', 'gw-stat-sub', desk.seatd_detail));
    strip.append(sDoor, sModels, sTerm, sDesk);
    return strip;
  }

  function catalogPanel(d) {
    const panel = h('section', 'gw-panel');
    panel.setAttribute('aria-label', 'Subscription and provider models');
    const head = h('div', 'gw-panel-head');
    const title = h('div', 'gw-panel-title');
    title.append(
      h('h2', '', 'Subscription & provider models'),
      h('span', 'gw-panel-sub', 'Choose which models each subscription advertises on /door/v1/models. Existing sessions keep working even if a model is hidden.'),
    );
    head.append(title);

    if (banner.text) {
      const note = h('div', 'gw-note ' + banner.tone, banner.text);
      note.setAttribute('role', 'status');
      if (banner.again) {
        const again = h('button', 'btn quiet press', 'Update Claude Desktop again');
        again.type = 'button';
        again.addEventListener('click', publishAgain);
        note.append(' ', again);
      }
      head.append(note);
    }
    panel.append(head);

    // Toolbar
    const bar = h('div', 'gw-toolbar');
    const left = h('div', 'gw-toolbar-left');
    const input = h('input', 'gw-search');
    input.type = 'search';
    input.placeholder = 'Filter models or providers…';
    input.setAttribute('aria-label', 'Filter models or providers');
    input.value = search;
    input.addEventListener('input', () => {
      search = input.value;
      closedInSearch.clear();
      const listEl = $('#gwProviders');
      if (listEl && state.data) fillProviders(listEl, state.data);
      else drawIfChanged();
    });

    const filt = segmented([
      { v: 'all', label: 'All' },
      { v: 'served', label: 'Served only' },
      { v: 'hidden', label: 'Hidden only' },
    ], filterMode, 'Filter visibility', v => { filterMode = v; drawIfChanged(); });
    left.append(input, filt);

    const right = h('div', 'gw-toolbar-right');
    const refreshBtn = h('button', 'btn quiet press', refreshing ? 'Refreshing…' : 'Refresh models');
    refreshBtn.type = 'button';
    refreshBtn.disabled = refreshing;
    refreshBtn.addEventListener('click', refreshModelsNow);

    const latestAll = h('button', 'btn quiet press', 'Reset all to Latest');
    latestAll.type = 'button';
    latestAll.disabled = saving;
    latestAll.addEventListener('click', () => patchModels({ preset: 'latest' }, 'Reset all providers to Latest only (default)'));

    const serveAll = h('button', 'btn quiet press', 'Serve all models');
    serveAll.type = 'button';
    serveAll.disabled = saving;
    serveAll.addEventListener('click', () => patchModels({ preset: 'all' }, 'Switched all providers to serve every discovered model'));

    const prevBtn = h('button', 'btn quiet press', previewOpen ? 'Hide /door/v1/models' : 'Preview /door/v1/models');
    prevBtn.type = 'button';
    prevBtn.addEventListener('click', () => { previewOpen = !previewOpen; drawIfChanged(); });

    right.append(refreshBtn, latestAll, serveAll, prevBtn);
    bar.append(left, right);
    panel.append(bar);

    if (previewOpen) panel.append(previewBox(d));

    // Provider cards
    const list = h('div', 'gw-providers');
    list.id = 'gwProviders';
    fillProviders(list, d);
    panel.append(list);
    return panel;
  }

  function fillProviders(list, d) {
    list.replaceChildren();
    const q = search.trim().toLowerCase();
    const providers = d.providers || [];
    let rendered = 0;
    providers.forEach(p => {
      const card = providerCard(p, q);
      if (card) { list.append(card); rendered++; }
    });
    // a provider splice.toml declares that the gateway could not start serves nothing, so it has a card that says why
    const unbuilt = (d.unbuilt_providers || []).filter(u => u && u.key && !providers.some(p => p.key === u.key));
    unbuilt.forEach(u => {
      if (q && !u.key.toLowerCase().includes(q)) return;
      if (filterMode !== 'all') return;
      const off = (d.switched_off || []).some(p => p.part === 'providers.' + u.key);
      list.append(unbuiltCard(u, off));
      rendered++;
    });
    if (!rendered) {
      const message = providers.length || unbuilt.length
        ? 'No models match this filter.'
        : 'No local providers. Run splice setup to connect one, or splice remote to check remote terminal commands.';
      list.append(h('p', 'faint', message));
    }
  }

  function unbuiltCard(u, off) {
    const card = h('article', 'gw-provider');
    card.dataset.provider = u.key;
    const head = h('div', 'gw-provider-head'), id = h('div', 'gw-provider-id');
    id.append(h('span', 'gw-dot'), h('span', 'gw-provider-name', u.key), h('span', 'gw-pill is-warn', off ? 'Off' : 'Could not start'));
    const ctrls = h('div', 'gw-provider-ctrls');
    ctrls.append(h('span', 'gw-provider-count', 'Nothing served'));
    head.append(id, ctrls);
    const empty = h('div', 'gw-provider-empty');
    // the gateway builds its providers as splice starts, so a fix takes effect on the next start
    const said = h('span'); said.append(SPLICE.sentence('Why: ' + (u.reason || 'not given') + '. Splice tries it again when it restarts (`splice restart`).')); empty.append(said);
    card.append(head, empty);
    return card;
  }

  function previewBox(d) {
    const box = h('div', 'gw-preview');
    const rows = d.door_models_preview || [];
    const head = h('div', 'gw-preview-head');
    head.append(h('code', '', `GET /door/v1/models · ${Deck.count(rows.length, 'model')}`));
    const close = h('button', 'btn quiet press', 'Close');
    close.type = 'button';
    close.addEventListener('click', () => { previewOpen = false; drawIfChanged(); });
    head.append(close);
    box.append(head);

    const list = h('div', 'gw-preview-list');
    if (!rows.length) {
      list.append(h('p', 'faint', 'No models currently advertised on /door/v1/models.'));
    } else {
      rows.forEach(m => {
        const row = h('div', 'gw-preview-row');
        row.append(h('code', '', m.id), h('span', '', m.display_name || ''));
        list.append(row);
      });
    }
    box.append(list);
    return box;
  }

  function providerCard(p, query) {
    const allModels = p.models || [];
    const providerHit = !query || String(p.label || '').toLowerCase().includes(query) || String(p.key || '').toLowerCase().includes(query);
    const matching = allModels.filter(m => {
      if (filterMode === 'served' && !m.served) return false;
      if (filterMode === 'hidden' && m.served) return false;
      if (providerHit) return true;
      return String(m.label || '').toLowerCase().includes(query)
        || String(m.id || '').toLowerCase().includes(query)
        || String(m.selector || '').toLowerCase().includes(query);
    });
    if (query && !providerHit && !matching.length) return null;
    if (filterMode !== 'all' && !matching.length && allModels.length) return null;

    const card = h('article', 'gw-provider');
    card.dataset.provider = p.key;

    const head = h('div', 'gw-provider-head');
    const id = h('div', 'gw-provider-id');
    const dot = h('span', 'gw-dot');
    dot.style.setProperty('--pc', SPLICE.familyColor(p.family || p.key));
    id.append(dot, h('span', 'gw-provider-name', p.label || p.key), h('span', 'gw-provider-key', p.key));
    const auth = authLabel(p.auth_kind, p.desktop_only);
    if (auth) id.append(h('span', 'gw-pill', auth));
    const acc = accountBadge(p);
    id.append(h('span', 'gw-pill ' + acc.cls, acc.text));

    const ctrls = h('div', 'gw-provider-ctrls');
    ctrls.append(h('span', 'gw-provider-count', `${p.served_count} / ${p.total_count} served`));

    if (allModels.length) {
      const currentMode = p.mode === 'custom'
        ? ((p.served_count || 0) === 0 ? 'none' : 'latest')
        : (p.mode || 'latest');
      const modeSwitch = segmented([
        { v: 'latest', label: 'Latest only' },
        { v: 'all', label: 'All' },
        { v: 'none', label: 'Off' },
      ], currentMode, `${p.label || p.key} serving mode`, nextMode => {
        const label = nextMode === 'latest' ? 'Latest only' : nextMode === 'all' ? 'All models' : 'Off';
        patchModels({ provider: p.key, mode: nextMode }, `${p.label || p.key} set to ${label}`);
      }, saving);
      ctrls.append(modeSwitch);

      const open = isExpanded(p);
      const expBtn = h('button', 'btn quiet press gw-expand', open ? 'Collapse' : 'Show models');
      expBtn.type = 'button';
      expBtn.setAttribute('aria-expanded', String(open));
      expBtn.addEventListener('click', () => {
        if (!search.trim()) expanded.set(p.key, !open);
        else if (open) closedInSearch.add(p.key);
        else closedInSearch.delete(p.key);
        drawIfChanged();
      });
      ctrls.append(expBtn);
    }

    head.append(id, ctrls);
    card.append(head);

    if (!allModels.length) {
      const empty = h('div', 'gw-provider-empty');
      const said = h('span'); said.append(SPLICE.sentence(p.account_detail || 'No discovered models.')); empty.append(said);
      if (p.account_status === 'needs_signin') {
        const link = h('a', 'btn quiet press', 'Open Accounts');
        link.href = 'accounts.html';
        empty.append(link);
      }
      card.append(empty);
      return card;
    }

    if (isExpanded(p)) {
      const mList = h('div', 'gw-models');
      if (!matching.length) {
        mList.append(h('p', 'faint', 'No models in this provider match the current filter.'));
      } else {
        matching.forEach(m => mList.append(modelRow(p, m)));
      }
      card.append(mList);
    }
    return card;
  }

  function modelRow(provider, model) {
    const row = h('div', 'gw-model' + (model.served ? '' : ' is-hidden'));
    const info = h('div', 'gw-model-info');
    const top = h('div', 'gw-model-top');
    top.append(h('span', 'gw-model-name', model.label || model.id));
    if (model.is_latest) top.append(h('span', 'gw-pill is-info', 'Latest'));
    info.append(top, h('span', 'gw-model-sel', model.gateway_id || model.selector || model.id));

    const right = h('div', 'gw-model-right');
    const ctx = fmtCtx(model.context_window);
    if (ctx) right.append(h('span', 'gw-ctx', ctx));

    const sw = h('button', 'gw-switch press');
    sw.type = 'button';
    sw.disabled = saving;
    sw.setAttribute('role', 'switch');
    sw.setAttribute('aria-checked', String(!!model.served));
    sw.setAttribute('aria-label', `${model.served ? 'Hide' : 'Serve'} ${model.label || model.id}`);
    sw.addEventListener('click', () => {
      const all = provider.models || [];
      const baseMode = provider.mode === 'all' ? 'all' : 'latest';
      const nextServed = new Set(all.filter(item => (item.id === model.id ? !model.served : !!item.served)).map(item => item.id));
      const enabledIds = [];
      const disabledIds = [];
      all.forEach(item => {
        const inBase = baseMode === 'all' ? true : !!item.is_latest;
        const want = nextServed.has(item.id);
        if (want && !inBase) enabledIds.push(item.id);
        if (!want && inBase) disabledIds.push(item.id);
      });
      expanded.set(provider.key, true);
      const payload = { provider: provider.key, mode: baseMode, enabled_ids: enabledIds, disabled_ids: disabledIds };
      patchModels(payload, `${model.label || model.id} ${model.served ? 'hidden' : 'enabled'}`);
    });
    right.append(sw);
    row.append(info, right);
    return row;
  }

  function defaultsPanel(d) {
    const panel = h('section', 'gw-panel');
    panel.setAttribute('aria-label', 'Default models and gateway behavior');
    const head = h('div', 'gw-panel-head');
    const title = h('div', 'gw-panel-title');
    title.append(
      h('h2', '', 'Default models & gateway behavior'),
      h('span', 'gw-panel-sub', 'Starting models for terminal claude and Claude Desktop, plus reasoning defaults applied across the gateway.'),
    );
    head.append(title);
    panel.append(head);

    const grid = h('div', 'gw-defaults-grid');
    grid.append(startingModelsColumn(d), behaviorColumn(d));
    panel.append(grid, quickLinksRow());
    return panel;
  }

  function startingModelsColumn(d) {
    const box = h('div', 'gw-rows');
    const allProviders = d.providers || [];
    const terminalServed = allProviders.filter(p => !p.desktop_only).flatMap(p => (p.models || []).filter(m => m.served).map(m => ({ ...m, providerLabel: p.label || p.key })));
    const desktopServed = allProviders.flatMap(p => (p.models || []).filter(m => m.served).map(m => ({ ...m, providerLabel: p.label || p.key })));

    const term = d.terminal || {};
    box.append(modelPickerRow(
      'Terminal claude starting model',
      term.starting_from || 'Model new terminal sessions start on',
      'Terminal starting model',
      term.starting_model_selector || '',
      term.starting_model_label || term.starting_model || '',
      terminalServed,
      val => patchDefaults({ terminal_starting_model: val || null }, 'Terminal starting model'),
    ));

    const desk = d.desktop || {};
    box.append(modelPickerRow(
      'Claude Code Desktop starting model',
      desk.enabled ? 'Listed first when Claude Desktop opens' : 'Applied when Claude Desktop gateway is enabled',
      'Desktop starting model',
      desk.starting_model_selector || '',
      desk.starting_model_label || desk.starting_model || '',
      desktopServed,
      val => patchDefaults({ desktop_starting_model: val || null }, 'Desktop starting model'),
    ));
    return box;
  }

  function modelPickerRow(title, sub, ariaLabel, currentSelector, currentLabel, options, onChange) {
    const row = h('div', 'gw-row');
    const nm = h('div', 'gw-row-nm');
    nm.append(h('b', '', title), h('span', '', sub));

    const sel = h('select', 'gw-select');
    sel.disabled = saving;
    sel.setAttribute('aria-label', ariaLabel);
    const autoOpt = h('option', '', 'Auto (gateway default)');
    autoOpt.value = '';
    sel.append(autoOpt);

    const seen = new Set();
    options.forEach(m => {
      const value = m.selector || m.gateway_id || m.id;
      if (seen.has(value)) return;
      seen.add(value);
      const opt = h('option', '', `${m.label || m.id} · ${m.providerLabel}`);
      opt.value = value;
      sel.append(opt);
    });
    if (currentSelector && !seen.has(currentSelector)) {
      const extra = h('option', '', `${currentLabel || currentSelector} (hidden)`);
      extra.value = currentSelector;
      sel.append(extra);
    }
    sel.value = currentSelector || '';
    sel.addEventListener('change', () => onChange(sel.value));

    const ctl = h('div', 'gw-row-ctl');
    ctl.append(sel);
    row.append(nm, ctl);
    return row;
  }

  function behaviorColumn(d) {
    const box = h('div', 'gw-rows');
    const def = d.defaults || {};

    // Effort
    const effortRow = h('div', 'gw-row');
    const effNm = h('div', 'gw-row-nm');
    effNm.append(h('b', '', 'Default effort'), h('span', '', def.effort_restart_required ? 'Applies after restart · auto uses model default' : 'Default reasoning effort'));
    const effSel = h('select', 'gw-select');
    effSel.disabled = saving;
    effSel.setAttribute('aria-label', 'Default effort');
    const effAuto = h('option', '', 'Auto (model default)');
    effAuto.value = '';
    effSel.append(effAuto);
    (def.effort_options || ['none', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max']).forEach(opt => {
      const o = h('option', '', opt); o.value = opt; effSel.append(o);
    });
    effSel.value = def.effort || '';
    effSel.addEventListener('change', () => patchDefaults({ effort: effSel.value || null }, 'Default effort'));
    const effCtl = h('div', 'gw-row-ctl');
    effCtl.append(effSel);
    effortRow.append(effNm, effCtl);
    box.append(effortRow);

    // Reasoning display
    const showOpts = (def.show_reasoning_options || ['text', 'thinking', 'off']).map(v => ({ v, label: v }));
    box.append(segSettingRow(
      'Reasoning display',
      'Where model reasoning appears in replies',
      showOpts,
      def.show_reasoning || 'text',
      v => patchDefaults({ show_reasoning: v }, 'Reasoning display'),
    ));

    // Reasoning summary
    const sumOpts = (def.reasoning_summary_options || ['detailed', 'concise', 'auto', 'none']).map(v => ({ v, label: v }));
    box.append(segSettingRow(
      'Reasoning summary',
      'Verbosity of upstream reasoning summaries',
      sumOpts,
      def.reasoning_summary || 'detailed',
      v => patchDefaults({ reasoning_summary: v }, 'Reasoning summary'),
    ));

    // Reasoning replay
    box.append(segSettingRow(
      'Reasoning replay',
      'Carry prior turns\u2019 reasoning back upstream until compaction',
      [{ v: 'true', label: 'On' }, { v: 'false', label: 'Off' }],
      String(def.replay_reasoning !== false),
      v => patchDefaults({ replay_reasoning: v === 'true' }, 'Reasoning replay'),
    ));

    // Mirror reasoning
    const mirRow = h('div', 'gw-row');
    const mirNm = h('div', 'gw-row-nm');
    mirNm.append(h('b', '', 'Mirror reasoning'), h('span', '', 'Synthetic transcript summary block (locked off by Splice invariant)'));
    const mirCtl = h('div', 'gw-row-ctl');
    mirCtl.append(h('span', 'gw-pill', def.mirror_reasoning ? 'On' : 'Off (locked)'));
    mirRow.append(mirNm, mirCtl);
    box.append(mirRow);

    return box;
  }

  function segSettingRow(title, sub, options, current, onPick) {
    const row = h('div', 'gw-row');
    const nm = h('div', 'gw-row-nm');
    nm.append(h('b', '', title), h('span', '', sub));
    const ctl = h('div', 'gw-row-ctl');
    ctl.append(segmented(options, current, title, onPick, saving));
    row.append(nm, ctl);
    return row;
  }

  function segmented(options, current, ariaLabel, onPick, disabled = false) {
    const group = h('div', 'gw-seg');
    group.setAttribute('role', 'radiogroup');
    group.setAttribute('aria-label', ariaLabel);
    options.forEach(opt => {
      const btn = h('button', 'press', opt.label);
      btn.type = 'button';
      btn.disabled = disabled;
      btn.setAttribute('role', 'radio');
      btn.setAttribute('aria-checked', String(opt.v === current));
      btn.addEventListener('click', () => {
        if (opt.v === current) return;
        onPick(opt.v);
      });
      group.append(btn);
    });
    return group;
  }

  function quickLinksRow() {
    const row = h('div', 'gw-links');
    [
      ['Claude Desktop Policy', 'settings.html#desktop'],
      ['Splice Mods', 'settings.html#modes'],
      ['Accounts', 'accounts.html'],
      ['Team Server Mode', 'server.html'],
    ].forEach(([label, href]) => {
      const a = h('a', 'gw-link press', label);
      a.href = href;
      row.append(a);
    });
    return row;
  }

  read();
  setInterval(() => { if (!document.hidden && !typing()) read(); }, READ_MS);
  addEventListener('splice:signed-in', () => read());
  document.addEventListener('visibilitychange', () => { if (!document.hidden) read(); });
})();
