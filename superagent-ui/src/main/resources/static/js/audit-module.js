// SuperAgent UI — Admin Audit module: sign-ins, MCP calls and outbound messages, one sub-page each, newest first.
// Admins see the whole company; a member sees only their own sign-ins (the server narrows them). Classic script.
"use strict";

let auditSigninPageNo = 1;
let auditMcpPageNo = 1;
let auditOutboundPageNo = 1;
let auditMessagesPageNo = 1;
const AUDIT_MODULE_SIZE = 20;

const amEl = {
  mcpNav: document.getElementById("navAuditMcp"),
  outboundNav: document.getElementById("navAuditOutbound"),
  messagesNav: document.getElementById("navAuditMessages"),
  signin: {
    period: document.getElementById("auditSigninPeriod"),
    actor: document.getElementById("auditSigninActor"),
    actorField: document.getElementById("auditSigninActorField"),
    rows: document.getElementById("auditSigninRows"),
    empty: document.getElementById("auditSigninEmpty"),
    pager: document.getElementById("auditSigninPager"),
    pagerInfo: document.getElementById("auditSigninPagerInfo"),
    prev: document.getElementById("auditSigninPrev"),
    next: document.getElementById("auditSigninNext"),
    search: document.getElementById("auditSigninSearch"),
    exportBtn: document.getElementById("auditSigninExport"),
  },
  mcp: {
    period: document.getElementById("auditMcpPeriod"),
    tool: document.getElementById("auditMcpTool"),
    status: document.getElementById("auditMcpStatus"),
    user: document.getElementById("auditMcpUser"),
    rows: document.getElementById("auditMcpRows"),
    empty: document.getElementById("auditMcpEmpty"),
    pager: document.getElementById("auditMcpPager"),
    pagerInfo: document.getElementById("auditMcpPagerInfo"),
    prev: document.getElementById("auditMcpPrev"),
    next: document.getElementById("auditMcpNext"),
    search: document.getElementById("auditMcpSearch"),
  },
  outbound: {
    period: document.getElementById("auditOutboundPeriod"),
    actor: document.getElementById("auditOutboundActor"),
    actorField: document.getElementById("auditOutboundActorField"),
    rows: document.getElementById("auditOutboundRows"),
    empty: document.getElementById("auditOutboundEmpty"),
    pager: document.getElementById("auditOutboundPager"),
    pagerInfo: document.getElementById("auditOutboundPagerInfo"),
    prev: document.getElementById("auditOutboundPrev"),
    next: document.getElementById("auditOutboundNext"),
    search: document.getElementById("auditOutboundSearch"),
    exportBtn: document.getElementById("auditOutboundExport"),
  },
  messages: {
    period: document.getElementById("auditMessagesPeriod"),
    owner: document.getElementById("auditMessagesOwner"),
    rows: document.getElementById("auditMessagesRows"),
    empty: document.getElementById("auditMessagesEmpty"),
    pager: document.getElementById("auditMessagesPager"),
    pagerInfo: document.getElementById("auditMessagesPagerInfo"),
    prev: document.getElementById("auditMessagesPrev"),
    next: document.getElementById("auditMessagesNext"),
    search: document.getElementById("auditMessagesSearch"),
    exportBtn: document.getElementById("auditMessagesExport"),
  },
};

function amCell(content) {
  const td = document.createElement("td");
  if (content instanceof window.Node) td.appendChild(content); else td.textContent = content == null ? "" : content;
  return td;
}

/** The period select as an ISO instant the API takes; empty when all time is asked for. */
function amFrom(period) {
  return period ? new Date(Date.now() - Number(period) * 86400000).toISOString() : "";
}

/** "method=password; second factor" → "password". */
function amMethod(detail) {
  const m = /(?:^|;\s*)method=([^;]+)/.exec(detail || "");
  return m ? m[1].trim() : "";
}

function amMethodLabel(method) {
  if (!method) return "—";
  if (method === "password") return L("auditPage.method.password");
  if (method === "phone") return L("auditPage.method.phone");
  if (method.startsWith("sso-")) return L("auditPage.method.sso") + " · " + method.slice(4);
  return method;
}

/** The detail without the method (it has its own column): the reason or second-factor note. */
function amDetail(detail) {
  return (detail || "").replace(/(?:^|;\s*)method=[^;]+/, "").replace(/^;\s*/, "").trim();
}

/** "origin=proactive; format=text; text=hi" → "proactive". */
function amOrigin(detail) {
  const m = /(?:^|;\s*)origin=([^;]+)/.exec(detail || "");
  return m ? m[1].trim() : "";
}

