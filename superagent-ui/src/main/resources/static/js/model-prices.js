// SuperAgent UI — Supported models (admin, Models → Models): the company's model list. The admin adds models from those
// the keys can run now; each can be switched off or removed, and one that stops running shows so. Each has a tier and a
// price. Tasks are matched by difficulty to a tier (easy basic, medium standard, hard
// advanced) and run on the cheapest model there; a failed task moves up a tier. Tiers come from price, and the admin
// can set one by hand; prices too (a relay bills its own), and a model can be kept out of tasks.
// Classic script sharing one global scope.
"use strict";

Object.assign(api, {
  mpOverview: () => fetch("/api/v1/admin/model-prices").then(kbJson),
  mpRefresh: () => kbPost("/api/v1/admin/model-prices/refresh", {}),
  mpSetPrice: (model, price) => fetch("/api/v1/admin/model-prices/price?model=" + encodeURIComponent(model), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(price),
  }).then(kbJson),
  mpSetForTasks: (model, forTasks) => fetch("/api/v1/admin/model-prices/tasks?model=" + encodeURIComponent(model), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ forTasks }),
  }).then(kbJson),
  mpAdd: (model, tier) => kbPost("/api/v1/admin/model-prices/models?model=" + encodeURIComponent(model), { tier }),
  mpRemove: model => fetch("/api/v1/admin/model-prices/models?model=" + encodeURIComponent(model), { method: "DELETE" }).then(kbJson),
  mpSetEnabled: (model, enabled) => fetch("/api/v1/admin/model-prices/enabled?model=" + encodeURIComponent(model), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ enabled }),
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
  add: document.getElementById("mtAdd"),
  rows: document.getElementById("mtRows"),
  empty: document.getElementById("mtEmpty"),
};
const MP_TIERS = ["basic", "standard", "advanced"];
let mpCliNames = null; // CLI key → its name, from the provider catalogue

async function mpLoad() {
  if (!mpCliNames) {
    try {
      const res = await api.providerCatalog();
      mpCliNames = Object.fromEntries(((res && res.data) || []).map(e => [e.key, e.name]));
    } catch (e) { mpCliNames = {}; }
  }
  try { mpRender(await api.mpOverview()); } catch (e) { showToast(e.message, true); }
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
  mtEl.summary.textContent = L("mp.summaryList", { total: view.models.length, used: inUse.length,
    basic: count("basic"), standard: count("standard"), advanced: count("advanced") });
  mtEl.add.title = (view.addable || []).length ? "" : L("mp.nothingToAdd");
  const def = systemSettings.agentDefaultModel; // loaded with the app (settings.js)
  mtEl.rows.replaceChildren(...view.models.map(m => mpRow(m, def)));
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
  const name = document.createElement("td");
  const id = document.createElement("span");
  id.className = "mt-model";
  id.textContent = m.id;
  name.appendChild(id);
  if (m.id === def) {
    const tag = document.createElement("span");
    tag.className = "mt-use";
    tag.textContent = L("mp.default");
    name.appendChild(tag);
  }
  const cli = document.createElement("td");
  cli.appendChild(mpCliChip(m.cli));
  const tier = document.createElement("td");
  tier.appendChild(mpTierChip(m));
  const price = mpCell(m.input == null ? L("mp.noPrice") : mpPair(m.input, m.output), "num mt-price" + (m.input == null ? " mt-none" : ""));
  if (m.manual) {
    const tag = document.createElement("span");
    tag.className = "mt-manual";
    tag.textContent = L("mp.manual");
    price.prepend(tag);
  }
  const cache = mpCell(m.input == null ? "—" : mpPair(m.cacheRead, m.cacheWrite), "num mt-price kb-list__meta");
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
  tr.append(name, cli, tier, price, cache, tasks, state, act);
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

mtEl.refresh.addEventListener("click", async () => {
  mtEl.refresh.disabled = true;
  try { mpRender(await api.mpRefresh()); } catch (e) { showToast(e.message, true); }
  finally { mtEl.refresh.disabled = false; }
});
