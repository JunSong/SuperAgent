// SuperAgent UI — Model management: vendor CLIs, model lists, inference checks.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

// ---------- models (vendor CLIs) ----------
Object.assign(api, {
  listProviders: () => fetch("/api/v1/providers").then(r => r.json()),
  providerCatalog: () => fetch("/api/v1/providers/catalog").then(r => r.json()),
  addProvider: key => fetch("/api/v1/providers", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ key }),
  }).then(r => r.json()),
  providerDetail: id => fetch("/api/v1/providers/" + id).then(r => r.json()),
  removeProvider: id => fetch("/api/v1/providers/" + id, { method: "DELETE" }),
  setProviderEnabled: (id, enabled) => fetch("/api/v1/providers/" + id + "/enabled", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ enabled }),
  }).then(kbJson),
  installProvider: id => fetch("/api/v1/providers/" + id + "/install", { method: "POST" }).then(r => r.json()),
  installMissingProviders: () => fetch("/api/v1/providers/install-missing", { method: "POST" }).then(r => r.json()),
  upgradeOutdatedProviders: () => fetch("/api/v1/providers/upgrade-outdated", { method: "POST" }).then(r => r.json()),
  upgradeProvider: id => fetch("/api/v1/providers/" + id + "/upgrade", { method: "POST" }).then(r => r.json()),
  refreshProviderModels: id => fetch("/api/v1/providers/" + id + "/models/refresh", { method: "POST" }).then(r => r.json()),
  nodeRuntime: () => fetch("/api/v1/providers/node").then(r => r.json()),
  checkLatest: id => fetch("/api/v1/providers/" + id + "/check-latest", { method: "POST" }).then(r => r.json()),
  credentials: id => fetch("/api/v1/providers/" + id + "/credentials").then(kbJson),
  importCredentials: id => fetch("/api/v1/providers/" + id + "/credentials/import", { method: "POST" }).then(kbJson),
  saveCredential: (id, cid, body) => fetch("/api/v1/providers/" + id + "/credentials" + (cid ? "/" + cid : ""), {
    method: cid ? "PUT" : "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  deleteCredential: (id, cid) => fetch("/api/v1/providers/" + id + "/credentials/" + cid, { method: "DELETE" }).then(kbJson),
  checkCredential: (id, cid) => fetch("/api/v1/providers/" + id + "/credentials/" + cid + "/check", { method: "POST" }).then(kbJson),
  orderCredentials: (id, ids) => fetch("/api/v1/providers/" + id + "/credentials/order", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ ids }),
  }).then(kbJson),
  installNode: () => fetch("/api/v1/providers/node/install", { method: "POST" }).then(r => r.json()),
  installLog: id => fetch("/api/v1/providers/" + id + "/install-log").then(kbJson),
  nodeInstallLog: () => fetch("/api/v1/providers/node/install-log").then(kbJson),
  ffmpeg: () => fetch("/api/v1/providers/ffmpeg").then(r => r.json()),
  installFfmpeg: () => fetch("/api/v1/providers/ffmpeg/install", { method: "POST" }).then(r => r.json()),
  ffmpegInstallLog: () => fetch("/api/v1/providers/ffmpeg/install-log").then(kbJson),
});

const mel = {
  listView: document.getElementById("modelListView"),
  detailView: document.getElementById("modelDetailView"),
  rows: document.getElementById("modelRows"),
  empty: document.getElementById("modelsEmpty"),
  regionTabs: document.getElementById("modelRegionTabs"),
  addBtn: document.getElementById("modelAddBtn"),
  back: document.getElementById("modelBackBtn"),
  title: document.getElementById("modelDetailTitle"),
  meta: document.getElementById("modelDetailMeta"),
  status: document.getElementById("modelDetailStatus"),
  tabs: document.getElementById("modelTabs"),
  info: document.getElementById("modelInfo"),
  models: document.getElementById("modelModels"),
  modelsPanel: document.getElementById("modelModelsPanel"),
  modelsMeta: document.getElementById("modelModelsMeta"),
  statusTabs: document.getElementById("modelStatusTabs"),
  statusSummary: document.getElementById("modelStatusSummary"),
  modelsError: document.getElementById("modelModelsError"),
  modelsEmpty: document.getElementById("modelModelsEmpty"),
  refreshBtn: document.getElementById("modelRefreshBtn"),
};

function startModelPolling() {
  stopModelPolling();
  refreshModels();
  modelPollTimer = setInterval(refreshModels, 3000);
}
function stopModelPolling() {
  if (modelPollTimer) { clearInterval(modelPollTimer); modelPollTimer = null; }
}

function refreshModels() {
  if (modelDetailId) loadModelDetail(modelDetailId); else loadModels();
}

function showModelList() {
  setDetailHash("models", null);
  modelDetailId = null;
  mel.detailView.hidden = true;
  mel.listView.hidden = false;
  loadCatalog();
}

const mpl = {
  modal: document.getElementById("modelPickModal"),
  form: document.getElementById("modelPickForm"),
  list: document.getElementById("modelPickList"),
  error: document.getElementById("modelPickError"),
};

