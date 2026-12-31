// SuperAgent UI — Supported models (admin, Models → Models): the company's model list. The admin adds models from those
// the keys can run now; each can be switched off or removed, and one that stops running shows so. Each has a tier and a
// price. Tasks are matched by difficulty to a tier (easy basic, medium standard, hard
// advanced) and run on the cheapest model there; a failed task moves up a tier. Tiers come from price, and the admin
// can set one by hand; prices too (a relay bills its own), and a model can be kept out of tasks.
// Classic script sharing one global scope.
"use strict";

Object.assign(api, {
  mpOverview: () => fetch("/api/v1/admin/model-prices").then(kbJson),
  mpPriceChanges: () => fetch("/api/v1/admin/model-prices/changes").then(kbJson).catch(() => []),
  mpCapabilities: () => fetch("/api/v1/admin/model-prices/capability").then(kbJson),
  mpCapabilityResults: () => fetch("/api/v1/admin/model-prices/capability/results").then(kbJson),
  mpExperiment: () => fetch("/api/v1/observability/experiment").then(kbJson).catch(() => null),
  mpCapabilityTags: () => fetch("/api/v1/admin/model-prices/capabilities").then(kbJson),
  mpSetCapability: (model, body) => fetch("/api/v1/admin/model-prices/capability?model=" + encodeURIComponent(model), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  mpRemoveCapability: model => fetch("/api/v1/admin/model-prices/capability?model=" + encodeURIComponent(model), {
    method: "DELETE",
  }).then(kbJson),
  mpCapabilityProposals: () => fetch("/api/v1/admin/model-prices/capability/proposals").then(kbJson),
  mpGenerateProposals: () => fetch("/api/v1/admin/model-prices/capability/proposals/generate", { method: "POST" }).then(kbJson),
  mpApproveProposal: id => fetch("/api/v1/admin/model-prices/capability/proposals/" + encodeURIComponent(id) + "/approve", { method: "POST" }).then(kbJson),
  mpRejectProposal: id => fetch("/api/v1/admin/model-prices/capability/proposals/" + encodeURIComponent(id) + "/reject", { method: "POST" }).then(kbJson),
  mpWeights: () => fetch("/api/v1/admin/model-prices/capability/weights").then(kbJson),
  mpSaveWeights: abilityWeight => fetch("/api/v1/admin/model-prices/capability/weights", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ abilityWeight }),
  }).then(kbJson),
  mpRefresh: () => kbPost("/api/v1/admin/model-prices/refresh", {}),
  mpDiscover: () => kbPost("/api/v1/admin/model-prices/discover", {}),
  mpSetPrice: (model, price) => fetch("/api/v1/admin/model-prices/price?model=" + encodeURIComponent(model), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(price),
  }).then(kbJson),
  mpSetForTasks: (model, forTasks) => fetch("/api/v1/admin/model-prices/tasks?model=" + encodeURIComponent(model), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ forTasks }),
  }).then(kbJson),
  mpAdd: (model, tier) => kbPost("/api/v1/admin/model-prices/models?model=" + encodeURIComponent(model), { tier }),
  mpBulk: (action, models) => kbPost("/api/v1/admin/model-prices/bulk", { action, models }),
  mpRemove: model => fetch("/api/v1/admin/model-prices/models?model=" + encodeURIComponent(model), { method: "DELETE" }).then(kbJson),
  mpSetEnabled: (model, enabled) => fetch("/api/v1/admin/model-prices/enabled?model=" + encodeURIComponent(model), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ enabled }),
  }).then(kbJson),
  mpSetCli: (model, cli) => fetch("/api/v1/admin/model-prices/cli?model=" + encodeURIComponent(model), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ cli }),
  }).then(kbJson),
  mpSetRecommended: (model, recommended) => fetch("/api/v1/admin/model-prices/recommended?model=" + encodeURIComponent(model), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ recommended }),
  }).then(kbJson),
  mpSetTier: (model, tier) => fetch("/api/v1/admin/model-prices/tier?model=" + encodeURIComponent(model), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ tier }),
  }).then(kbJson),
});

const mtEl = {
  panel: document.getElementById("mtPanel"),
  status: document.getElementById("mtStatus"),
  summary: document.getElementById("mtSummary"),
  refresh: document.getElementById("mtRefresh"),
  cliWarning: document.getElementById("mpCliWarning"),
  add: document.getElementById("mtAdd"),
  selectAll: document.getElementById("mtSelectAll"),
  bulk: document.getElementById("mtBulk"),
  bulkCount: document.getElementById("mtBulkCount"),
  rows: document.getElementById("mtRows"),
  empty: document.getElementById("mtEmpty"),
};
const MP_TIERS = ["basic", "standard", "advanced"];
let mpCliNames = null; // CLI key → its name, from the provider catalogue
const mpSelected = new Set(); // model ids ticked for a bulk change

