// API keys: the company's shared key pool. One key may serve an OpenAI-compatible endpoint and an
// Anthropic-compatible one; every CLI run uses it, in priority order. Classic script sharing one global scope.
"use strict";

Object.assign(api, {
  apiKeys: () => fetch("/api/v1/admin/api-keys").then(kbJson),
  apiKeyLocalLogins: () => fetch("/api/v1/admin/api-keys/local-logins").then(kbJson),
  createApiKey: body => kbPost("/api/v1/admin/api-keys", body),
  updateApiKey: (id, body) => fetch("/api/v1/admin/api-keys/" + id, {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  checkApiKey: id => fetch("/api/v1/admin/api-keys/" + id + "/check", { method: "POST" }).then(kbJson),
  testApiKey: body => kbPost("/api/v1/admin/api-keys/test", body),
  // The edit dialog's Test: an empty key stands for the saved one.
  testSavedKey: (id, body) => kbPost("/api/v1/admin/api-keys/" + id + "/test", body),
  importApiKeys: () => fetch("/api/v1/admin/api-keys/import", { method: "POST" }).then(kbJson),
  apiKeyModels: id => fetch("/api/v1/admin/api-keys/" + id + "/models").then(kbJson),
  localCodexModels: () => fetch("/api/v1/admin/api-keys/local-logins/codex/models").then(kbJson),
  refreshLocalCodexModels: () => fetch("/api/v1/admin/api-keys/local-logins/codex/models/refresh", { method: "POST" }).then(kbJson),
  deleteApiKey: id => fetch("/api/v1/admin/api-keys/" + id, { method: "DELETE" }).then(kbJson),
  setApiKeyEnabled: (id, enabled) => fetch("/api/v1/admin/api-keys/" + id + "/enabled", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ enabled }),
  }).then(kbJson),
  orderApiKeys: ids => fetch("/api/v1/admin/api-keys/order", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ ids }),
  }).then(kbJson),
});

const ak = {
  rows: document.getElementById("akRows"),
  empty: document.getElementById("akEmpty"),
  add: document.getElementById("akAddBtn"),
  importAll: document.getElementById("akImportAll"),
  listView: document.getElementById("akListView"),
  detailView: document.getElementById("akDetailView"),
  back: document.getElementById("akBackBtn"),
  detailTitle: document.getElementById("akDetailTitle"),
  detailMeta: document.getElementById("akDetailMeta"),
  detailStatus: document.getElementById("akDetailStatus"),
  facts: document.getElementById("akFacts"),
  modelsMeta: document.getElementById("akModelsMeta"),
  modelsRefresh: document.getElementById("akModelsRefresh"),
  modelsRows: document.getElementById("akModelsRows"),
  modelsEmpty: document.getElementById("akModelsEmpty"),
  modelTabs: document.getElementById("akModelTabs"),
  modelsSummary: document.getElementById("akModelsSummary"),
  modal: document.getElementById("akModal"),
  form: document.getElementById("akForm"),
  title: document.getElementById("akModalTitle"),
  name: document.getElementById("akName"),
  openai: document.getElementById("akOpenai"),
  anthropic: document.getElementById("akAnthropic"),
  key: document.getElementById("akKey"),
  keyField: document.getElementById("akKeyField"),
  bearer: document.getElementById("akBearer"),
  error: document.getElementById("akError"),
  testBtn: document.getElementById("akTestBtn"),
  testResult: document.getElementById("akTestResult"),
  saveBtn: null, // the dialog's submit: shown only once the key has been tested
  testNote: document.getElementById("akTestNote"),
};
let akList = [];
let akLocalLogins = [];
let akProviders = [];
let akDetailId = null;
let akDetailLocalLogin = null;
let akModels = [];
let akModelView = "ok";
let akEditing = null; // null = closed, "new", or an id
let akChecking = new Set(); // keys being checked right now: the list says so until each answer is in
let akOriginal = null; // the record as opened: what counts as a change to what the key reaches