/** Fills the add dialog: one row per catalogue entry, those already added ticked and not pickable. */
async function loadCatalog() {
  let list = [];
  try { const res = await api.providerCatalog(); list = (res && res.data) || []; } catch (e) { /* ignore */ }
  mpl.list.innerHTML = "";
  let firstFree = null;
  list.forEach(c => {
    const row = document.createElement("label");
    row.className = "model-pick__item" + (c.added ? " is-added" : " is-free");
    const radio = document.createElement("input");
    radio.type = "radio";
    radio.name = "model-pick";
    radio.value = c.key;
    radio.disabled = !!c.added;
    const body = document.createElement("span");
    body.className = "model-pick__body";
    const name = document.createElement("span");
    name.className = "model-pick__name";
    name.textContent = c.name;
    const tag = document.createElement("span");
    tag.className = "model-pick__tag";
    const note = c.supported ? "" : c.installable ? (c.preview ? L("models.preview") : "") : L("models.displayOnly");
    tag.textContent = c.added ? L("models.alreadyAdded") : (note || L("models.canAdd"));
    tag.classList.toggle("is-free", !c.added);
    body.append(name, tag);
    row.append(radio, body);
    mpl.list.appendChild(row);
    if (!c.added && !firstFree) firstFree = radio;
  });
  if (firstFree) firstFree.checked = true;
  if (mel.addBtn) mel.addBtn.disabled = !firstFree; // the page lists every supported CLI; the dialog is gone
}

// The CLI list is split in two: domestic vendors and everyone else. No "all" view — the split is the point.
const DOMESTIC_PROVIDERS = new Set(["deepseek", "glm", "kimi", "qwen", "minimax", "codebuddy", "qoder"]);
const OPEN_SOURCE_PROVIDERS = new Set(["opencode"]);
const regionOf = key => OPEN_SOURCE_PROVIDERS.has(key) ? "oss"
  : DOMESTIC_PROVIDERS.has(key) ? "domestic" : "intl";
let modelRegion = "domestic";
let modelStatusView = "ok"; // the Models tab opens on the healthy ones
try {
  const saved = localStorage.getItem("superagent.models.region");
  if (saved === "domestic" || saved === "intl") modelRegion = saved;
} catch (e) { /* default */ }


// The Software page holds the CLI list and the base software in two tabs.
const swTabs = document.getElementById("softwareTabs");
const swCli = document.getElementById("softwareCli");
const swBase = document.getElementById("softwareBase");
let modelListTimer = null;
function setSoftwareTab(tab) {
  if (!swCli || !swBase) return;
  if (currentView === "environment-software") setDetailHash("environment-software", tab);
  swCli.hidden = tab !== "cli";
  swBase.hidden = tab !== "base";
  swTabs?.querySelectorAll(".auto-tab").forEach(b => b.classList.toggle("is-active", b.dataset.sw === tab));
  clearTimeout(modelListTimer);
  modelListTimer = null;
  if (tab === "cli") loadModels();
}
swTabs?.addEventListener("click", e => {
  const b = e.target.closest("[data-sw]");
  if (b) setSoftwareTab(b.dataset.sw);
});

async function loadModels() {
  let list = [];
  try { const res = await api.listProviders(); list = (res && res.data) || []; } catch (e) { /* ignore */ }
  const shown = list.filter(p => regionOf(p.key) === modelRegion);
  mel.rows.replaceChildren();
  mel.empty.hidden = shown.length > 0;
  shown.forEach(p => mel.rows.appendChild(modelRow(p)));
  mel.regionTabs?.querySelectorAll(".auto-tab").forEach(t =>
    t.classList.toggle("is-active", t.dataset.region === modelRegion));
  // A CLI still being probed (or never probed) would otherwise sit on a stale state until Refresh is pressed.
  clearTimeout(modelListTimer);
  modelListTimer = null;
  const pending = shown.some(p => p.installable && (p.checkingSince != null || !p.lastCheckedAt));
  if (pending && !swCli?.hidden) {
    modelListTimer = setTimeout(loadModels, 3000);
  }
}


// One click for every CLI: install the ones that aren't, update the ones that are behind. They queue behind each
// other on the server (npm's global folder isn't safe to write concurrently), so this only starts them.
async function bulkCli(button, call) {
  button.disabled = true;
  try {
    const res = await call();
    const n = ((res && res.data) || []).length;
    showToast(n ? L("models.bulkStarted", { n }) : L("models.bulkNone"), false);
  } catch (e) {
    showToast(e.message, true);
  } finally {
    button.disabled = false;
    loadModels();
  }
}
document.getElementById("cliInstallMissing")?.addEventListener("click", e =>
  bulkCli(e.currentTarget, () => api.installMissingProviders()));
document.getElementById("cliUpgradeOutdated")?.addEventListener("click", e =>
  bulkCli(e.currentTarget, () => api.upgradeOutdatedProviders()));

