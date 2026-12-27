// SuperAgent UI — Knowledge: one search over every knowledge base a person may use, their own authorisations for the
// connected ones, and (admin) the knowledge bases themselves.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

Object.assign(api, {
  knSearch: (q, bases, types, limit) => {
    const p = new URLSearchParams({ q, limit: String(limit || 20) });
    if (bases.length) p.set("bases", bases.join(","));
    if (types.length) p.set("types", types.join(","));
    return fetch("/api/v1/knowledge/search?" + p).then(kbJson);
  },
  knAvailable: () => fetch("/api/v1/knowledge/bases/available").then(kbJson),
  knAuths: () => fetch("/api/v1/knowledge/auth").then(kbJson),
  knAuthorize: (id, token, expiresAt) => kbPost("/api/v1/knowledge/bases/" + encodeURIComponent(id) + "/authorize",
    { token, expiresAt }),
  knRevoke: id => fetch("/api/v1/knowledge/bases/" + encodeURIComponent(id) + "/authorize", { method: "DELETE" })
    .then(kbJson),
  kbaList: () => fetch("/api/v1/knowledge/bases").then(kbJson),
  kbaAdapters: () => fetch("/api/v1/knowledge/adapters").then(kbJson),
  kbaCreate: body => kbPost("/api/v1/knowledge/bases", body),
  kbaUpdate: (id, body) => fetch("/api/v1/knowledge/bases/" + encodeURIComponent(id), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  kbaDelete: id => fetch("/api/v1/knowledge/bases/" + encodeURIComponent(id), { method: "DELETE" }).then(kbJson),
  kbaTest: id => kbPost("/api/v1/knowledge/bases/" + encodeURIComponent(id) + "/test", {}),
  kbaEmbedding: () => fetch("/api/v1/knowledge/embedding").then(kbJson),
  kbaEmbeddingEndpointSave: body => fetch("/api/v1/knowledge/embedding/endpoint", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  kbaEmbeddingSave: body => fetch("/api/v1/knowledge/embedding", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
});

const knPane = document.querySelector('[data-pane="knowledge"]');
const kbaPane = document.querySelector('[data-pane="knowledge-bases"]');
const knEl = {
  tabs: document.getElementById("knTabs"),
  form: document.getElementById("knForm"),
  query: document.getElementById("knQuery"),
  bases: document.getElementById("knBases"),
  type: document.getElementById("knType"),
  status: document.getElementById("knStatus"),
  results: document.getElementById("knResults"),
  empty: document.getElementById("knEmpty"),
  recent: document.getElementById("knRecent"),
  recentList: document.getElementById("knRecentList"),
  recentEmpty: document.getElementById("knRecentEmpty"),
  upload: document.getElementById("knUpload"),
  uploadInput: document.getElementById("knUploadInput"),
  authTab: document.querySelector('#knTabs [data-kn-tab="auth"]'),
  authCount: document.getElementById("knAuthCount"),
  authRows: document.getElementById("knAuthRows"),
  authEmpty: document.getElementById("knAuthEmpty"),
  keyModal: document.getElementById("knKeyModal"),
  keyForm: document.getElementById("knKeyForm"),
  keyTitle: document.getElementById("knKeyTitle"),
  key: document.getElementById("knKey"),
  expires: document.getElementById("knExpires"),
  keyError: document.getElementById("knKeyError"),
};
let knAvailable = [];      // KnowledgeBaseSummaryDto
let knAuthList = [];       // KnowledgeAuthDto: every connected base needing the person's authorisation
const knPicked = new Set(); // empty: every enabled base
let knTab = "search";
let knKeyFor = null;       // the base being authorised
let knSeq = 0;             // drops answers to searches that were overtaken

const knLabel = (prefix, value) => {
  const key = prefix + "." + value;
  const text = L(key);
  return text === key ? value : text;
};
const knBaseName = id => (knAvailable.find(b => b.id === id) || {}).name || id;

async function loadKnowledge() {
  try {
    [knAvailable, knAuthList] = await Promise.all([api.knAvailable(), api.knAuths()]);
  } catch (e) { showToast(e.message, true); knAvailable = knAvailable || []; knAuthList = knAuthList || []; }
  [...knPicked].forEach(id => { if (!knAvailable.some(b => b.id === id && b.enabled)) knPicked.delete(id); });
  renderKnBases();
  renderKnAuth();
  showKnTab(knTab);
  if (!knEl.query.value.trim()) await loadKnRecent();
}

function showKnTab(tab) {
  knTab = tab;
  knEl.tabs.querySelectorAll("[data-kn-tab]").forEach(t => t.classList.toggle("is-active", t.dataset.knTab === tab));
  knPane.querySelectorAll("[data-kn-panel]").forEach(p => { p.hidden = p.dataset.knPanel !== tab; });
}
knEl.tabs.querySelectorAll("[data-kn-tab]").forEach(t => t.addEventListener("click", () => showKnTab(t.dataset.knTab)));

// ---------- search ----------

function renderKnBases() {
  const enabled = knAvailable.filter(b => b.enabled);
  const chip = (label, active, onClick) => {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "fl-tag" + (active ? " is-active" : "");
    b.setAttribute("aria-pressed", String(active));
    b.textContent = label;
    b.addEventListener("click", onClick);
    return b;
  };
  knEl.bases.replaceChildren(
    chip(L("kn.allBases"), knPicked.size === 0, () => { knPicked.clear(); renderKnBases(); knRerun(); }),
    ...enabled.map(b => chip(b.builtin ? L("kn.builtin") : b.name, knPicked.has(b.id), () => {
      if (!knPicked.delete(b.id)) knPicked.add(b.id);
      renderKnBases();
      knRerun();
    })));
}

function knRerun() {
  if (knEl.query.value.trim()) knRun();
}

async function knRun() {
  const q = knEl.query.value.trim();
  knEl.recent.hidden = !!q;
  if (!q) {
    knEl.results.replaceChildren();
    knEl.status.hidden = true;
    knEl.empty.hidden = true;
    loadKnRecent();
    return;
  }
  const seq = ++knSeq;
  knEl.status.hidden = false;
  knEl.status.textContent = L("kn.searching");
  let result;
  try {
    result = await api.knSearch(q, [...knPicked], knEl.type.value ? [knEl.type.value] : [], 20);
  } catch (e) {
    if (seq !== knSeq) return;
    knEl.status.textContent = e.message;
    return;
  }
  if (seq !== knSeq) return;
  renderKnStatus(result);
  const groups = knGroups(result.hits || []);
  knEl.results.replaceChildren(...groups.map(g => knResult(g, q)));
  knEl.empty.hidden = groups.length > 0;
  knEl.empty.textContent = L("kn.noHits");
}

knEl.form.addEventListener("submit", e => { e.preventDefault(); knRun(); });
knEl.type.addEventListener("change", knRerun);
knEl.query.addEventListener("search", () => { if (!knEl.query.value) knRun(); }); // the field's own clear (×)

/** Which bases were searched, and which could not be — and why — so "nothing found" is never a silent gap. */
function renderKnStatus(result) {
  const parts = [];
  const queried = (result.bases || []).map(id => id === "builtin" ? L("kn.builtin") : knBaseName(id));
  parts.push(document.createTextNode(L("kn.searched", { n: queried.length, names: queried.join("、") || "—" })));
  (result.unavailable || []).forEach(u => {
    parts.push(document.createTextNode(" · "));
    const name = knBaseName(u.base);
    if (u.reason === "needs_auth") {
      const a = document.createElement("button");
      a.type = "button";
      a.className = "kn-link";
      a.textContent = L("kn.reason.needs_auth", { name });
      a.addEventListener("click", () => showKnTab("auth"));
      parts.push(a);
    } else {
      const s = document.createElement("span");
      s.className = "kn-status__warn";
      s.textContent = L("kn.reason." + u.reason, { name }) !== "kn.reason." + u.reason
        ? L("kn.reason." + u.reason, { name }) : name + "：" + u.reason;
      parts.push(s);
    }
  });
  knEl.status.hidden = false;
  knEl.status.replaceChildren(...parts);
}

/** Several hits in one document fold into one result: its first (best) hit leads, the others list their places. */
function knGroups(hits) {
  const groups = new Map();
  hits.forEach(h => {
    // A memory fact stands alone (each is its own item); slices of one document fold together.
    const doc = h.base + "|" + (h.type === "memory_fact" ? h.ref || "" : (h.ref || "").replace(/#\d+$/, ""));
    if (!groups.has(doc)) groups.set(doc, { lead: h, more: [] });
    else groups.get(doc).more.push(h);
  });
  return [...groups.values()];
}

/** A file hit from the built-in base: its sourceId, or the id in "file:<id>#<chunk>". */
const knFileId = h => (h.base === "builtin" && h.type === "file")
  ? (h.sourceId || (/^file:/.test(h.ref || "") ? h.ref.slice(5).replace(/#\d+$/, "") : null)) : null;

function knResult(group, q) {
  const h = group.lead;
  const li = document.createElement("li");
  li.className = "kn-hit";
  const head = document.createElement("div");
  head.className = "kn-hit__head";
  const title = document.createElement("button");
  title.type = "button";
  title.className = "kn-hit__title";
  title.textContent = h.title || L("kn.untitled");
  const fileId = knFileId(h);
  const open = () => {
    if (fileId) openFile(fileId);
    else if (h.url && /^https?:\/\//i.test(h.url)) window.open(h.url, "_blank", "noopener,noreferrer");
  };
  title.disabled = !fileId && !(h.url && /^https?:\/\//i.test(h.url));
  title.addEventListener("click", open);
  const badge = document.createElement("span");
  badge.className = "pill pill--method";
  badge.textContent = h.base === "builtin" ? L("kn.builtin") : (h.baseName || knBaseName(h.base));
  const type = document.createElement("span");
  type.className = "kn-hit__meta";
  type.textContent = [knLabel("kn.type", h.type), h.locator, h.updatedAt ? formatDateTime(h.updatedAt) : null]
    .filter(Boolean).join(" · ");
  head.append(title, badge, type);
  const snippet = document.createElement("p");
  snippet.className = "kn-hit__snippet";
  snippet.append(...knHighlight(h.snippet || "", q));
  li.append(head, snippet);
  (h.more || []).forEach(seg => {
    const p = document.createElement("p");
    p.className = "kn-hit__snippet";
    if (seg.locator) {
      const loc = document.createElement("span");
      loc.className = "kn-hit__meta";
      loc.textContent = seg.locator + " · ";
      p.appendChild(loc);
    }
    p.append(...knHighlight(seg.snippet || "", q));
    li.appendChild(p);
  });
  if (fileId && h.base === "builtin") {
    const openBtn = document.createElement("button");
    openBtn.type = "button";
    openBtn.className = "kn-link kn-hit__open";
    openBtn.textContent = L("kn.openFile");
    openBtn.addEventListener("click", () => openFile(fileId));
    li.appendChild(openBtn);
  }
  if (group.more.length) {
    const more = document.createElement("p");
    more.className = "kn-hit__more";
    more.textContent = L("kn.moreHits", { n: group.more.length,
      places: group.more.map(m => m.locator).filter(Boolean).slice(0, 4).join("、") });
    li.appendChild(more);
  }
  if (h.url && /^https?:\/\//i.test(h.url)) {
    const copy = document.createElement("button");
    copy.type = "button";
    copy.className = "kn-link kn-hit__copy";
    copy.textContent = L("kn.copyLink");
    copy.addEventListener("click", async () => {
      try { await navigator.clipboard.writeText(h.url); showToast(L("kn.copied")); } catch (e) { showToast(h.url); }
    });
    li.appendChild(copy);
  }
  return li;
}

/** The snippet as text nodes, each query word wrapped in <mark>; never parsed as HTML. */
function knHighlight(text, q) {
  const words = q.split(/\s+/).filter(Boolean).map(w => w.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"));
  if (!words.length) return [document.createTextNode(text)];
  // split() with one capturing group alternates: text, match, text, match, …
  return text.split(new RegExp("(" + words.join("|") + ")", "i")).flatMap((part, i) => {
    if (part === "") return [];
    if (i % 2 === 0) return [document.createTextNode(part)];
    const m = document.createElement("mark");
    m.textContent = part;
    return [m];
  });
}

// ---------- recently updated (built-in files; connected bases have no common "recent", so none is made up) ----------

async function loadKnRecent() {
  let list = [];
  try { list = (await api.listFiles()) || []; } catch (e) { list = []; }
  const recent = list.slice().sort((a, b) => String(b.updatedAt || "").localeCompare(String(a.updatedAt || "")))
    .slice(0, 12);
  knEl.recentList.replaceChildren(...recent.map((f, i) => {
    const tr = document.createElement("tr");
    const no = document.createElement("td");
    no.className = "kn-recent__no";
    no.textContent = String(i + 1);
    const titleCell = document.createElement("td");
    const name = document.createElement("button");
    name.type = "button";
    name.className = "kn-recent__name";
    name.textContent = fileIcon(f) + " " + f.name;
    name.title = f.name;
    name.addEventListener("click", () => openFile(f));
    titleCell.appendChild(name);
    const by = document.createElement("td");
    by.className = "kn-recent__creator";
    by.textContent = f.agentName || f.ownerName || "—";
    const at = document.createElement("td");
    at.className = "kn-recent__time";
    at.textContent = formatDateTime(f.createdAt || f.updatedAt);
    tr.append(no, titleCell, by, at);
    return tr;
  }));
  knEl.recentEmpty.hidden = recent.length > 0;
}

// A secondary way in: chats and tasks already put their files here; this is for adding a few by hand.
knEl.upload.addEventListener("click", () => knEl.uploadInput.click());
knEl.uploadInput.addEventListener("change", async () => {
  const picked = [...knEl.uploadInput.files];
  knEl.uploadInput.value = "";
  if (!picked.length) return;
  const failed = picked.filter(f => f.size > uploadMaxBytes()).map(f => L("fw.tooBig", { name: f.name, mb: maxUploadMb }));
  let done = 0;
  knEl.upload.disabled = true;
  for (const f of picked.filter(x => x.size <= uploadMaxBytes())) {
    knEl.upload.textContent = L("fw.uploading", { n: done + 1, total: picked.length });
    try { await api.uploadFileTo(f, null); done++; } catch (e) { failed.push(f.name + "：" + e.message); }
  }
  knEl.upload.disabled = false;
  knEl.upload.textContent = L("kn.upload");
  if (failed.length) showToast(L("fw.someFailed", { n: failed.length }) + " " + failed.join("；"), true);
  else showToast(L("fw.uploaded", { n: done }));
  if (!knEl.query.value.trim()) loadKnRecent();
});

// ---------- my authorisations ----------

function renderKnAuth() {
  // The tab only matters when the company connected a base that needs this person's own access.
  const show = knAuthList.length > 0;
  knEl.authTab.hidden = !show;
  if (!show && knTab === "auth") showKnTab("search");
  const pending = knAuthList.filter(a => a.status !== "ok").length;
  knEl.authCount.textContent = pending || "";
  knEl.authRows.replaceChildren(...knAuthList.map(a => {
    const base = knAvailable.find(b => b.id === a.baseId) || { name: a.baseId, authMode: "" };
    const tr = document.createElement("tr");
    const name = document.createElement("td");
    name.textContent = base.name + (base.enabled === false ? " · " + L("kn.disabled") : "");
    const mode = document.createElement("td");
    mode.textContent = knLabel("kb2.auth", base.authMode);
    const status = document.createElement("td");
    const pill = document.createElement("span");
    pill.className = "kn-auth kn-auth--" + a.status;
    pill.textContent = knLabel("kn.auth", a.status);
    status.appendChild(pill);
    if (a.status === "ok" && a.expiresAt) {
      const exp = document.createElement("span");
      exp.className = "kn-hit__meta";
      exp.textContent = " " + L("kn.expiresAt", { at: formatDateTime(a.expiresAt) });
      status.appendChild(exp);
    }
    const actions = document.createElement("td");
    actions.className = "ctable__actions";
    if (base.authMode === "connector") {
      // Authorised on the Connectors page (adapters) or the MCP list (MCP servers), where the agents use it too.
      if (a.status !== "ok") {
        const go = document.createElement("a");
        go.className = "btn btn--sm btn--primary";
        go.href = base.connectorId ? "#mcp-list" : "#connectors";
        go.textContent = L(base.connectorId ? "kn.goMcpList" : "kn.goConnectors");
        actions.appendChild(go);
      }
    } else if (base.authMode === "oauth") {
      // A full-page trip to the provider and back (a popup would be blocked or lose the session).
      const go = document.createElement("a");
      go.className = "btn btn--sm" + (a.status === "ok" ? "" : " btn--primary");
      go.href = "/api/v1/knowledge/bases/" + encodeURIComponent(a.baseId) + "/oauth/authorize";
      go.textContent = L(a.status === "ok" ? "kn.signInAgain" : "kn.signIn");
      actions.appendChild(go);
    } else {
      const go = document.createElement("button");
      go.type = "button";
      go.className = "btn btn--sm" + (a.status === "ok" ? "" : " btn--primary");
      go.textContent = L(a.status === "ok" ? "kn.reauthorise" : "kn.authorise");
      go.addEventListener("click", () => openKnKey(base));
      actions.appendChild(go);
    }
    if (a.status === "ok" && base.authMode !== "connector") {
      const revoke = document.createElement("button");
      revoke.type = "button";
      revoke.className = "btn btn--sm";
      revoke.textContent = L("kn.revoke");
      revoke.addEventListener("click", () => kbOpenModal({
        title: L("kn.revokeTitle", { name: base.name }), message: L("kn.revokeMsg"), submit: L("kn.revoke"),
        danger: true, action: async () => { await api.knRevoke(a.baseId); await refreshKnAuth(); },
      }));
      actions.appendChild(revoke);
    }
    tr.append(name, mode, status, actions);
    return tr;
  }));
  knEl.authEmpty.hidden = knAuthList.length > 0;
}

async function refreshKnAuth() {
  try { knAuthList = await api.knAuths(); } catch (e) { showToast(e.message, true); }
  renderKnAuth();
  knRerun();
}

function openKnKey(base) {
  knKeyFor = base;
  knEl.keyTitle.textContent = L("kn.keyTitle", { name: base.name });
  knEl.key.value = "";
  knEl.expires.value = "";
  knEl.keyError.hidden = true;
  knEl.keyModal.hidden = false;
  knEl.key.focus();
}
const closeKnKey = () => { knEl.keyModal.hidden = true; knEl.key.value = ""; knKeyFor = null; };
knEl.keyModal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", closeKnKey));
knEl.keyForm.addEventListener("submit", async e => {
  e.preventDefault();
  const token = knEl.key.value.trim();
  if (!token) { knEl.keyError.hidden = false; knEl.keyError.textContent = L("common.required"); return; }
  const expiresAt = knEl.expires.value ? new Date(knEl.expires.value + "T23:59:59").toISOString() : null;
  try {
    await api.knAuthorize(knKeyFor.id, token, expiresAt);
  } catch (err) { knEl.keyError.hidden = false; knEl.keyError.textContent = err.message; return; }
  closeKnKey();
  showToast(L("kn.authorised"));
  await refreshKnAuth();
});

// ---------- knowledge bases (admin) ----------

const kbaEl = {
  tabs: document.getElementById("kbaTabs"),
  rows: document.getElementById("kbaRows"),
  add: document.getElementById("kbaAdd"),
  modal: document.getElementById("kbaModal"),
  form: document.getElementById("kbaForm"),
  title: document.getElementById("kbaModalTitle"),
  name: document.getElementById("kbaName"),
  kind: document.getElementById("kbaKind"),
  endpoint: document.getElementById("kbaEndpoint"),
  auth: document.getElementById("kbaAuth"),
  config: document.getElementById("kbaConfig"),
  error: document.getElementById("kbaError"),
  oauth: document.getElementById("kbaOauth"),
  adapterField: document.getElementById("kbaAdapterField"),
  adapter: document.getElementById("kbaAdapter"),
  connectorField: document.getElementById("kbaConnectorField"),
  connector: document.getElementById("kbaConnector"),
  mcpHint: document.getElementById("kbaMcpHint"),
  endpointField: document.getElementById("kbaEndpointField"),
  authField: document.getElementById("kbaAuthField"),
  connectorHint: document.getElementById("kbaConnectorHint"),
  callback: document.getElementById("kbaCallback"),
  authorizeUrl: document.getElementById("kbaAuthorizeUrl"),
  tokenUrl: document.getElementById("kbaTokenUrl"),
  clientId: document.getElementById("kbaClientId"),
  clientSecret: document.getElementById("kbaClientSecret"),
  scopes: document.getElementById("kbaScopes"),
  embModel: document.getElementById("kbaEmbModel"),
  embStatus: document.getElementById("kbaEmbStatus"),
  covStatus: document.getElementById("kbaCovStatus"),
  embVendor: document.getElementById("kbaEmbVendor"),
  embOwn: document.getElementById("kbaEmbOwn"),
  embSave: document.getElementById("kbaEmbSave"),
  embOwnUrl: document.getElementById("kbaEmbOwnUrl"),
  embOwnModel: document.getElementById("kbaEmbOwnModel"),
  embOwnKey: document.getElementById("kbaEmbOwnKey"),
  embOwnSave: document.getElementById("kbaEmbOwnSave"),
};
let kbaAdapterList = []; // KnowledgeAdapterDto, loaded with the list
let kbaConnectorList = []; // MCP-list servers that take each person's own authorization
let kbaLegacy = false; // an older MCP base with an address instead of an MCP-list server

function kbaShowTab(tab) {
  kbaEl.tabs.querySelectorAll("[data-kba-tab]").forEach(b => {
    const on = b.dataset.kbaTab === tab;
    b.classList.toggle("is-active", on);
    b.setAttribute("aria-selected", String(on));
  });
  kbaPane.querySelectorAll("[data-kba-panel]").forEach(p => { p.hidden = p.dataset.kbaPanel !== tab; });
}
kbaEl.tabs.addEventListener("click", e => {
  const b = e.target.closest("[data-kba-tab]");
  if (b) kbaShowTab(b.dataset.kbaTab);
});

/**
 * The form follows the choice: an MCP server picked from the MCP list (its authorization is each person's own), or an
 * adapter (an address only when needed, no way in for connector adapters).
 */
function kbaSyncForm() {
  const isAdapter = kbaEl.kind.value === "adapter";
  const a = isAdapter ? kbaAdapterList.find(x => x.type === kbaEl.adapter.value) : null;
  const viaConnector = isAdapter && !!a && a.access === "connector";
  const mcp = !isAdapter;
  const byAddress = mcp && kbaLegacy && !kbaEl.connector.value;
  kbaEl.adapterField.hidden = !isAdapter;
  kbaEl.connectorField.hidden = !mcp;
  kbaEl.mcpHint.hidden = !mcp;
  kbaEl.endpointField.hidden = mcp ? !byAddress : !(a && a.needsEndpoint);
  kbaEl.endpoint.placeholder = isAdapter ? "https://…" : "https://…/mcp";
  kbaEl.authField.hidden = viaConnector || (mcp && !byAddress);
  kbaEl.connectorHint.hidden = !viaConnector;
  kbaEl.oauth.hidden = viaConnector || (mcp && !byAddress) || kbaEl.auth.value !== "oauth";
}
kbaEl.auth.addEventListener("change", kbaSyncForm);
kbaEl.kind.addEventListener("change", kbaSyncForm);
kbaEl.adapter.addEventListener("change", kbaSyncForm);
kbaEl.connector.addEventListener("change", kbaSyncForm);
let kbaList = [];
let kbaEditing = null; // KnowledgeBaseDto being changed; null while adding
let kbaEmbState = null; // latest KnowledgeEmbeddingDto

async function loadKnowledgeBases() {
  try {
    [kbaList, kbaAdapterList] = await Promise.all([api.kbaList(), api.kbaAdapters()]);
    kbaConnectorList = ((await api.listConnectors()) || []).filter(c =>
      isOwnMcpServer(c) && c.kind === "mcp" && c.needsAuthorization && c.enabled);
    renderEmbedding(await api.kbaEmbedding());
  } catch (e) { showToast(e.message, true); return; }
  renderKnowledgeBases();
}

/** Switch between the API Keys provider and a self-hosted embedding service. */
function showEmbSource(source) {
  const own = source === "own";
  document.querySelectorAll('input[name="kbaEmbSource"]').forEach(r => { r.checked = r.value === source; });
  kbaEl.embVendor.hidden = own;
  kbaEl.embOwn.hidden = !own;
}

/** The company's embedding model and whether the text index is really indexed. */
function renderEmbedding(e) {
  kbaEmbState = e;
  const models = e.models || [];
  const defLabel = e.defaultModel
    ? L("kb2.embDefaultOpt", { model: e.defaultModel })
    : L("kb2.embDefault");
  const opts = [new Option(defLabel, "")];
  models.forEach(m => opts.push(new Option(m, m)));
  if (e.chosen && !models.includes(e.chosen)) opts.push(new Option(e.chosen, e.chosen));
  kbaEl.embModel.replaceChildren(...opts);
  kbaEl.embModel.value = e.chosen || "";
  kbaEl.embStatus.textContent = e.configured
    ? L(e.builtin ? "kb2.embBuiltinOn" : e.endpointUrl ? "kb2.embOwnOn" : "kb2.embOn", { model: e.model })
    : L("kb2.embOff");
  kbaEl.embOwnUrl.value = e.endpointUrl || "";
  kbaEl.embOwnModel.value = e.endpointModel || "";
  showEmbSource(e.endpointUrl ? "own" : "vendor");
  kbaEl.covStatus.textContent = e.chunks > 0
    ? (e.configured ? L("kb2.embCoverage", { embedded: e.embedded, total: e.chunks })
      : L("kb2.embChunks", { total: e.chunks }))
    : "";
}

document.querySelectorAll('input[name="kbaEmbSource"]').forEach(r => r.addEventListener("change", () => {
  showEmbSource(r.value);
}));

kbaEl.embOwnSave.addEventListener("click", async () => {
  const url = kbaEl.embOwnUrl.value.trim();
  const model = kbaEl.embOwnModel.value.trim();
  if (!url || !model) {
    showToast(L("kb2.embOwnRequired"), true);
    return;
  }
  kbaEl.embOwnSave.disabled = true;
  try {
    renderEmbedding(await api.kbaEmbeddingEndpointSave({
      url,
      model,
      key: kbaEl.embOwnKey.value,
    }));
    kbaEl.embOwnKey.value = "";
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { kbaEl.embOwnSave.disabled = false; }
});

kbaEl.embSave.addEventListener("click", async () => {
  kbaEl.embSave.disabled = true;
  try {
    // Choosing the provider clears any saved self-hosted service: only one source can be active.
    if (kbaEmbState && kbaEmbState.endpointUrl) {
      await api.kbaEmbeddingEndpointSave({ url: "", model: "", key: "" });
    }
    renderEmbedding(await api.kbaEmbeddingSave({ model: kbaEl.embModel.value }));
    showToast(L("common.saved"));
  } catch (e) { showToast(e.message, true); }
  finally { kbaEl.embSave.disabled = false; }
});

function renderKnowledgeBases() {
  kbaEl.rows.replaceChildren(...kbaList.map(b => {
    const tr = document.createElement("tr");
    const name = document.createElement("td");
    const strong = document.createElement("b");
    strong.textContent = b.builtin ? L("kn.builtin") : b.name;
    name.appendChild(strong);
    if (b.connectorId) {
      const where = document.createElement("div");
      where.className = "kn-hit__meta";
      const c = kbaConnectorList.find(x => x.id === b.connectorId);
      where.textContent = c ? c.name : b.connectorId;
      name.appendChild(where);
    } else if (b.endpoint) {
      const where = document.createElement("div");
      where.className = "kn-hit__meta";
      where.textContent = b.endpoint;
      name.appendChild(where);
    }
    const kind = document.createElement("td");
    const adapter = b.adapter && kbaAdapterList.find(x => x.type === b.adapter);
    kind.textContent = b.adapter ? (adapter ? adapter.label : b.adapter + " · " + L("kb2.adapterGone"))
      : knLabel("kb2.kind", b.kind);
    const auth = document.createElement("td");
    auth.textContent = b.builtin ? "—" : b.connectorId ? L("kb2.authMcpList") : knLabel("kb2.auth", b.authMode);
    const health = document.createElement("td");
    const pill = document.createElement("span");
    pill.className = "kn-auth kn-auth--" + (b.health === "ok" ? "ok" : b.health === "unknown" ? "unknown" : "error");
    pill.textContent = knLabel("kb2.health", b.health);
    if (b.lastError) pill.title = b.lastError;
    health.appendChild(pill);
    if (b.lastError) {
      const err = document.createElement("div");
      err.className = "kn-hit__meta";
      err.textContent = b.lastError;
      health.appendChild(err);
    }
    const enabled = document.createElement("td");
    const toggle = document.createElement("input");
    toggle.type = "checkbox";
    toggle.checked = b.enabled;
    toggle.setAttribute("aria-label", L("kb2.colEnabled"));
    toggle.addEventListener("change", async () => {
      try { await api.kbaUpdate(b.id, { enabled: toggle.checked }); await loadKnowledgeBases(); }
      catch (e) { toggle.checked = !toggle.checked; showToast(e.message, true); }
    });
    enabled.appendChild(toggleControl(toggle, ""));
    const actions = document.createElement("td");
    actions.className = "ctable__actions";
    if (!b.builtin) {
      const btn = (label, fn) => {
        const x = document.createElement("button");
        x.type = "button";
        x.className = "btn btn--sm";
        x.textContent = label;
        x.addEventListener("click", () => fn(x));
        return x;
      };
      actions.append(
        btn(L("kb2.test"), async x => {
          x.disabled = true;
          x.textContent = L("kb2.testing");
          try {
            const after = await api.kbaTest(b.id);
            showToast(after.health === "ok" ? L("kb2.testOk") : (after.lastError || knLabel("kb2.health", after.health)),
              after.health !== "ok");
          } catch (e) { showToast(e.message, true); }
          await loadKnowledgeBases();
        }),
        btn(L("common.edit"), () => openKba(b)),
        btn(L("common.delete"), () => kbOpenModal({
          title: L("kb2.deleteTitle", { name: b.name }), message: L("kb2.deleteMsg"), submit: L("common.delete"),
          danger: true, action: async () => { await api.kbaDelete(b.id); await loadKnowledgeBases(); },
        })));
    }
    tr.append(name, kind, auth, health, enabled, actions);
    return tr;
  }));
}

function openKba(base) {
  kbaEditing = base || null;
  kbaEl.title.textContent = L(base ? "kb2.editTitle" : "kb2.addTitle");
  kbaEl.name.value = base ? base.name : "";
  kbaEl.kind.value = base ? base.kind : "mcp";
  kbaEl.kind.disabled = !!base; // a base keeps its kind and adapter; add another one instead
  kbaEl.adapter.replaceChildren(...kbaAdapterList.map(a => new Option(a.label, a.type)));
  if (base && base.adapter && !kbaAdapterList.some(a => a.type === base.adapter)) {
    kbaEl.adapter.appendChild(new Option(base.adapter, base.adapter));
  }
  kbaEl.adapter.value = base && base.adapter ? base.adapter : (kbaAdapterList[0] || {}).type || "";
  kbaEl.adapter.disabled = !!base;
  kbaLegacy = !!base && base.kind === "mcp" && !base.connectorId && !!base.endpoint;
  kbaEl.connector.replaceChildren();
  if (kbaLegacy) kbaEl.connector.appendChild(new Option(L("kb2.connectorLegacy"), ""));
  else kbaEl.connector.appendChild(new Option(L("kb2.connectorPick"), ""));
  kbaConnectorList.forEach(c => kbaEl.connector.appendChild(new Option(c.name, c.id)));
  if (base && base.connectorId && !kbaConnectorList.some(c => c.id === base.connectorId)) {
    kbaEl.connector.appendChild(new Option(base.connectorId, base.connectorId));
  }
  kbaEl.connector.value = base && base.connectorId ? base.connectorId : "";
  kbaEl.endpoint.value = base ? (base.endpoint || "") : "";
  kbaEl.auth.value = base ? base.authMode : "per_user_key";
  kbaEl.config.value = "";
  kbaEl.config.placeholder = base ? L("kb2.configKept") : '{"tool": "search"}';
  const o = (base && base.oauth) || {};
  kbaEl.authorizeUrl.value = o.authorizeUrl || "";
  kbaEl.tokenUrl.value = o.tokenUrl || "";
  kbaEl.clientId.value = o.clientId || "";
  kbaEl.clientSecret.value = "";
  kbaEl.clientSecret.placeholder = o.secretSet ? L("kb2.secretKept") : "";
  kbaEl.scopes.value = o.scopes || "";
  // What to register at the provider: where its sign-in comes back to.
  kbaEl.callback.textContent = L("kb2.callbackHint", { url: location.origin + "/api/v1/knowledge/oauth/callback" });
  kbaSyncForm();
  kbaEl.error.hidden = true;
  kbaEl.modal.hidden = false;
  kbaEl.name.focus();
}
const closeKba = () => { kbaEl.modal.hidden = true; kbaEditing = null; };
kbaEl.add.addEventListener("click", () => openKba(null));
kbaEl.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", closeKba));
kbaEl.form.addEventListener("submit", async e => {
  e.preventDefault();
  const config = kbaEl.config.value.trim();
  if (config) {
    try { JSON.parse(config); } catch (err) { kbaEl.error.hidden = false; kbaEl.error.textContent = L("kb2.badJson"); return; }
  }
  const isMcp = kbaEl.kind.value === "mcp";
  const connectorId = isMcp ? (kbaEl.connector.value || null) : null;
  if (isMcp && !connectorId && !(kbaLegacy && !kbaEl.connector.value)) {
    kbaEl.error.hidden = false;
    kbaEl.error.textContent = L("kb2.needConnector");
    return;
  }
  const authMode = connectorId ? "connector" : kbaEl.auth.value;
  const body = {
    name: kbaEl.name.value.trim(),
    endpoint: connectorId ? "" : kbaEl.endpoint.value.trim(),
    authMode,
    connectorId,
    config: config || null, // on a change, empty keeps what is saved
    oauth: authMode !== "oauth" ? null : {
      authorizeUrl: kbaEl.authorizeUrl.value.trim(), tokenUrl: kbaEl.tokenUrl.value.trim(),
      clientId: kbaEl.clientId.value.trim(), clientSecret: kbaEl.clientSecret.value, // blank keeps the saved one
      scopes: kbaEl.scopes.value.trim(),
    },
  };
  try {
    if (kbaEditing) {
      const moved = (kbaEditing.endpoint || "") !== body.endpoint
        || (kbaEditing.connectorId || null) !== connectorId;
      await api.kbaUpdate(kbaEditing.id, body);
      if (moved) showToast(L("kb2.movedAuthCleared"));
    } else {
      await api.kbaCreate({ ...body, kind: kbaEl.kind.value,
        adapter: kbaEl.kind.value === "adapter" ? kbaEl.adapter.value : null });
    }
  } catch (err) { kbaEl.error.hidden = false; kbaEl.error.textContent = err.message; return; }
  kbaEl.clientSecret.value = "";
  closeKba();
  await loadKnowledgeBases();
});

// Back from an OAuth sign-in: the server sent the browser here with ?kn_oauth=<base> or ?kn_oauth_error=<code>.
(function knOAuthReturn() {
  const params = new URLSearchParams(location.search);
  const ok = params.get("kn_oauth");
  const error = params.get("kn_oauth_error");
  if (!ok && !error) return;
  params.delete("kn_oauth");
  params.delete("kn_oauth_error");
  const rest = params.toString();
  history.replaceState(history.state, document.title, location.pathname + (rest ? "?" + rest : "") + location.hash);
  knTab = "auth";
  setTimeout(() => showToast(ok ? L("kn.oauthOk")
    : (L("kn.oauthError." + error) !== "kn.oauthError." + error ? L("kn.oauthError." + error)
      : L("kn.oauthFailed", { code: error })), !ok), 0);
})();

document.addEventListener("keydown", e => {
  if (e.key !== "Escape") return;
  if (!knEl.keyModal.hidden) closeKnKey();
  else if (!kbaEl.modal.hidden) closeKba();
});

// ---------- an agent's knowledge bases (its details drawer; owner only) ----------
// None picked means every enabled base. A pick is saved at once, and applies to its chats and tasks alike; a run
// cannot search beyond it.

Object.assign(api, {
  knSelection: agentId => fetch("/api/v1/knowledge/selection?scopeType=agent&scopeId="
    + encodeURIComponent(agentId)).then(kbJson),
  knSelect: (agentId, bases) => fetch("/api/v1/knowledge/selection", {
    method: "PUT", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ scopeType: "agent", scopeId: agentId, bases }),
  }).then(kbJson),
});

const akEl = {
  field: document.getElementById("agentKnowledgeField"),
  chips: document.getElementById("agentKnowledge"),
  edit: document.getElementById("agentKnowledgeEdit"),
  hint: document.getElementById("agentKnowledgeHint"),
};
let akAgent = null;
let akPicked = [];
let agentKnEditing = false;

async function renderAgentKnowledge(agent) {
  akAgent = agent;
  agentKnEditing = false;
  akEl.field.hidden = !agent || !isOwner(agent);
  if (akEl.field.hidden) return;
  try {
    const [available, selection] = await Promise.all([
      knAvailable.length ? Promise.resolve(knAvailable) : api.knAvailable(), api.knSelection(agent.id)]);
    if (akAgent !== agent) return; // switched agents while loading
    knAvailable = available || [];
    akPicked = (selection && selection.bases) || [];
  } catch (e) {
    if (akAgent !== agent) return;
    akEl.field.hidden = true; // nothing to show it with; the agent still searches as before
    return;
  }
  drawAgentKnowledge();
}

function drawAgentKnowledge() {
  akEl.edit.textContent = L(agentKnEditing ? "kn.done" : "common.edit");
  akEl.hint.hidden = !agentKnEditing;
  const label = b => b.builtin ? L("kn.builtin") : b.name;
  if (!agentKnEditing) {
    const picked = akPicked.map(id => knAvailable.find(b => b.id === id) || { id, name: id, enabled: false });
    if (!picked.length) {
      const all = document.createElement("span");
      all.className = "skill-chips__empty";
      all.textContent = L("kn.allBases");
      akEl.chips.replaceChildren(all);
      return;
    }
    akEl.chips.replaceChildren(...picked.map(b => {
      const chip = document.createElement("span");
      chip.className = "skill-chip skill-chip--static";
      chip.textContent = label(b) + (b.enabled ? "" : " (" + L("kn.disabled") + ")");
      return chip;
    }));
    return;
  }
  // Editing: every enabled base, plus any picked one that has since been disabled (so it can be taken out).
  const shown = knAvailable.filter(b => b.enabled || akPicked.includes(b.id));
  const all = document.createElement("button");
  all.type = "button";
  all.className = "fl-tag" + (akPicked.length ? "" : " is-active");
  all.setAttribute("aria-pressed", String(!akPicked.length));
  all.textContent = L("kn.allBases");
  all.addEventListener("click", () => saveAgentKnowledge([]));
  akEl.chips.replaceChildren(all, ...shown.map(b => {
    const on = akPicked.includes(b.id);
    const chip = document.createElement("button");
    chip.type = "button";
    chip.className = "fl-tag" + (on ? " is-active" : "");
    chip.setAttribute("aria-pressed", String(on));
    chip.textContent = label(b) + (b.enabled ? "" : " (" + L("kn.disabled") + ")");
    chip.addEventListener("click", () => saveAgentKnowledge(on ? akPicked.filter(id => id !== b.id) : [...akPicked, b.id]));
    return chip;
  }));
}

async function saveAgentKnowledge(next) {
  const agent = akAgent;
  const before = akPicked;
  akPicked = next;
  drawAgentKnowledge();
  try {
    const saved = await api.knSelect(agent.id, next);
    if (akAgent === agent) { akPicked = (saved && saved.bases) || []; drawAgentKnowledge(); }
  } catch (e) {
    if (akAgent === agent) { akPicked = before; drawAgentKnowledge(); }
    showToast(e.message, true);
  }
}

akEl.edit.addEventListener("click", () => { agentKnEditing = !agentKnEditing; drawAgentKnowledge(); });