function mpSyncBulk() {
  if (!mtEl.bulk || !mtEl.bulkCount) return; // an older page without the bulk bar: nothing to sync
  const n = mpSelected.size;
  mtEl.bulk.hidden = n === 0;
  mtEl.bulkCount.textContent = L("mp.selectedCount", { n });
  const all = (mpView && mpView.models) || [];
  mtEl.selectAll.checked = all.length > 0 && all.every(m => mpSelected.has(m.id));
  mtEl.selectAll.indeterminate = n > 0 && !mtEl.selectAll.checked;
}

async function mpLoad() {
  if (!mpCliNames) {
    try {
      const res = await api.providerCatalog();
      mpCliNames = Object.fromEntries(((res && res.data) || []).map(e => [e.key, e.name]));
    } catch (e) { mpCliNames = {}; }
  }
  // The available models are recorded from the API keys; the page only reads the company's model list.
  try { mpRender(await api.mpOverview()); } catch (e) { showToast(e.message, true); }
  mpLoadPriceChanges();
}

/**
 * The company's capability profiles: a model rated below 0.5 at a kind of work is taken out of that kind's pool; a
 * model without a profile is unknown, not excluded. Scores are typed compactly ("coding=0.8, chinese=0.7").
 * The page is static markup (index.html): this fills the fields, the two tables and the proposal section.
 */
async function mpRenderCapabilities() {
  const host = document.getElementById("msCapHost");
  if (!host) return;
  if (!mpView) {
    try { mpView = await api.mpOverview(); } catch (e) { mpView = { models: [] }; }
  }
  let rows = [];
  let tags = { tags: [] };
  try {
    rows = (await api.mpCapabilities()) || [];
    tags = (await api.mpCapabilityTags()) || { tags: [] };
  } catch (e) { return; }

  const weight = document.getElementById("mpCapWeight");
  try {
    const saved = await api.mpWeights();
    weight.value = saved && saved.abilityWeight != null ? saved.abilityWeight : 0.6;
  } catch (e) {
    weight.value = 0.6;
  }
  document.getElementById("mpCapModels").replaceChildren(...((mpView && mpView.models) || []).map(m => {
    const o = document.createElement("option");
    o.value = m.id;
    return o;
  }));
  document.getElementById("mpCapScores").placeholder = L("mp.capScores", { tags: (tags.tags || []).join(" / ") });
  document.getElementById("mpCapContext").placeholder = "—";
  document.getElementById("mpCapNote").placeholder = L("common.optional");

  document.getElementById("mpCapRows").replaceChildren(...rows.map(c => {
    const tr = document.createElement("tr");
    const del = document.createElement("button");
    del.type = "button";
    del.className = "link-btn link-btn--danger";
    del.textContent = L("mp.capRemove");
    del.addEventListener("click", () => mpRemoveCapability(c.model));
    [c.model,
      Object.entries(c.scores || {}).map(([k, v]) => k + "=" + v).join(", "),
      (c.modalities || []).join(", "),
      c.maxContextTokens == null ? "—" : Number(c.maxContextTokens).toLocaleString(),
      c.source || "—",
      Math.round((c.confidence == null ? 1 : c.confidence) * 100) + "%",
      c.reviewDue ? (c.overdue ? L("mp.capOverdue") + " · " : "") + formatDateTime(c.reviewDue) : "—",
      String(c.version || 1)].forEach(v => {
      const td = document.createElement("td");
      td.textContent = v;
      tr.append(td);
    });
    const act = document.createElement("td");
    act.className = "ctable__actions";
    act.append(del);
    tr.append(act);
    return tr;
  }));
  document.getElementById("mpCapTableWrap").hidden = rows.length === 0;
  document.getElementById("mpCapEmpty").hidden = rows.length > 0;

  let pending = [];
  try { pending = (await api.mpCapabilityProposals()) || []; } catch (e) { pending = []; }
  document.getElementById("mpCapProposalsTitle").textContent = L("mp.capProposals", { n: pending.length });
  document.getElementById("mpCapProposalRows").replaceChildren(...pending.map(p => {
    const tr = document.createElement("tr");
    const sample = p.runs > 0
      ? L("mp.capSampleText", {
          ok: p.success || 0,
          rework: p.rework || 0,
          human: p.human || 0,
          accept: p.userAccept || 0,
          edit: p.userEdit || 0,
        })
      : "—";
    [p.model, p.tag + " → " + p.score, String(p.runs), sample].forEach(v => {
      const td = document.createElement("td");
      td.textContent = v;
      tr.append(td);
    });
    const decide = document.createElement("td");
    decide.className = "ctable__actions";
    const yes = document.createElement("button");
    yes.type = "button";
    yes.className = "link-btn";
    yes.textContent = L("mp.capApprove");
    yes.addEventListener("click", async () => {
      try { await api.mpApproveProposal(p.id); await mpRenderCapabilities(); } catch (e) { showToast(e.message, true); }
    });
    const no = document.createElement("button");
    no.type = "button";
    no.className = "link-btn";
    no.textContent = L("mp.capReject");
    no.addEventListener("click", async () => {
      try { await api.mpRejectProposal(p.id); await mpRenderCapabilities(); } catch (e) { showToast(e.message, true); }
    });
    decide.append(yes, no);
    tr.append(decide);
    return tr;
  }));
  document.getElementById("mpCapProposalWrap").hidden = pending.length === 0;
  document.getElementById("mpCapProposalEmpty").hidden = pending.length > 0;
  await mpRenderCapabilityResults(pending);
}