mel.regionTabs?.addEventListener("click", e => {
  const b = e.target.closest("[data-region]");
  if (!b) return;
  modelRegion = b.dataset.region;
  try { localStorage.setItem("superagent.models.region", modelRegion); } catch (e) { /* not remembered */ }
  loadModels();
});

// ---------- install / upgrade log ----------
const iel = {
  drawer: document.getElementById("instDrawer"),
  title: document.getElementById("instTitle"),
  meta: document.getElementById("instMeta"),
  error: document.getElementById("instError"),
  log: document.getElementById("instLog"),
};
let instTimer = null;
let instLoad = null;

function openInstallLog(name, load) {
  instLoad = load;
  iel.title.textContent = L("inst.title", { name });
  iel.meta.textContent = "";
  iel.error.hidden = true;
  iel.log.textContent = "";
  iel.drawer.hidden = false;
  renderInstallLog();
}

function closeInstallLog() {
  iel.drawer.hidden = true;
  instLoad = null;
  if (instTimer) { clearTimeout(instTimer); instTimer = null; }
}

async function renderInstallLog() {
  if (instTimer) { clearTimeout(instTimer); instTimer = null; }
  const load = instLoad;
  if (!load) return;
  let j;
  try { j = await load(); } catch (e) { iel.meta.textContent = e.message; return; }
  if (load !== instLoad) return; // closed or switched meanwhile
  if (!j) { iel.meta.textContent = L("inst.none"); return; }
  const end = j.finishedAt ? new Date(j.finishedAt) : new Date();
  const secs = Math.max(0, Math.round((end - new Date(j.startedAt)) / 1000));
  const took = secs >= 60 ? L("inst.minSec", { m: Math.floor(secs / 60), s: secs % 60 }) : L("inst.sec", { s: secs });
  iel.meta.textContent = [L("inst.action." + j.action), new Date(j.startedAt).toLocaleString(),
    j.running ? L("inst.running", { t: took }) : j.error ? L("inst.failed", { t: took }) : L("inst.done", { t: took })].join(" · ");
  iel.error.hidden = !j.error;
  iel.error.textContent = j.error || "";
  // Follow the end while the reader is there; leave the scroll alone when they've scrolled up to read.
  const atEnd = iel.log.scrollHeight - iel.log.scrollTop - iel.log.clientHeight < 40;
  iel.log.textContent = (j.lines || []).join("\n");
  if (atEnd) iel.log.scrollTop = iel.log.scrollHeight;
  if (j.running) instTimer = setTimeout(renderInstallLog, 1500);
}

iel.drawer.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", closeInstallLog));

function yesNo(v, supported) {
  if (!supported) return "—";
  return v ? "✓" : "✗";
}

/**
 * Two states only: ready (it runs; a newer release is the Upgrade button's business, not a state) or not ready, the
 * reason (not installed, not signed in, installing…) on hover.
 */
const modelReady = p => p.status === "ok" || p.status === "needs_upgrade";
function paintModelStatus(b, p) {
  if (!p.enabled) {
    b.className = "status-badge is-model-disabled";
    b.textContent = L("models.status.disabled");
    b.title = L("models.status.disabledHint");
    return b;
  }
  const ready = modelReady(p);
  b.className = "status-badge is-model-" + (ready ? "ok" : "unready");
  b.textContent = L(ready ? "models.status.ok" : "models.status.unready");
  b.title = ready ? "" : L("models.status." + p.status);
  return b;
}
function modelStatusBadge(p) {
  return paintModelStatus(document.createElement("span"), p);
}

