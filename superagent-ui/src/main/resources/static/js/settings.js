// SuperAgent UI — System settings (admin).
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

let environmentRequest = 0;
let environmentFilter = "all";
let environmentCards = [];

function renderEnvironmentFilters() {
  const counts = { all: environmentCards.length, missing: 0, updates: 0, installed: 0 };
  let visible = 0;
  for (const c of environmentCards) {
    if (c.item) {
      if (c.item.installed) counts.installed++;
      else counts.missing++;
      if (c.item.installed && c.item.updateAvailable === true) counts.updates++;
    }
    const show = environmentFilter === "all" || (c.item && (
      environmentFilter === "installed" ? c.item.installed :
      environmentFilter === "missing" ? !c.item.installed : c.item.installed && c.item.updateAvailable === true));
    c.card.hidden = !show;
    if (show) visible++;
  }
  document.querySelectorAll("#environmentFilters [data-filter]").forEach(button => {
    const active = button.dataset.filter === environmentFilter;
    button.classList.toggle("is-active", active);
    button.setAttribute("aria-pressed", String(active));
    button.querySelector(".environment-filter__count").textContent = counts[button.dataset.filter];
  });
  const empty = document.getElementById("environmentEmpty");
  empty.hidden = visible > 0 || environmentCards.length === 0;
  empty.textContent = L(environmentCards.some(c => c.pending) ? "environment.filterChecking" : "environment.filterEmpty");
}

document.getElementById("environmentFilters").addEventListener("click", event => {
  const button = event.target.closest("button[data-filter]");
  if (!button) return;
  environmentFilter = button.dataset.filter;
  renderEnvironmentFilters();
});

function environmentCard(id) {
  const card = document.createElement("article");
  card.className = "environment-card";
  const top = document.createElement("div"); top.className = "environment-card__top";
  const title = document.createElement("div");
  const name = document.createElement("h3"); name.textContent = ({ node: "Node.js", npm: "npm", git: "Git", ffmpeg: "ffmpeg" })[id] || id;
  const purpose = document.createElement("p"); purpose.textContent = L("environment.purpose." + id);
  title.append(name, purpose);
  const badge = document.createElement("span"); badge.className = "environment-badge is-checking";
  badge.textContent = L("environment.checking");
  top.append(title, badge);
  const details = document.createElement("div"); details.className = "environment-card__details";
  const fields = {};
  for (const key of ["current", "latest", "update", "checked"]) {
    const field = document.createElement("div"); const label = document.createElement("span");
    const value = document.createElement("strong"); label.textContent = L("environment." + key);
    value.textContent = "—"; field.append(label, value); details.appendChild(field); fields[key] = value;
  }
  const note = document.createElement("p"); note.className = "environment-card__note"; note.hidden = true;
  card.append(top, details, note);
  return { card, badge, fields, note };
}

