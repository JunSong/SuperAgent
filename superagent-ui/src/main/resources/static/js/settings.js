// SuperAgent UI — System settings (admin).
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

// ---------- system settings (admin) ----------
Object.assign(api, {
  getSettings: () => fetch("/api/v1/settings").then(r => r.json()),
  updateSettings: body => fetch("/api/v1/settings", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(r => r.json()),
  getInboxSettings: () => fetch("/api/v1/settings/inbox").then(r => r.json()),
  getRequirementSettings: () => fetch("/api/v1/settings/requirement").then(kbJson),
  updateRequirementSettings: body => fetch("/api/v1/settings/requirement", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  getInboxSuggestions: () => fetch("/api/v1/inbox/rule-suggestions").then(r => r.json()),
  getInboxWeeklySuggestions: () => fetch("/api/v1/inbox/rule-suggestions/weekly").then(r => r.json()),
  getPersonalWorkers: () => fetch("/api/v1/settings/personal-workers").then(r => r.json()),
  putPersonalWorkers: body => fetch("/api/v1/settings/personal-workers", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(r => r.json()),
  updateInboxSettings: body => fetch("/api/v1/settings/inbox", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(r => r.json()),
  getGatewaySettings: () => fetch("/api/v1/settings/gateway").then(kbJson),
  putGatewaySettings: body => fetch("/api/v1/settings/gateway", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  getGatewayKeys: () => fetch("/api/v1/settings/gateway/keys").then(kbJson),
  rotateGatewayKey: userId => fetch("/api/v1/settings/gateway/keys/" + encodeURIComponent(userId) + "/rotate",
    { method: "POST" }).then(kbJson),
  revokeGatewayKey: userId => fetch("/api/v1/settings/gateway/keys/" + encodeURIComponent(userId) + "/revoke",
    { method: "POST" }).then(kbJson),
  getMediaSettings: () => fetch("/api/v1/media/transcribe-settings").then(kbJson),
  putMediaSettings: body => fetch("/api/v1/media/transcribe-settings", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  companyMemory: () => fetch("/api/v1/company/memory").then(r => r.json()),
  addCompanyMemoryFact: body => fetch("/api/v1/company/memory/facts", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(r => r.json()),
  updateCompanyMemoryFact: (id, body) => fetch("/api/v1/company/memory/facts/" + encodeURIComponent(id), {
    method: "PATCH", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(r => r.json()),
  deleteCompanyMemoryFact: id => fetch("/api/v1/company/memory/facts/" + encodeURIComponent(id),
    { method: "DELETE" }).then(r => r.json()),
  companyInsights: () => fetch("/api/v1/company/memory/insights").then(r => r.json()),
  promoteCompanyInsight: text => fetch("/api/v1/company/memory/insights/promote", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ text }),
  }).then(r => r.json()),
  exportCompanyMemory: () => fetch("/api/v1/company/memory/export").then(kbJson),
  importCompanyMemory: (mode, file) => kbPost(
    "/api/v1/company/memory/import?mode=" + encodeURIComponent(mode), file),
});

const listOf = value => (value || "").split(",").map(s => s.trim()).filter(Boolean);

/** What people's own corrections suggest: adding a source to the blocked list is a click, then Save. */
async function renderInboxSuggestions() {
  if (!sel.inboxSuggestions) return;
  let list = [];
  let weekly = null;
  try {
    const [res, weeklyRes] = await Promise.all([
      api.getInboxSuggestions(),
      api.getInboxWeeklySuggestions().catch(() => null),
    ]);
    list = (res && res.data) || [];
    weekly = (weeklyRes && weeklyRes.data) || null;
  } catch (e) {
    list = [];
  }
  sel.inboxSuggestionList.innerHTML = "";
  const weeklyCount = (weekly && weekly.corrections) || 0;
  sel.inboxSuggestions.hidden = list.length === 0 && weeklyCount === 0;
  if (sel.inboxSuggestionWeekly) {
    sel.inboxSuggestionWeekly.hidden = weeklyCount === 0;
    sel.inboxSuggestionWeekly.textContent = weeklyCount > 0
      ? L("settings.inboxSuggestionsWeekly", { n: weeklyCount }) : "";
  }
  list.forEach(s => {
    const li = document.createElement("li");
    const text = document.createElement("span");
    text.textContent = s.suggestion;
    const apply = document.createElement("button");
    apply.type = "button";
    apply.className = "link-btn";
    const labelKey = s.kind === "threshold" ? "settings.inboxSuggestionApplyThreshold"
      : s.kind === "keyword" ? "settings.inboxSuggestionApplyKeyword"
      : s.kind === "dnd" ? "settings.inboxSuggestionApplyDnd"
      : "settings.inboxSuggestionApply";
    apply.textContent = L(labelKey);
    apply.addEventListener("click", () => {
      if (s.kind === "keyword") {
        const words = listOf(sel.inboxBlockedKeywords.value);
        if (!words.includes(s.value)) words.push(s.value);
        sel.inboxBlockedKeywords.value = words.join(", ");
      } else if (s.kind === "dnd") {
        const [start, end] = String(s.value).split("-");
        sel.inboxDndStart.value = start || "";
        sel.inboxDndEnd.value = end || "";
      } else if (s.kind === "threshold") {
        sel.inboxActionThreshold.value = s.value;
      } else {
        const values = listOf(sel.inboxBlockedSources.value);
        if (!values.includes(s.value)) values.push(s.value);
        sel.inboxBlockedSources.value = values.join(", ");
      }
      apply.disabled = true;
      apply.textContent = L("settings.inboxSuggestionApplied");
    });
    li.append(text, apply);
    sel.inboxSuggestionList.appendChild(li);
  });
}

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
  form: document.getElementById("companyForm"),
  quotaDefaultSave: document.getElementById("sfQuotaDefaultSave"),
  quotaCurrencySave: document.getElementById("sfQuotaCurrencySave"),
  quotaCreditsSave: document.getElementById("sfQuotaCreditsSave"),
  agentModelsSave: document.getElementById("sfAgentModelsSave"),
  taskModelsSave: document.getElementById("sfTaskModelsSave"),
  chatSave: document.getElementById("sfChatSave"),
  tasksSave: document.getElementById("sfTasksSave"),
  inboxSave: document.getElementById("sfInboxSave"),
  reqMode: document.getElementById("sfReqMode"),
  reqConnector: document.getElementById("sfReqConnector"),
  reqConnectorField: document.getElementById("sfReqConnectorField"),
  reqError: document.getElementById("sfReqError"),
  reqSave: document.getElementById("sfReqSave"),
  companyName: document.getElementById("sfCompanyName"),
  logoPreview: document.getElementById("sfLogoPreview"),
  logoInput: document.getElementById("sfLogoInput"),
  logoReset: document.getElementById("sfLogoReset"),
  companyShortName: document.getElementById("sfCompanyShortName"),
  userQuota: document.getElementById("sfUserQuota"),
  displayCurrency: document.getElementById("sfDisplayCurrency"),
  cnyRate: document.getElementById("sfCnyRate"),
  cnyRateField: document.getElementById("sfCnyRateField"),
  qoderCredit: document.getElementById("sfQoderCredit"),
  publicUrl: document.getElementById("sfPublicUrl"),
  companyTimezone: document.getElementById("sfCompanyTimezone"),
  chatMaxToolCalls: document.getElementById("sfChatMaxToolCalls"),
  chatMaxMinutes: document.getElementById("sfChatMaxMinutes"),
  reqChildConcurrency: document.getElementById("sfReqChildConcurrency"),
  inboxQuiet: document.getElementById("sfInboxQuiet"),
  inboxDigest: document.getElementById("sfInboxDigest"),
  inboxUpgradeNotify: document.getElementById("sfInboxUpgradeNotify"),
  inboxUpgradeTodo: document.getElementById("sfInboxUpgradeTodo"),
  inboxBlockedKeywords: document.getElementById("sfInboxBlockedKeywords"),
  inboxBlockedSources: document.getElementById("sfInboxBlockedSources"),
  inboxAutoTask: document.getElementById("sfInboxAutoTask"),
  inboxAutoTaskCreate: document.getElementById("sfInboxAutoTaskCreate"),
  inboxAutoTaskKeywords: document.getElementById("sfInboxAutoTaskKeywords"),
  inboxAutoTaskMax: document.getElementById("sfInboxAutoTaskMax"),
  inboxAutoTaskProjectMax: document.getElementById("sfInboxAutoTaskProjectMax"),
  inboxImportantPeople: document.getElementById("sfInboxImportantPeople"),
  inboxUrgentWords: document.getElementById("sfInboxUrgentWords"),
  inboxDndStart: document.getElementById("sfInboxDndStart"),
  inboxDndEnd: document.getElementById("sfInboxDndEnd"),
  inboxNotifyPerHour: document.getElementById("sfInboxNotifyPerHour"),
  inboxActionThreshold: document.getElementById("sfInboxActionThreshold"),
  inboxModelDecide: document.getElementById("sfInboxModelDecide"),
  inboxModelDecideMax: document.getElementById("sfInboxModelDecideMax"),
  inboxModelDecideModel: document.getElementById("sfInboxModelDecideModel"),
  inboxSemanticMerge: document.getElementById("sfInboxSemanticMerge"),
  inboxMergeWindowDays: document.getElementById("sfInboxMergeWindowDays"),
  inboxRetentionDays: document.getElementById("sfInboxRetentionDays"),
  inboxSuggestions: document.getElementById("sfInboxSuggestions"),
  inboxSuggestionWeekly: document.getElementById("sfInboxSuggestionWeekly"),
  inboxSuggestionList: document.getElementById("sfInboxSuggestionList"),
  docStyleOn: document.getElementById("sfDocStyleOn"),
  docStyleText: document.getElementById("sfDocStyleText"),
  docStyleCount: document.getElementById("sfDocStyleCount"),
  docStyleSave: document.getElementById("sfDocStyleSave"),
  mediaAuto: document.getElementById("sfMediaAuto"),
  mediaIndex: document.getElementById("sfMediaIndex"),
  mediaMaxMinutes: document.getElementById("sfMediaMaxMinutes"),
  mediaSave: document.getElementById("sfMediaSave"),
  gwReportMode: document.getElementById("sfGwReportMode"),
  gwUserRpm: document.getElementById("sfGwUserRpm"),
  gwUserConc: document.getElementById("sfGwUserConc"),
  gwCompanyRpm: document.getElementById("sfGwCompanyRpm"),
  gwCompanyConc: document.getElementById("sfGwCompanyConc"),
  gatewaySave: document.getElementById("sfGatewaySave"),
  gatewayKeys: document.getElementById("sfGatewayKeys"),
  gatewayKeySecret: document.getElementById("sfGatewayKeySecret"),
  missing: document.getElementById("sfAgentModelMissing"),
  filtered: document.getElementById("sfAgentModelFiltered"),
  status: document.getElementById("sfStatus"),
};

// ---------- page tabs: each settings page keeps its tabs, and the tab in the URL hash (#view/tab) ----------
function showPageTab(tabsId, tabAttr, panelAttr, view, tab) {
  const tabs = document.getElementById(tabsId);
  if (!tabs) return;
  if (currentView === view) setDetailHash(view, tab);
  tabs.querySelectorAll("[" + tabAttr + "]").forEach(b => {
    const on = b.getAttribute(tabAttr) === tab;
    b.classList.toggle("is-active", on);
    b.setAttribute("aria-selected", String(on));
  });
  tabs.closest("[data-pane]").querySelectorAll("[" + panelAttr + "]").forEach(p => {
    p.hidden = p.getAttribute(panelAttr) !== tab;
  });
}
function bindPageTabs(tabsId, tabAttr, panelAttr, view) {
  const tabs = document.getElementById(tabsId);
  if (!tabs) return;
  tabs.addEventListener("click", e => {
    const b = e.target.closest("[" + tabAttr + "]");
    if (b) showPageTab(tabsId, tabAttr, panelAttr, view, b.getAttribute(tabAttr));
  });
}
bindPageTabs("companyTabs", "data-company-tab", "data-company-panel", "settings");
bindPageTabs("modelSettingsTabs", "data-model-tab", "data-model-panel", "model-settings");
bindPageTabs("gatewayTabs", "data-gw-tab", "data-gw-panel", "model-gateway");
document.getElementById("modelSettingsTabs")?.addEventListener("click", e => {
  const b = e.target.closest("[data-model-tab]");
  if (b && b.getAttribute("data-model-tab") === "capability" && typeof mpRenderCapabilities === "function") mpRenderCapabilities();
});
bindPageTabs("quotaTabs", "data-quota-tab", "data-quota-panel", "quota-settings");
bindPageTabs("chatTasksTabs", "data-ct-tab", "data-ct-panel", "chat-tasks");
bindPageTabs("inboxTabs", "data-inbox-tab", "data-inbox-panel", "inbox-settings");
bindPageTabs("alertsTabs", "data-alert-tab", "data-alert-panel", "alerts");
bindPageTabs("workerTabs", "data-worker-tab", "data-worker-panel", "workers");
bindPageTabs("sandboxTabs", "data-sandbox-tab", "data-sandbox-panel", "sandboxes");
bindPageTabs("mcTabs", "data-mc-tab", "data-mc-panel", "computers");
bindPageTabs("fsTabs", "data-fs-tab", "data-fs-panel", "file-storage");
function showSettingsTab(tab) {
  showPageTab("companyTabs", "data-company-tab", "data-company-panel", "settings", tab);
  if (tab === "memory") loadCompanyMemoryPage();
}
document.getElementById("companyTabs")?.addEventListener("click", e => {
  const b = e.target.closest("[data-company-tab]");
  if (b && b.getAttribute("data-company-tab") === "memory") loadCompanyMemoryPage();
});
function showModelSettingsTab(tab) {
  showPageTab("modelSettingsTabs", "data-model-tab", "data-model-panel", "model-settings", tab);
  if (tab === "capability" && typeof mpRenderCapabilities === "function") mpRenderCapabilities();
}
function showGatewayTab(tab) { showPageTab("gatewayTabs", "data-gw-tab", "data-gw-panel", "model-gateway", tab); }
function showQuotaTab(tab) { showPageTab("quotaTabs", "data-quota-tab", "data-quota-panel", "quota-settings", tab); }
function showChatTasksTab(tab) { showPageTab("chatTasksTabs", "data-ct-tab", "data-ct-panel", "chat-tasks", tab); }
function showInboxTab(tab) { showPageTab("inboxTabs", "data-inbox-tab", "data-inbox-panel", "inbox-settings", tab); }
function showAlertsTab(tab) { showPageTab("alertsTabs", "data-alert-tab", "data-alert-panel", "alerts", tab); }

async function loadSystemSettings() {
  try { const res = await api.getSettings(); systemSettings = (res && res.data) || {}; } catch (e) { systemSettings = {}; }
}

// ---------- company page: name, logo, public address, company memory ----------
async function loadCompanyPage() {
  sel.status.textContent = "";
  await loadSystemSettings();
  sel.companyName.value = systemSettings.companyName || "";
  sel.companyShortName.value = systemSettings.companyShortName || "";
  sel.publicUrl.value = systemSettings.publicUrl || "";
  fillCompanyTimezones(systemSettings.companyTimezone || "");
  refreshLogo();
}

// A fixed IANA list; an empty choice follows each viewer's browser time zone.
function fillCompanyTimezones(selected) {
  if (!sel.companyTimezone) return;
  let zones = [];
  try { zones = Intl.supportedValuesOf("timeZone"); } catch (e) { /* keep the fallback list */ }
  if (!zones.length) zones = ["Asia/Shanghai", "Asia/Hong_Kong", "Asia/Singapore", "Asia/Tokyo", "UTC",
    "Europe/London", "Europe/Berlin", "America/New_York", "America/Los_Angeles"];
  const opts = [["", L("settings.companyTimezoneFollow")]].concat(zones.map(z => [z, z]));
  if (selected && !opts.some(o => o[0] === selected)) opts.push([selected, selected]);
  sel.companyTimezone.replaceChildren(...opts.map(([value, label]) => {
    const o = document.createElement("option");
    o.value = value;
    o.textContent = label;
    return o;
  }));
  sel.companyTimezone.value = selected;
}

// ---------- model settings page: chat models, task models, voice transcription, the gateway ----------
async function loadModelSettingsPage() {
  const [{ groups, listed, failed }] = await Promise.all([loadChatModels(), loadSystemSettings()]);
  const ok = groups.reduce((n, g) => n + g.models.length, 0);
  const current = systemSettings.agentDefaultModel || "";
  renderModelChoices(groups, listed, failed, current);
  backupModels = (systemSettings.backupModels || []).slice();
  backupGroups = groups;
  renderBackupModels();
  loadFixedModels();
  if (!failed && !ok) waitForModels();
  loadMediaSettings();
  if (typeof mpRenderCapabilities === "function") mpRenderCapabilities();
}

// ---------- model gateway page: managed CLIs, report mode, limits, internal gateway keys ----------
async function loadModelGatewayPage() {
  await loadGatewaySettings();
}

// ---------- quota & billing page ----------
async function loadQuotaPage() {
  await loadSystemSettings();
  sel.userQuota.value = systemSettings.userMonthlyQuotaUsd ?? 500;
  fillDisplayCurrency();
  loadCompanyQuota();
}

// ---------- conversations & tasks page ----------
async function loadChatTasksPage() {
  await loadSystemSettings();
  sel.chatMaxToolCalls.value = systemSettings.chatTurnMaxToolCalls ?? 0;
  sel.chatMaxMinutes.value = systemSettings.chatTurnMaxMinutes ?? 10;
  sel.reqChildConcurrency.value = Math.min(5, Math.max(1, systemSettings.requirementChildConcurrencyLimit ?? 2));
  sel.docStyleOn.checked = systemSettings.docStyleOn !== false;
  sel.docStyleText.value = systemSettings.docStyleText || "";
  renderDocStyleCount();
  loadPluginSettings();
}

// ---------- inbox page ----------
async function loadInboxSettingsPage() {
  try {
    const inbox = await api.getInboxSettings();
    const s = (inbox && inbox.data) || {};
    sel.inboxQuiet.value = s.quietMinutes ?? 30;
    sel.inboxDigest.value = s.digestTime || "09:00";
    sel.inboxUpgradeNotify.checked = s.upgradeNotify !== false;
    sel.inboxUpgradeTodo.checked = s.upgradeTodo !== false;
    sel.inboxBlockedKeywords.value = (s.blockedKeywords || []).join(", ");
    sel.inboxBlockedSources.value = (s.blockedSources || []).join(", ");
    sel.inboxAutoTask.checked = s.autoTask === true;
    sel.inboxAutoTaskCreate.checked = s.autoTaskCreate === true;
    sel.inboxAutoTaskKeywords.value = (s.autoTaskKeywords || []).join(", ");
    sel.inboxAutoTaskMax.value = s.autoTaskMax || 5;
    sel.inboxAutoTaskProjectMax.value = s.autoTaskProjectMax || 5;
    sel.inboxImportantPeople.value = (s.importantPeople || []).join(", ");
    sel.inboxUrgentWords.value = (s.urgentWords || []).join(", ");
    sel.inboxDndStart.value = s.dndStart || "";
    sel.inboxDndEnd.value = s.dndEnd || "";
    sel.inboxNotifyPerHour.value = s.notifyPerHour ?? 0;
    sel.inboxActionThreshold.value = s.actionThreshold ?? 0;
    sel.inboxModelDecide.checked = s.modelDecide === true;
    sel.inboxModelDecideMax.value = s.modelDecideMax ?? 100;
    sel.inboxModelDecideModel.value = s.modelDecideModel || "";
    sel.inboxSemanticMerge.checked = s.semanticMerge !== false;
    sel.inboxMergeWindowDays.value = s.mergeWindowDays ?? 7;
    sel.inboxRetentionDays.value = s.retentionDays ?? 30;
    renderInboxSuggestions();
  } catch (e) { /* keep the defaults */ }
}

// ---------- requirement settings page ----------
/** Only Jira (Cloud / Data Center) and Confluence connectors can be the external requirement platform. */
function reqPlatformConnector(c) {
  return c.id === "confluence" || /^jira-(cloud|dc)-/.test(c.id || "");
}

function syncReqConnectorField() {
  sel.reqConnectorField.hidden = sel.reqMode.value !== "external";
}

async function loadRequirementSettingsPage() {
  sel.reqError.hidden = true;
  try {
    const [settings, connectors] = await Promise.all([
      api.getRequirementSettings(),
      api.listConnectors().catch(() => []),
    ]);
    const platforms = (connectors || []).filter(c => c.kind === "mcp" && c.enabled && reqPlatformConnector(c));
    sel.reqConnector.replaceChildren(...platforms.map(c => new Option(c.name, c.id)));
    const current = settings && settings.connectorId;
    if (current && !platforms.some(c => c.id === current)) {
      sel.reqConnector.appendChild(new Option((settings && settings.connectorName) || current, current));
    }
    sel.reqMode.value = settings && settings.mode === "external" ? "external" : "builtin";
    if (current) sel.reqConnector.value = current;
    syncReqConnectorField();
  } catch (e) {
    sel.reqError.hidden = false;
    sel.reqError.textContent = e.message;
  }
}

sel.reqMode.addEventListener("change", syncReqConnectorField);
sel.reqSave.addEventListener("click", async () => {
  sel.reqSave.disabled = true;
  sel.reqError.hidden = true;
  try {
    const mode = sel.reqMode.value;
    await api.updateRequirementSettings({ mode, connectorId: mode === "external" ? sel.reqConnector.value : null });
    showToast(L("settings.reqSaved"), false);
  } catch (e) {
    sel.reqError.hidden = false;
    sel.reqError.textContent = e.message;
  } finally {
    sel.reqSave.disabled = false;
  }
});

// ---------- company memory / alerts pages (their own scripts load the data) ----------
function loadCompanyMemoryPage() {
  if (typeof cmemLoad === "function") cmemLoad();
}
function loadAlertsPage() {
  if (typeof nfLoad === "function") nfLoad();
  loadSecuritySettings();
}
async function loadSecuritySettings() {
  const keep = document.getElementById("sfSecurityRetention");
  const factor = document.getElementById("sfSecurityAnomalyFactor");
  const min = document.getElementById("sfSecurityAnomalyMin");
  const stepUsd = document.getElementById("sfStepBudgetUsd");
  const stepMinutes = document.getElementById("sfStepBudgetMinutes");
  const stepTools = document.getElementById("sfStepBudgetToolCalls");
  const save = document.getElementById("sfSecuritySave");
  if (!keep || !factor || !min || !save) return;
  await loadSystemSettings();
  keep.value = systemSettings.securityRetentionDays ?? "";
  factor.value = systemSettings.spendAnomalyFactor ?? "";
  min.value = systemSettings.spendAnomalyMinUsd ?? "";
  if (stepUsd) stepUsd.value = systemSettings.stepBudgetUsd ?? "";
  if (stepMinutes) stepMinutes.value = systemSettings.stepBudgetMinutes ?? "";
  if (stepTools) stepTools.value = systemSettings.stepBudgetToolCalls ?? "";
  if (save.dataset.bound) return;
  save.dataset.bound = "1";
  save.addEventListener("click", async () => {
    save.disabled = true;
    try {
      await patchSettings({
        securityRetentionDays: keep.value === "" ? null : Number(keep.value),
        spendAnomalyFactor: factor.value === "" ? null : Number(factor.value),
        spendAnomalyMinUsd: min.value === "" ? null : Number(min.value),
        stepBudgetUsd: stepUsd && stepUsd.value !== "" ? Number(stepUsd.value) : null,
        stepBudgetMinutes: stepMinutes && stepMinutes.value !== "" ? Number(stepMinutes.value) : null,
        stepBudgetToolCalls: stepTools && stepTools.value !== "" ? Number(stepTools.value) : null,
      });
      showToast(L("common.saved"));
    } catch (e) { showToast(e.message, true); }
    finally { save.disabled = false; }
  });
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

// Opened right after a start, the models may not have passed their check yet: look again for a while, and refresh
// only the model choices when they appear, so nothing typed into the form meanwhile is lost.
const MODEL_WAIT_MS = 5000, MODEL_WAIT_TRIES = 24;
let modelWait = null;
function waitForModels(tries = MODEL_WAIT_TRIES) {
  clearTimeout(modelWait);
  modelWait = setTimeout(async () => {
    if (document.querySelector('[data-pane="model-settings"]').hidden) return; // left the page: loading it again restarts this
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
  sel.qoderCredit.value = systemSettings.qoderCreditPriceCny ?? "";
  showCnyRate();
}
// The rate also turns the Qoder credit price (CNY) into USD.
function showCnyRate() {
  sel.cnyRateField.hidden = sel.displayCurrency.value !== "CNY" && !(Number(sel.qoderCredit.value) > 0);
}
sel.displayCurrency.addEventListener("change", showCnyRate);
sel.qoderCredit.addEventListener("input", showCnyRate);

/** A partial settings save: only the fields sent change; null keeps a saved value. */
async function patchSettings(patch) {
  const res = await api.updateSettings(patch);
  if (!res || !res.data) throw new Error((res && res.message) || "no data");
  systemSettings = res.data;
  return systemSettings;
}

// Company profile (name, short name, public address). Logo and quota save themselves.
sel.form.addEventListener("submit", async e => {
  e.preventDefault();
  sel.status.textContent = "";
  try {
    await patchSettings({
      companyName: sel.companyName.value.trim(),
      companyShortName: sel.companyShortName.value.trim(),
      publicUrl: sel.publicUrl.value.trim(), // "" clears it
      companyTimezone: sel.companyTimezone ? sel.companyTimezone.value : null, // "" clears it
    });
    if (currentMe) {
      currentMe.companyName = systemSettings.companyName;
      currentMe.companyShortName = systemSettings.companyShortName;
      renderAccount();
    }
    if (activeAgent) renderAgentPanel(activeAgent);
    sel.status.textContent = L("settings.saved");
  } catch (err) {
    sel.status.textContent = L("settings.saveFailed") + " " + err.message;
  }
});

sel.agentModelsSave.addEventListener("click", async () => {
  sel.agentModelsSave.disabled = true;
  try {
    await patchSettings({ agentDefaultModel: agentModelPick.value, backupModels });
    backupModels = (systemSettings.backupModels || []).slice();
    renderBackupModels();
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { sel.agentModelsSave.disabled = false; }
});

sel.taskModelsSave.addEventListener("click", async () => {
  sel.taskModelsSave.disabled = true;
  try {
    await patchSettings({ taskFixedModelsOn: fixedSelect.on.checked, taskFixedModels: fixedOrder() });
    fixedModels = (systemSettings.taskFixedModels || []).slice();
    fixedSelect.on.checked = !!systemSettings.taskFixedModelsOn;
    fixedSelect.field.hidden = !fixedSelect.on.checked;
    renderFixedModels();
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { sel.taskModelsSave.disabled = false; }
});

sel.quotaDefaultSave.addEventListener("click", async () => {
  sel.quotaDefaultSave.disabled = true;
  try {
    await patchSettings({ userMonthlyQuotaUsd: sel.userQuota.value === "" ? null : Number(sel.userQuota.value) });
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { sel.quotaDefaultSave.disabled = false; }
});

sel.quotaCurrencySave.addEventListener("click", async () => {
  const cny = sel.displayCurrency.value === "CNY";
  const rate = Number(sel.cnyRate.value);
  if (cny && (sel.cnyRate.value.trim() === "" || !(rate > 0))) {
    showToast(L("settings.saveFailed") + L("settings.cnyRateInvalid"), true);
    sel.cnyRate.focus();
    return;
  }
  sel.quotaCurrencySave.disabled = true;
  try {
    await patchSettings({
      displayCurrency: sel.displayCurrency.value,
      cnyExchangeRate: cny ? sel.cnyRate.value.trim() : null, // not in use: the saved rate is kept
    });
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { sel.quotaCurrencySave.disabled = false; }
});

sel.quotaCreditsSave.addEventListener("click", async () => {
  const credit = sel.qoderCredit.value.trim() === "" ? 0 : Number(sel.qoderCredit.value);
  const rate = Number(sel.cnyRate.value);
  if (credit > 0 && (sel.cnyRate.value.trim() === "" || !(rate > 0))) {
    showToast(L("settings.saveFailed") + L("settings.cnyRateInvalid"), true);
    sel.cnyRate.focus();
    return;
  }
  sel.quotaCreditsSave.disabled = true;
  try {
    const patch = { qoderCreditPriceCny: credit }; // 0 clears it
    if (sel.cnyRate.value.trim() !== "") patch.cnyExchangeRate = sel.cnyRate.value.trim();
    await patchSettings(patch);
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { sel.quotaCreditsSave.disabled = false; }
});

sel.chatSave.addEventListener("click", async () => {
  sel.chatSave.disabled = true;
  try {
    await patchSettings({
      chatTurnMaxToolCalls: sel.chatMaxToolCalls.value === "" ? null : Number(sel.chatMaxToolCalls.value),
      chatTurnMaxMinutes: sel.chatMaxMinutes.value === "" ? null : Number(sel.chatMaxMinutes.value),
      requirementChildConcurrencyLimit: Math.min(5, Math.max(1, Number(sel.reqChildConcurrency.value) || 2)),
    });
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { sel.chatSave.disabled = false; }
});

function renderDocStyleCount() {
  sel.docStyleCount.textContent = L("settings.docStyleCount", { n: sel.docStyleText.value.length });
}
sel.docStyleText.addEventListener("input", renderDocStyleCount);
document.getElementById("sfDocStylePresets").addEventListener("click", e => {
  const button = e.target.closest("[data-doc-preset]");
  if (!button) return;
  const text = L("settings.docStylePreset." + button.dataset.docPreset + ".text");
  if (sel.docStyleText.value.trim() && sel.docStyleText.value !== text
      && !window.confirm(L("settings.docStylePresetReplace"))) return;
  sel.docStyleText.value = text;
  renderDocStyleCount();
  sel.docStyleText.focus();
});
sel.docStyleSave.addEventListener("click", async () => {
  sel.docStyleSave.disabled = true;
  try {
    await patchSettings({
      docStyleOn: sel.docStyleOn.checked,
      docStyleText: sel.docStyleText.value,
    });
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { sel.docStyleSave.disabled = false; }
});

sel.tasksSave.addEventListener("click", async () => {
  sel.tasksSave.disabled = true;
  try {
    await savePluginSettings();
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { sel.tasksSave.disabled = false; }
});

// Inbox rules live on their own endpoint; blank digest time restores the default.
sel.inboxSave.addEventListener("click", async () => {
  sel.inboxSave.disabled = true;
  try {
    const inbox = await api.updateInboxSettings({
      quietMinutes: sel.inboxQuiet.value === "" ? null : Number(sel.inboxQuiet.value),
      digestTime: sel.inboxDigest.value || "",
      upgradeNotify: sel.inboxUpgradeNotify.checked,
      upgradeTodo: sel.inboxUpgradeTodo.checked,
      blockedKeywords: listOf(sel.inboxBlockedKeywords.value),
      blockedSources: listOf(sel.inboxBlockedSources.value),
      autoTask: sel.inboxAutoTask.checked,
      autoTaskCreate: sel.inboxAutoTaskCreate.checked,
      autoTaskKeywords: listOf(sel.inboxAutoTaskKeywords.value),
      autoTaskMax: Number(sel.inboxAutoTaskMax.value) || 5,
      autoTaskProjectMax: Number(sel.inboxAutoTaskProjectMax.value) || 5,
      importantPeople: listOf(sel.inboxImportantPeople.value),
      urgentWords: listOf(sel.inboxUrgentWords.value),
      dndStart: sel.inboxDndStart.value || "",
      dndEnd: sel.inboxDndEnd.value || "",
      notifyPerHour: Number(sel.inboxNotifyPerHour.value) || 0,
      actionThreshold: sel.inboxActionThreshold.value === "" ? 0 : Number(sel.inboxActionThreshold.value),
      modelDecide: sel.inboxModelDecide.checked,
      modelDecideMax: Number(sel.inboxModelDecideMax.value) || 0,
      modelDecideModel: sel.inboxModelDecideModel.value.trim(),
      semanticMerge: sel.inboxSemanticMerge.checked,
      mergeWindowDays: Number(sel.inboxMergeWindowDays.value) || 7,
      retentionDays: Number(sel.inboxRetentionDays.value) || 30,
    });
    if (inbox && inbox.data) {
      sel.inboxQuiet.value = inbox.data.quietMinutes;
      sel.inboxDigest.value = inbox.data.digestTime;
      sel.inboxUpgradeNotify.checked = inbox.data.upgradeNotify !== false;
      sel.inboxUpgradeTodo.checked = inbox.data.upgradeTodo !== false;
    }
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { sel.inboxSave.disabled = false; }
});

// ---------- voice transcription: on demand or automatic on arrival, and the length cap ----------
async function loadMediaSettings() {
  try {
    const s = await api.getMediaSettings();
    sel.mediaAuto.checked = !!s.autoChannel;
    sel.mediaIndex.checked = !!s.indexFiles;
    sel.mediaMaxMinutes.value = s.maxMinutes;
  } catch (e) { showToast(e.message, true); }
}

sel.mediaSave.addEventListener("click", async () => {
  sel.mediaSave.disabled = true;
  try {
    const s = await api.putMediaSettings({
      autoChannel: sel.mediaAuto.checked,
      indexFiles: sel.mediaIndex.checked,
      maxMinutes: Number(sel.mediaMaxMinutes.value),
    });
    sel.mediaAuto.checked = !!s.autoChannel;
    sel.mediaIndex.checked = !!s.indexFiles;
    sel.mediaMaxMinutes.value = s.maxMinutes;
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { sel.mediaSave.disabled = false; }
});

// ---------- model gateway: usage report mode, rate limits, and each person's internal key ----------
async function loadGatewaySettings() {
  try {
    renderGatewaySettings(await api.getGatewaySettings());
    await loadGatewayKeys();
  } catch (e) { showToast(e.message, true); }
}

function renderGatewaySettings(s) {
  sel.gwReportMode.value = s.reportMode || "LEGACY";
  sel.gwUserRpm.value = s.limits.userRequestsPerMinute;
  sel.gwUserConc.value = s.limits.userConcurrency;
  sel.gwCompanyRpm.value = s.limits.companyRequestsPerMinute;
  sel.gwCompanyConc.value = s.limits.companyConcurrency;
}

sel.gatewaySave.addEventListener("click", async () => {
  sel.gatewaySave.disabled = true;
  try {
    const s = await api.putGatewaySettings({
      reportMode: sel.gwReportMode.value,
      limits: {
        userRequestsPerMinute: Number(sel.gwUserRpm.value),
        userConcurrency: Number(sel.gwUserConc.value),
        companyRequestsPerMinute: Number(sel.gwCompanyRpm.value),
        companyConcurrency: Number(sel.gwCompanyConc.value),
      },
    });
    renderGatewaySettings(s);
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { sel.gatewaySave.disabled = false; }
});

async function loadGatewayKeys() {
  const res = await api.getGatewayKeys();
  renderGatewayKeys((res && res.active) || []);
}

function renderGatewayKeys(keys) {
  sel.gatewayKeys.replaceChildren();
  if (!keys.length) {
    const p = document.createElement("p");
    p.className = "field-hint";
    p.textContent = L("settings.gatewayKeysEmpty");
    sel.gatewayKeys.appendChild(p);
    return;
  }
  const table = document.createElement("table");
  table.className = "ctable";
  const head = document.createElement("tr");
  [L("settings.gatewayKeyUser"), L("settings.gatewayKeyCreated"), L("settings.gatewayKeyLastUsed"), ""]
    .forEach(h => { const th = document.createElement("th"); th.textContent = h; head.appendChild(th); });
  table.createTHead().appendChild(head);
  const body = table.createTBody();
  keys.forEach(k => {
    const tr = document.createElement("tr");
    const who = document.createElement("td");
    who.textContent = k.userName || k.userId;
    if (k.userName) who.title = k.userId;
    tr.appendChild(who);
    [formatDateTime(new Date(k.createdAt).toISOString()),
      k.lastUsedAt ? formatDateTime(new Date(k.lastUsedAt).toISOString()) : "—"]
      .forEach(v => { const td = document.createElement("td"); td.textContent = v; tr.appendChild(td); });
    const actions = document.createElement("td");
    const rotate = document.createElement("button");
    rotate.type = "button";
    rotate.className = "link-btn";
    rotate.textContent = L("settings.gatewayKeyRotate");
    rotate.addEventListener("click", () => rotateGatewayKey(k.userId));
    const revoke = document.createElement("button");
    revoke.type = "button";
    revoke.className = "link-btn link-btn--danger";
    revoke.textContent = L("settings.gatewayKeyRevoke");
    revoke.addEventListener("click", () => revokeGatewayKey(k.userId));
    actions.append(rotate, revoke);
    tr.appendChild(actions);
    body.appendChild(tr);
  });
  sel.gatewayKeys.appendChild(table);
}

async function rotateGatewayKey(userId) {
  try {
    const issued = await api.rotateGatewayKey(userId);
    sel.gatewayKeySecret.hidden = false;
    sel.gatewayKeySecret.textContent = L("settings.gatewayKeyIssued", {
      user: issued.userName || issued.userId, key: issued.plaintext });
    await loadGatewayKeys();
    showToast(L("settings.gatewayKeyRotated"));
  } catch (e) { showToast(e.message, true); }
}

async function revokeGatewayKey(userId) {
  if (!window.confirm(L("settings.gatewayKeyRevokeConfirm"))) return;
  try {
    await api.revokeGatewayKey(userId);
    sel.gatewayKeySecret.hidden = true;
    await loadGatewayKeys();
    showToast(L("settings.gatewayKeyRevoked"));
  } catch (e) { showToast(e.message, true); }
}

// ---------- the company logo ----------// Applied the moment it's chosen (no Save needed); the sign-in page and the top left both show it.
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

// A "?" inside a label must only explain, not tick the checkbox or focus the field it labels.
["settings", "model-settings", "quota-settings", "chat-tasks", "inbox-settings", "requirement-settings"].forEach(pane =>
  document.querySelectorAll('[data-pane="' + pane + '"] .tip').forEach(t => t.addEventListener("click", e => e.preventDefault())));


// ---------- each plugin's settings (System settings → Tasks) ----------
// Drawn from what the plugins declare: one card per plugin, a field per setting, saved with the rest of the form.
Object.assign(api, {
  pluginSettings: () => fetch("/api/v1/admin/plugins/settings").then(kbJson),
  savePluginSettings: (kind, values) => fetch("/api/v1/admin/plugins/" + encodeURIComponent(kind) + "/settings", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(values),
  }).then(kbJson),
  setPluginEnabled: (kind, enabled) => fetch("/api/v1/admin/plugins/" + encodeURIComponent(kind) + "/enabled", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ enabled }),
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
    const head = document.createElement("div");
    head.className = "settings-card__head";
    const title = document.createElement("h3");
    title.className = "settings-card__title";
    title.textContent = pluginText("plugin.label." + p.kind, p.label);
    const check = document.createElement("input");
    check.type = "checkbox";
    check.checked = p.enabled !== false;
    check.addEventListener("change", async () => {
      try {
        await api.setPluginEnabled(p.kind, check.checked);
        loadPluginSettings();
      } catch (e) {
        check.checked = !check.checked;
      }
    });
    head.append(title, toggleControl(check, ""));
    card.appendChild(head);
    if (p.enabled !== false && p.settings.length) {
      const row = document.createElement("div");
      row.className = "field-row";
      p.settings.forEach(s => row.appendChild(pluginSettingField(p.kind, s)));
      card.appendChild(row);
    }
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

// Company quota card: the company's own limits, set by its administrators (0 = unlimited).
async function loadCompanyQuota() {
  try {
    const res = await fetch("/api/v1/settings/company-status").then(r => r.json());
    const s = res && res.data;
    if (!s) return;
    document.getElementById("sfQuotaUsers").value = s.maxUsers;
    document.getElementById("sfQuotaTasks").value = s.maxRunningTasks;
    document.getElementById("sfQuotaBudget").value = s.monthlyBudgetUsd;
    document.getElementById("sfQuotaUsage").textContent = L("settings.quotaUsage", {
      accounts: s.users, tasks: s.runningTasks, spent: "$" + Number(s.spentThisMonthUsd || 0).toFixed(2),
    });
  } catch (e) { /* not an administrator: the card stays as it is */ }
}

document.getElementById("sfQuotaSave")?.addEventListener("click", async () => {
  const btn = document.getElementById("sfQuotaSave");
  btn.disabled = true;
  try {
    const res = await fetch("/api/v1/settings/company-quota", {
      method: "PUT", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        maxUsers: Number(document.getElementById("sfQuotaUsers").value || 0),
        maxRunningTasks: Number(document.getElementById("sfQuotaTasks").value || 0),
        monthlyBudgetUsd: Number(document.getElementById("sfQuotaBudget").value || 0),
      }),
    }).then(r => r.json());
    if (!res || !res.data) throw new Error((res && res.message) || "no data");
    showToast(L("common.saved"));
    await loadCompanyQuota();
  } catch (e) { showToast(e.message, true); }
  finally { btn.disabled = false; }
});

// ---------- company memory (admin) ----------
// What every agent of the company is told at the start of each new conversation. Administrators curate it here;
// every member's agents read it (and it shows up in their memory_search).
const cmemEl = {
  meta: document.getElementById("cmemMeta"),
  view: document.getElementById("cmemFacts"),
  form: document.getElementById("cmemForm"),
  category: document.getElementById("cmemCategory"),
  text: document.getElementById("cmemText"),
  add: document.getElementById("cmemAdd"),
  exportBtn: document.getElementById("cmemExport"),
  importBtn: document.getElementById("cmemImport"),
  cancel: document.getElementById("cmemCancel"),
};
let cmemState = null;
let cmemEditing = null;
let cmemInsights = [];

async function cmemLoad() {
  let state;
  try { state = await api.companyMemory(); } catch (e) { showToast(e.message, true); return; }
  cmemState = state;
  try { cmemInsights = (await api.companyInsights()) || []; } catch (e) { cmemInsights = []; }
  cmemRender();
  cmemRenderInsights();
}

/** Facts several agents or projects learned on their own, each adoptable into company memory in one click. */
function cmemRenderInsights() {
  const box = document.getElementById("cmemInsights");
  const list = document.getElementById("cmemInsightList");
  if (!box || !list) return;
  box.hidden = !cmemInsights.length;
  list.innerHTML = "";
  cmemInsights.forEach(i => {
    const li = document.createElement("li");
    li.className = "mem-fact";
    const text = document.createElement("p");
    text.className = "mem-fact__text";
    text.textContent = i.text;
    const meta = document.createElement("span");
    meta.className = "mem-fact__meta";
    const names = (i.sources || []).map(s => s.name || s.id);
    meta.textContent = [i.category, L("cmem.insightsSeen", { list: names.join("、") })]
            .filter(Boolean).join(" · ");
    const actions = document.createElement("span");
    actions.className = "mem-fact__actions";
    const adopt = document.createElement("button");
    adopt.type = "button";
    adopt.className = "btn btn--sm";
    adopt.textContent = L("cmem.promote");
    adopt.addEventListener("click", () => cmemPromote(i));
    actions.appendChild(adopt);
    li.append(text, meta, actions);
    list.appendChild(li);
  });
}

async function cmemPromote(insight) {
  let state;
  try { state = await api.promoteCompanyInsight(insight.text); } catch (e) { showToast(e.message, true); return; }
  cmemState = state;
  try { cmemInsights = (await api.companyInsights()) || []; } catch (e) { cmemInsights = []; }
  showToast(L("cmem.promoted"), false);
  cmemRender();
  cmemRenderInsights();
}

function cmemRender() {
  const s = cmemState || { facts: [] };
  const facts = s.facts || [];
  cmemEl.meta.textContent = [s.updatedAt ? L("cmem.updated", { time: formatDateTime(s.updatedAt) }) : "",
    facts.length ? L("cmem.count", { n: facts.length }) : ""].filter(Boolean).join(" · ");
  cmemEl.add.hidden = !cmemEl.form.hidden;
  cmemEl.exportBtn.hidden = !isAdmin || !cmemEl.form.hidden;
  cmemEl.importBtn.hidden = !isAdmin || !cmemEl.form.hidden;
  cmemEl.view.innerHTML = "";
  if (!facts.length) {
    const p = document.createElement("p");
    p.className = "kb-empty";
    p.textContent = L("cmem.empty");
    cmemEl.view.appendChild(p);
    return;
  }
  const groups = new Map();
  facts.forEach(f => {
    const key = f.category || L("mem.other");
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(f);
  });
  groups.forEach((list, category) => {
    const box = document.createElement("section");
    box.className = "mem-cat";
    const h = document.createElement("h4");
    h.className = "mem-cat__title";
    h.textContent = category;
    box.appendChild(h);
    const ul = document.createElement("ul");
    ul.className = "mem-cat__list";
    list.forEach(f => {
      const li = document.createElement("li");
      li.className = "mem-fact";
      const text = document.createElement("p");
      text.className = "mem-fact__text";
      text.textContent = f.text;
      const meta = document.createElement("span");
      meta.className = "mem-fact__meta";
      meta.textContent = [f.useCount ? L("mem.used", { n: f.useCount }) : "",
        f.updatedAt ? formatDateTime(f.updatedAt) : ""].filter(Boolean).join(" · ");
      const actions = document.createElement("span");
      actions.className = "mem-fact__actions";
      const edit = document.createElement("button");
      edit.type = "button";
      edit.className = "btn link-btn btn--sm";
      edit.textContent = L("common.edit");
      edit.addEventListener("click", () => cmemForm(f));
      const del = document.createElement("button");
      del.type = "button";
      del.className = "btn link-btn link-btn--danger btn--sm";
      del.textContent = L("common.delete");
      del.addEventListener("click", () => cmemDelete(f));
      actions.append(edit, del);
      li.append(text, meta, actions);
      ul.appendChild(li);
    });
    box.appendChild(ul);
    cmemEl.view.appendChild(box);
  });
}

function cmemForm(fact) {
  cmemEditing = fact || null;
  cmemEl.category.value = fact ? fact.category : "";
  cmemEl.text.value = fact ? fact.text : "";
  cmemEl.form.hidden = false;
  cmemEl.add.hidden = true;
  cmemEl.text.focus();
}

async function cmemSave() {
  const body = { category: cmemEl.category.value.trim(), text: cmemEl.text.value.trim() };
  let state;
  try {
    state = cmemEditing
      ? await api.updateCompanyMemoryFact(cmemEditing.id, body)
      : await api.addCompanyMemoryFact(body);
  } catch (e) { showToast(e.message, true); return; }
  cmemState = state;
  cmemEditing = null;
  cmemEl.form.hidden = true;
  showToast(L("cmem.saved"), false);
  cmemRender();
}

async function cmemDelete(fact) {
  if (!window.confirm(L("cmem.deleteConfirm", { text: fact.text }))) return;
  let state;
  try { state = await api.deleteCompanyMemoryFact(fact.id); } catch (e) { showToast(e.message, true); return; }
  cmemState = state;
  showToast(L("cmem.deleted"), false);
  cmemRender();
}

cmemEl.add.addEventListener("click", () => cmemForm(null));
cmemEl.cancel.addEventListener("click", () => { cmemEditing = null; cmemEl.form.hidden = true; cmemRender(); });
cmemEl.form.addEventListener("submit", e => { e.preventDefault(); cmemSave(); });
cmemEl.exportBtn.addEventListener("click", async () => {
  let file;
  try { file = await api.exportCompanyMemory(); } catch (e) { showToast(e.message, true); return; }
  memDownload("company-memory-" + memDate() + ".json", file);
  showToast(L("cmem.exportDone", { facts: (file.facts || []).length }), false);
});
cmemEl.importBtn.addEventListener("click", () => {
  memOpenImport(async (mode, data) => {
    const result = await api.importCompanyMemory(mode, data);
    memImportDone(result);
    await cmemLoad();
  });
});