async function loadApiKeys() {
  try {
    akList = (await api.apiKeys()) || [];
  } catch (e) {
    akList = [];
    showToast(e.message, true);
  }
  try { akLocalLogins = (await api.apiKeyLocalLogins()) || []; }
  catch (e) { akLocalLogins = []; }
  try {
    const res = await api.listProviders();
    akProviders = (res && res.data) || [];
  } catch (e) {
    akProviders = [];
  }
  ak.importAll.hidden = !akProviders.some(p => p.machineImport); // the built-in company only
  renderApiKeys();
}

function renderApiKeys() {
  ak.rows.replaceChildren(...akList.map((k, i) => akRow(k, i)), ...akLocalLogins.map(akLocalLoginRow));
  ak.empty.hidden = akList.length + akLocalLogins.length > 0;
}

function akLocalLoginRow(login) {
  const tr = document.createElement("tr");
  tr.classList.toggle("is-off", !login.loggedIn);
  const cell = (text, cls) => {
    const td = document.createElement("td");
    if (cls) td.className = cls;
    td.textContent = text;
    return td;
  };
  const status = document.createElement("td");
  const badge = document.createElement("span");
  badge.className = "status-badge is-cred-" + (login.loggedIn ? "ok" : "error");
  badge.textContent = L(login.loggedIn ? "apikeys.localLoginOn" : "apikeys.localLoginOff");
  status.appendChild(badge);
  const actions = document.createElement("td");
  actions.className = "ctable__actions-col";
  const wrap = document.createElement("div");
  wrap.className = "cell-actions";
  wrap.append(linkBtn(L("apikeys.models"), () => openLocalCodexDetail(login), "link-btn--muted"));
  actions.appendChild(wrap);
  tr.append(cell("—", "cred-col-order"), cell(L("apikeys.localCodex"), "c-name"),
    cell(L("apikeys.localCli"), "cred-url"), cell("—", "cred-url"), cell("—", "cred-key"), status, actions);
  return tr;
}

function akRow(k, index) {
  const tr = document.createElement("tr");
  tr.classList.toggle("is-off", !k.enabled);
  const cell = (text, cls) => {
    const td = document.createElement("td");
    if (cls) td.className = cls;
    td.textContent = text;
    td.title = text;
    return td;
  };

  const priority = document.createElement("td");
  priority.className = "cred-col-order";
  priority.append(String(index + 1));
  const up = linkBtn("↑", () => akMove(index, -1), "link-btn--muted");
  const down = linkBtn("↓", () => akMove(index, 1), "link-btn--muted");
  priority.append(up, down);
  if (index === 0) up.hidden = true;
  if (index === akList.length - 1) down.hidden = true;

  const name = cell(k.name, "c-name");
  const openai = cell(k.openaiBaseUrl || "—", "cred-url");
  const anthropic = cell(k.anthropicBaseUrl || "—", "cred-url");
  const key = cell(k.keyHint || "••••", "cred-key");
  const status = document.createElement("td");
  const badge = document.createElement("span");
  const st = akChecking.has(k.id) ? "checking" : (k.status || "unknown");
  badge.className = "status-badge is-cred-" + (st === "ok" ? "ok" : st === "error" ? "error" : "unknown");
  badge.textContent = L("apikeys.status." + st);
  if (k.lastError && st === "error") {
    const tip = document.createElement("span");
    tip.className = "cred-tip";
    tip.tabIndex = 0;
    const body = document.createElement("span");
    body.className = "cred-tip__body is-error";
    body.setAttribute("role", "tooltip");
    body.textContent = k.lastError;
    tip.append(badge, body);
    status.appendChild(tip);
  } else {
    status.appendChild(badge);
  }

  const actions = document.createElement("td");
  actions.className = "ctable__actions-col";
  const wrap = document.createElement("div");
  wrap.className = "cell-actions";
  // Two actions in the row; the rest sit in one menu, so the column stays short whatever a key can do.
  const more = document.createElement("button");
  more.type = "button";
  more.className = "link-btn link-btn--muted";
  more.textContent = "⋯";
  more.title = L("common.more");
  more.setAttribute("aria-haspopup", "menu");
  more.addEventListener("click", e => {
    e.stopPropagation();
    openMenu(more, [
      { label: L("common.edit"), onClick: () => openApiKeyForm(k) },
      { label: L(k.enabled ? "cred.disable" : "cred.enable"), onClick: async () => {
        try {
          await api.setApiKeyEnabled(k.id, !k.enabled);
          showToast(L(k.enabled ? "apikeys.disabled" : "apikeys.enabled"), false);
        } catch (e) { showToast(e.message, true); }
        loadApiKeys();
      } },
      { sep: true },
      { label: L("common.delete"), danger: true, onClick: async () => {
        if (!(await uiConfirm({
          title: L("apikeys.deleteTitle", { name: k.name }),
          note: L("apikeys.deleteBody"),
          confirmText: L("common.delete"),
        }))) return;
        try { await api.deleteApiKey(k.id); } catch (e) { showToast(e.message, true); }
        showToast(L("apikeys.deleted"), false);
        loadApiKeys();
      } },
    ]);
  });
  wrap.append(
    linkBtn(L("apikeys.models"), () => openApiKeyDetail(k), "link-btn--muted"),
    linkBtn(L("apikeys.check"), () => checkKey(k.id), "link-btn--muted"),
    more);
  actions.appendChild(wrap);

  tr.append(priority, name, openai, anthropic, key, status, actions);
  return tr;
}