function modelRow(p) {
  const tr = document.createElement("tr");
  tr.classList.toggle("is-disabled", !p.enabled);

  const tdName = document.createElement("td");
  tdName.className = "c-name";
  tdName.appendChild(document.createTextNode(p.name));
  const sub = document.createElement("small");
  const code = document.createElement("code");
  code.textContent = p.cli || "—";
  sub.appendChild(code);
  if (!p.installable) sub.appendChild(document.createTextNode("  · " + L("models.displayOnly")));
  tdName.appendChild(sub);
  // What the newer CLIs are stays out of the list (it's on hover): the row is for installing and running it.
  const note = L("models.note." + p.key);
  if (p.installable && note !== "models.note." + p.key) tdName.title = note;

  const cell = text => { const td = document.createElement("td"); td.textContent = text; return td; };

  // Whether it installs, and how far that got, is the only state this page has: keys and models are configured elsewhere.
  if (p.installStep) {
    const st = document.createElement("small");
    st.className = "model-step";
    st.textContent = p.installStep;
    st.title = p.installStep;
    tdName.appendChild(st);
  }
  if (p.message) {
    const m = document.createElement("small");
    m.className = "model-error";
    m.textContent = p.message;
    tdName.appendChild(m);
  }

  const tdActions = document.createElement("td");
  const wrap = document.createElement("div");
  wrap.className = "cell-actions";
  // Not installed yet: installing it is the only thing to do; nothing else applies until it is.
  if (!p.installed) {
    if (p.installable && p.status !== "installing") {
      wrap.appendChild(linkBtn(L("models.install"), () => providerAction(p, "install")));
    } else if (p.installable) {
      wrap.appendChild(linkBtn(L("inst.log"), () => openInstallLog(p.name, () => api.installLog(p.id)),
        p.message ? "link-btn--danger" : "link-btn--muted"));
    }
  } else {
    // Every action is a text link of the same size; the one that needs doing (upgrade) in the brand blue.
    if (p.upgradeAvailable && p.status !== "installing") {
      wrap.appendChild(linkBtn(L("models.upgrade"), () => providerAction(p, "upgrade")));
    }
    // No "check for updates" button: an hourly sweep finds new releases and the Upgrade button appears then.
    if (p.hasInstallLog) {
      wrap.appendChild(linkBtn(L("inst.log"), () => openInstallLog(p.name, () => api.installLog(p.id)),
        p.message ? "link-btn--danger" : "link-btn--muted"));
    }
  }
  tdActions.appendChild(wrap);

  const yesCell = (v, supported, checking) => {
    const td = document.createElement("td");
    if (!supported) { td.textContent = "—"; return td; }
    if (checking) {
      const s = document.createElement("span");
      s.className = "yes-no is-unknown";
      s.textContent = L("models.checking");
      td.title = L("models.checkingHint");
      td.appendChild(s);
      return td;
    }
    const s = document.createElement("span");
    s.className = "yes-no " + (v ? "is-yes" : "is-no");
    s.textContent = v ? "✓" : "✗";
    td.appendChild(s);
    return td;
  };
  // Before the first probe finishes the row knows nothing yet: neither installed nor missing.
  const checking = p.installable && (p.checkingSince != null || !p.lastCheckedAt);
  tr.append(tdName,
    yesCell(p.installed, p.installable, checking),
    cell(p.currentVersion || "—"),
    cell(p.latestVersion || "—"),
    tdActions);
  return tr;
}

async function setProviderEnabled(p) {
  if (!(await uiConfirm({
    tone: "warn",
    title: L(p.enabled ? "models.disableTitle" : "models.enableTitle"),
    label: L("models.providerLabel"),
    name: p.name,
    note: L(p.enabled ? "models.disableBody" : "models.enableBody"),
    confirmText: L(p.enabled ? "cred.disable" : "cred.enable"),
  }))) return;
  try {
    await api.setProviderEnabled(p.id, !p.enabled);
  } catch (e) {
    showToast(e.message || L("models.enableFailed"), true);
  }
  refreshModels();
}

// How many models the CLI lists, and how many answered the last inference check ("not checked" counts apart).
function modelCountCell(p) {
  const td = document.createElement("td");
  td.className = "model-count";
  const models = p.models || [];
  if (!p.supported || !models.length) { td.textContent = "—"; return td; }
  const ok = models.filter(m => m.inferStatus === "ok").length;
  const bad = models.filter(m => m.inferStatus === "error").length;
  const parts = [];
  const chip = (n, cls, key) => {
    const s = document.createElement("span");
    s.className = "model-count__chip " + cls;
    s.textContent = L(key, { n });
    return s;
  };
  // One chip: how many can be used (green), or none can (red); only a CLI nothing was checked on yet says so.
  const pending = models.length - ok - bad;
  const one = ok ? chip(ok, "is-ok", "models.countOk")
    : bad || !pending ? chip(0, "is-bad", "models.countOk") : chip(pending, "is-pending", "models.countPending");
  one.title = [L("models.countTotal", { n: models.length }), L("models.countOk", { n: ok }), L("models.countBad", { n: bad }),
    pending ? L("models.countPending", { n: pending }) : null].filter(Boolean).join(" · ");
  parts.push(one);
  td.append(...parts);
  return td;
}

async function providerAction(p, action) {
  const cmd = action === "install" ? p.installCommand : p.upgradeCommand;
  if (!(await uiConfirm({
    tone: "warn",
    title: L(action === "install" ? "models.installTitle" : "models.upgradeTitle"),
    label: L("models.providerLabel"),
    name: p.name,
    note: L("models.commandNote", { cmd }),
    confirmText: L(action === "install" ? "models.install" : "models.upgrade"),
  }))) return;
  try {
    await (action === "install" ? api.installProvider(p.id) : api.upgradeProvider(p.id));
  } catch (e) { /* ignore */ }
  refreshModels();
  openInstallLog(p.name, () => api.installLog(p.id)); // show what it's doing rather than a status that sits still
}

async function removeProvider(p) {
  if (!(await uiConfirm({
    title: L("models.removeTitle"),
    label: L("models.providerLabel"),
    name: p.name,
    note: L("models.removeBody"),
    confirmText: L("common.delete"),
  }))) return;
  try { await api.removeProvider(p.id); } catch (e) { /* ignore */ }
  loadCatalog();
  loadModels();
}

if (mel.addBtn) mel.addBtn.addEventListener("click", async () => {
  await loadCatalog(); // fresh: what is already added may have changed
  mpl.error.hidden = true;
  mpl.modal.hidden = false;
});