async function loadEnvironmentSoftware() {
  const rows = document.getElementById("environmentRows");
  const message = document.getElementById("environmentMessage");
  const identity = document.getElementById("environmentIdentity");
  const button = document.getElementById("environmentRefresh");
  const request = ++environmentRequest;
  button.disabled = true;
  message.textContent = L("environment.loading");
  rows.replaceChildren();
  environmentCards = [];
  renderEnvironmentFilters();
  try {
    const response = await fetch("/api/v1/admin/environment/software/catalog");
    if (!response.ok) throw new Error(response.status);
    const result = await response.json();
    if (!result.data) throw new Error(result.message || "");
    if (request !== environmentRequest) return;
    const data = result.data;
    identity.textContent = L("environment.runtime", { name: data.environment });
    message.textContent = data.supported ? "" : L("environment.unsupported");
    const cards = (data.software || []).map(id => ({ id, item: null, pending: data.supported, ...environmentCard(id) }));
    environmentCards = cards;
    cards.forEach(c => rows.appendChild(c.card));
    renderEnvironmentFilters();
    await Promise.all(cards.map(async c => {
      if (!data.supported) {
        c.badge.className = "environment-badge is-unknown";
        c.badge.textContent = L("environment.notSupported");
        renderEnvironmentFilters();
        return;
      }
      try {
        const response = await fetch("/api/v1/admin/environment/software/" + encodeURIComponent(c.id));
        if (!response.ok) throw new Error(response.status);
        const result = await response.json();
        const item = result.data && result.data.software && result.data.software[0];
        if (!item) throw new Error("missing status");
        if (request !== environmentRequest) return;
        c.item = item;
        c.pending = false;
        const unknown = L("environment.unknown");
        const state = !item.installed ? "missing" : item.version ? "ready" : "unknown";
        c.badge.className = "environment-badge is-" + state;
        c.badge.textContent = L("environment." + state);
        c.fields.current.textContent = item.version || (item.installed ? unknown : "—");
        c.fields.latest.textContent = item.latestVersion ? item.latestVersion + (item.latestSource ? " · " + item.latestSource : "") : unknown;
        c.fields.update.textContent = !item.installed ? "—" : item.updateAvailable == null ? unknown : L(item.updateAvailable ? "environment.updateYes" : "environment.upToDate");
        c.fields.update.className = item.updateAvailable ? "is-update" : "";
        c.fields.checked.textContent = item.checkedAt ? new Date(item.checkedAt).toLocaleString() : unknown;
        c.note.hidden = !item.error && !item.path;
        c.note.textContent = [item.path, item.error].filter(Boolean).join(" · ");
        c.note.title = c.note.textContent; // the path is cut to one line; the whole of it on hover
        renderEnvironmentFilters();
      } catch (e) {
        if (request !== environmentRequest) return;
        c.pending = false;
        c.badge.className = "environment-badge is-error";
        c.badge.textContent = L("environment.checkFailed");
        c.note.hidden = false; c.note.textContent = L("environment.failed");
        renderEnvironmentFilters();
      }
    }));
  } catch (e) {
    if (request === environmentRequest) message.textContent = L("environment.failed");
  } finally {
    if (request === environmentRequest) button.disabled = false;
  }
}
document.getElementById("environmentRefresh").addEventListener("click", loadEnvironmentSoftware);