/** Last 30 days of task outcomes per model and work type, the running experiment, and pending proposals. */
async function mpRenderCapabilityResults(pending) {
  const rowsEl = document.getElementById("mpCapResultRows");
  if (!rowsEl) return;
  let results = [];
  let experiment = null;
  try {
    results = (await api.mpCapabilityResults()) || [];
    experiment = await api.mpExperiment();
  } catch (e) {
    results = results || [];
  }
  const running = experiment && experiment.enabled && experiment.modelA && experiment.modelB;
  const exp = document.getElementById("mpCapExperiment");
  exp.hidden = !running;
  if (running) {
    exp.textContent = L("mp.capExperimentRunning", {
      key: experiment.key,
      a: experiment.modelA,
      b: experiment.modelB,
      share: Math.round((experiment.shareB == null ? 0.5 : experiment.shareB) * 100),
    });
  }
  const proposalBy = new Map((pending || []).map(p => [p.model + "\u0000" + p.tag, p]));
  rowsEl.replaceChildren(...results.map(r => {
    const tr = document.createElement("tr");
    const p = proposalBy.get(r.model + "\u0000" + r.flow);
    const role = !running ? "" : r.model === experiment.modelA ? "A" : r.model === experiment.modelB ? "B" : "";
    [r.model,
      r.flow,
      String(r.done) + " / " + String(r.tasks),
      Math.round((r.successRate || 0) * 100) + "%",
      r.done > 0 ? mpPrice(r.perSuccessUsd) : "—",
      role || "—",
      p ? L("mp.capPendingValue", { score: p.score }) : "—"].forEach(v => {
      const td = document.createElement("td");
      td.textContent = v;
      tr.append(td);
    });
    return tr;
  }));
  document.getElementById("mpCapResultWrap").hidden = results.length === 0;
  document.getElementById("mpCapResultEmpty").hidden = results.length > 0;
}

(function wireCapabilityForm() {
  const weightSave = document.getElementById("mpCapWeightSave");
  if (!weightSave) return;
  weightSave.addEventListener("click", async () => {
    try {
      await api.mpSaveWeights(Number(document.getElementById("mpCapWeight").value || 0.6));
      showToast(L("common.saved"));
      await mpRenderCapabilities();
    } catch (e) {
      showToast(e.message, true);
    }
  });
  document.getElementById("mpCapSave").addEventListener("click", mpSaveCapability);
  document.getElementById("mpCapGenerate").addEventListener("click", async () => {
    try { await api.mpGenerateProposals(); await mpRenderCapabilities(); } catch (e) { showToast(e.message, true); }
  });
})();

/** "coding=0.8, chinese=0.7" → {coding:0.8, chinese:0.7}; a bad pair or value is refused here and on the server. */
function mpParseScores(text) {
  const out = {};
  text.split(",").map(s => s.trim()).filter(Boolean).forEach(pair => {
    const i = pair.indexOf("=");
    if (i <= 0) throw new Error(L("mp.capBadScores", { pair }));
    const value = Number(pair.slice(i + 1).trim());
    if (Number.isNaN(value) || value < 0 || value > 1) throw new Error(L("mp.capBadScores", { pair }));
    out[pair.slice(0, i).trim()] = value;
  });
  return out;
}

async function mpSaveCapability() {
  try {
    const model = document.getElementById("mpCapModel").value.trim();
    if (!model) throw new Error(L("mp.capModel"));
    const context = Number(document.getElementById("mpCapContext").value || 0);
    await api.mpSetCapability(model, {
      scores: mpParseScores(document.getElementById("mpCapScores").value),
      modalities: ["text"],
      maxContextTokens: context > 0 ? context : null,
      note: document.getElementById("mpCapNote").value.trim(),
    });
    showToast(L("common.saved"));
    await mpRenderCapabilities();
  } catch (e) {
    showToast(e.message, true);
  }
}

