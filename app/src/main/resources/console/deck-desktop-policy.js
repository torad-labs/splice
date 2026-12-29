/* Settings' Claude Code Desktop Policy (window.DESKTOP_POLICY), for deck-settings.js: the Claude Code Desktop policy
   keys a person sets from splice, in the five groups the daemon gives, each saved the moment it is picked, with Reset
   where the console holds a value of its own or Desktop's configuration keeps one that is not the default. Every word, value, default and group is the daemon's; the page only draws
   them.

   Reads: GET /api/desktop/policy ({ groups: [{ id, title, keys: [{ key, label, description, type, options?, models?,
   min?, max?, max_chars?, default, effective, override, overridden }] }], restart_required, overrides_error, ignored }).
   Writes: PATCH /api/desktop/policy ({ key: value } to set one, { key: null } to put it back to the default).
   A refused value keeps its reason under its row across every later read, until that key saves. */
window.DESKTOP_POLICY = (() => {
  'use strict';
  const { h } = Deck;
  const P = { data: null, status: null };
  /** what splice last refused for each key, kept until that key saves */
  const errors = new Map();
  /** what a row last said splice answered, so a row drawn again keeps saying it for a moment */
  const told = new Map();
  /** whether a save is waiting for splice's answer */
  let saving = false;
  /** collapsible state and unsaved draft for the structured autoModeRules editor */
  let amrOpen = false;
  let amrDraft = null;
  let amrDirty = false;
  let amrSeed = null;
  /** what is typed in each section's field and not added yet, by section: every change draws the fields again */
  const amrTyped = {};
  const why = res => (res.status === 0 ? 'splice is not answering' : (res.body && res.body.error) || 'splice answered ' + res.status);

  /** the words each choice's values are drawn with; a value with none is drawn as it is */
  const WORDS = {
    standard: 'Standard', simple: 'Simple', 'no-vm': 'No VM', off: 'Off', low: 'Low', medium: 'Medium', high: 'High',
    xhigh: 'Extra high', max: 'Max', manual: 'Ask first', acceptEdits: 'Accept edits', plan: 'Plan', auto: 'Auto',
    dontAsk: "Don't ask", bypassPermissions: 'Bypass', allow: 'Allow', block: 'Block', detect: 'Detect', show: 'Show',
  };
  const word = v => WORDS[v] || String(v);
  const SWITCH = [{ v: false, label: 'Off' }, { v: true, label: 'On' }];
  const AMR_DEFAULT = '$defaults';
  const AMR_MAX_DEFAULT = 16384;
  const AMR_WARN_SHARE = 0.85;
  const AMR_SECTIONS = [
    { key: 'allow', label: 'Allow', hint: 'Exceptions to the soft deny rules', defaults: true, placeholder: 'e.g. Allow git push to feature branches' },
    { key: 'soft_deny', label: 'Soft deny', hint: 'Blocked unless the user asked for it', defaults: true, placeholder: 'e.g. Block modifying deployment manifests' },
    { key: 'hard_deny', label: 'Hard deny', hint: 'Blocked even when the user asked for it', defaults: true, placeholder: 'e.g. Never read or print private keys' },
    { key: 'environment', label: 'Environment', hint: 'Trusted hosts, repositories, and services', defaults: false, placeholder: 'e.g. Internal registry registry.internal' },
  ];

  P.editing = () => !!amrDraft && amrDirty;

  /** counts the saves, as each starts and as it lands: a read out during one may be older than what that save returned */
  let saves = 0;
  P.read = async () => {
    const before = saves, res = await API.get('/api/desktop/policy');
    if (before !== saves) return res.ok;
    P.status = res.status;
    if (res.ok && res.body && Array.isArray(res.body.groups)) P.data = res.body;
    else if (res.status === 404) P.data = null;
    return res.ok;
  };
  const keys = () => (P.data ? P.data.groups.flatMap(g => g.keys) : []);

  /** save [changes] ({ key: value | null }); the daemon's answer as a row reads it */
  P.save = async changes => {
    saves++;
    const res = await Deck.patchDesktopSetting('/api/desktop/policy', changes);
    saves++;
    if (!res.ok || !res.body || !Array.isArray(res.body.groups)) {
      const per = res.body && res.body.keys && typeof res.body.keys === 'object' ? res.body.keys : {};
      const said = why(res) + (res.body?.backup ? ' Backup saved at ' + res.body.backup : '');
      Object.keys(changes).forEach(k => errors.set(k, per[k] || said));
      return { state: 'refused', why: Object.keys(changes).map(k => errors.get(k)).find(Boolean) || said };
    }
    Object.keys(changes).forEach(k => errors.delete(k));
    if ('autoModeRules' in changes) { amrDraft = null; amrDirty = false; amrSeed = null; }
    P.data = res.body;
    const reset = Object.values(changes).every(v => v === null);
    return { state: 'applied', word: reset ? 'Default' : res.body.restart_required ? 'Saved · reopen Desktop' : 'Saved' };
  };

  /** the part's figure on the field: defaults active when 0 overrides, otherwise how many overrides are set here */
  P.summary = () => {
    if (!P.data) return { fig: '—', cap: P.status === 503 ? 'Opens once the door is up' : 'Not read' };
    const set = keys().filter(k => k.overridden).length;
    const cap = P.data.overrides_error
      ? 'Overrides file unreadable'
      : P.data.restart_required
        ? 'Reopen Claude Desktop to apply'
        : set === 0
          ? 'Policy active · 0 custom overrides'
          : 'Policy active · overrides defaults';
    return {
      fig: set === 0 ? 'Defaults' : String(set),
      unit: set === 0 ? '' : set === 1 ? 'override' : 'overrides',
      cap,
      waiting: !!P.data.restart_required,
      changed: set > 0,
    };
  };

  /* ---------- the glass ---------- */
  /** the glass's rows into [body]; [kit] is the page's: commit (a save that says on its row what splice answered),
   *  and reopen (the glass drawn again from what splice holds now) */
  P.lens = (body, kit) => {
    if (!P.data) {
      const { r, sv } = line('desktopPolicy', 'Claude Code Desktop Policy', P.status === 503 ? 'Opens once the daemon\'s door is up' : 'Not read');
      sv.set('idle', ''); body.append(r); return;
    }
    body.append(h('p', 'dp-intro faint small', 'Policy is active with built-in defaults for every parameter. Changes made here override those defaults.'));
    if (P.data.restart_required) body.append(note('dp-need', 'var(--ormolu)', 'Quit Claude Desktop and open it again', 'Desktop reads its policy only when it starts'));
    if (P.data.backup) body.append(note('dp-need', 'var(--verdigris)', 'Original backed up', P.data.backup));
    if (P.data.overrides_error) body.append(note('dp-bad', 'var(--vermilion)', 'Overrides not used', P.data.overrides_error));
    if ((P.data.ignored || []).length) body.append(note('dp-bad', 'var(--ink-faint)', 'Ignored in the overrides file', P.data.ignored.join(', ')));
    for (const g of P.data.groups) {
      body.append(h('div', 'eyebrow lr-sec', g.title));
      g.keys.forEach(k => body.append(row(k, kit)));
    }
  };

  function note(cls, color, title, sub) {
    const n = h('div', 'lr dp-note ' + cls), nm = h('div', 'lr-nm');
    nm.append(Deck.lamp('next', color), ' ', title, h('small', '', sub));
    n.append(nm); return n;
  }
  /** a row: name and its line, the state at its end (at rest: Set here, Kept in Desktop, or Default), the control under it */
  function line(id, name, sub, rest) {
    const r = h('div', 'lr'); r.dataset.item = 'dp:' + id;
    const nm = h('div', 'lr-nm', name); if (sub) nm.append(h('small', '', sub));
    const sv = Deck.saveState({ rest: () => rest || '' });
    const t = told.get(id);
    if (t && Date.now() - t.at < Deck.px('--dur') * 8) sv.set(t.state, t.word);
    const ctl = h('div', 'lr-ctl');
    r.append(nm, sv, ctl);
    return { r, sv, ctl };
  }

  function row(k, kit) {
    // a value of its own in Desktop's configuration, which splice fills but never overrules
    const kept = !k.overridden && JSON.stringify(k.effective ?? null) !== JSON.stringify(k.default ?? null);
    const { r, sv, ctl } = line(k.key, k.label, k.description, k.overridden ? 'Set here' : kept ? 'Kept in Desktop' : 'Default');
    // one save at a time: every control in the glass waits for splice's answer, so a second pick never races the first
    // or saves from values the first has already changed
    const save = (changes, revert) => {
      if (saving) { revert && revert(); return Promise.resolve({ state: 'busy' }); }
      saving = true;
      const glass = r.closest('.lens') || r;
      const live = [...glass.querySelectorAll('.lr button, .lr input, .lr select, .lr textarea')].filter(x => !x.disabled);
      live.forEach(x => { x.disabled = true; });
      return kit.commit(r, sv, async () => {
        const res = await P.save(changes);
        if (res.state === 'applied') told.set(k.key, { state: 'applied', word: res.word, at: Date.now() });
        return res;
      }, revert).then(res => {
        if (res.state !== 'refused') kit.reopen(true);
        return res;
      }).finally(() => { saving = false; live.forEach(x => { x.disabled = false; }); });
    };
    switch (k.type) {
      case 'boolean': { let c; c = Deck.choice(SWITCH, k.effective === true, v => save({ [k.key]: v }, () => c.set(k.effective === true)), { label: k.label }); ctl.append(c); break; }
      case 'enum': { let c; c = Deck.choice(k.options.map(v => ({ v, label: word(v) })), k.effective, v => save({ [k.key]: v }, () => c.set(k.effective)), { label: k.label, empty: 'Default' }); ctl.append(c); break; }
      case 'integer': ctl.append(...number(k, save)); break;
      case 'model': ctl.append(modelPicker(k, save)); break;
      case 'auto_mode_rules': ctl.append(autoModeRules(k, save, k.overridden || kept)); break;
      case 'hosts': ctl.append(list(k, save, x => x, text => text)); break;
      case 'plugin_refs': ctl.append(list(k, save, x => x, text => text)); break;
      case 'marketplaces': ctl.append(list(k, save, market, marketOf)); break;
      case 'import': ctl.append(...importParts(k, save)); break;
      default: ctl.append(h('span', 'faint small', 'Not editable here'));
    }
    if ((k.overridden || kept) && !(k.type === 'auto_mode_rules' && amrOpen)) {
      const back = h('button', 'btn quiet press', 'Reset'); back.type = 'button';
      back.title = 'Back to ' + shown(k.default);
      back.addEventListener('click', () => save({ [k.key]: null }));
      ctl.append(back);
    }
    const said = errors.get(k.key);
    if (said) r.append(h('div', 'lr-why', said));
    return r;
  }

  /** a gateway model selector: dropdown of served models + Default (Claude Code) + optional custom model ID input */
  function modelPicker(k, save) {
    const box = h('div', 'dp-model');
    const current = typeof k.effective === 'string' && k.effective.trim() ? k.effective : null;
    const served = Array.isArray(k.models) ? k.models : [];
    const opts = [{ v: null, label: 'Default (Claude Code)', sub: 'Uses Claude Code\'s built-in model' }];
    served.forEach(m => {
      opts.push({ v: m.id, label: m.label || m.id, sub: [m.id, m.provider].filter(Boolean).join(' · ') });
    });
    if (current && !opts.some(o => o.v === current)) {
      opts.push({ v: current, label: current, sub: 'Custom model ID' });
    }
    let c;
    c = Deck.choice(opts, current, v => save({ [k.key]: v }, () => c.set(current)), { label: k.label, max: 0, empty: 'Default (Claude Code)' });
    const custom = h('div', 'dp-add dp-model-custom');
    const inp = h('input', 'lr-in'); inp.spellcheck = false;
    inp.placeholder = 'Custom model ID…';
    inp.setAttribute('aria-label', 'Custom ' + k.label);
    const apply = h('button', 'btn quiet press', 'Apply'); apply.type = 'button';
    const go = () => {
      const v = inp.value.trim();
      if (!v) return;
      inp.blur();
      save({ [k.key]: v }, () => { inp.value = ''; });
    };
    apply.addEventListener('click', go);
    inp.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); go(); } e.stopPropagation(); });
    custom.append(inp, apply);
    box.append(c, custom);
    return box;
  }

  /* ---------- structured Auto Mode rules editor ---------- */
  function parseRules(raw) {
    const obj = raw && typeof raw === 'object' && !Array.isArray(raw) ? raw : {};
    const sections = {};
    for (const sec of AMR_SECTIONS) {
      const has = Array.isArray(obj[sec.key]);
      const items = has ? obj[sec.key].filter(x => typeof x === 'string') : [];
      const keepDefaults = sec.defaults ? (!has || items.includes(AMR_DEFAULT)) : false;
      const rules = sec.defaults ? items.filter(x => x !== AMR_DEFAULT) : items.slice();
      sections[sec.key] = { keepDefaults, rules };
    }
    return { classifyAllShell: obj.classifyAllShell === true, sections };
  }

  function serializeRules(draft, defObj) {
    const out = {};
    for (const sec of AMR_SECTIONS) {
      const st = draft.sections[sec.key];
      if (sec.defaults) {
        if (st.rules.length > 0) out[sec.key] = st.keepDefaults ? [AMR_DEFAULT, ...st.rules] : [...st.rules];
        else if (!st.keepDefaults) out[sec.key] = [];
      } else if (st.rules.length > 0) {
        out[sec.key] = [...st.rules];
      }
    }
    if (draft.classifyAllShell) out.classifyAllShell = true;
    else if (defObj && defObj.classifyAllShell === true) out.classifyAllShell = false;
    return out;
  }

  function rulesSummary(draft) {
    const parts = [];
    for (const sec of AMR_SECTIONS) {
      const st = draft.sections[sec.key];
      if (st.rules.length > 0) parts.push(`${st.rules.length} ${sec.label.toLowerCase()}`);
      else if (sec.defaults && !st.keepDefaults) parts.push(`${sec.label.toLowerCase()} defaults off`);
    }
    if (draft.classifyAllShell) parts.push('all shell checked');
    return parts.length ? parts.join(' · ') : 'Built-in defaults';
  }

  /** [own]: whether there is a value to take back, set here or kept in Desktop */
  function autoModeRules(k, save, own) {
    const maxChars = typeof k.max_chars === 'number' && k.max_chars > 0 ? k.max_chars : AMR_MAX_DEFAULT;
    const warnAt = Math.floor(maxChars * AMR_WARN_SHARE);
    const seedKey = JSON.stringify(k.effective ?? null);
    if (!amrDraft || (!amrDirty && amrSeed !== seedKey)) {
      amrDraft = parseRules(k.effective);
      amrSeed = seedKey;
      amrDirty = false;
    }
    const defObj = k.default && typeof k.default === 'object' && !Array.isArray(k.default) ? k.default : null;
    const wrap = h('div', 'dp-amr-wrap');

    const head = h('div', 'dp-amr-head');
    const sum = h('span', 'dp-amr-sum faint small');
    const toggle = h('button', 'btn quiet press'); toggle.type = 'button';
    toggle.dataset.amrToggle = '';
    const panel = h('div', 'dp-amr');

    const paintHead = () => {
      sum.textContent = rulesSummary(amrDraft) + (amrDirty ? ' · unsaved' : '');
      toggle.textContent = amrOpen ? 'Hide rules' : 'Configure rules';
      toggle.setAttribute('aria-expanded', String(amrOpen));
      panel.hidden = !amrOpen;
    };

    const paintPanel = () => {
      panel.replaceChildren();
      paintHead();
      if (!amrOpen) return;

      const shellRow = h('div', 'dp-amr-shell');
      const shellInfo = h('div', 'dp-amr-shell-info');
      shellInfo.append(h('span', 'dp-amr-sec-t', 'Check every shell command'), h('span', 'faint small', 'Classify every shell command before running'));
      const shellChoice = Deck.choice(SWITCH, amrDraft.classifyAllShell, v => {
        amrDraft.classifyAllShell = v;
        amrDirty = true;
        paintPanel();
      }, { label: 'Check every shell command' });
      shellRow.append(shellInfo, shellChoice);
      panel.append(shellRow);

      for (const sec of AMR_SECTIONS) {
        const st = amrDraft.sections[sec.key];
        const secEl = h('div', 'dp-amr-sec');
        secEl.dataset.amrSection = sec.key;

        const shd = h('div', 'dp-amr-sec-hd');
        const stitle = h('div', 'dp-amr-sec-id');
        stitle.append(h('span', 'dp-amr-sec-t', sec.label), h('span', 'faint small', sec.hint));
        shd.append(stitle);

        if (sec.defaults) {
          const defLbl = h('label', 'dp-amr-def');
          const chk = h('input'); chk.type = 'checkbox'; chk.checked = st.keepDefaults;
          chk.dataset.amrDefaults = sec.key;
          chk.addEventListener('change', () => {
            st.keepDefaults = chk.checked;
            amrDirty = true;
            paintPanel();
          });
          defLbl.append(chk, ' Keep built-in defaults (', h('code', '', AMR_DEFAULT), ')');
          shd.append(defLbl);
        }
        secEl.append(shd);

        const items = h('div', 'kvs fill');
        if (!st.rules.length) {
          items.append(h('div', 'faint', sec.defaults && !st.keepDefaults ? 'Built-in defaults disabled' : 'No custom rules'));
        } else {
          st.rules.forEach((rule, idx) => {
            const d = h('div'), rm = h('button', 'btn quiet press', 'Remove'); rm.type = 'button';
            rm.addEventListener('click', () => {
              st.rules.splice(idx, 1);
              amrDirty = true;
              paintPanel();
            });
            d.append(h('b', '', rule), rm);
            items.append(d);
          });
        }
        secEl.append(items);

        const add = h('div', 'dp-add');
        const inp = h('input', 'lr-in'); inp.spellcheck = false;
        inp.placeholder = sec.placeholder;
        inp.dataset.amrInput = sec.key;
        inp.value = amrTyped[sec.key] || '';
        inp.addEventListener('input', () => { amrTyped[sec.key] = inp.value; });
        inp.setAttribute('aria-label', 'Add ' + sec.label + ' rule');
        const addBtn = h('button', 'btn quiet press', 'Add'); addBtn.type = 'button';
        addBtn.dataset.amrAdd = sec.key;
        const doAdd = () => {
          const t = inp.value.trim();
          if (!t) return;
          amrTyped[sec.key] = '';
          if (!st.rules.includes(t)) st.rules.push(t);
          amrDirty = true;
          paintPanel();
          const next = panel.querySelector(`[data-amr-input="${sec.key}"]`);
          if (next) next.focus({ preventScroll: true });
        };
        addBtn.addEventListener('click', doAdd);
        inp.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); doAdd(); } e.stopPropagation(); });
        add.append(inp, addBtn);
        secEl.append(add);
        panel.append(secEl);
      }

      const payload = serializeRules(amrDraft, defObj);
      const len = JSON.stringify(payload).length;
      const over = len > maxChars;
      const near = !over && len >= warnAt;

      const foot = h('div', 'dp-amr-foot');
      const meta = h('div', 'dp-amr-meta');
      const size = h('span', 'dp-amr-size mono small' + (over ? ' is-over' : near ? ' is-warn' : ''), `${len.toLocaleString('en-US')} / ${maxChars.toLocaleString('en-US')} chars`);
      size.dataset.amrSize = '';
      meta.append(size);
      if (over) {
        meta.append(h('span', 'dp-amr-warn is-over', `Exceeds ${maxChars.toLocaleString('en-US')}-character limit — shorten or remove rules before saving`));
      } else if (near) {
        meta.append(h('span', 'dp-amr-warn is-warn', `Approaching ${maxChars.toLocaleString('en-US')}-character limit`));
      }

      const acts = h('div', 'dp-amr-acts');
      const saveBtn = h('button', 'btn primary press', 'Save'); saveBtn.type = 'button';
      saveBtn.dataset.amrSave = '';
      saveBtn.disabled = over || !amrDirty;
      saveBtn.addEventListener('click', () => {
        if (over) return;
        save({ [k.key]: payload });
      });
      acts.append(saveBtn);

      if (amrDirty) {
        const discard = h('button', 'btn quiet press', 'Discard changes'); discard.type = 'button';
        discard.dataset.amrDiscard = '';
        discard.addEventListener('click', () => {
          amrDraft = parseRules(k.effective);
          amrDirty = false;
          paintPanel();
        });
        acts.append(discard);
      }
      if (own) {
        const resetBtn = h('button', 'btn quiet press', 'Reset to default'); resetBtn.type = 'button';
        resetBtn.dataset.amrReset = '';
        resetBtn.title = 'Back to ' + shown(k.default);
        resetBtn.addEventListener('click', () => save({ [k.key]: null }));
        acts.append(resetBtn);
      }
      foot.append(meta, acts);
      panel.append(foot, h('div', 'dp-amr-note faint small', 'Changes apply to Claude Desktop 3P Gateway sessions when Desktop is reopened.'));
    };

    toggle.addEventListener('click', () => {
      amrOpen = !amrOpen;
      paintPanel();
    });
    head.append(sum, toggle);
    wrap.append(head, panel);
    paintPanel();
    return wrap;
  }

  /** a whole number typed in its range, saved on Enter or when the field is left */
  function number(k, save) {
    const i = h('input', 'lr-in dp-num'); i.type = 'number'; i.min = k.min; i.max = k.max; i.step = 1;
    i.value = k.effective ?? ''; i.setAttribute('aria-label', k.label);
    const go = () => {
      const v = Number(i.value);
      if (i.value === '' || v === k.effective) { i.value = k.effective ?? ''; return; }
      save({ [k.key]: Number.isInteger(v) ? v : i.value }, () => { i.value = k.effective ?? ''; });
    };
    // Enter leaves the field, and leaving it saves: one save, and the glass is drawn again once it is answered
    i.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); i.blur(); } e.stopPropagation(); });
    i.addEventListener('change', go);
    return [i, h('span', 'faint small', `seconds · ${k.min}–${k.max}`)];
  }

  /** a list: each entry with Remove, and a field that adds one; [show] draws an entry, [parse] reads a typed one */
  function list(k, save, show, parse) {
    const box = h('div', 'dp-list'), now = Array.isArray(k.effective) ? k.effective : [];
    const items = h('div', 'kvs fill');
    if (!now.length) items.append(h('div', 'faint', 'None'));
    now.forEach((entry, at) => {
      const d = h('div'), rm = h('button', 'btn quiet press', 'Remove'); rm.type = 'button';
      rm.addEventListener('click', () => save({ [k.key]: now.filter((_, n) => n !== at) }));
      d.append(h('b', '', show(entry)), rm); items.append(d);
    });
    const add = h('div', 'dp-add'), i = h('input', 'lr-in'); i.spellcheck = false;
    i.placeholder = k.type === 'hosts'
      ? 'example.com or *.example.com'
      : k.type === 'plugin_refs'
        ? 'name@marketplace'
        : 'owner/repo or https://…/marketplace.json';
    i.setAttribute('aria-label', 'Add to ' + k.label);
    const b = h('button', 'btn quiet press', 'Add'); b.type = 'button';
    const go = () => { const t = i.value.trim(); if (!t) return; i.blur(); save({ [k.key]: [...now, parse(t)] }); };
    b.addEventListener('click', go);
    i.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); go(); } e.stopPropagation(); });
    add.append(i, b);
    box.append(items, add); return box;
  }
  const market = m => (m && typeof m === 'object' ? (m.source === 'github' ? m.repo : m.url) + (m.source === 'git' ? ' · git' : '') : String(m));
  /** a typed marketplace: owner/repo is GitHub's, a URL ending .git a git remote, any other URL a hosted file */
  const marketOf = t => (/^[\w.-]+\/[\w.-]+$/.test(t) ? { source: 'github', repo: t } : /\.git$/.test(t) || /^git@/.test(t) ? { source: 'git', url: t } : { source: 'url', url: t });

  /** the claude.ai import settings: whether it is offered, and how its banner shows; the rest keeps splice's default */
  function importParts(k, save) {
    const now = k.effective && typeof k.effective === 'object' ? k.effective : {};
    const mine = k.override && typeof k.override === 'object' ? k.override : {};
    const part = (label, opts, v, sub) => {
      const box = h('div'); box.append(h('div', 'eyebrow', label));
      let c; c = Deck.choice(opts, v, x => save({ [k.key]: { ...mine, [sub]: x } }, () => c.set(v)), { label });
      box.append(c); return box;
    };
    return [part('Import', SWITCH, now.enabled === true, 'enabled'), part('Banner', ['off', 'detect', 'show'].map(v => ({ v, label: word(v) })), now.bannerBehavior, 'bannerBehavior')];
  }
  /** a default as Reset's hint says it */
  const shown = v => (v === null || v === undefined ? 'none' : typeof v === 'boolean' ? (v ? 'On' : 'Off') : Array.isArray(v) ? `${v.length} entries` : typeof v === 'object' ? 'splice\'s default' : word(v));

  return P;
})();