// ---------- system settings (admin) ----------
Object.assign(api, {
  getSettings: () => fetch("/api/v1/settings").then(r => r.json()),
  updateSettings: body => fetch("/api/v1/settings", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(r => r.json()),
  getInboxSettings: () => fetch("/api/v1/settings/inbox").then(r => r.json()),
  changeLog: q => fetch("/api/v1/admin/settings/log?" + new URLSearchParams(q)).then(kbJson),
  updateInboxSettings: body => fetch("/api/v1/settings/inbox", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(r => r.json()),
});

// Default model: a single-choice dropdown in the same style as the ones below, grouped by tier. Keeps the value
// itself ("" = no model picked), because it is no longer a native select.
const agentModelPick = {
  root: document.getElementById("sfAgentModel"),
  trigger: document.getElementById("sfAgentModelTrigger"),
  menu: document.getElementById("sfAgentModelMenu"),
  rows: [], // {group} headings and {value,label} choices, in the order shown
  value: "",
  placeholder: "",
  disabled: false,
  render() {
    const nodes = [];
    let last = null;
    this.rows.forEach(r => {
      if (r.group !== undefined) {
        if (r.group && r.group !== last) {
          const h = document.createElement("p");
          h.className = "multi-select__group";
          h.textContent = r.group;
          nodes.push(h);
        }
        last = r.group;
        return;
      }
      const b = document.createElement("button");
      b.type = "button";
      b.className = "multi-select__option multi-select__option--single" + (r.value === this.value ? " is-current" : "");
      b.setAttribute("role", "option");
      b.setAttribute("aria-selected", String(r.value === this.value));
      const name = document.createElement("span");
      name.className = "multi-select__name";
      name.textContent = r.label;
      const check = document.createElement("span");
      check.className = "multi-select__check";
      check.textContent = r.value === this.value ? "✓" : "";
      b.append(name, check);
      b.addEventListener("click", () => {
        this.value = r.value;
        this.render();
        this.paint();
        closeAgentModelMenu();
      });
      nodes.push(b);
    });
    this.menu.replaceChildren(...nodes);
  },
  paint() {
    this.trigger.replaceChildren();
    const picked = this.rows.find(r => r.value !== undefined && r.value === this.value);
    const span = document.createElement("span");
    if (this.value) {
      span.className = "multi-select__name";
      span.textContent = picked ? picked.label : this.value;
    } else {
      span.className = "multi-select__placeholder";
      span.textContent = this.placeholder;
    }
    this.trigger.appendChild(span);
    this.trigger.disabled = this.disabled;
    this.root.classList.toggle("is-unavailable", this.disabled);
  },
};

function closeAgentModelMenu() {
  agentModelPick.menu.hidden = true;
  agentModelPick.trigger.setAttribute("aria-expanded", "false");
}

agentModelPick.trigger.addEventListener("click", () => {
  if (agentModelPick.disabled) return;
  const open = agentModelPick.menu.hidden;
  agentModelPick.menu.hidden = !open;
  agentModelPick.trigger.setAttribute("aria-expanded", String(open));
});
document.addEventListener("click", e => { if (!agentModelPick.root.contains(e.target)) closeAgentModelMenu(); });
agentModelPick.root.addEventListener("keydown", e => {
  if (e.key === "Escape" && !agentModelPick.menu.hidden) {
    e.stopPropagation();
    closeAgentModelMenu();
    agentModelPick.trigger.focus();
  }
});

const sel = {
  form: document.getElementById("settingsForm"),
  companyName: document.getElementById("sfCompanyName"),
  logoPreview: document.getElementById("sfLogoPreview"),
  logoInput: document.getElementById("sfLogoInput"),
  logoReset: document.getElementById("sfLogoReset"),
  companyShortName: document.getElementById("sfCompanyShortName"),
  userQuota: document.getElementById("sfUserQuota"),
  displayCurrency: document.getElementById("sfDisplayCurrency"),
  cnyRate: document.getElementById("sfCnyRate"),
  cnyRateField: document.getElementById("sfCnyRateField"),
  publicUrl: document.getElementById("sfPublicUrl"),
  codeRoots: document.getElementById("sfCodeRoots"),
  chatMaxToolCalls: document.getElementById("sfChatMaxToolCalls"),
  inboxQuiet: document.getElementById("sfInboxQuiet"),
  inboxDigest: document.getElementById("sfInboxDigest"),
  inboxUpgradeNotify: document.getElementById("sfInboxUpgradeNotify"),
  inboxUpgradeTodo: document.getElementById("sfInboxUpgradeTodo"),
  docStyleOn: document.getElementById("sfDocStyleOn"),
  docStyleSkill: document.getElementById("sfDocStyleSkill"),
  missing: document.getElementById("sfAgentModelMissing"),
  filtered: document.getElementById("sfAgentModelFiltered"),
  status: document.getElementById("sfStatus"),
};

// ---------- tabs: one form split by kind; the requirement source tab loads when opened ----------
const settingsTabs = document.getElementById("settingsTabs");
let settingsTab = "company";

function showSettingsTab(tab) {
  if (currentView === "settings") setDetailHash("settings", tab); // a refresh comes back to this tab
  settingsTab = tab;
  settingsTabs.querySelectorAll("[data-settings-tab]").forEach(b => {
    const on = b.dataset.settingsTab === tab;
    b.classList.toggle("is-active", on);
    b.setAttribute("aria-selected", String(on));
  });
  document.querySelectorAll("[data-settings-panel]").forEach(p => { p.hidden = p.dataset.settingsPanel !== tab; });
  document.getElementById("settingsActions").hidden = false;
  if (tab === "changelog") renderChangeLog();
}
settingsTabs.addEventListener("click", e => {
  const b = e.target.closest("[data-settings-tab]");
  if (b) showSettingsTab(b.dataset.settingsTab);
});

async function loadSystemSettings() {
  try { const res = await api.getSettings(); systemSettings = (res && res.data) || {}; } catch (e) { systemSettings = {}; }
}

async function loadSettingsForm() {
  sel.status.textContent = "";
  const [{ groups, listed, failed }] = await Promise.all([loadChatModels(), loadSystemSettings()]);
  const ok = groups.reduce((n, g) => n + g.models.length, 0);
  const current = systemSettings.agentDefaultModel || "";
  sel.companyName.value = systemSettings.companyName || "";
  refreshLogo();
  sel.companyShortName.value = systemSettings.companyShortName || "";
  sel.userQuota.value = systemSettings.userMonthlyQuotaUsd ?? 500;
  fillDisplayCurrency();
  sel.publicUrl.value = systemSettings.publicUrl || "";
  sel.codeRoots.value = (systemSettings.codeRoots || []).join("\n");
  loadPluginSettings();
  sel.chatMaxToolCalls.value = systemSettings.chatTurnMaxToolCalls ?? 60;
  sel.docStyleOn.checked = systemSettings.docStyleOn !== false;
  fillDocStyleSkills(systemSettings.docStyleSkill || "");
  try {
    const inbox = await api.getInboxSettings();
    const s = (inbox && inbox.data) || {};
    sel.inboxQuiet.value = s.quietMinutes ?? 30;
    sel.inboxDigest.value = s.digestTime || "09:00";
    sel.inboxUpgradeNotify.checked = s.upgradeNotify !== false;
    sel.inboxUpgradeTodo.checked = s.upgradeTodo !== false;
  } catch (e) { /* keep the defaults */ }

  renderModelChoices(groups, listed, failed, current);
  backupModels = (systemSettings.backupModels || []).slice();
  backupGroups = groups;
  renderBackupModels();
  loadFixedModels();
  if (!failed && !ok) waitForModels();
}

/** The default-model dropdown, from the models that pass the check; {@code current} stays selected. */
function renderModelChoices(groups, listed, failed, current) {
  const ok = groups.reduce((n, g) => n + g.models.length, 0);
  const label = m => m.displayName && m.displayName !== m.id ? m.displayName + " (" + m.id + ")" : m.id;
  // Nothing picked = the most expensive model that can run; say so, or that nothing can.
  const auto = L(failed || ok ? "settings.modelAuto" : "chat.noModel");
  const rows = [{ group: null }, { value: "", label: auto }];
  tierGroups(groups).forEach(gr => {
    rows.push({ group: gr.label });
    gr.models.forEach(m => rows.push({ value: m.id, label: label(m) }));
  });
  // Keep a saved value pickable even if it no longer passes the check.
  if (current && !groups.some(g => g.models.some(m => m.id === current))) {
    rows.push({ group: L("settings.modelCurrent") }, { value: current, label: current });
  }
  agentModelPick.rows = rows;
  agentModelPick.value = current || "";
  agentModelPick.placeholder = auto;
  const none = !failed && !ok;
  agentModelPick.disabled = none && !current;
  agentModelPick.render();
  agentModelPick.paint();
  sel.missing.hidden = !none;
  sel.filtered.hidden = !ok || ok === listed;
  sel.filtered.textContent = L("settings.modelsFiltered", { ok, total: listed });
}

// Every admin configuration change in one list: who, which area, what moved, and from what to what.
let chgAreasBuilt = false;
async function renderChangeLog() {
  const areaSel = document.getElementById("chgArea");
  const rows = document.getElementById("chgRows");
  const empty = document.getElementById("chgEmpty");
  if (!chgAreasBuilt) {
    chgAreasBuilt = true;
    [["", "chg.area.all"], ["company", "chg.area.company"], ["login", "chg.area.login"],
      ["inbox", "chg.area.inbox"], ["tasks", "chg.area.tasks"]]
      .forEach(([v, k]) => areaSel.append(new Option(L(k), v)));
    areaSel.addEventListener("change", () => renderChangeLog());
  }
  let list = [];
  try { list = (await api.changeLog(areaSel.value ? { area: areaSel.value, limit: 200 } : { limit: 200 })) || []; }
  catch (e) { showToast(e.message, true); }
  empty.hidden = list.length > 0;
  rows.replaceChildren(...list.map(e => {
    const tr = document.createElement("tr");
    const cell = text => {
      const td = document.createElement("td");
      td.textContent = text;
      return td;
    };
    const area = L("chg.area." + e.area);
    const field = L("chg.field." + e.field);
    tr.append(cell(e.at ? new Date(e.at).toLocaleString() : "—"), cell(e.actor || "—"),
      cell(area === "chg.area." + e.area ? e.area : area),
      cell(field === "chg.field." + e.field ? e.field : field),
      cell(e.oldValue ?? "—"), cell(e.newValue ?? "—"));
    return tr;
  }));
}

// Opened right after a start, the models may not have passed their check yet: look again for a while, and refresh
// only the model choices when they appear, so nothing typed into the form meanwhile is lost.
const MODEL_WAIT_MS = 5000, MODEL_WAIT_TRIES = 24;
let modelWait = null;
function waitForModels(tries = MODEL_WAIT_TRIES) {
  clearTimeout(modelWait);
  modelWait = setTimeout(async () => {
    if (document.querySelector('[data-pane="settings"]').hidden) return; // left the page: loading it again restarts this
    const { groups, listed, failed } = await loadChatModels();
    if (failed || !groups.length) {
      if (tries > 1) waitForModels(tries - 1);
      return;
    }
    renderModelChoices(groups, listed, failed, agentModelPick.value);
    backupGroups = groups;
    renderBackupModels();
    refreshFixedOffered();
  }, MODEL_WAIT_MS);
}

// Backup models: where conversations go, in order, when the default model can't run.
// A multi-select dropdown; the order models are ticked in is the order they're tried.
let backupModels = [];
let backupGroups = [];
const backupSelect = {
  root: document.getElementById("sfBackup"),
  trigger: document.getElementById("sfBackupTrigger"),
  menu: document.getElementById("sfBackupMenu"),
};
function renderBackupModels() {
  backupSelect.menu.replaceChildren();
  const offered = tierGroups(backupGroups).flatMap(g => g.models.map(m => ({ group: g.label, model: m })));
  // A saved backup that no longer passes the check stays listed, so it can be unticked.
  backupModels.filter(id => !offered.some(o => o.model.id === id))
    .forEach(id => offered.push({ group: L("settings.modelCurrent"), model: { id } }));
  if (!offered.length) {
    const p = document.createElement("p");
    p.className = "multi-select__empty";
    p.textContent = L("settings.modelsMissing");
    backupSelect.menu.appendChild(p);
  }
  let lastGroup = null;
  offered.forEach(({ group, model: m }) => {
    if (group !== lastGroup) {
      const h = document.createElement("p");
      h.className = "multi-select__group";
      h.textContent = group;
      backupSelect.menu.appendChild(h);
      lastGroup = group;
    }
    const label = document.createElement("label");
    label.className = "multi-select__option";
    label.setAttribute("role", "option");
    const cb = document.createElement("input");
    cb.type = "checkbox";
    cb.checked = backupModels.includes(m.id);
    label.setAttribute("aria-selected", String(cb.checked));
    cb.addEventListener("change", () => {
      backupModels = backupModels.filter(id => id !== m.id);
      if (cb.checked) backupModels.push(m.id);
      label.setAttribute("aria-selected", String(cb.checked));
      renderBackupTrigger();
    });
    const name = document.createElement("span");
    name.className = "multi-select__name";
    name.textContent = m.displayName && m.displayName !== m.id ? m.displayName + " (" + m.id + ")" : m.id;
    label.append(cb, name);
    backupSelect.menu.appendChild(label);
  });
  renderBackupTrigger();
}
function renderBackupTrigger() {
  backupSelect.trigger.replaceChildren();
  if (!backupModels.length) {
    const ph = document.createElement("span");
    ph.className = "multi-select__placeholder";
    ph.textContent = L("settings.backupAuto");
    backupSelect.trigger.appendChild(ph);
    return;
  }
  backupModels.forEach((id, i) => {
    const chip = document.createElement("span");
    chip.className = "multi-select__chip";
    chip.textContent = (i + 1) + ". " + id;
    backupSelect.trigger.appendChild(chip);
  });
}
function closeBackupMenu() {
  backupSelect.menu.hidden = true;
  backupSelect.trigger.setAttribute("aria-expanded", "false");
}
backupSelect.trigger.addEventListener("click", () => {
  const open = backupSelect.menu.hidden;
  backupSelect.menu.hidden = !open;
  backupSelect.trigger.setAttribute("aria-expanded", String(open));
});
document.addEventListener("click", e => { if (!backupSelect.root.contains(e.target)) closeBackupMenu(); });
backupSelect.root.addEventListener("keydown", e => { if (e.key === "Escape" && !backupSelect.menu.hidden) { e.stopPropagation(); closeBackupMenu(); backupSelect.trigger.focus(); } });

// Fixed task models: only models with "use for tasks" on can be picked; they're tried cheapest first, so they're
// listed (and numbered) in price order rather than in the order ticked.
let fixedModels = [];
let fixedOffered = []; // model-price rows with forTasks on, cheapest first
const fixedSelect = {
  on: document.getElementById("sfFixedOn"),
  field: document.getElementById("sfFixedField"),
  root: document.getElementById("sfFixed"),
  trigger: document.getElementById("sfFixedTrigger"),
  menu: document.getElementById("sfFixedMenu"),
};
async function loadFixedModels() {
  fixedModels = (systemSettings.taskFixedModels || []).slice();
  fixedSelect.on.checked = !!systemSettings.taskFixedModelsOn;
  fixedSelect.field.hidden = !fixedSelect.on.checked;
  await refreshFixedOffered();
}
/** The models tasks may be held to; the ticks made so far stay. */
async function refreshFixedOffered() {
  try { fixedOffered = ((await api.mpOverview()) || {}).models || []; } catch (e) { fixedOffered = []; }
  fixedOffered = fixedOffered.filter(m => m.forTasks && m.enabled && m.available);
  renderFixedModels();
}
const fixedOrder = () => fixedOffered.map(m => m.id).filter(id => fixedModels.includes(id))
  .concat(fixedModels.filter(id => !fixedOffered.some(m => m.id === id)));
function renderFixedModels() {
  fixedSelect.menu.replaceChildren();
  // A saved model that can't be used for tasks any more stays listed, so it can be unticked.
  const stale = fixedModels.filter(id => !fixedOffered.some(m => m.id === id));
  if (!fixedOffered.length && !stale.length) {
    const p = document.createElement("p");
    p.className = "multi-select__empty";
    p.textContent = L("settings.fixedNone");
    fixedSelect.menu.appendChild(p);
  }
  const option = (id, hint) => {
    const label = document.createElement("label");
    label.className = "multi-select__option";
    label.setAttribute("role", "option");
    const cb = document.createElement("input");
    cb.type = "checkbox";
    cb.checked = fixedModels.includes(id);
    label.setAttribute("aria-selected", String(cb.checked));
    cb.addEventListener("change", () => {
      fixedModels = fixedModels.filter(x => x !== id);
      if (cb.checked) fixedModels.push(id);
      label.setAttribute("aria-selected", String(cb.checked));
      renderFixedTrigger();
    });
    const name = document.createElement("span");
    name.className = "multi-select__name";
    name.textContent = hint ? id + " · " + hint : id;
    label.append(cb, name);
    fixedSelect.menu.appendChild(label);
  };
  // By the same tiers the chat and the default-model picker use; inside a tier, cheapest first (the order offered).
  const byCli = new Map();
  fixedOffered.forEach(m => {
    const key = m.cli || "other";
    if (!byCli.has(key)) byCli.set(key, []);
    byCli.get(key).push(m);
  });
  tierGroups([...byCli.entries()].map(([key, models]) => ({ label: key, models }))).forEach(gr => {
    const h = document.createElement("p");
    h.className = "multi-select__group";
    h.textContent = gr.label;
    fixedSelect.menu.appendChild(h);
    gr.models.forEach(m => option(m.id, [m.cli, m.input == null ? null : "$" + m.input + " / $" + m.output].filter(Boolean).join(" · ")));
  });
  if (stale.length) {
    const h = document.createElement("p");
    h.className = "multi-select__group";
    h.textContent = L("settings.fixedUnavailable");
    fixedSelect.menu.appendChild(h);
    stale.forEach(id => option(id, null));
  }
  renderFixedTrigger();
}
function renderFixedTrigger() {
  fixedSelect.trigger.replaceChildren();
  const ids = fixedOrder();
  if (!ids.length) {
    const ph = document.createElement("span");
    ph.className = "multi-select__placeholder";
    ph.textContent = L("settings.fixedPick");
    fixedSelect.trigger.appendChild(ph);
    return;
  }
  ids.forEach((id, i) => {
    const chip = document.createElement("span");
    chip.className = "multi-select__chip";
    chip.textContent = (i + 1) + ". " + id;
    fixedSelect.trigger.appendChild(chip);
  });
}
function closeFixedMenu() {
  fixedSelect.menu.hidden = true;
  fixedSelect.trigger.setAttribute("aria-expanded", "false");
}
fixedSelect.on.addEventListener("change", () => { fixedSelect.field.hidden = !fixedSelect.on.checked; });
fixedSelect.trigger.addEventListener("click", () => {
  const open = fixedSelect.menu.hidden;
  fixedSelect.menu.hidden = !open;
  fixedSelect.trigger.setAttribute("aria-expanded", String(open));
});
document.addEventListener("click", e => { if (!fixedSelect.root.contains(e.target)) closeFixedMenu(); });
fixedSelect.root.addEventListener("keydown", e => { if (e.key === "Escape" && !fixedSelect.menu.hidden) { e.stopPropagation(); closeFixedMenu(); fixedSelect.trigger.focus(); } });

function fillDisplayCurrency() {
  sel.displayCurrency.value = systemSettings.displayCurrency === "CNY" ? "CNY" : "USD";
  sel.cnyRate.value = systemSettings.cnyExchangeRate ?? 7.2;
  sel.cnyRateField.hidden = sel.displayCurrency.value !== "CNY";
}
sel.displayCurrency.addEventListener("change", () => { sel.cnyRateField.hidden = sel.displayCurrency.value !== "CNY"; });

sel.form.addEventListener("submit", async e => {
  e.preventDefault();
  sel.status.textContent = "";
  const cny = sel.displayCurrency.value === "CNY";
  const rate = Number(sel.cnyRate.value);
  if (cny && (sel.cnyRate.value.trim() === "" || !(rate > 0))) {
    sel.status.textContent = L("settings.saveFailed") + " " + L("settings.cnyRateInvalid");
    sel.cnyRate.focus();
    return;
  }
  try {
    const res = await api.updateSettings({
      // "" clears; null would keep the saved value
      agentDefaultModel: agentModelPick.value,
      companyName: sel.companyName.value.trim(),
      companyShortName: sel.companyShortName.value.trim(),
      userMonthlyQuotaUsd: sel.userQuota.value === "" ? null : Number(sel.userQuota.value),
      displayCurrency: sel.displayCurrency.value,
      cnyExchangeRate: cny ? sel.cnyRate.value.trim() : null, // ignored while USD: the saved rate is kept
      publicUrl: sel.publicUrl.value.trim(), // "" clears it
      backupModels,
      taskFixedModelsOn: fixedSelect.on.checked,
      taskFixedModels: fixedOrder(),
      codeRoots: sel.codeRoots.value.split("\n").map(s => s.trim()).filter(Boolean),
      chatTurnMaxToolCalls: sel.chatMaxToolCalls.value === "" ? null : Number(sel.chatMaxToolCalls.value),
      docStyleOn: sel.docStyleOn.checked,
      docStyleSkill: sel.docStyleSkill.value,
    });
    if (!res || !res.data) throw new Error((res && res.message) || "no data");
    await savePluginSettings();
    // The inbox rules live on their own endpoint; blank digest time restores the default.
    const inbox = await api.updateInboxSettings({
      quietMinutes: sel.inboxQuiet.value === "" ? null : Number(sel.inboxQuiet.value),
      digestTime: sel.inboxDigest.value || "",
      upgradeNotify: sel.inboxUpgradeNotify.checked,
      upgradeTodo: sel.inboxUpgradeTodo.checked,
    });
    if (inbox && inbox.data) {
      sel.inboxQuiet.value = inbox.data.quietMinutes;
      sel.inboxDigest.value = inbox.data.digestTime;
      sel.inboxUpgradeNotify.checked = inbox.data.upgradeNotify !== false;
      sel.inboxUpgradeTodo.checked = inbox.data.upgradeTodo !== false;
    }
    systemSettings = res.data;
    sel.codeRoots.value = (systemSettings.codeRoots || []).join("\n");
  sel.chatMaxToolCalls.value = systemSettings.chatTurnMaxToolCalls ?? 60;
    sel.docStyleOn.checked = systemSettings.docStyleOn !== false;
    fillDocStyleSkills(systemSettings.docStyleSkill || "");
    backupModels = (systemSettings.backupModels || []).slice();
    renderBackupModels();
    fixedModels = (systemSettings.taskFixedModels || []).slice();
    fixedSelect.on.checked = !!systemSettings.taskFixedModelsOn;
    renderFixedModels();
    fillDisplayCurrency();
    sel.status.textContent = L("settings.saved");
      if (currentMe) {
      currentMe.companyName = systemSettings.companyName;
      currentMe.companyShortName = systemSettings.companyShortName;
      renderAccount();
    }
    if (activeAgent) renderAgentPanel(activeAgent);
  } catch (err) {
    sel.status.textContent = L("settings.saveFailed") + " " + err.message;
  }
});

// ---------- the company logo ----------
// Applied the moment it's chosen (no Save needed); the sign-in page and the top left both show it.
Object.assign(api, {
  hasLogo: () => fetch("/api/v1/settings/logo").then(kbJson),
  setLogo: data => fetch("/api/v1/settings/logo", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ data }),
  }).then(kbJson),
  resetLogo: () => fetch("/api/v1/settings/logo", { method: "DELETE" }).then(kbJson),
});