async function mpRemoveCapability(model) {
  try {
    await api.mpRemoveCapability(model);
    await mpRenderCapabilities();
  } catch (e) {
    showToast(e.message, true);
  }
}

/** What the vendors changed since the last reading: a rise of 10% or more was also announced as an alert. */
async function mpLoadPriceChanges() {
  const box = document.getElementById("mtPriceChanges");
  if (!box) return;
  try {
    const rows = (await api.mpPriceChanges()) || [];
    box.hidden = rows.length === 0;
    if (!rows.length) return;
    const head = document.createElement("tr");
    [L("mp.changeModel"), L("mp.changeBefore"), L("mp.changeAfter"), L("mp.changeShare")].forEach(text => {
      const th = document.createElement("th");
      th.textContent = text;
      head.append(th);
    });
    const body = rows.map(r => {
      const tr = document.createElement("tr");
      [r.model, mpPair(r.beforeInput, r.beforeOutput), mpPair(r.afterInput, r.afterOutput),
        (r.change > 0 ? "+" : "") + Math.round(r.change * 100) + "%"].forEach(text => {
        const td = document.createElement("td");
        td.textContent = text;
        tr.append(td);
      });
      return tr;
    });
    const table = document.createElement("table");
    const thead = document.createElement("thead");
    thead.append(head);
    const tbody = document.createElement("tbody");
    tbody.append(...body);
    table.append(thead, tbody);
    box.replaceChildren(table);
  } catch (e) {
    box.hidden = true;
  }
}

// Two decimals; a price that would round to nothing still shows it isn't free.
const mpPrice = v => v == null ? "—" : Number(v) > 0 && Number(v) < 0.005 ? "<$0.01" : "$" + Number(v).toFixed(2);
const mpPair = (a, b) => a == null && b == null ? "—" : mpPrice(a) + " / " + mpPrice(b);
const mpTierName = t => L("mp.tier." + (MP_TIERS.includes(t) ? t : "standard"));

let mpView = null; // the last overview, so the dialog can read the model it edits

function mpRender(view) {
  mpView = view;
  mtEl.status.textContent = view.pricesError ? L("mp.pricesError", { msg: view.pricesError })
    : view.pricesReadAt ? L("mp.pricesRead", { when: formatDateTime(view.pricesReadAt) }) : L("mp.pricesBuiltIn");
  mtEl.status.classList.toggle("mt-none", !!view.pricesError);
  mtEl.empty.hidden = view.models.length > 0;
  mtEl.empty.textContent = L((view.addable || []).length ? "mp.emptyList" : "mp.noModels");
  const inUse = view.models.filter(m => m.enabled && m.available);
  const count = t => inUse.filter(m => m.tier === t).length;
  mtEl.summary.hidden = view.models.length === 0;
  const tiers = L("mp.summaryList", { total: view.models.length, basic: count("basic"),
    standard: count("standard"), advanced: count("advanced") });
  mtEl.summary.textContent = inUse.length === view.models.length ? tiers
    : tiers + " · " + L("mp.summaryUsable", { used: inUse.length, total: view.models.length });
  mtEl.add.title = (view.addable || []).length ? "" : L("mp.nothingToAdd");
  const def = systemSettings.agentDefaultModel; // loaded with the app (settings.js)
  const missing = (view.models || []).filter(m => m.available && !m.cliInstalled);
  const missingNames = [...new Set(missing.map(m => (mpCliNames && mpCliNames[m.cli]) || m.cli))];
  mtEl.cliWarning.hidden = missingNames.length === 0;
  mtEl.cliWarning.textContent = missingNames.length ? L("mp.cliWarning", { names: missingNames.join("、") }) : "";
  mtEl.rows.replaceChildren(...view.models.map(m => mpRow(m, def)));
  const ids = new Set(view.models.map(m => m.id));
  [...mpSelected].forEach(id => { if (!ids.has(id)) mpSelected.delete(id); });
  mpSyncBulk();
}

function mpCell(text, className) {
  const td = document.createElement("td");
  if (className) td.className = className;
  td.textContent = text;
  return td;
}

const mpTierKey = t => MP_TIERS.includes(t) ? t : "standard";

/** The tier as a coloured chip; "auto" when it follows the price rather than a hand-set choice. */
function mpTierChip(m) {
  const chip = document.createElement("span");
  chip.className = "mt-chip mt-chip--" + mpTierKey(m.tier);
  chip.textContent = mpTierName(m.tier);
  if (!m.tierManual) {
    const auto = document.createElement("small");
    auto.textContent = L("mp.autoTag");
    chip.appendChild(auto);
  }
  chip.title = L(m.tierManual ? "mp.tierManualHint" : "mp.tierAutoHint");
  return chip;
}