function amOriginLabel(origin) {
  if (!origin) return "—";
  if (origin === "system") return L("auditPage.origin.system");
  if (origin === "passive_reply") return L("auditPage.origin.reply");
  if (origin === "proactive") return L("auditPage.origin.proactive");
  return origin;
}

/** The outbound detail without origin/format (they have their own columns): the message text and any error. */
function amOutboundText(detail) {
  const m = /(?:^|;\s*)text=(.*)$/.exec(detail || "");
  return m ? m[1].trim() : (detail || "").trim();
}

async function loadAuditSignins() {
  const params = new URLSearchParams({
    action: "auth.login", page: String(auditSigninPageNo), size: String(AUDIT_MODULE_SIZE),
  });
  if (amEl.signin.period.value) params.set("from", amFrom(amEl.signin.period.value));
  if (isAdmin && amEl.signin.actor.value.trim()) params.set("actor", amEl.signin.actor.value.trim());
  let data;
  try {
    const res = await fetch("/api/v1/audit?" + params).then(r => r.json());
    data = res && res.data;
  } catch (e) {
    data = null;
  }
  if (!data) return;
  auditSigninPageNo = data.page;
  amEl.signin.empty.hidden = data.items.length > 0;
  amEl.signin.rows.replaceChildren(...data.items.map(e => {
    const tr = document.createElement("tr");
    const result = document.createElement("span");
    result.className = "audit-result" + (e.result === "failure" ? " is-failure" : "");
    result.textContent = e.result === "failure" ? L("au.resultFailure") : L("au.resultSuccess");
    tr.append(amCell(e.at ? new Date(e.at).toLocaleString() : "—"),
      amCell(e.actorName || e.targetName || e.actor || "—"),
      amCell(amMethodLabel(amMethod(e.detail))),
      amCell(result),
      amCell(e.ip || "—"),
      amCell(amDetail(e.detail) || "—"));
    return tr;
  }));
  const pages = Math.max(1, Math.ceil(data.total / data.size));
  amEl.signin.pager.hidden = pages <= 1;
  amEl.signin.pagerInfo.textContent = L("auditPage.signinPager", { total: data.total, page: data.page, pages });
  amEl.signin.prev.disabled = data.page <= 1;
  amEl.signin.next.disabled = data.page >= pages;
}

async function loadAuditMcpCalls() {
  const params = new URLSearchParams({ page: String(auditMcpPageNo), size: String(AUDIT_MODULE_SIZE) });
  if (amEl.mcp.period.value) params.set("from", amFrom(amEl.mcp.period.value));
  if (amEl.mcp.tool.value.trim()) params.set("tool", amEl.mcp.tool.value.trim());
  if (amEl.mcp.status.value) params.set("status", amEl.mcp.status.value);
  if (amEl.mcp.user.value.trim()) params.set("userId", amEl.mcp.user.value.trim());
  let data;
  try {
    const res = await fetch("/api/v1/admin/company-mcp/calls?" + params).then(r => r.json());
    data = res && res.data;
  } catch (e) {
    data = null;
  }
  if (!data) return;
  auditMcpPageNo = data.page;
  amEl.mcp.empty.hidden = data.items.length > 0;
  amEl.mcp.rows.replaceChildren(...data.items.map(c => {
    const tr = document.createElement("tr");
    const status = document.createElement("span");
    status.className = "status-badge " + (c.status === "ok" ? "is-model-ok" : "is-model-unready");
    status.textContent = c.status + (c.httpStatus != null ? " · " + c.httpStatus : "");
    tr.append(amCell(c.createdAt ? new Date(c.createdAt).toLocaleString() : "—"),
      amCell(c.tool), amCell(c.userId || "—"), amCell(c.runKind || "—"), amCell(status),
      amCell(c.confirmedBy || "—"), amCell(String(c.durationMs)), amCell(c.paramsDigest || "—"),
      amCell(c.reason || ""));
    return tr;
  }));
  const pages = Math.max(1, Math.ceil(data.total / data.size));
  amEl.mcp.pager.hidden = pages <= 1;
  amEl.mcp.pagerInfo.textContent = L("auditPage.mcpPager", { total: data.total, page: data.page, pages });
  amEl.mcp.prev.disabled = data.page <= 1;
  amEl.mcp.next.disabled = data.page >= pages;
}