function closeModelPick() {
  mpl.modal.hidden = true;
}

mpl.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", closeModelPick));

mpl.form.addEventListener("submit", async e => {
  e.preventDefault();
  const picked = mpl.list.querySelector("input[type=radio]:checked");
  if (!picked) return;
  const submit = mpl.form.querySelector("[type=submit]");
  submit.disabled = true;
  mpl.error.hidden = true;
  try {
    await api.addProvider(picked.value);
    closeModelPick();
    await loadCatalog();
    await loadModels();
  } catch (err) {
    mpl.error.textContent = err.message;
    mpl.error.hidden = false;
  } finally {
    submit.disabled = false;
  }
});

function openModelDetail(id) {
  modelDetailId = id;
  setDetailHash("models", id);
  credLoadedFor = null;
  modelStatusView = "ok";
  mel.listView.hidden = true;
  mel.detailView.hidden = false;
  closeCredentialForm();
  setModelTab("info");
  loadModelDetail(id);
}

async function loadModelDetail(id) {
  let p;
  try { const res = await api.providerDetail(id); p = res && res.data; } catch (e) { /* ignore */ }
  if (!p || modelDetailId !== id) return;
  mel.title.textContent = p.name;
  credProviderKey = p.key;
  credApplicable = p.installable; // every installable CLI keeps its keys here
  cel2.importBtn.hidden = !p.machineImport; // only the built-in company may read the server's own keys
  if (!mel.info.hidden) {
    cel2.panel.hidden = !credApplicable;
    if (credApplicable && credLoadedFor !== id) loadCredentials();
  }
  mel.meta.textContent = p.cli || "";
  paintModelStatus(mel.status, p);

  const facts = [
    [L("models.colName"), p.cli || "—"],
    [L("models.colInstalled"), yesNo(p.installed, p.supported)],
    [L("models.colInfer"), yesNo(p.canInfer, p.supported)],
    [L("models.colVersion"), p.currentVersion || "—"],
    [L("models.colLatest"), p.latestVersion || "—"],
    [L("models.installCmd"), p.installCommand || "—"],
    [L("models.upgradeCmd"), p.upgradeCommand || "—"],
    [L("models.lastChecked"), formatDateTime(p.lastCheckedAt)],
  ];
  if (p.message) facts.push([L("models.lastError"), p.message]);
  mel.info.innerHTML = "";
  facts.forEach(([k, v]) => {
    const dt = document.createElement("dt"); dt.textContent = k;
    const dd = document.createElement("dd"); dd.textContent = v;
    mel.info.append(dt, dd);
  });

  mel.models.replaceChildren();
  const models = p.models || [];
  const healthy = models.filter(m => m.inferStatus === "ok");
  const failing = models.filter(m => m.inferStatus !== "ok");
  const shown = modelStatusView === "ok" ? healthy : failing;
  const inferRank = m => ({ ok: 0, error: 2 }[m.inferStatus] ?? 1);
  shown.slice().sort((a, b) => inferRank(a) - inferRank(b))
    .forEach(m => mel.models.appendChild(modelItem(m, p.checkingSince)));
  mel.modelsEmpty.hidden = shown.length > 0;
  mel.modelsEmpty.textContent = p.supported
    ? (modelStatusView === "ok" ? L("models.noHealthy") : L("models.noFailing"))
    : L("models.modelsComingSoon");
  mel.statusSummary.textContent = p.supported
    ? L("models.statusSummary", { ok: healthy.length, bad: failing.length }) : "";
  mel.statusTabs?.querySelectorAll(".auto-tab").forEach(t =>
    t.classList.toggle("is-active", t.dataset.ms === modelStatusView));
  mel.refreshBtn.hidden = !p.supported;
  // Short on the page; where the list came from and what the checks cost on hover.
  mel.modelsMeta.textContent = p.supported
    ? L("models.modelsMeta", { count: models.length, time: formatDateTime(p.modelsCheckedAt) })
      + (p.checkingSince ? L("models.checkingNow") : "")
    : "";
  mel.modelsMeta.title = p.supported
    ? [L("models.modelsSource", { source: p.modelsSource || "—" }),
       p.checkTokens24h ? L("models.checkTokens", { n: Number(p.checkTokens24h).toLocaleString() }) : null]
        .filter(Boolean).join(" · ")
    : "";
  mel.refreshBtn.disabled = !!p.checkingSince;
  mel.modelsError.hidden = !p.modelsError;
  mel.modelsError.textContent = p.modelsError ? L("models.modelsError", { msg: p.modelsError }) : "";
}