/** Which CLI runs it, each in its own colour. */
function mpCliChip(cli) {
  const chip = document.createElement("span");
  chip.className = "mt-cli mt-cli--" + String(cli || "other").replace(/[^a-z0-9]/gi, "").toLowerCase();
  chip.textContent = (mpCliNames && mpCliNames[cli]) || cli || "—";
  return chip;
}

function mpRow(m, def) {
  const tr = document.createElement("tr");
  tr.classList.toggle("is-off", !m.enabled || !m.available);
  const pick = document.createElement("td");
  pick.className = "mt-select";
  const cb = document.createElement("input");
  cb.type = "checkbox";
  cb.checked = mpSelected.has(m.id);
  cb.setAttribute("aria-label", m.id);
  cb.addEventListener("change", () => {
    if (cb.checked) mpSelected.add(m.id); else mpSelected.delete(m.id);
    mpSyncBulk();
  });
  pick.appendChild(cb);
  const name = document.createElement("td");
  const id = document.createElement("span");
  id.className = "mt-model";
  id.textContent = m.id;
  name.appendChild(id);
  if (m.recommended) {
    const tag = document.createElement("span");
    tag.className = "mt-rec";
    tag.textContent = L("mp.recommended");
    name.appendChild(tag);
  }
  if (m.keys && m.keys.length) {
    const keys = document.createElement("button");
    keys.type = "button";
    keys.className = "mt-keys";
    keys.textContent = L("mp.keysCount", { n: m.keys.length });
    keys.title = m.keys.join("、");
    keys.addEventListener("click", () => openPriceDetail(m));
    name.appendChild(keys);
  }
  id.style.cursor = "pointer";
  id.addEventListener("click", () => openPriceDetail(m));
  if (m.id === def) {
    const tag = document.createElement("span");
    tag.className = "mt-use";
    tag.textContent = L("mp.default");
    name.appendChild(tag);
  }
  const cli = document.createElement("td");
  const cliSelect = document.createElement("select");
  cliSelect.className = "mt-cli-select";
  cliSelect.setAttribute("aria-label", L("mp.colCli"));
  const cliName = k => (mpCliNames && mpCliNames[k]) || k;
  const cliOptions = [...(m.cliOptions || [])];
  if (m.cli && !cliOptions.includes(m.cli)) cliOptions.push(m.cli); // the current one, even when it isn't installed
  cliOptions.sort((a, b) => cliName(a).localeCompare(cliName(b)));
  cliOptions.forEach(k => cliSelect.add(new Option(cliName(k), k)));
  cliSelect.value = m.cli;
  cliSelect.addEventListener("change", async () => {
    try {
      mpRender(await api.mpSetCli(m.id, cliSelect.value));
      showToast(L("mp.cliSaved"), false);
    } catch (e) {
      cliSelect.value = m.cli;
      showToast(e.message, true);
    }
  });
  cli.appendChild(cliSelect);
  if (!m.cliInstalled) {
    const tag = document.createElement("span");
    tag.className = "mt-cli-missing";
    tag.textContent = L("mp.cliMissing");
    cli.appendChild(tag);
  }
  if (m.cliManual) {
    const tag = document.createElement("span");
    tag.className = "mt-cli-manual";
    tag.textContent = L("mp.cliManual");
    cli.appendChild(tag);
  }
  const tier = document.createElement("td");
  tier.appendChild(mpTierChip(m));
  const price = mpCell(m.input == null ? L("mp.noPrice") : mpPair(m.input, m.output), "num mt-price" + (m.input == null ? " mt-none" : ""));
  if (m.manual) {
    const tag = document.createElement("span");
    tag.className = "mt-manual";
    tag.textContent = L("mp.manual");
    price.prepend(tag);
  }
  const tasks = document.createElement("td");
  tasks.appendChild(mpSwitch(m.forTasks, L("mp.colTasks"), L(m.forTasks ? "mp.tasksOn" : "mp.tasksOff"),
    on => api.mpSetForTasks(m.id, on)));
  const state = document.createElement("td");
  state.className = "mt-state-cell";
  state.appendChild(mpSwitch(m.enabled, L("mp.colState"), L(m.enabled ? "mp.state_on" : "mp.state_off"),
    on => api.mpSetEnabled(m.id, on)));
  if (!m.available) { // on the list, but it doesn't run now: skipped until it does
    const down = document.createElement("span");
    down.className = "mt-state mt-state--down";
    down.textContent = L("mp.state_down");
    down.title = L("mp.stateDownHint");
    state.appendChild(down);
  }
  const act = document.createElement("td");
  act.className = "ctable__actions-col mt-actions";
  const link = (label, fn, cls) => {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "link-btn" + (cls ? " " + cls : "");
    b.textContent = L(label);
    b.addEventListener("click", fn);
    act.appendChild(b);
  };
  link("mp.edit", () => mpOpenEdit(m));
  if (!m.recommended) {
    link("mp.recommend", async () => {
      try { mpRender(await api.mpSetRecommended(m.id, true)); showToast(L("mp.recommendSaved"), false); }
      catch (e) { showToast(e.message, true); }
    });
  } else if (m.recommendedManual) {
    link("mp.recommendAuto", async () => {
      try { mpRender(await api.mpSetRecommended(m.id, false)); showToast(L("mp.recommendSaved"), false); }
      catch (e) { showToast(e.message, true); }
    });
  }
  link("mp.remove", async () => {
    if (!(await uiConfirm({
      title: L("mp.removeTitle"),
      label: L("mp.modelLabel"),
      name: m.id,
      note: L("mp.removeBody"),
      confirmText: L("common.delete"),
    }))) return;
    try { mpRender(await api.mpRemove(m.id)); } catch (e) { showToast(e.message, true); }
  }, "link-btn--danger");
  tr.append(pick, name, cli, tier, price, tasks, state, act);
  tr.classList.add("is-clickable");
  tr.addEventListener("click", e => {
    if (e.target.closest("button, select, input, a, label, .mt-select")) return;
    openPriceDetail(m);
  });
  return tr;
}