async function refreshLogo() {
  const bust = "/api/v1/branding/logo?t=" + Date.now();
  sel.logoPreview.src = bust;
  document.getElementById("brandLogo").src = bust;
  try { sel.logoReset.hidden = !(await api.hasLogo()); } catch (e) { sel.logoReset.hidden = true; }
}

sel.logoInput.addEventListener("change", async () => {
  const file = sel.logoInput.files && sel.logoInput.files[0];
  sel.logoInput.value = "";
  if (!file) return;
  if (file.size > 1024 * 1024) { showToast(L("settings.logoTooBig"), true); return; }
  try {
    await api.setLogo(await readBase64(file));
    await refreshLogo();
    showToast(L("settings.logoSaved"), false);
  } catch (e) { showToast(e.message, true); }
});
sel.logoReset.addEventListener("click", async () => {
  try { await api.resetLogo(); await refreshLogo(); showToast(L("settings.logoResetDone"), false); }
  catch (e) { showToast(e.message, true); }
});

/** The select lists the company's skills; an empty value is the default standard (去 AI 味写作规范). */
function fillDocStyleSkills(current) {
  const select = sel.docStyleSkill;
  select.innerHTML = "";
  const def = document.createElement("option");
  def.value = "";
  def.textContent = "去 AI 味写作规范";
  select.appendChild(def);
  fetch("/api/v1/skills").then(r => r.json()).then(res => {
    ((res && res.data) || []).filter(s => s.space === "company" && s.name !== "去 AI 味写作规范").forEach(s => {
      const o = document.createElement("option");
      o.value = s.id;
      o.textContent = s.name;
      select.appendChild(o);
    });
    select.value = current;
  }).catch(() => { select.value = ""; });
}

