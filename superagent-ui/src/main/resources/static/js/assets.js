// SuperAgent UI — company asset ledger. Classic script; loaded after knowledge.js.
"use strict";

const AS_KINDS = ["FILE", "AGENT", "MEMORY", "SKILL", "WORK_TYPE", "PROJECT", "GLOSSARY", "KNOWLEDGE_BASE"];
const AS_LAYERS = ["PERSONAL", "PROJECT", "COMPANY"];
let asTab = "PERSONAL";
let asTabChosen = false;
let asPage = 1;
let asAdmin = false;

function asEl(id) { return document.getElementById(id); }

function asFillKinds() {
  const sel = asEl("asKind");
  if (!sel || sel.options.length > 1) return;
  AS_KINDS.forEach(k => {
    const o = document.createElement("option");
    o.value = k;
    o.textContent = L("as.kind." + k);
    sel.appendChild(o);
  });
}

async function asFillProjects() {
  const sel = asEl("asProject");
  if (!sel) return;
  const keep = sel.value;
  const projects = await fetch("/api/v1/projects").then(kbJson).catch(() => []);
  sel.innerHTML = "";
  const all = document.createElement("option");
  all.value = "";
  all.textContent = L("as.any");
  sel.appendChild(all);
  (projects || []).forEach(p => {
    const o = document.createElement("option");
    o.value = p.id;
    o.textContent = p.name || p.id;
    sel.appendChild(o);
  });
  if (keep && [...sel.options].some(o => o.value === keep)) sel.value = keep;
}

function asSummaryLine(summary) {
  let line = L("as.summary", { total: summary.total, orphan: summary.orphan });
  const kinds = summary.byKind || {};
  const layers = summary.byLayer || {};
  const kindBits = AS_KINDS.filter(k => kinds[k]).map(k => L("as.kind." + k) + " " + kinds[k]);
  const layerBits = AS_LAYERS.filter(l => layers[l]).map(l => L("as.layer." + l) + " " + layers[l]);
  if (kindBits.length) line += " · " + kindBits.join(" · ");
  if (layerBits.length) line += " · " + layerBits.join(" · ");
  if (summary.lastError) {
    const trace = String(summary.lastError).startsWith("RECONCILE_FAILED:")
      ? String(summary.lastError).slice("RECONCILE_FAILED:".length) : "";
    line += " · " + (asAdmin && trace ? L("as.reconcileFailedAdmin", { trace }) : L("as.reconcileFailed"));
  }
  return line;
}

function asQuery() {
  const p = new URLSearchParams();
  if (asTab) p.set("layer", asTab);
  const kind = asEl("asKind").value;
  const status = asEl("asStatus").value;
  const projectId = asEl("asProject").value;
  const q = asEl("asQuery").value.trim();
  const owner = asEl("asOwner").value.trim();
  if (kind) p.set("kind", kind);
  if (status) p.set("status", status);
  if (projectId) p.set("projectId", projectId);
  if (q) p.set("q", q);
  if (asAdmin && owner) p.set("owner", owner);
  p.set("page", String(asPage));
  p.set("size", "50");
  return p.toString();
}

async function loadAssets(detailId) {
  asFillKinds();
  asEl("asError").hidden = true;
  try {
    const summary = await fetch("/api/v1/assets/summary").then(kbJson);
    asAdmin = !!(summary && summary.admin);
    asEl("asReconcile").hidden = !asAdmin;
    asEl("asTabAll").hidden = !asAdmin;
    asEl("asOwnerField").hidden = !asAdmin;
    if (asAdmin && !asTabChosen) asTab = "";
    if (!asAdmin && asTab === "") asTab = "PERSONAL";
    document.querySelectorAll("#asTabs [data-as-tab]").forEach(b => b.classList.toggle("is-active", b.dataset.asTab === asTab));
    asEl("asSummary").textContent = asSummaryLine(summary);
    await asFillProjects();
    const page = await fetch("/api/v1/assets?" + asQuery()).then(kbJson);
    renderAssets(page);
    if (detailId) await openAssetDetail(detailId);
  } catch (e) {
    asEl("asError").hidden = false;
    asEl("asError").textContent = e.message;
  }
}

function renderAssets(page) {
  const rows = asEl("asRows");
  rows.innerHTML = "";
  const items = (page && page.items) || [];
  asEl("asEmpty").hidden = items.length > 0;
  asEl("asTable").hidden = items.length === 0;
  items.forEach(item => {
    const tr = document.createElement("tr");
    tr.innerHTML = "<td></td><td></td><td></td><td></td><td></td><td></td><td></td><td></td>";
    const cells = tr.children;
    cells[0].textContent = item.title || "";
    cells[1].textContent = L("as.kind." + item.kind);
    cells[2].textContent = L("as.layer." + item.layer);
    cells[3].textContent = item.projectName || "";
    cells[4].textContent = item.ownerUserId ? personName(item.ownerUserId) : L("as.companyOwner");
    cells[5].textContent = asStatusLabel(item);
    cells[6].textContent = item.sourceUpdatedAt ? new Date(item.sourceUpdatedAt).toLocaleString() : "";
    const open = document.createElement("button");
    open.type = "button";
    open.className = "link-btn";
    open.textContent = L("as.open");
    open.addEventListener("click", () => openAsset(item));
    cells[7].appendChild(open);
    tr.addEventListener("click", ev => { if (ev.target !== open) openAssetDetail(item.id); });
    rows.appendChild(tr);
  });
  const total = page ? page.total : 0;
  const size = page ? page.size : 50;
  const pages = Math.max(1, Math.ceil(total / size));
  asEl("asPage").textContent = asPage + " / " + pages;
  asEl("asPrev").disabled = asPage <= 1;
  asEl("asNext").disabled = asPage >= pages;
}