/** A blue / grey switch that saves at once (the connectors' look). */
function mpSwitch(on, label, word, save) {
  const sw = document.createElement("label");
  sw.className = "conn-switch";
  const box = document.createElement("input");
  box.type = "checkbox";
  box.setAttribute("role", "switch");
  box.setAttribute("aria-label", label);
  box.checked = box.defaultChecked = on;
  box.addEventListener("change", async () => {
    try { mpRender(await save(box.checked)); }
    catch (e) { box.checked = !box.checked; showToast(e.message, true); }
  });
  const text = document.createElement("span");
  text.textContent = word;
  sw.append(box, text);
  return sw;
}

// ---------- the edit dialog: tier, prices and whether tasks may use it ----------

const mpEl = {
  modal: document.getElementById("mpModal"),
  form: document.getElementById("mpForm"),
  title: document.getElementById("mpModalTitle"),
  sub: document.getElementById("mpModalSub"),
  tier: document.getElementById("mpTier"),
  prices: ["mpInput", "mpOutput", "mpCacheRead", "mpCacheWrite"].map(id => document.getElementById(id)),
  reset: document.getElementById("mpReset"),
  error: document.getElementById("mpError"),
};
let mpEdit = null;

function mpOpenEdit(m) {
  mpEdit = m;
  mpEl.title.textContent = m.id;
  mpEl.sub.replaceChildren(mpCliChip(m.cli), document.createTextNode(" " + (m.manual ? L("mp.manual")
    : (m.source || "—") + (m.released ? " · " + m.released : ""))));
  mpEl.tier.replaceChildren(new Option(L("mp.tierAuto", { tier: mpTierName(m.autoTier) }), ""),
    ...MP_TIERS.map(t => new Option(mpTierName(t), t)));
  mpEl.tier.value = m.tierManual ? m.tier : "";
  [m.input, m.output, m.cacheRead, m.cacheWrite].forEach((v, i) => { mpEl.prices[i].value = v == null ? "" : v; });
  mpEl.reset.hidden = !m.manual;
  mpEl.error.hidden = true;
  mpEl.modal.hidden = false;
  mpEl.tier.focus();
}

const mpNum = i => { const x = mpEl.prices[i].value.trim(); return x === "" ? null : Number(x); };
const mpSame = (a, b) => (a == null ? null : Number(a)) === (b == null ? null : Number(b));

mpEl.form.addEventListener("submit", async e => {
  e.preventDefault();
  const m = mpEdit;
  if (!m) return;
  const price = { input: mpNum(0), output: mpNum(1), cacheRead: mpNum(2), cacheWrite: mpNum(3) };
  const priceChanged = !mpSame(price.input, m.input) || !mpSame(price.output, m.output)
    || !mpSame(price.cacheRead, m.cacheRead) || !mpSame(price.cacheWrite, m.cacheWrite);
  if (priceChanged && (price.input == null || price.output == null)) {
    mpEl.error.textContent = L("mp.needBoth");
    mpEl.error.hidden = false;
    return;
  }
  const tier = mpEl.tier.value || null;
  let view = null;
  try {
    if (priceChanged) view = await api.mpSetPrice(m.id, price);
    if (tier !== (m.tierManual ? m.tier : null)) view = await api.mpSetTier(m.id, tier);
  } catch (err) {
    mpEl.error.textContent = err.message;
    mpEl.error.hidden = false;
    mpLoad();
    return;
  }
  mpEl.modal.hidden = true;
  if (view) mpRender(view);
});