async function akMove(index, delta) {
  const next = index + delta;
  if (next < 0 || next >= akList.length) return;
  const ids = akList.map(k => k.id);
  [ids[index], ids[next]] = [ids[next], ids[index]];
  try { akList = (await api.orderApiKeys(ids)) || akList; } catch (e) { showToast(e.message, true); }
  renderApiKeys();
}

/** The values the add dialog would save; Test tries them and Save stores them. */
function apiKeyFormBody() {
  return {
    name: ak.name.value.trim(),
    openaiBaseUrl: ak.openai.value.trim(),
    anthropicBaseUrl: ak.anthropic.value.trim(),
    apiKey: ak.key.value.trim(),
    anthropicBearer: ak.bearer.checked,
  };
}

/** A new key is saved only once it has been tested: Save stays locked until then, and locks again on any edit. */
let akTestPassed = false;

/** Whether this edit changes what the key reaches (a new key, either endpoint, the header): only then must it be tested. */
function connectivityChanged() {
  if (akEditing === "new") {
    return true;
  }
  if (!akOriginal) {
    return false;
  }
  return !!ak.key.value.trim()
    || ak.openai.value.trim() !== akOriginal.openai
    || ak.anthropic.value.trim() !== akOriginal.anthropic
    || ak.bearer.checked !== akOriginal.bearer;
}

function gateSave() {
  if (!ak.saveBtn) {
    ak.saveBtn = ak.form.querySelector('button[type="submit"]');
  }
  if (!ak.saveBtn) return;
  // Needs a test: Save is not there at all until it passes, and Test is the one button to press until then.
  const needsTest = connectivityChanged() && !akTestPassed;
  ak.saveBtn.hidden = needsTest;
  ak.testNote.hidden = !needsTest;
  ak.testBtn.classList.toggle("btn--primary", needsTest);
}

function paintTestResult(ok, text) {
  ak.testResult.hidden = !text;
  ak.testResult.className = "field-hint ak-test" + (text ? (ok ? " is-ok" : " is-bad") : "");
  ak.testResult.textContent = text || "";
  akTestPassed = ok;
  gateSave();
}

function openApiKeyForm(k) {
  akEditing = k ? k.id : "new";
  akOriginal = k ? {
    openai: (k.openaiBaseUrl || "").trim(),
    anthropic: (k.anthropicBaseUrl || "").trim(),
    bearer: !!k.anthropicBearer,
  } : null;
  akTestPassed = false;
  paintTestResult(false, "");
  ak.title.textContent = L(k ? "apikeys.editTitle" : "apikeys.addTitle");
  ak.name.value = k ? k.name : "";
  ak.openai.value = k ? (k.openaiBaseUrl || "") : "";
  ak.anthropic.value = k ? (k.anthropicBaseUrl || "") : "";
  ak.key.value = "";
  ak.key.placeholder = k ? L("apikeys.keepKey") : "";
  ak.key.required = !k; // editing keeps the saved key unless a new one is typed
  ak.bearer.checked = k ? !!k.anthropicBearer : false;
  ak.error.hidden = true;
  ak.modal.hidden = false;
  gateSave();
  ak.name.focus();
}