// One table row per model: id (+ display name, non-native tag), effort levels, default level, context.
function modelItem(m, checkingSince) {
  const tr = document.createElement("tr");

  const tdModel = document.createElement("td");
  tdModel.className = "c-name";
  const id = document.createElement("code");
  id.className = "model-id";
  id.textContent = m.id;
  tdModel.appendChild(id);
  if (!m.nativeModel) {
    const tag = document.createElement("span");
    tag.className = "model-tag model-tag--warn";
    tag.textContent = L("models.nonNative");
    tag.title = L("models.nonNativeHint");
    tdModel.appendChild(tag);
  }
  if (m.displayName && m.displayName !== m.id) {
    const name = document.createElement("small");
    name.textContent = m.displayName;
    tdModel.appendChild(name);
  }

  const tdEfforts = document.createElement("td");
  if (m.efforts && m.efforts.length) {
    const chips = document.createElement("div");
    chips.className = "model-chips";
    m.efforts.forEach(e => {
      const chip = document.createElement("span");
      chip.className = "model-tag" + (e === m.defaultEffort ? " model-tag--default" : "");
      chip.textContent = e;
      chips.appendChild(chip);
    });
    tdEfforts.appendChild(chips);
    if (m.effortSource === "cli") {
      const note = document.createElement("small");
      note.className = "model-note";
      note.textContent = L("models.effortCli");
      tdEfforts.appendChild(note);
    }
  } else {
    tdEfforts.className = "model-note";
    tdEfforts.textContent = L("models.effortUnknown");
  }

  const tdDefault = document.createElement("td");
  tdDefault.textContent = m.defaultEffort || "—";
  const tdCtx = document.createElement("td");
  tdCtx.className = "t-spend";
  tdCtx.textContent = m.contextWindow ? formatContext(m.contextWindow) : "—";

  tr.append(tdModel, tdEfforts, tdDefault, tdCtx, inferenceCell(m, checkingSince));
  return tr;
}

// Background probe result: healthy / failing (with the reason) / not checked yet.
function inferenceCell(m, checkingSince) {
  const td = document.createElement("td");
  // A round is running and this model's result is from before it: it's being checked right now.
  const pending = checkingSince && (!m.inferCheckedAt || new Date(m.inferCheckedAt) < new Date(checkingSince));
  const state = pending ? "checking" : m.inferStatus === "ok" ? "ok" : m.inferStatus === "error" ? "error" : "unchecked";
  const badge = document.createElement("span");
  badge.className = "status-badge is-infer-" + state;
  badge.textContent = L({ ok: "models.inferOk", error: "models.inferError", unchecked: "models.inferUnchecked",
    checking: "models.inferChecking" }[state]);
  if (m.inferError && !pending) {
    // The reason is long raw API text — keep it out of the row, show it on hover.
    const wrap = document.createElement("span");
    wrap.className = "infer-tip";
    const err = document.createElement("span");
    err.className = "infer-tip__body";
    err.textContent = m.inferError;
    wrap.append(badge, err);
    td.appendChild(wrap);
  } else {
    td.appendChild(badge);
  }
  if (m.inferCheckedAt) {
    const when = document.createElement("small");
    when.className = "model-note";
    when.textContent = L("models.inferCheckedAt", { time: formatDateTime(m.inferCheckedAt) });
    td.appendChild(when);
  }
  return td;
}


function formatContext(n) {
  return n >= 1000000 ? (n / 1000000).toFixed(n % 1000000 ? 1 : 0) + "M" : Math.round(n / 1000) + "K";
}

function setModelTab(tab) {
  mel.tabs.querySelectorAll(".model-tab").forEach(b => b.classList.toggle("is-active", b.dataset.tab === tab));
  mel.info.hidden = tab !== "info";
  mel.modelsPanel.hidden = tab !== "models";
  // The keys live under Basic info now: the facts, then the key table and its two buttons.
  cel2.panel.hidden = tab !== "info" || !credApplicable;
  if (tab === "info" && credApplicable && credLoadedFor !== modelDetailId) loadCredentials();
}

// ---------- API keys: a CLI's endpoints + keys, in the order runs try them ----------
const cel2 = {
  panel: document.getElementById("modelKeysPanel"),
  rows: document.getElementById("credRows"),
  add: document.getElementById("credAddBtn"),
  importBtn: document.getElementById("credImportBtn"),
  modal: document.getElementById("credModal"),
  title: document.getElementById("credModalTitle"),
  form: document.getElementById("credForm"),
  label: document.getElementById("credLabel"),
  url: document.getElementById("credUrl"),
  key: document.getElementById("credKey"),
  bearer: document.getElementById("credBearer"),
  bearerField: document.getElementById("credBearerField"),
  error: document.getElementById("credError"),
  cancel: document.getElementById("credCancel"),
};
let credList = [];
let credApplicable = false; // this CLI keeps keys in Basic info
let credLoadedFor = null; // the provider whose keys are already on screen
let credEditing = null; // null = closed, "new", or an id
let credProviderKey = null;

async function loadCredentials() {
  const id = modelDetailId;
  if (!id) return;
  try { credList = (await api.credentials(id)) || []; } catch (e) { showToast(e.message, true); return; }
  if (modelDetailId !== id) return;
  renderCredentials();
  credLoadedFor = id;
}

function renderCredentials() {
  const pool = credList.filter(c => !c.env);
  cel2.rows.replaceChildren(...credList.map((c, i) => credRow(c, i, pool.length)));
}

