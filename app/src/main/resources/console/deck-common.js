/* What every Night Deck page knows of this splice: the providers its gateway knows, and the models each serves. The
   prototype kit's common.js held a snapshot of them; here they are read live, once as the page loads, from GET
   /api/gateway (the gateway's own list: every provider it knows, served, Desktop-only or left out), through api.js.
   SPLICE.ready settles once that read has landed; until then SPLICE.providers is empty. Every page names, counts and
   offers its acts on these providers and nothing else. A provider's route is the key its acts go to on the daemon's
   {head} routes (/api/auth/{head}/..., /api/heads/{head}/..., /api/perf/turns?head=, the playground): the key its books
   are kept under (books_key: its own key, or providers.<key> where a legacy head holds that name), which those routes
   answer for every provider the gateway serves itself, and null for a Desktop-only one, which the gateway does not
   carry, or one it could not start (unbuilt_providers, whose reason the provider carries). launch is the key for the two acts that still start Claude Code on a legacy
   head's command (a session's Continue on, a team's slot): the first head splice.toml links to it, read from
   /api/topology, and null where it has none, so those acts are left out for that provider. Neither is ever shown. Provider colour lives only in dots
   and meters: each provider carries its family's (deck.css --p-<id>). */
window.SPLICE = (() => {
  'use strict';
  // A provider's colour, by the family the gateway gives it (ProviderFamilyRule.kt). The id is the colour's
  // (deck.css --p-<id>); a family the kit has no colour for draws in none. Its name is the gateway's label.
  const COLOUR = {
    anthropic: 'claude', openai: 'chatgpt', codex: 'chatgpt', xai: 'grok', grok: 'grok', moonshot: 'kimi', kimi: 'kimi',
    meta: 'muse', muse: 'muse', openrouter: 'openrouter', router: 'openrouter', deepseek: 'deepseek',
  };
  /** [{ id, key, name, family, auth, color, status, detail, served, total, desktopOnly, mode, models, heads, route, launch, unbuilt }],
   *  one per provider the gateway knows, in its order: the served ones, then the Desktop-only ones, then the ones it
   *  leaves out. models are the ones it serves, [[name, model id, selector, gateway id, context window], ...]. status is how its account
   *  reads (ready, quota_full, needs_signin) and detail says it in words. heads are the legacy heads linked to it, which the daemon still files some rows under, route is the key its acts go to (null where none can), unbuilt why the gateway could not start it, and launch the
   *  legacy head a Claude Code start takes, or null: routing only, never shown. */
  const providers = [], off = [];
  function offRow(part) {
    const { h } = Deck;
    const row = h('div', 'config-off-row');
    const where = part.line ? ' (line ' + part.line + ')' : '';
    const text = h('span');
    text.append(h('b', '', part.part + (part.setting ? ' left out' : ' off')), where + ': ' + part.reason);
    row.append(text);
    if (part.inert) {
      const remove = h('button', 'btn quiet press', 'Remove unused line');
      remove.type = 'button';
      remove.addEventListener('click', async () => {
        remove.disabled = true;
        const res = await API.post('/api/topology/remove-lines', { parts: [part.part] });
        if (!res.ok) {
          text.textContent = Deck.why(res);
          remove.disabled = false;
          return;
        }
        row.replaceChildren(h('span', '', 'Removed ' + part.part + '. Backup: ' + res.body.backup_path));
      });
      row.append(remove);
    }
    return row;
  }

  function showOff(parts) {
    if (JSON.stringify(parts) === JSON.stringify(off)) return;
    off.splice(0, off.length, ...parts);
    document.querySelector('#configOff')?.remove();
    if (!off.length) return;
    const { h } = Deck;
    const notice = h('section', 'config-off');
    notice.id = 'configOff';
    notice.setAttribute('aria-label', 'Configuration problems');
    const tools = h('div', 'config-off-tools');
    const copy = h('button', 'btn quiet press', 'Copy fix command');
    copy.type = 'button';
    copy.addEventListener('click', async () => {
      try {
        await navigator.clipboard.writeText('splice check-config --fix');
        copy.textContent = 'Copied';
      } catch (error) {
        API.recordError('configOff.copy', error);
        copy.textContent = 'splice check-config --fix';
      }
    });
    const go = h('a', 'btn press', 'Restart options');
    go.href = 'settings.html#splice';
    tools.append(h('b', '', 'Check splice.toml'), copy, go);
    notice.append(tools, ...off.map(offRow));
    document.querySelector('main.field > .centre').prepend(notice);
  }
  const rows = res => (res && res.ok && Array.isArray(res.body && res.body.providers) ? res.body.providers : []);
  function fill(list, topology, unbuilt) {
    const linked = Object.entries((topology && topology.heads) || {});
    const taken = new Set();
    // a provider the gateway could not start is listed with its reason, whether or not the gateway lists it too
    const why = new Map((unbuilt || []).filter(u => u && u.key).map(u => [u.key, u.reason || 'It could not be started']));
    const all = list.concat([...why.keys()].filter(k => !list.some(g => g && g.key === k)).map(key => ({ key })));
    providers.length = 0;
    for (const g of all) {
      if (!g || !g.key) continue;
      const base = COLOUR[String(g.family || '').toLowerCase()] || 'local';
      let id = base;
      for (let n = 2; taken.has(id); n++) id = base + '-' + n;
      taken.add(id);
      const heads = linked.filter(([, h]) => h && h.provider === g.key).map(([k]) => k);
      providers.push({
        id, key: g.key, name: g.label || g.key, family: g.family || null, auth: g.auth_kind || null, accountLogin: g.account_login || null, color: 'var(--p-' + base + ')',
        status: g.account_status || null, detail: g.account_detail || why.get(g.key) || null, unbuilt: why.get(g.key) || null, served: g.served_count || 0, total: g.total_count || 0,
        off: off.some(p => p.part === 'providers.' + g.key),
        desktopOnly: g.desktop_only === true, mode: g.mode || null,
        heads, route: g.desktop_only === true || why.has(g.key) ? null : g.books_key || g.key, launch: heads[0] || null,
        models: (Array.isArray(g.models) ? g.models : []).filter(m => m && m.id && m.served !== false)
          .map(m => [m.label || m.id, m.id, m.selector || null, m.gateway_id || null, m.context_window || null]),
        // the request fields its turns ran without because splice does not know them, [{field, turns}]
        leftOut: g.left_out_fields || [],
      });
    }
  }
  /** reads /api/gateway (and the head keys) again and refills SPLICE.providers in place; answers whether it was read */
  const read = () => Promise.all([API.get('/api/gateway'), API.get('/api/topology')]).then(([res, tp]) => {
    if (res.ok) {
      showOff(res.body.switched_off || []);
      fill(rows(res), tp.ok && tp.body ? tp.body.topology : null, res.body.unbuilt_providers);
    }
    return res.ok;
  });
  const ready = read();
  // a page that was locked reads them again the moment this browser is signed in (api.js)
  addEventListener('splice:signed-in', () => { read(); });
  const names = m => m.slice(1, 4).filter(Boolean);
  /** a model's name as the gateway spells it, by its id, selector or gateway id; the id itself where none serves it. Two
   *  providers can serve the same id under different names, so a row that knows its provider's key names it there first. */
  const modelName = (id, key) => {
    const own = key ? providerOf(key) : null;
    if (own) for (const m of own.models) if (names(m).includes(id)) return m[0];
    for (const p of providers) for (const m of p.models) if (names(m).includes(id)) return m[0];
    return id;
  };
  /** the provider a key names: the one it is the key (or books key) of, else the one whose head it is (the daemon still labels sessions,
   *  logins and requests by head), or null */
  const providerOf = key => (key ? providers.find(p => p.key === key || p.route === key) || providers.find(p => p.heads.includes(key)) || null : null);
  /** the provider that serves a model, by its id, selector or gateway id, or null */
  const providerOfModel = id => (id ? providers.find(p => p.models.some(m => names(m).includes(id))) || null : null);
  /** a provider's name, with its key beside it where another provider shares the name */
  const label = p => (providers.filter(x => x.name === p.name).length < 2 ? p.name : p.name + ' · ' + p.key);
  /** deterministic project/repo accent token (--proj-0 .. --proj-7), normalized by trailing path segment so
   *  `/work/harbor` and `harbor` always resolve to the same colour across Sessions and Teams */
  const PROJ_SLOTS = 8;
  function projectKey(value) {
    if (!value) return '';
    const s = String(value).trim().replace(/\/+$/, '');
    if (!s) return '';
    const seg = s.includes('/') ? s.split('/').filter(Boolean).pop() : s;
    return (seg || s).toLowerCase();
  }
  function projectAccent(value) {
    const k = projectKey(value);
    if (!k) return null;
    let hash = 2166136261;
    for (let i = 0; i < k.length; i++) {
      hash ^= k.charCodeAt(i);
      hash = Math.imul(hash, 16777619);
    }
    return 'var(--proj-' + ((hash >>> 0) % PROJ_SLOTS) + ')';
  }
  const why = res => (res.status === 0 ? 'splice is not answering' : (res.body && (res.body.error || res.body.reason)) || 'splice answered ' + res.status);
  /* The manager, the one session that runs splice for him: its state (GET /api/manager), and a message to it, typed into
     its session (POST /api/sessions/{id}/say), started first when it is not running (POST /api/manager/start), as the
     console's composer has always reached it. say answers what the daemon said, in the composer's { state, said }. */
  const manager = {
    async read() { const r = await API.get('/api/manager'); return r.ok ? r.body : null; },
    async say(text) {
      let m = await manager.read();
      if (!m) return { state: 'stalled', said: 'Not sent: the manager did not answer' };
      if (m.state !== 'live' || !m.session_id) {
        const offered = Array.isArray(m.heads) ? (m.heads.find(x => x && x.ready && x.key) || m.heads.find(x => x && x.key)) : null;
        const head = m.head || (offered && offered.key) || null;
        const s = await API.post('/api/manager/start', head ? { head } : {});
        if (!s.ok) return { state: 'stalled', said: 'The manager did not start: ' + why(s) };
        m = s.body && s.body.session_id ? s.body : await manager.read();
        if (!m || !m.session_id) return { state: 'stalled', said: 'The manager is starting. Send again in a moment' };
      }
      const r = await API.post('/api/sessions/' + encodeURIComponent(m.session_id) + '/say', { text });
      return r.ok ? { state: 'idle', said: 'Sent to the manager' } : { state: 'stalled', said: 'Not sent: ' + why(r) };
    },
  };
  /** a sentence the daemon wrote, its `quoted` commands set in the data face, so a flag such as --stdin reads as typed
   *  and not as a dash in the text face */
  const sentence = text => {
    const f = document.createDocumentFragment();
    String(text || '').split('`').forEach((part, i) => {
      if (!part) return;
      if (i % 2) { const c = document.createElement('span'); c.className = 'mono'; c.textContent = part; f.append(c); } else f.append(part);
    });
    return f;
  };
  return { providers, off, offRow, refresh: read, sentence, modelName, providerOf, providerOfModel, label, projectKey, projectAccent, ready, manager };
})();