mpEl.reset.addEventListener("click", async () => {
  if (!mpEdit) return;
  try { mpRender(await api.mpSetPrice(mpEdit.id, {})); mpEl.modal.hidden = true; }
  catch (e) { mpEl.error.textContent = e.message; mpEl.error.hidden = false; }
});
mpEl.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { mpEl.modal.hidden = true; }));

// ---------- adding a model from those that can run ----------

const mpAddEl = {
  modal: document.getElementById("mpAddModal"),
  form: document.getElementById("mpAddForm"),
  model: document.getElementById("mpAddModel"),
  info: document.getElementById("mpAddInfo"),
  tier: document.getElementById("mpAddTier"),
  error: document.getElementById("mpAddError"),
};
const mpAddable = id => ((mpView && mpView.addable) || []).find(m => m.id === id);

let mpAddChosen = null;

/** A dropdown of every model that can run: the ones not on the list first, those already on it greyed out below. */
function mpAddList() {
  const addable = (mpView && mpView.addable) || [];
  const added = ((mpView && mpView.models) || []).filter(m => m.available);
  const cli = m => (mpCliNames && mpCliNames[m.cli]) || m.cli;
  const opts = addable.map(m => new Option(m.id + " · " + cli(m), m.id));
  if (!addable.length) {
    const none = new Option(L(added.length ? "mp.nothingToAdd" : "mp.noRunnable"), "");
    none.disabled = true;
    opts.push(none);
  }
  if (added.length) {
    const group = document.createElement("optgroup");
    group.label = L("mp.alreadyAdded");
    added.forEach(m => {
      const o = new Option(m.id + " · " + cli(m), m.id);
      o.disabled = true;
      group.appendChild(o);
    });
    opts.push(group);
  }
  mpAddEl.model.replaceChildren(...opts);
  mpAddEl.model.value = mpAddChosen || "";
  document.getElementById("mpAddSubmit").disabled = !mpAddChosen;
}

function mpAddPicked() {
  const m = mpAddable(mpAddChosen);
  document.getElementById("mpAddTierField").hidden = !m;
  mpAddEl.info.replaceChildren();
  if (!m) return;
  mpAddEl.info.append(mpCliChip(m.cli), document.createTextNode(" " + (m.input == null ? L("mp.noPrice")
    : mpPair(m.input, m.output) + " · " + L("mp.colCache") + " " + mpPair(m.cacheRead, m.cacheWrite))));
  mpAddEl.tier.replaceChildren(new Option(L("mp.tierAuto", { tier: mpTierName(m.autoTier) }), ""),
    ...MP_TIERS.map(t => new Option(mpTierName(t), t)));
}

mtEl.add.addEventListener("click", () => {
  // Adding is intentionally instant: use the already-loaded usable-model list. Discovery belongs to the API-key
  // lifecycle, never to opening this picker (which must not probe a Key or wait on a remote /models endpoint).
  const list = (mpView && mpView.addable) || [];
  mpAddChosen = list.length ? list[0].id : null;
  mpAddEl.error.hidden = true;
  mpAddEl.tier.replaceChildren();
  mpAddList();
  mpAddPicked();
  mpAddEl.modal.hidden = false;
});
mpAddEl.model.addEventListener("change", () => { mpAddChosen = mpAddEl.model.value || null; mpAddPicked(); });
mpAddEl.form.addEventListener("submit", async e => {
  e.preventDefault();
  try {
    if (!mpAddChosen) return;
    mpRender(await api.mpAdd(mpAddChosen, mpAddEl.tier.value || null));
    mpAddEl.modal.hidden = true;
  } catch (err) {
    mpAddEl.error.textContent = err.message;
    mpAddEl.error.hidden = false;
  }
});
mpAddEl.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { mpAddEl.modal.hidden = true; }));


/** The models the shared keys can reach, each with the CLI that should run it. */

const mpd = {
  drawer: document.getElementById("mpDetailDrawer"),
  title: document.getElementById("mpDetailTitle"),
  facts: document.getElementById("mpFacts"),
  keysMeta: document.getElementById("mpKeysMeta"),
  keys: document.getElementById("mpDetailKeys"),
  cli: document.getElementById("mpDetailCli"),
};
let mpDetail = null;

function openPriceDetail(m) {
  if (currentView === "model-prices") setDetailHash("model-prices", m.id);
  mpDetail = m;
  mpd.drawer.hidden = false;
  mpd.title.textContent = m.id;
  renderModelDetail();
}
function closeModelDetail() {
  mpd.drawer.hidden = true;
  mpDetail = null;
  if (currentView === "model-prices") setDetailHash("model-prices", null);
}