function credRow(c, index, poolSize) {
  const tr = document.createElement("tr");
  tr.className = "cred-row" + (c.current ? " is-current" : "") + (c.env ? " is-env" : "") + (c.enabled ? "" : " is-off");
  const cell = (text, cls) => { const td = document.createElement("td"); if (cls) td.className = cls; td.textContent = text; td.title = text; return td; };

  const order = document.createElement("td");
  order.className = "cred-col-order";
  if (c.env) {
    order.textContent = "—";
  } else {
    order.append(String(index + 1));
    const up = linkBtn("↑", () => moveCredential(index, -1), "link-btn--muted");
    const down = linkBtn("↓", () => moveCredential(index, 1), "link-btn--muted");
    up.disabled = index === 0;
    down.disabled = index === poolSize - 1;
    up.title = L("cred.up"); down.title = L("cred.down");
    order.append(up, down);
  }

  const name = document.createElement("td");
  name.className = "cred-name";
  name.textContent = c.env ? L("cred.envLabel") : c.label;
  if (c.current) {
    const badge = document.createElement("span");
    badge.className = "cred-current";
    badge.textContent = L("cred.current");
    name.appendChild(badge);
  }
  if (!c.env && c.source === "machine") {
    const badge = document.createElement("span");
    badge.className = "cred-source";
    badge.textContent = L("cred.fromMachine");
    badge.title = L("cred.fromMachineHint");
    name.appendChild(badge);
  }
  if (c.env) {
    const sub = document.createElement("small");
    sub.textContent = L("cred.envHint");
    name.appendChild(sub);
  }

  // No endpoint of its own = the vendor's official one, named so nobody has to guess where calls go.
  const url = c.env ? cell(L("cred.defaultUrl"), "cred-url")
    : cell(c.baseUrl || (c.defaultBaseUrl || "") + " · " + L("cred.official"), "cred-url");
  const key = cell(c.env ? "—" : c.keyHint + (credProviderKey === "claude" ? " · " + L(c.bearer ? "cred.bearer" : "cred.apiKey") : ""), "cred-key");

  const status = document.createElement("td");
  if (c.env) {
    status.textContent = L("cred.envStatus");
    status.className = "cred-muted";
  } else {
    const b = document.createElement("span");
    const st = c.enabled ? c.status : "off";
    b.className = "status-badge is-cred-" + st;
    b.textContent = L("cred.status." + st);
    if (c.lastError && c.enabled) {
      // The badge alone in the row; the whole reason on hover (or keyboard focus), however long.
      const tip = document.createElement("span");
      tip.className = "cred-tip";
      tip.tabIndex = 0;
      const body = document.createElement("span");
      body.className = "cred-tip__body" + (c.status === "error" ? " is-error" : "");
      body.setAttribute("role", "tooltip");
      body.textContent = c.lastError;
      tip.append(b, body);
      status.appendChild(tip);
    } else {
      status.appendChild(b);
    }
    if (c.checkedAt) {
      const when = document.createElement("small");
      when.className = "cred-when";
      when.textContent = L("cred.checkedAt", { time: formatDateTime(c.checkedAt) });
      status.appendChild(when);
    }
  }

  const actions = document.createElement("td");
  actions.className = "ctable__actions-col";
  if (!c.env) {
    const wrap = document.createElement("div");
    wrap.className = "cell-actions";
    wrap.append(
      linkBtn(L("cred.check"), async () => {
        try {
          const r = await api.checkCredential(modelDetailId, c.id);
          if (r && r.status === "ok") {
            showToast(L("cred.checkOk"), false);
            // The key works: refresh the model list with it, so the Models tab is current without a second click.
            try { await api.refreshProviderModels(modelDetailId); } catch (e) { /* the check itself stands */ }
            loadModelDetail(modelDetailId);
          } else if (r) {
            showToast(L("cred.checkFailed", { reason: r.lastError || L("cred.status." + r.status) }), true);
          }
        } catch (e) { showToast(e.message, true); }
        loadCredentials();
      }, "link-btn--muted"),
      linkBtn(L("common.edit"), () => openCredentialForm(c), "link-btn--muted"),
      linkBtn(L(c.enabled ? "cred.disable" : "cred.enable"), async () => {
        try { await api.saveCredential(modelDetailId, c.id, { enabled: !c.enabled }); } catch (e) { showToast(e.message, true); }
        loadCredentials();
      }, "link-btn--muted"),
      linkBtn("×", () => kbOpenModal({
        title: L("cred.deleteTitle"), submit: L("common.delete"), danger: true,
        message: L("cred.deleteConfirm", { name: c.label }),
        action: async () => { await api.deleteCredential(modelDetailId, c.id); await loadCredentials(); },
      }), "link-btn--danger"));
    wrap.lastChild.title = L("common.delete");
    actions.appendChild(wrap);
  }
  tr.append(order, name, url, key, status, actions);
  return tr;
}