// A "?" inside a label must only explain, not tick the checkbox or focus the field it labels.
document.querySelectorAll('[data-pane="settings"] .tip').forEach(t => t.addEventListener("click", e => e.preventDefault()));


// ---------- each plugin's settings (System settings → Tasks) ----------
// Drawn from what the plugins declare: one card per plugin, a field per setting, saved with the rest of the form.
Object.assign(api, {
  pluginSettings: () => fetch("/api/v1/admin/plugins/settings").then(kbJson),
  savePluginSettings: (kind, values) => fetch("/api/v1/admin/plugins/" + encodeURIComponent(kind) + "/settings", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(values),
  }).then(kbJson),
});

/** A plugin writes its settings in one language; the page's dictionary overrides it where it has an entry. */
function pluginText(key, fallback) {
  const t = L(key);
  return t === key ? fallback : t;
}

async function loadPluginSettings() {
  const box = document.getElementById("sfPlugins");
  let list = [];
  try { list = (await api.pluginSettings()) || []; } catch (e) { list = []; }
  box.replaceChildren(...list.map(p => {
    const card = document.createElement("section");
    card.className = "settings-card";
    const title = document.createElement("h3");
    title.className = "settings-card__title";
    title.textContent = pluginText("plugin.label." + p.kind, p.label);
    const row = document.createElement("div");
    row.className = "field-row";
    p.settings.forEach(s => row.appendChild(pluginSettingField(p.kind, s)));
    card.append(title, row);
    return card;
  }));
}