function closeApiKeyForm() {
  ak.modal.hidden = true;
  akEditing = null;
}

async function checkKey(id, quiet) {
  akChecking.add(id);
  renderApiKeys();
  try {
    const r = await api.checkApiKey(id);
    if (r && r.status === "ok") {
      if (!quiet) showToast(L("apikeys.checkOk"), false);
    } else if (r) {
      showToast(L("apikeys.checkFailed", { reason: r.lastError || L("apikeys.status." + r.status) }), true);
    }
  } catch (e) {
    showToast(e.message, true);
  } finally {
    akChecking.delete(id);
    await loadApiKeys();
    if (akDetailId === id) loadKeyModels();
  }
}


/** One click: every CLI's page imports the server's own key, as visiting each one would. */
ak.importAll?.addEventListener("click", async () => {
  ak.importAll.disabled = true;
  try {
    const r = await api.importApiKeys();
    showToast(L("models.importedAll", { n: (r && r.added) || 0 }), false);
    loadApiKeys();
  } catch (e) {
    showToast(e.message, true);
  } finally {
    ak.importAll.disabled = false;
  }
});


function paintKeyStatus(el, k) {
  const st = k.status || "unknown";
  el.className = "status-badge is-cred-" + (st === "ok" ? "ok" : st === "error" ? "error" : "unknown");
  el.textContent = L("apikeys.status." + st);
  el.title = st === "error" && k.lastError ? k.lastError : "";
}

function openApiKeyDetail(k) {
  if (typeof k === "string") {
    k = akList.find(x => x.id === k); // a refresh: the hash names the key, the list has it
  }
  if (!k) return;
  akDetailLocalLogin = null;
  akDetailId = k.id;
  setDetailHash("api-keys", k.id);
  akModelView = "ok";
  ak.listView.hidden = true;
  ak.detailView.hidden = false;
  ak.detailTitle.textContent = k.name;
  ak.detailMeta.textContent = k.keyHint || "";
  paintKeyStatus(ak.detailStatus, k);
  renderKeyFacts(k);
  loadKeyModels();
}

function openLocalCodexDetail(login) {
  akDetailLocalLogin = login;
  akDetailId = "local:codex";
  akModelView = "ok";
  ak.listView.hidden = true;
  ak.detailView.hidden = false;
  ak.detailTitle.textContent = L("apikeys.localCodex");
  ak.detailMeta.textContent = L("apikeys.readOnly");
  paintKeyStatus(ak.detailStatus, { status: login.loggedIn ? "ok" : "error" });
  renderLocalCodexFacts(login);
  loadKeyModels();
}

function renderKeyFacts(k) {
  ak.facts.replaceChildren();
  const facts = [
    [L("apikeys.colName"), k.name],
    [L("apikeys.colOpenai"), k.openaiBaseUrl || "—"],
    [L("apikeys.colAnthropic"), k.anthropicBaseUrl || "—"],
    [L("apikeys.colKey"), k.keyHint || "••••"],
    [L("apikeys.colStatus"), L("apikeys.status." + (k.status || "unknown"))],
    [L("apikeys.lastChecked"), k.checkedAt ? formatDateTime(k.checkedAt) : "—"],
  ];
  facts.forEach(([key, value]) => {
    const dt = document.createElement("dt");
    dt.textContent = key;
    const dd = document.createElement("dd");
    dd.textContent = value;
    ak.facts.append(dt, dd);
  });
}

function renderLocalCodexFacts(login) {
  ak.facts.replaceChildren();
  const facts = [
    [L("apikeys.colName"), L("apikeys.localCodex")],
    [L("apikeys.colOpenai"), L("apikeys.localCli")],
    [L("apikeys.colAnthropic"), "—"],
    [L("apikeys.colKey"), "—"],
    [L("apikeys.colStatus"), L(login.loggedIn ? "apikeys.localLoginOn" : "apikeys.localLoginOff")],
  ];
  facts.forEach(([key, value]) => {
    const dt = document.createElement("dt");
    dt.textContent = key;
    const dd = document.createElement("dd");
    dd.textContent = value;
    ak.facts.append(dt, dd);
  });
}