async function moveCredential(index, delta) {
  const ids = credList.filter(c => !c.env).map(c => c.id);
  const to = index + delta;
  if (to < 0 || to >= ids.length) return;
  [ids[index], ids[to]] = [ids[to], ids[index]];
  try { credList = (await api.orderCredentials(modelDetailId, ids)) || credList; } catch (e) { showToast(e.message, true); }
  renderCredentials();
}

function openCredentialForm(c) {
  credEditing = c ? c.id : "new";
  cel2.title.textContent = L(c ? "cred.editTitle" : "cred.addTitle");
  cel2.label.value = c ? c.label : "";
  cel2.url.value = c ? c.baseUrl || "" : "";
  const official = (credList.find(x => x.defaultBaseUrl) || {}).defaultBaseUrl;
  cel2.url.placeholder = credProviderKey === "qoder" ? L("cred.fUrlPhQoder")
    : official ? L("cred.fUrlPhDefault", { url: official }) : L("cred.fUrlPh");
  cel2.key.value = "";
  cel2.key.placeholder = c ? L("cred.keepKey", { hint: c.keyHint }) : "";
  cel2.key.required = !c;
  cel2.bearer.checked = c ? c.bearer : true;
  cel2.bearerField.hidden = credProviderKey !== "claude"; // the others' header is fixed by their API
  cel2.error.hidden = true;
  cel2.modal.hidden = false;
  cel2.label.focus();
}

function closeCredentialForm() {
  credEditing = null;
  cel2.modal.hidden = true;
  cel2.key.value = ""; // never keep a typed key around in the page
}

cel2.add.addEventListener("click", () => openCredentialForm(null));
cel2.cancel.addEventListener("click", closeCredentialForm);
cel2.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", closeCredentialForm));

document.addEventListener("keydown", e => {
  if (e.key !== "Escape") return;
  if (!cel2.modal.hidden) closeCredentialForm();
  else if (!mpl.modal.hidden) closeModelPick();
});

// Import the keys this server already has — the CLI's own config (where a switcher like cc-switch keeps them) and
// the environment. Keys already in the pool are left alone, so pressing it twice changes nothing.
cel2.importBtn.addEventListener("click", async () => {
  const id = modelDetailId;
  if (!id) return;
  cel2.importBtn.disabled = true;
  try {
    const res = await api.importCredentials(id);
    const imported = (res && res.data && res.data.imported) || 0;
    const found = (res && res.data && res.data.found) || 0;
    const kept = (res && res.data && res.data.kept) || 0;
    const deleted = (res && res.data && res.data.deleted) || 0;
    const sources = (res && res.data && res.data.sources) || [];
    // What it found, and what happened to it: new, already in the pool, or deleted earlier (not added back).
    showToast(imported ? L("cred.imported", { n: imported })
      : deleted ? L("cred.importDeleted", { n: found, d: deleted })
      : kept ? L("cred.importAllKnown", { n: kept })
      : sources.length ? L("cred.importNoneWhere", { where: sources.join("、") })
      : L("cred.importNone"), !imported && !kept && !deleted);
    // Check what came in, so the row says right away whether it works.
    const fresh = (res && res.data && res.data.credentials) || [];
    for (const c of fresh) {
      if (!c.env && c.source === "machine" && c.status === "unknown") {
        await api.checkCredential(id, c.id);
      }
    }
    if (modelDetailId === id) await loadCredentials();
  } catch (err) {
    showToast(L("cred.importFailed", { reason: err.message }), true);
  } finally {
    cel2.importBtn.disabled = false;
  }
});
cel2.form.addEventListener("submit", async e => {
  e.preventDefault();
  const body = { label: cel2.label.value.trim(), baseUrl: cel2.url.value.trim(), apiKey: cel2.key.value.trim(),
    bearer: cel2.bearer.checked };
  cel2.error.hidden = true;
  try {
    await api.saveCredential(modelDetailId, credEditing === "new" ? null : credEditing, body);
    closeCredentialForm();
    await loadCredentials();
    // The new/changed key is checked in the background: show its result shortly.
    setTimeout(loadCredentials, 4000);
  } catch (err) {
    cel2.error.textContent = err.message;
    cel2.error.hidden = false;
  }
});
mel.tabs.addEventListener("click", e => {
  const b = e.target.closest(".model-tab");
  if (b) setModelTab(b.dataset.tab);
});
mel.statusTabs?.addEventListener("click", e => {
  const b = e.target.closest("[data-ms]");
  if (!b) return;
  modelStatusView = b.dataset.ms;
  if (modelDetailId) loadModelDetail(modelDetailId);
});
mel.refreshBtn.addEventListener("click", async () => {
  const id = modelDetailId;
  if (!id) return;
  mel.refreshBtn.disabled = true;
  mel.refreshBtn.textContent = L("models.refreshing");
  try { await api.refreshProviderModels(id); } catch (e) { /* surfaced via modelsError */ }
  mel.refreshBtn.disabled = false;
  mel.refreshBtn.textContent = L("models.refresh");
  loadModelDetail(id);
});
mel.back.addEventListener("click", () => { showModelList(); loadModels(); });