async function loadAuditOutbound() {
  const params = new URLSearchParams({
    action: "channel.outbound", page: String(auditOutboundPageNo), size: String(AUDIT_MODULE_SIZE),
  });
  if (amEl.outbound.period.value) params.set("from", amFrom(amEl.outbound.period.value));
  if (amEl.outbound.actor.value.trim()) params.set("actor", amEl.outbound.actor.value.trim());
  let data;
  try {
    const res = await fetch("/api/v1/audit?" + params).then(r => r.json());
    data = res && res.data;
  } catch (e) {
    data = null;
  }
  if (!data) return;
  auditOutboundPageNo = data.page;
  amEl.outbound.empty.hidden = data.items.length > 0;
  amEl.outbound.rows.replaceChildren(...data.items.map(e => {
    const tr = document.createElement("tr");
    const result = document.createElement("span");
    result.className = "audit-result" + (e.result === "failure" ? " is-failure" : "");
    result.textContent = e.result === "failure" ? L("au.resultFailure") : L("au.resultSuccess");
    tr.append(amCell(e.at ? new Date(e.at).toLocaleString() : "—"),
      amCell(e.actorName || e.actor || "—"),
      amCell(e.targetName || "—"),
      amCell(amOriginLabel(amOrigin(e.detail))),
      amCell(result),
      amCell(amOutboundText(e.detail) || "—"));
    return tr;
  }));
  const pages = Math.max(1, Math.ceil(data.total / data.size));
  amEl.outbound.pager.hidden = pages <= 1;
  amEl.outbound.pagerInfo.textContent = L("auditPage.outboundPager", { total: data.total, page: data.page, pages });
  amEl.outbound.prev.disabled = data.page <= 1;
  amEl.outbound.next.disabled = data.page >= pages;
}

async function loadAuditMessages() {
  const params = new URLSearchParams({
    page: String(auditMessagesPageNo), size: String(AUDIT_MODULE_SIZE),
  });
  if (amEl.messages.period.value) params.set("from", amFrom(amEl.messages.period.value));
  if (amEl.messages.owner.value.trim()) params.set("owner", amEl.messages.owner.value.trim());
  let data;
  try {
    const res = await fetch("/api/v1/admin/inbox/messages?" + params).then(r => r.json());
    data = res && res.data;
  } catch (e) {
    data = null;
  }
  if (!data) return;
  auditMessagesPageNo = data.page;
  amEl.messages.empty.hidden = data.items.length > 0;
  amEl.messages.rows.replaceChildren(...data.items.map(m => {
    const tr = document.createElement("tr");
    tr.append(amCell(m.receivedAt ? new Date(m.receivedAt).toLocaleString() : "—"),
      amCell(amChannelLabel(m.channel)),
      amCell(m.chatName || "—"),
      amCell(m.senderName || "—"),
      amCell(m.text || ""),
      amCell(m.owner || "—"),
      amCell(m.projectId || "—"));
    return tr;
  }));
  const pages = Math.max(1, Math.ceil(data.total / data.size));
  amEl.messages.pager.hidden = pages <= 1;
  amEl.messages.pagerInfo.textContent = L("auditPage.messagesPager", { total: data.total, page: data.page, pages });
  amEl.messages.prev.disabled = data.page <= 1;
  amEl.messages.next.disabled = data.page >= pages;
}

/** The channel key as people read it; falls back to the raw key. */
function amChannelLabel(key) {
  const label = L("chan.name." + key);
  return label === "chan.name." + key ? (key || "—") : label;
}

const AUDIT_MODULE_PANELS = ["signins", "mcp", "outbound", "messages"];
let auditModulePanel = "signins";

/** One of the Audit sub-pages: the sidebar sub-item (#audit/signins, #audit/mcp, #audit/outbound) picks the panel. */
function showAuditModulePanel(panel) {
  if (!AUDIT_MODULE_PANELS.includes(panel)) panel = "signins";
  if (!isAdmin && panel !== "signins") panel = "signins"; // a member sees their own sign-ins only
  auditModulePanel = panel;
  if (currentView === "audit") setDetailHash("audit", panel);
  document.querySelectorAll('[data-pane="audit"] [data-audit-panel]').forEach(p => {
    p.hidden = p.dataset.auditPanel !== panel;
  });
  if (panel === "signins") loadAuditSignins();
  else if (panel === "mcp") loadAuditMcpCalls();
  else if (panel === "outbound") loadAuditOutbound();
  else loadAuditMessages();
}

/** Entered the Audit page: members only have sign-ins, and no person filter (the server narrows them). */
function loadAuditModule(detail) {
  if (amEl.signin.actorField) amEl.signin.actorField.hidden = !isAdmin;
  if (amEl.mcpNav) amEl.mcpNav.hidden = !isAdmin;
  if (amEl.outboundNav) amEl.outboundNav.hidden = !isAdmin;
  if (amEl.messagesNav) amEl.messagesNav.hidden = !isAdmin;
  const fromHash = hashState().view === "audit" ? hashState().detail : null;
  showAuditModulePanel(detail || fromHash || auditModulePanel);
}