function closeApiKeyDetail() {
  setDetailHash("api-keys", null);
  akDetailId = null;
  akDetailLocalLogin = null;
  ak.detailView.hidden = true;
  ak.listView.hidden = false;
  loadApiKeys();
}

async function loadKeyModels() {
  const id = akDetailId;
  if (!id) return;
  ak.modelsRefresh.disabled = true;
  try {
    const list = (akDetailLocalLogin ? await api.localCodexModels() : await api.apiKeyModels(id)) || [];
    if (akDetailId !== id) return;
    let providers = [];
    try { const res = await api.listProviders(); providers = (res && res.data) || []; } catch (e) { /* no hints */ }
    const byKey = new Map(providers.map(p => [p.key, p]));
    akModels = list;
    renderKeyModels(byKey);
  } catch (e) {
    showToast(e.message, true);
  } finally {
    ak.modelsRefresh.disabled = false;
  }
}

function renderKeyModels(byKey) {
  const healthy = akModels.filter(m => m.status === "ok");
  const failing = akModels.filter(m => m.status === "error");
  const unchecked = akModels.filter(m => m.status !== "ok" && m.status !== "error");
  const shown = akModelView === "ok" ? healthy : akModels.filter(m => m.status !== "ok");
  ak.modelsMeta.textContent = L("apikeys.modelsMeta", { n: akModels.length });
  ak.modelsSummary.textContent = L("apikeys.modelsSummary",
    { ok: healthy.length, bad: failing.length, unknown: unchecked.length });
  ak.modelTabs?.querySelectorAll(".auto-tab").forEach(t =>
    t.classList.toggle("is-active", t.dataset.ms === akModelView));
  ak.modelsRows.replaceChildren(...shown.map(m => {
    const tr = document.createElement("tr");
    const model = document.createElement("td");
    model.textContent = m.id;
    const cli = document.createElement("td");
    cli.textContent = (byKey.get(m.cli) || {}).name || m.cli;
    const source = document.createElement("td");
    source.textContent = m.source || "—";
    const status = document.createElement("td");
    const badge = document.createElement("span");
    const st = m.status === "ok" ? "ok" : m.status === "error" ? "error" : "unknown";
    badge.className = "status-badge is-model-" + (st === "ok" ? "ok" : "unready");
    badge.textContent = L("models." + (st === "ok" ? "tabHealthy" : st === "error" ? "tabFailing" : "tabUnchecked"));
    if (st === "error" && m.error) {
      const tip = document.createElement("span");
      tip.className = "cred-tip";
      tip.tabIndex = 0;
      const body = document.createElement("span");
      body.className = "cred-tip__body is-error";
      body.setAttribute("role", "tooltip");
      body.textContent = m.error;
      tip.append(badge, body);
      status.appendChild(tip);
    } else {
      status.appendChild(badge);
    }
    tr.append(model, cli, source, status);
    return tr;
  }));
  ak.modelsEmpty.hidden = shown.length > 0;
  ak.modelsEmpty.textContent = akModelView === "ok" ? L("models.noHealthy") : L("models.noFailing");
}
ak.back?.addEventListener("click", closeApiKeyDetail);
ak.modelsRefresh?.addEventListener("click", refreshKeyDetail);
ak.modelTabs?.addEventListener("click", e => {
  const b = e.target.closest("[data-ms]");
  if (!b) return;
  akModelView = b.dataset.ms;
  renderKeyModels(new Map((akProviders || []).map(p => [p.key, p])));
});