/** Opens one by id after a refresh: the overview the page just read has it. */
function openPriceDetailById(id) {
  const m = ((mpView && mpView.models) || []).find(x => x.id === id);
  if (m) openPriceDetail(m);
}
function renderModelDetail() {
  const m = mpDetail;
  if (!m) return;
  const cliName = k => (mpCliNames && mpCliNames[k]) || k || "—";
  mpd.facts.replaceChildren();
  const facts = [
    [L("mp.colTier"), mpTierName(m.tier) + (m.tierManual ? " · " + L("mp.manual") : " · " + L("mp.autoTag"))],
    [L("mp.colPrice"), mpPair(m.input, m.output)],
    [L("mp.colCache"), mpPair(m.cacheRead, m.cacheWrite)],
    [L("mp.colSource"), (m.source || "—") + (m.released ? " · " + m.released : "")],
    [L("mp.colState"), L(m.available ? "mp.detailReady" : "mp.detailUnavailable")],
  ];
  facts.forEach(([key, value]) => {
    const dt = document.createElement("dt");
    dt.textContent = key;
    const dd = document.createElement("dd");
    dd.textContent = value;
    mpd.facts.append(dt, dd);
  });
  mpd.keysMeta.textContent = L("mp.keysTitle", { n: (m.keys || []).length });
  mpd.keys.replaceChildren(...(m.keys || []).map(k => {
    const li = document.createElement("li");
    li.textContent = k;
    return li;
  }));
  const cliOptions = [...(m.cliOptions || [])];
  if (m.cli && !cliOptions.includes(m.cli)) cliOptions.push(m.cli);
  const sel = document.createElement("select");
  sel.className = "mt-cli-select";
  cliOptions.sort((a, b) => cliName(a).localeCompare(cliName(b)));
  cliOptions.forEach(k => sel.add(new Option(cliName(k), k)));
  sel.value = m.cli;
  sel.addEventListener("change", async () => {
    try {
      const view = await api.mpSetCli(m.id, sel.value);
      mpRender(view);
      mpDetail = (view.models || []).find(x => x.id === m.id) || m;
      renderModelDetail();
      showToast(L("mp.cliSaved"), false);
    } catch (e) {
      sel.value = m.cli;
      showToast(e.message, true);
    }
  });
  mpd.cli.replaceChildren(sel);
  // No edit or remove here: the row's own actions do that; this is the model's detail.
}
mpd.drawer.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", closeModelDetail));

mtEl.refresh.addEventListener("click", async () => {
  mtEl.refresh.disabled = true;
  mtEl.refresh.classList.add("is-loading");
  try {
    mpRender(await api.mpRefresh());
    showToast(L("mp.refreshed"), false);
  } catch (e) {
    showToast(e.message, true);
  } finally {
    mtEl.refresh.classList.remove("is-loading");
    mtEl.refresh.disabled = false;
  }
});

if (mtEl.selectAll) mtEl.selectAll.addEventListener("change", () => {
  const all = mtEl.selectAll.checked;
  ((mpView && mpView.models) || []).forEach(m => {
    if (all) mpSelected.add(m.id); else mpSelected.delete(m.id);
  });
  mpRender(mpView);
});

if (mtEl.bulk) mtEl.bulk.addEventListener("click", async e => {
  const b = e.target.closest("[data-bulk]");
  if (!b || !mpSelected.size) return;
  const action = b.dataset.bulk;
  const n = mpSelected.size;
  const dialog = {
    enable: { tone: "warn", title: "mp.bulkEnableTitle", body: "mp.bulkEnableBody", ok: "mp.bulkEnable" },
    disable: { tone: "warn", title: "mp.bulkDisableTitle", body: "mp.bulkDisableBody", ok: "mp.bulkDisable" },
    "tasks-on": { tone: "warn", title: "mp.bulkTasksOnTitle", body: "mp.bulkTasksOnBody", ok: "mp.bulkTasksOn" },
    "tasks-off": { tone: "warn", title: "mp.bulkTasksOffTitle", body: "mp.bulkTasksOffBody", ok: "mp.bulkTasksOff" },
    remove: { tone: "danger", title: "mp.bulkDeleteTitle", body: "mp.bulkDeleteBody", ok: "mp.bulkDelete" },
  }[action];
  if (!dialog) return;
  if (!(await uiConfirm({
    tone: dialog.tone,
    title: L(dialog.title, { n }),
    note: L(dialog.body, { n }),
    confirmText: L(dialog.ok),
  }))) return;
  b.disabled = true;
  try {
    const view = await api.mpBulk(action, [...mpSelected]);
    mpSelected.clear(); // before drawing: the rows must not come back ticked
    mpRender(view);
    showToast(L("mp.bulkDone", { n }), false);
  } catch (err) {
    showToast(err.message, true);
  } finally {
    b.disabled = false;
  }
});