function pluginSettingField(kind, s) {
  const label = document.createElement("label");
  label.className = "field";
  const name = document.createElement("span");
  name.className = "field__label";
  const text = document.createElement("span");
  text.textContent = pluginText("plugin." + kind + "." + s.key, s.label);
  name.appendChild(text);
  if (s.help) {
    const tip = document.createElement("span");
    tip.className = "tip";
    tip.tabIndex = 0;
    tip.setAttribute("role", "button");
    tip.setAttribute("aria-label", "?");
    tip.textContent = "?";
    const bubble = document.createElement("span");
    bubble.className = "tip__bubble";
    bubble.setAttribute("role", "tooltip");
    bubble.textContent = pluginText("plugin." + kind + "." + s.key + ".help", s.help);
    tip.appendChild(bubble);
    name.appendChild(tip);
  }
  let input;
  if (s.type === "paths" || s.type === "text") {
    input = document.createElement("textarea");
    input.rows = 3;
    input.spellcheck = false;
  } else if (s.type === "boolean") {
    input = document.createElement("input");
    input.type = "checkbox";
    input.checked = s.value === "true";
  } else {
    input = document.createElement("input");
    input.type = "number";
    if (s.min != null) input.min = s.min;
    if (s.max != null) input.max = s.max;
    input.step = s.type === "integer" ? "1" : "any";
  }
  if (s.type !== "boolean") input.value = s.value ?? "";
  input.id = "sfPlugin-" + kind + "-" + s.key;
  input.dataset.plugin = kind;
  input.dataset.key = s.key;
  label.append(name, input);
  return label;
}

async function savePluginSettings() {
  const byKind = {};
  document.querySelectorAll("#sfPlugins [data-plugin]").forEach(i => {
    (byKind[i.dataset.plugin] = byKind[i.dataset.plugin] || {})[i.dataset.key] = i.type === "checkbox" ? String(i.checked) : i.value;
  });
  for (const [kind, values] of Object.entries(byKind)) {
    await api.savePluginSettings(kind, values);
  }
}