/** One action: re-check the key, re-read its models, and ask every CLI involved to check them now. */
async function refreshKeyDetail() {
  const id = akDetailId;
  if (!id) return;
  const btn = ak.modelsRefresh;
  const label = btn.textContent;
  btn.disabled = true;
  btn.textContent = L("models.refreshing");
  try {
    if (akDetailLocalLogin) {
      akModels = (await api.refreshLocalCodexModels()) || [];
      if (akDetailId !== id) return;
      renderKeyModels(providerMap());
      showToast(L("apikeys.refreshDone"), false);
      return;
    }
    const checked = await api.checkApiKey(id);
    if (akDetailId !== id) return;
    paintKeyStatus(ak.detailStatus, checked || {});
    renderKeyFacts(checked || {});
    let models = (await api.apiKeyModels(id)) || [];
    if (akDetailId !== id) return;
    akModels = models;
    renderKeyModels(providerMap());
    // The statuses come from each CLI's own check; trigger the CLIs this key's models run on.
    const providerIds = [...new Set(models
      .map(m => (providerMap().get(m.cli) || {}).id)
      .filter(Boolean))];
    await Promise.all(providerIds.map(pid => api.refreshProviderModels(pid).catch(() => null)));
    // Checks run in the background: poll a few times so the page fills in without another click.
    for (let i = 0; i < 10 && akDetailId === id; i++) {
      await new Promise(r => setTimeout(r, 2000));
      if (akDetailId !== id) return;
      const fresh = (await api.apiKeyModels(id)) || [];
      akModels = fresh;
      renderKeyModels(providerMap());
      if (fresh.every(m => m.status === "ok" || m.status === "error")) break;
    }
    if (akDetailId === id) showToast(L("apikeys.refreshDone"), false);
  } catch (e) {
    showToast(e.message, true);
  } finally {
    if (akDetailId === id) {
      btn.disabled = false;
      btn.textContent = label;
    }
  }
}

function providerMap() {
  return new Map((akProviders || []).map(p => [p.key, p]));
}


ak.testBtn.addEventListener("click", async () => {
  const body = apiKeyFormBody();
  if (akEditing === "new" && !body.apiKey) {
    paintTestResult(false, L("apikeys.testNoKey"));
    return;
  }
  ak.testBtn.disabled = true;
  const label = ak.testBtn.textContent;
  ak.testBtn.textContent = L("apikeys.testing");
  paintTestResult(false, "");
  try {
    const r = akEditing === "new" ? await api.testApiKey(body) : await api.testSavedKey(akEditing, body);
    if (r && r.ok) paintTestResult(true, L("apikeys.testOk"));
    else paintTestResult(false, L("apikeys.testFailed", { reason: (r && r.error) || L("apikeys.status.error") }));
  } catch (e) {
    paintTestResult(false, L("apikeys.testFailed", { reason: e.message }));
  } finally {
    ak.testBtn.disabled = false;
    ak.testBtn.textContent = label;
  }
});
// Changing the key, an endpoint or the header after a passing test: the test no longer describes these values.
["input", "change"].forEach(ev => [ak.key, ak.openai, ak.anthropic, ak.bearer].forEach(el => {
  el.addEventListener(ev, () => {
    if (akTestPassed) paintTestResult(false, L("apikeys.testAgain"));
    else gateSave(); // typed back to the saved values: Save comes back without another test
  });
}));

ak.add.addEventListener("click", () => openApiKeyForm(null));
ak.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", closeApiKeyForm));
ak.form.addEventListener("submit", async e => {
  e.preventDefault();
  const body = {
    name: ak.name.value.trim(),
    openaiBaseUrl: ak.openai.value.trim(),
    anthropicBaseUrl: ak.anthropic.value.trim(),
    anthropicBearer: ak.bearer.checked,
  };
  try {
    if (connectivityChanged() && !akTestPassed) {
      paintTestResult(false, L("apikeys.testFirst"));
      return;
    }
    if (akEditing === "new") {
      body.apiKey = ak.key.value.trim();
      const created = await api.createApiKey(body);
      closeApiKeyForm();
      showToast(L("apikeys.checkStarted"), false);
      if (created && created.id) checkKey(created.id, true); else loadApiKeys();
    } else {
      const id = akEditing;
      if (body.apiKey) {
        body.apiKey = ak.key.value.trim(); // empty: the saved key stays
      }
      await api.updateApiKey(id, body);
      closeApiKeyForm();
      showToast(L("apikeys.checkStarted"), false);
      checkKey(id, true);
    }
  } catch (err) {
    ak.error.textContent = err.message;
    ak.error.hidden = false;
  }
});