function asDetailRows(item) {
  const extra = item.extra || {};
  const rows = [];
  const add = (key, value) => { if (value !== undefined && value !== null && value !== "") rows.push([L(key), String(value)]); };
  add("as.detail.origin", extra.origin);
  add("as.detail.agent", extra.agentId);
  add("as.detail.task", extra.taskId);
  add("as.detail.space", extra.space);
  add("as.detail.scope", extra.scope);
  add("as.detail.facts", extra.facts);
  add("as.detail.members", extra.members);
  add("as.detail.terms", extra.terms);
  add("as.detail.health", extra.health);
  if (extra.suspended) add("as.detail.suspended", L("as.suspended"));
  if (extra.deleted) add("as.detail.deleted", L("as.st.DELETED"));
  return rows;
}

function asStatusLabel(item) {
  let label = L("as.st." + item.status);
  if (item.extra && item.extra.suspended) label += " · " + L("as.suspended");
  return label;
}

function asInTrash(item) {
  return item && item.kind === "FILE" && (item.status === "DELETED" || (item.extra && item.extra.deleted));
}

async function openAssetDetail(id) {
  try {
    const item = await fetch("/api/v1/assets/" + encodeURIComponent(id)).then(kbJson);
    const box = asEl("asDetail");
    box.hidden = false;
    box.innerHTML = "";
    const title = document.createElement("h3");
    title.textContent = item.title;
    box.appendChild(title);
    const meta = document.createElement("p");
    meta.textContent = [L("as.kind." + item.kind), L("as.layer." + item.layer), asStatusLabel(item),
      item.ownerUserId ? personName(item.ownerUserId) : L("as.companyOwner")].join(" · ");
    box.appendChild(meta);
    const facts = asDetailRows(item);
    if (facts.length) {
      const list = document.createElement("dl");
      list.className = "as-detail-fields";
      facts.forEach(([label, value]) => {
        const dt = document.createElement("dt");
        dt.textContent = label;
        const dd = document.createElement("dd");
        dd.textContent = value;
        list.append(dt, dd);
      });
      box.appendChild(list);
    }
    const open = document.createElement("button");
    open.type = "button";
    open.className = "btn";
    open.textContent = L("as.open");
    open.addEventListener("click", () => openAsset(item));
    box.appendChild(open);
    if (item.kind === "FILE" || item.kind === "MEMORY") {
      const knowledge = document.createElement("button");
      knowledge.type = "button";
      knowledge.className = "btn btn--ghost";
      knowledge.textContent = L("as.openInKnowledge");
      knowledge.addEventListener("click", () => openAssetInKnowledge(item));
      box.appendChild(knowledge);
    }
    setDetailHash("assets", id);
  } catch (e) {
    asEl("asError").hidden = false;
    asEl("asError").textContent = e.message;
  }
}

function openAssetInKnowledge(item) {
  if (asInTrash(item)) {
    window.alert(item.extra && item.extra.restoreAllowed ? L("as.inTrashRestore") : L("as.inTrash"));
    return;
  }
  if (!item.contentAllowed) {
    window.alert(L("as.noContent"));
    return;
  }
  if (item.kind === "FILE" && item.sourceId) {
    location.hash = "#knowledge/" + encodeURIComponent(item.sourceId);
    return;
  }
  location.hash = "#knowledge";
}

async function openAsset(item) {
  if (asInTrash(item)) {
    window.alert(item.extra && item.extra.restoreAllowed ? L("as.inTrashRestore") : L("as.inTrash"));
    return;
  }
  if (!item.contentAllowed) {
    window.alert(L("as.noContent"));
    return;
  }
  if (item.kind === "KNOWLEDGE_BASE") {
    location.hash = asAdmin && item.sourceId
      ? "#knowledge-bases/" + encodeURIComponent(item.sourceId)
      : "#knowledge";
    return;
  }
  if (item.kind === "MEMORY" && item.extra && item.extra.scope === "COMPANY") {
    location.hash = asAdmin ? "#settings/memory" : "#knowledge";
    return;
  }
  const view = item.openView;
  const id = item.openId;
  if (view === "chat" && id) {
    setView("chat");
    const agents = await api.listAgents().then(r => r.data || []);
    const agent = agents.find(a => a.id === id);
    if (agent) selectAgent(agent);
    return;
  }
  if (view && id) {
    location.hash = "#" + view + "/" + encodeURIComponent(id);
    return;
  }
  if (view) location.hash = "#" + view;
}

document.getElementById("asTabs").addEventListener("click", ev => {
  const btn = ev.target.closest("[data-as-tab]");
  if (!btn) return;
  asTab = btn.dataset.asTab;
  asTabChosen = true;
  asPage = 1;
  loadAssets();
});
document.getElementById("asApply").addEventListener("click", () => { asPage = 1; loadAssets(); });
document.getElementById("asPrev").addEventListener("click", () => { if (asPage > 1) { asPage--; loadAssets(); } });
document.getElementById("asNext").addEventListener("click", () => { asPage++; loadAssets(); });
document.getElementById("asReconcile").addEventListener("click", async () => {
  try {
    await fetch("/api/v1/assets/reconcile", { method: "POST" }).then(kbJson);
    await loadAssets();
  } catch (e) {
    asEl("asError").hidden = false;
    asEl("asError").textContent = e.message;
  }
});