function amSearchOnEnter(input, run) {
  input.addEventListener("keydown", e => {
    if (e.key === "Enter") { e.preventDefault(); run(); }
  });
}

if (amEl.signin.period) {
  amEl.signin.period.addEventListener("change", () => { auditSigninPageNo = 1; loadAuditSignins(); });
  amEl.signin.search.addEventListener("click", () => { auditSigninPageNo = 1; loadAuditSignins(); });
  amSearchOnEnter(amEl.signin.actor, () => { auditSigninPageNo = 1; loadAuditSignins(); });
  amEl.signin.prev.addEventListener("click", () => { auditSigninPageNo--; loadAuditSignins(); });
  amEl.signin.next.addEventListener("click", () => { auditSigninPageNo++; loadAuditSignins(); });
  /* The same filters, as a download; the server narrows a member to their own sign-ins. */
  amEl.signin.exportBtn.addEventListener("click", () => {
    const params = new URLSearchParams({ action: "auth.login", format: "csv", limit: "1000" });
    if (amEl.signin.period.value) params.set("from", amFrom(amEl.signin.period.value));
    if (isAdmin && amEl.signin.actor.value.trim()) params.set("actor", amEl.signin.actor.value.trim());
    window.location = "/api/v1/audit/export?" + params;
  });
}

if (amEl.mcp.period) {
  amEl.mcp.period.addEventListener("change", () => { auditMcpPageNo = 1; loadAuditMcpCalls(); });
  amEl.mcp.status.addEventListener("change", () => { auditMcpPageNo = 1; loadAuditMcpCalls(); });
  amEl.mcp.search.addEventListener("click", () => { auditMcpPageNo = 1; loadAuditMcpCalls(); });
  amSearchOnEnter(amEl.mcp.tool, () => { auditMcpPageNo = 1; loadAuditMcpCalls(); });
  amSearchOnEnter(amEl.mcp.user, () => { auditMcpPageNo = 1; loadAuditMcpCalls(); });
  amEl.mcp.prev.addEventListener("click", () => { auditMcpPageNo--; loadAuditMcpCalls(); });
  amEl.mcp.next.addEventListener("click", () => { auditMcpPageNo++; loadAuditMcpCalls(); });
}

if (amEl.messages.period) {
  amEl.messages.period.addEventListener("change", () => { auditMessagesPageNo = 1; loadAuditMessages(); });
  amEl.messages.search.addEventListener("click", () => { auditMessagesPageNo = 1; loadAuditMessages(); });
  amSearchOnEnter(amEl.messages.owner, () => { auditMessagesPageNo = 1; loadAuditMessages(); });
  amEl.messages.prev.addEventListener("click", () => { auditMessagesPageNo--; loadAuditMessages(); });
  amEl.messages.next.addEventListener("click", () => { auditMessagesPageNo++; loadAuditMessages(); });
  amEl.messages.exportBtn.addEventListener("click", () => {
    const params = new URLSearchParams({ limit: "5000" });
    if (amEl.messages.period.value) params.set("from", amFrom(amEl.messages.period.value));
    if (amEl.messages.owner.value.trim()) params.set("owner", amEl.messages.owner.value.trim());
    window.location = "/api/v1/admin/inbox/messages/export?" + params;
  });
}

if (amEl.outbound.period) {
  amEl.outbound.period.addEventListener("change", () => { auditOutboundPageNo = 1; loadAuditOutbound(); });
  amEl.outbound.search.addEventListener("click", () => { auditOutboundPageNo = 1; loadAuditOutbound(); });
  amSearchOnEnter(amEl.outbound.actor, () => { auditOutboundPageNo = 1; loadAuditOutbound(); });
  amEl.outbound.prev.addEventListener("click", () => { auditOutboundPageNo--; loadAuditOutbound(); });
  amEl.outbound.next.addEventListener("click", () => { auditOutboundPageNo++; loadAuditOutbound(); });
  amEl.outbound.exportBtn.addEventListener("click", () => {
    const params = new URLSearchParams({ action: "channel.outbound", format: "csv", limit: "1000" });
    if (amEl.outbound.period.value) params.set("from", amFrom(amEl.outbound.period.value));
    if (amEl.outbound.actor.value.trim()) params.set("actor", amEl.outbound.actor.value.trim());
    window.location = "/api/v1/audit/export?" + params;
  });
}
