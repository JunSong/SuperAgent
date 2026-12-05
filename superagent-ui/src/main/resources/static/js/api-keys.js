// API keys: the company's shared key pool. One key may serve an OpenAI-compatible endpoint and an
// Anthropic-compatible one; every CLI run uses it, in priority order. Classic script sharing one global scope.
"use strict";

Object.assign(api, {
  apiKeys: () => fetch("/api/v1/admin/api-keys").then(kbJson),
  createApiKey: body => kbPost("/api/v1/admin/api-keys", body),
  updateApiKey: (id, body) => fetch("/api/v1/admin/api-keys/" + id, {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  checkApiKey: id => fetch("/api/v1/admin/api-keys/" + id + "/check", { method: "POST" }).then(kbJson),
  importApiKeys: () => fetch("/api/v1/admin/api-keys/import", { method: "POST" }).then(kbJson),
  apiKeyModels: id => fetch("/api/v1/admin/api-keys/" + id + "/models").then(kbJson),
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
  bearer: document.getElementById("akBearer"),
  error: document.getElementById("akError"),
};
let akList = [];
let akProviders = [];
let akDetailId = null;
let akModels = [];
let akModelView = "ok";
let akEditing = null; // null = closed, "new", or an id

async function loadApiKeys() {
  try {
    akList = (await api.apiKeys()) || [];
  } catch (e) {
    akList = [];
    showToast(e.message, true);
  }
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
  ak.rows.replaceChildren(...akList.map((k, i) => akRow(k, i)));
  ak.empty.hidden = akList.length > 0;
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
  const st = k.status || "unknown";
  badge.className = "status-badge is-cred-" + (st === "ok" ? "ok" : st === "error" ? "error" : "unknown");
  badge.textContent = L("apikeys.status." + st);
  if (k.lastError && st === "error") {
    badge.title = k.lastError;
  }
  status.appendChild(badge);

  const actions = document.createElement("td");
  actions.className = "ctable__actions-col";
  const wrap = document.createElement("div");
  wrap.className = "cell-actions";
  wrap.append(
    linkBtn(L("apikeys.models"), () => openApiKeyDetail(k), "link-btn--muted"),
    linkBtn(L("apikeys.check"), async () => {
      try {
        const r = await api.checkApiKey(k.id);
        if (r && r.status === "ok") showToast(L("apikeys.checkOk"), false);
        else if (r) showToast(L("apikeys.checkFailed", { reason: r.lastError || L("apikeys.status." + r.status) }), true);
      } catch (e) { showToast(e.message, true); }
      loadApiKeys();
      if (akDetailId === k.id) loadKeyModels();
    }, "link-btn--muted"),
    linkBtn(L("common.edit"), () => openApiKeyForm(k), "link-btn--muted"),
    linkBtn(L(k.enabled ? "cred.disable" : "cred.enable"), async () => {
      try {
        await api.setApiKeyEnabled(k.id, !k.enabled);
        showToast(L(k.enabled ? "apikeys.disabled" : "apikeys.enabled"), false);
      } catch (e) { showToast(e.message, true); }
      loadApiKeys();
    }, k.enabled ? "link-btn--muted" : ""),
    linkBtn(L("common.delete"), async () => {
      if (!(await uiConfirm({
        title: L("apikeys.deleteTitle", { name: k.name }),
        note: L("apikeys.deleteBody"),
        confirmText: L("common.delete"),
      }))) return;
      try { await api.deleteApiKey(k.id); } catch (e) { showToast(e.message, true); }
      showToast(L("apikeys.deleted"), false);
      loadApiKeys();
    }, "link-btn--danger"));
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

function openApiKeyForm(k) {
  akEditing = k ? k.id : "new";
  ak.title.textContent = L(k ? "apikeys.editTitle" : "apikeys.addTitle");
  ak.name.value = k ? k.name : "";
  ak.openai.value = k ? (k.openaiBaseUrl || "") : "";
  ak.anthropic.value = k ? (k.anthropicBaseUrl || "") : "";
  ak.key.value = "";
  ak.key.placeholder = k ? L("apikeys.keepKey") : "";
  ak.bearer.checked = k ? !!k.anthropicBearer : false;
  ak.error.hidden = true;
  ak.modal.hidden = false;
  ak.name.focus();
}

function closeApiKeyForm() {
  ak.modal.hidden = true;
  akEditing = null;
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
  akDetailId = k.id;
  akModelView = "ok";
  ak.listView.hidden = true;
  ak.detailView.hidden = false;
  ak.detailTitle.textContent = k.name;
  ak.detailMeta.textContent = k.keyHint || "";
  paintKeyStatus(ak.detailStatus, k);
  renderKeyFacts(k);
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

function closeApiKeyDetail() {
  akDetailId = null;
  ak.detailView.hidden = true;
  ak.listView.hidden = false;
  loadApiKeys();
}

async function loadKeyModels() {
  const id = akDetailId;
  if (!id) return;
  ak.modelsRefresh.disabled = true;
  try {
    const list = (await api.apiKeyModels(id)) || [];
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
    status.appendChild(badge);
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


ak.add.addEventListener("click", () => openApiKeyForm(null));
ak.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", closeApiKeyForm));
ak.form.addEventListener("submit", async e => {
  e.preventDefault();
  const body = {
    name: ak.name.value.trim(),
    openaiBaseUrl: ak.openai.value.trim(),
    anthropicBaseUrl: ak.anthropic.value.trim(),
    apiKey: ak.key.value.trim(),
    anthropicBearer: ak.bearer.checked,
  };
  try {
    if (akEditing === "new") {
      await api.createApiKey(body);
    } else {
      await api.updateApiKey(akEditing, body);
    }
    closeApiKeyForm();
    showToast(L("apikeys.saved"), false);
    loadApiKeys();
  } catch (err) {
    ak.error.textContent = err.message;
    ak.error.hidden = false;
  }
});
