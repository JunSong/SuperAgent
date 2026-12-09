// SuperAgent UI — Connectors: how the company links to outside systems, each employee's own authorization,
// toasts and the OAuth return. Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

// ---------- connectors ----------
// Administrators add and edit connectors; everyone authorizes the ones that act as them (a personal token,
// their own GitHub account, their Feishu account). Agents only get a connector once that is in place.
const connSend = (method, url, body) => fetch(url, {
  method, headers: { "Content-Type": "application/json" }, body: body === undefined ? undefined : JSON.stringify(body),
}).then(kbJson);

Object.assign(api, {
  listConnectors: () => fetch("/api/v1/connectors").then(kbJson),
  createConnector: body => connSend("POST", "/api/v1/connectors", body),
  createJiraConnector: body => connSend("POST", "/api/v1/connectors/jira", body),
  updateConnector: (id, body) => connSend("PUT", "/api/v1/connectors/" + id, body),
  deleteConnector: id => connSend("DELETE", "/api/v1/connectors/" + id),
  setConnectorEnabled: (id, enabled) => connSend("PUT", "/api/v1/connectors/" + id + "/enabled", { enabled }),
  saveConnectorToken: (id, token, account) => connSend("PUT", "/api/v1/connectors/" + id + "/token", { token, account }),
  revokeConnector: id => connSend("DELETE", "/api/v1/connectors/" + id + "/token"),
  connectorBindCode: id => connSend("POST", "/api/v1/connectors/" + id + "/bind-code"),
  connectorTools: (id, refresh) => fetch("/api/v1/connectors/" + encodeURIComponent(id) + "/tools"
    + (refresh ? "?refresh=true" : "")).then(kbJson),
});

const cel = {
  rows: document.getElementById("connectorRows"),
  tabs: document.getElementById("connectorCategoryTabs"),
  empty: document.getElementById("connectorsEmpty"),
  modal: document.getElementById("connectorModal"),
  form: document.getElementById("connectorForm"),
  title: document.getElementById("connectorModalTitle"),
  name: document.getElementById("cfName"),
  category: document.getElementById("cfCategory"),
  description: document.getElementById("cfDescription"),
  transport: document.getElementById("cfTransport"),
  authMethod: document.getElementById("cfAuthMethod"),
  endpoint: document.getElementById("cfEndpoint"),
  token: document.getElementById("cfToken"),
  tokenField: document.getElementById("cfTokenField"),
  tokenEnv: document.getElementById("cfTokenEnv"),
  tokenEnvField: document.getElementById("cfTokenEnvField"),
  secretKept: document.getElementById("cfSecretKept"),
  product: document.getElementById("cfProduct"),
  productField: document.getElementById("cfProductField"),
  site: document.getElementById("cfSite"),
  siteField: document.getElementById("cfSiteField"),
  mcpSection: document.getElementById("cfMcpSection"),
  enabled: document.getElementById("cfEnabled"),
  required: document.getElementById("cfRequired"),
  error: document.getElementById("cfError"),
  submit: document.getElementById("cfSubmit"),
  tokenModal: document.getElementById("connTokenModal"),
  tokenForm: document.getElementById("connTokenForm"),
  tokenTitle: document.getElementById("connTokenTitle"),
  tokenInput: document.getElementById("connTokenInput"),
  tokenError: document.getElementById("connTokenError"),
  tokenHint: document.getElementById("connTokenHint"),
  tokenWhere: document.getElementById("connTokenWhere"),
  tokenLink: document.getElementById("connTokenLink"),
  tokenAccountField: document.getElementById("connTokenAccountField"),
  tokenAccount: document.getElementById("connTokenAccount"),
};
let editing = null;
let tokenFor = null;

// What a connector stands for, in the order the page shows them; "all" first and picked by default.
const CONNECTOR_TABS = ["all", "code", "docs", "collab", "infra", "system", "other"];
let connList = [];
let connTab = "all";

async function loadConnectors() {
  let list = [];
  try { list = (await api.listConnectors()) || []; } catch (e) { showToast(e.message, true); }
  connList = mergeParts(list);
  renderConnectorTabs();
  renderConnectorRows();
}

/** Whether a row shows under {@code tab}: one app, one row — its own category (Feishu / Lark's docs ride on it). */
function inTab(c, tab) {
  return tab === "all" || (c.category || "other") === tab || (c.tools && (c.tools.category || "other") === tab);
}

/** One tab per category that has something in it, plus All; each shows how many rows it holds. */
/** Reload what is in front of the reader: Integrations (apps and connectors in one list) or the Connectors page. */
async function reloadConnectors() {
  if (currentView === "integrations" && typeof loadIntegrations === "function") { await loadIntegrations(); return; }
  await loadConnectors();
}

function renderConnectorTabs() {
  const counts = {};
  const visible = connList.filter(c => c.enabled);
  CONNECTOR_TABS.forEach(key => { counts[key] = key === "all" ? visible.length : visible.filter(c => inTab(c, key)).length; });
  if (connTab !== "all" && !counts[connTab]) connTab = "all"; // its last connector went away
  [cel.tabs].filter(Boolean).forEach(strip => {
    strip.innerHTML = "";
    strip.hidden = connList.length === 0;
    CONNECTOR_TABS.forEach(key => {
      if (key !== "all" && !counts[key]) return;
      const active = key === connTab;
      const b = document.createElement("button");
      b.type = "button";
      b.setAttribute("role", "tab");
      b.className = "t-status-tab" + (active ? " is-active" : "");
      b.setAttribute("aria-selected", String(active));
      const name = document.createElement("span");
      name.textContent = L("conn.cat." + key);
      const n = document.createElement("span");
      n.className = "t-status-tab__count";
      n.textContent = counts[key];
      b.append(name, n);
      b.addEventListener("click", () => {
        if (active) return;
        connTab = key;
        renderConnectorTabs();
        renderConnectorRows();
      });
      strip.appendChild(b);
    });
  });
}

function renderConnectorRows() {
  const shown = connList.filter(c => c.enabled && inTab(c, connTab)); // a disabled connector is the administrator's business
  // The page everyone sees: connect or re-connect, nothing else. Setting one up is Admin → Integrations.
  cel.rows.replaceChildren(...shown.map(connectorRow));
  cel.empty.hidden = shown.length > 0;
}

/**
 * One row per app: Feishu messages and Feishu / Lark docs run on the same company app, and so do DingTalk messages
 * and DingTalk's tools. The parts ride along as {@code docs} / {@code tools}, so people see one row and configure one.
 */
function mergeParts(list) {
  const feishu = list.find(c => c.kind === "feishu");
  const docs = list.find(c => c.id === "feishu-docs");
  if (feishu && docs) {
    feishu.docs = docs;
    list = list.filter(c => c !== docs);
  }
  const dingtalk = list.find(c => c.kind === "dingtalk");
  const tools = list.find(c => c.id === "dingtalk-tools");
  if (dingtalk && tools) {
    dingtalk.tools = tools;
    list = list.filter(c => c !== tools);
  }
  return list;
}

// A recognisable mark per known service (matched on kind, name or command); anything else gets its initial.
const SVG_GITHUB = '<svg viewBox="0 0 16 16" aria-hidden="true"><path fill="currentColor" d="M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27.68 0 1.36.09 2 .27 1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.013 8.013 0 0016 8c0-4.42-3.58-8-8-8z"/></svg>';
const SVG_PLUG = '<svg viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M9 2v6M15 2v6M6 8h12v3a6 6 0 01-12 0V8zM12 17v5"/></svg>';
const CONNECTOR_MARKS = [
  { test: c => c.kind === "builtin", cls: "superagent", img: "/superagent-mark.png" },
  { test: c => /github/i.test(c.name + " " + (c.endpoint || "")), cls: "github", svg: SVG_GITHUB },
  { test: c => c.id === "gitee" || /gitee|码云/i.test(c.name + " " + (c.endpoint || "")), cls: "gitee", text: "G" },
  { test: c => c.kind === "feishu" || /feishu|lark|飞书/i.test(c.name), cls: "feishu", text: "飞" },
  { test: c => c.kind === "dingtalk" || /dingtalk|钉钉/i.test(c.name), cls: "dingtalk", text: "钉" },
  { test: c => c.kind === "wecom" || /wecom|企业微信/i.test(c.name), cls: "wecom", text: "企" },
  { test: c => /gitlab/i.test(c.name + " " + (c.endpoint || "")), cls: "gitlab", text: "GL" },
  { test: c => /confluence/i.test(c.name), cls: "atlassian", text: "C" },
  { test: c => c.id.startsWith("jira-") || /jira|atlassian|confluence/i.test(c.name + " " + (c.endpoint || "")), cls: "atlassian", text: "J" },
  { test: c => /notion/i.test(c.name + " " + (c.endpoint || "")), cls: "notion", text: "N" },
  { test: c => /slack/i.test(c.name + " " + (c.endpoint || "")), cls: "slack", text: "#" },
  { test: c => /postgres|mysql|sqlite|database|数据库/i.test(c.name + " " + (c.endpoint || "")), cls: "db", text: "DB" },
];

function connectorIcon(c) {
  const mark = CONNECTOR_MARKS.find(m => m.test(c));
  const icon = document.createElement("span");
  icon.className = "c-icon c-icon--" + (mark ? mark.cls : "generic");
  if (mark && mark.img) {
    const img = document.createElement("img");
    img.src = mark.img;
    img.alt = "";
    icon.appendChild(img);
  } else if (mark && mark.svg) icon.innerHTML = mark.svg; // our own constant markup, never data from the server
  else if (mark) icon.textContent = mark.text;
  else if (c.name && c.name.trim()) icon.textContent = c.name.trim().charAt(0).toUpperCase();
  else icon.innerHTML = SVG_PLUG;
  return icon;
}

/** The name cell: icon, name, the built-in tag, and (admins) the command or address it runs. */
function connectorNameCell(c, withConfig = true) {
  const name = document.createElement("td");
  name.className = "c-name c-name--icon";
  const text = document.createElement("div");
  text.className = "c-name__text";
  text.appendChild(document.createTextNode(c.docs ? L("conn.feishuMergedName") : c.name));
  const builtin = c.kind === "builtin"; // SuperAgent's own MCP: shown, never edited
  // No description in the table: the name says what it is. A longer note (and a custom connector's own) is a tooltip.
  const note = builtin ? L("conn.builtinDesc") : c.docs ? L("conn.feishuMergedDesc")
    : c.tools ? L("conn.dingtalkMergedDesc") : c.description;
  if (note) text.title = note;
  const config = withConfig ? c.endpoint : null; // admins only: null for everyone else
  if (config) {
    const wrap = document.createElement("small");
    const code = document.createElement("code");
    code.textContent = config;
    wrap.appendChild(code);
    text.appendChild(wrap);
  }
  const nameCell = document.createElement("div");
  nameCell.className = "c-name__cell";
  nameCell.append(connectorIcon(c), text);
  name.appendChild(nameCell);
  return name;
}

/** Where a connector comes from: with the system, or added by an administrator. */
function sourceCell(c) {
  const td = document.createElement("td");
  td.className = "conn-type";
  td.textContent = L(c.kind === "builtin" || c.system ? "conn.sourceBuiltin" : "conn.sourceAdded");
  return td;
}

/** Who authorizes it: the company once (required), or each employee (optional). */
function typeCell(c) {
  const td = document.createElement("td");
  td.className = "conn-type";
  td.textContent = L(c.required ? "conn.required" : "conn.optional");
  td.title = L(c.required ? "conn.requiredHint" : "conn.optionalHint");
  return td;
}

/** A token each person enters themselves (their own GitLab, Jira or Confluence token), not one the company sets. */
function ownToken(c) {
  return c.needsAuthorization && (c.authMethod === "personal_token" || c.authMethod === "shared_and_personal");
}

/** A person's own state, in a word: connected, not yet, or waiting for an administrator. */
function employeeState(c) {
  // What a person authorizes on a merged row is its own part (Feishu docs are theirs; messages are linked by phone).
  const part = c.docs && c.docs.needsAuthorization ? c.docs : c;
  const td = document.createElement("td");
  td.className = "conn-status";
  const say = (t, muted) => {
    const span = document.createElement("span");
    span.className = "status" + (muted ? "" : " is-connected");
    const dot = document.createElement("span");
    dot.className = "status__dot";
    span.append(dot, document.createTextNode(t));
    td.appendChild(span);
  };
  if (!c.enabled || !part.enabled) { say("—", true); return td; }
  if (isMessaging(c)) {
    if (c.authorized) { say(L("conn.feishuLinked")); return td; }
    say(c.setUp === false ? L("conn.notSetUp") : L("conn.autoLink"), true);
    return td;
  }
  if (part !== c) { // the merged row's own authorization (Feishu docs)
    if (!part.oauthConfigured) { say(L("conn.notSetUp"), true); return td; }
    say(part.authorized ? L("conn.status.connected") : L("conn.status.notConnected"), !part.authorized);
    return td;
  }
  if (ownToken(part)) {
    if (part.setUp === false) { say(L("conn.notSetUp"), true); return td; } // e.g. no Confluence site yet
    say(part.authorized ? L("conn.status.connected") : L("conn.status.notConnected"), !part.authorized);
    return td;
  }
  // Required, or a token the administrator sets up for the company: not the person's to authorize.
  const personal = !part.required && part.authMethod === "oauth" && part.needsAuthorization;
  if (!personal) {
    say(part.authorized ? L("conn.status.connected") : L("conn.notSetUp"), !part.authorized);
    return td;
  }
  if (!part.oauthConfigured) { say(L("conn.notSetUp"), true); return td; }
  say(part.authorized ? L("conn.status.connected") : L("conn.status.notConnected"), !part.authorized);
  return td;
}

/**
 * The one thing a person does with a connector. The button is always there; when the administrator hasn't set the
 * system up yet, clicking says so — a missing button would leave people guessing.
 */
function employeeAction(c) {
  const part = c.docs && c.docs.needsAuthorization ? c.docs : c;
  const td = document.createElement("td");
  td.className = "ctable__actions-col";
  if (!c.enabled || !part.enabled) return td;
  const cell = document.createElement("div");
  cell.className = "cell-actions";
  const notReady = () => showToast(L("conn.notReady"), true);
  const add = (labelKey, onClick, ghost) => cell.appendChild(primaryBtn(L(labelKey), onClick, ghost));
  const disconnect = () => cell.appendChild(linkBtn(L("conn.disconnect"), () => revoke(part), "link-btn--muted"));

  if (isMessaging(c)) { // linking themselves to the company app
    if (!c.authorized) add(c.bindCode ? "conn.newCode" : "conn.connect", () => c.setUp === false ? notReady() : newBindCode(c));
    td.appendChild(cell);
    return td;
  }
  if (part !== c) { // Feishu docs: the employee's own OAuth
    if (part.authorized) {
      add("conn.reconnect", () => oauthConnect(part), true);
      disconnect();
    } else {
      add("conn.connect", () => part.oauthConfigured ? oauthConnect(part) : notReady());
    }
    td.appendChild(cell);
    return td;
  }
  if (ownToken(part)) {
    if (part.setUp === false) add("conn.connect", notReady);
    else if (part.authorized) {
      add("conn.changeToken", () => openTokenModal(part), true);
      disconnect();
    } else add("conn.enterToken", () => openTokenModal(part));
    td.appendChild(cell);
    return td;
  }
  // Required, or a token the administrator sets up: nothing for this person to do once it is in place.
  const personal = !part.required && part.authMethod === "oauth" && part.needsAuthorization;
  if (!personal) {
    if (!part.authorized) add("conn.connect", notReady);
    td.appendChild(cell);
    return td;
  }
  if (part.authorized) {
    add("conn.reconnect", () => oauthConnect(part), true);
    disconnect();
  } else {
    add("conn.connect", () => part.oauthConfigured ? oauthConnect(part) : notReady());
  }
  td.appendChild(cell);
  return td;
}

/** What a person sees on Resources → Connectors: what it is, whether it's connected, and connect / re-connect. */
function connectorRow(c) {
  const tr = document.createElement("tr");
  tr.dataset.id = c.id;
  tr.append(connectorNameCell(c), typeCell(c), employeeState(c), employeeAction(c));
  return tr;
}

/** Company apps whose connector lives on the same row: github, gitee, feishu, dingtalk, wecom. */
const APP_CONNECTORS = new Set(["github", "gitee", "feishu", "dingtalk", "wecom"]);

/**
 * Admin → Integrations, one list: the apps' rows come from integrations.js; their connector's switches join them
 * (a Feishu app carries the docs switch, DingTalk carries its tools), and connectors with no company app get rows of
 * their own in the same table. One row per thing to configure, nothing twice.
 */
function renderAdminConnectorRows(tbody, apps) {
  (apps || []).forEach(i => {
    const tr = tbody.querySelector('tr[data-key="' + i.key + '"]');
    const c = connList.find(x => x.kind === i.key || x.id === i.key);
    if (!tr || !c) return;
    const act = tr.lastElementChild && tr.lastElementChild.querySelector(".cell-actions");
    if (!act) return;
    const part = c.docs || c.tools || c; // the stored connector behind the app
    const typeTd = tr.querySelector(".int-type");
    if (typeTd) {
      typeTd.textContent = L(c.required ? "conn.required" : "conn.optional");
      typeTd.title = L(c.required ? "conn.requiredHint" : "conn.optionalHint");
    }
    if (canSeeTools(part)) act.appendChild(linkBtn(L("conn.tools"), () => openConnTools(part)));
    if (part.system && part.kind === "mcp") {
      act.appendChild(systemSwitch(part, c.docs ? L("conn.part.docs") : null));
    }
  });
  connList.filter(c => !APP_CONNECTORS.has(c.kind) && !APP_CONNECTORS.has(c.id))
    .forEach(c => tbody.appendChild(connectorSettingsRow(c)));
}

/** A connector with no company app, as a row of the Integrations table: what it is, its state, where it points, controls. */
function connectorSettingsRow(c) {
  const tr = document.createElement("tr");
  tr.dataset.id = c.id;
  const name = connectorNameCell(c, false);

  const status = document.createElement("td");
  const state = connState(c);
  const st = document.createElement("span");
  st.className = "status" + (state === "connected" || state === "ready" ? " is-connected" : "") + (state === "error" ? " is-error" : "");
  const dot = document.createElement("span");
  dot.className = "status__dot";
  st.append(dot, document.createTextNode(L("conn.status." + state)));
  if (c.lastError) st.title = c.lastError;
  status.appendChild(st);
  if (c.needsAuthorization) {
    const n = document.createElement("small");
    n.className = "conn-count";
    n.textContent = L("conn.authorizedCount", { n: c.authorizedCount });
    status.appendChild(n);
  }

  const settings = document.createElement("td");
  settings.className = "int-config";
  if (c.endpoint) {
    const code = document.createElement("code");
    code.textContent = c.endpoint;
    settings.appendChild(code);
  } else {
    settings.textContent = "—";
  }

  const actions = document.createElement("td");
  const cell = document.createElement("div");
  cell.className = "cell-actions";
  actions.appendChild(cell);
  if (canSeeTools(c)) cell.appendChild(linkBtn(L("conn.tools"), () => openConnTools(c)));
  if (c.kind === "mcp" && c.system) {
    cell.appendChild(systemSwitch(c));
  } else if (c.kind === "mcp") {
    const edit = linkBtn("✎", () => openConnectorModal(c), "link-btn--muted");
    edit.title = L("common.edit");
    const del = linkBtn("×", () => deleteConnector(c), "link-btn--danger");
    del.title = L("common.delete");
    cell.append(edit, del);
  }
  tr.append(name, sourceCell(c), typeCell(c), status, settings, actions);
  return tr;
}

/** On/off for a connector that comes with the system: it isn't edited or deleted, only turned on and off. */
function systemSwitch(c, label) {
  const sw = document.createElement("label");
  sw.className = "conn-switch";
  sw.title = L(c.enabled ? "conn.disable" : "conn.enable");
  const box = document.createElement("input");
  box.type = "checkbox";
  box.setAttribute("role", "switch");
  box.checked = box.defaultChecked = c.enabled;
  box.setAttribute("aria-label", label ? label + " " + L("conn.enabledLabel") : L("conn.enabledLabel"));
  box.addEventListener("change", async () => {
    try { await api.setConnectorEnabled(c.id, box.checked); await reloadConnectors(); }
    catch (e) { box.checked = !box.checked; showToast(e.message, true); }
  });
  const word = document.createElement("span");
  word.textContent = (label ? label + " " : "") + L(c.enabled ? "conn.on" : "conn.off");
  sw.append(box, word);
  return sw;
}

/** One labelled part of a merged row's "mine" cell (messages, docs). */
function connPart(label, body) {
  const part = document.createElement("div");
  part.className = "conn-part";
  const head = document.createElement("span");
  head.className = "conn-part__label";
  head.textContent = label;
  part.append(head, body);
  return part;
}

/** Feishu and DingTalk: messaging apps the company sets up once; each employee is linked, not authorized. */
const isMessaging = c => c.kind === "feishu" || c.kind === "dingtalk" || c.kind === "wecom";

/** disabled · connected / connecting / error (Feishu's live connection) · noToken (company token missing) · ready */
function connState(c) {
  if (!c.enabled) return "disabled";
  if (c.setUp === false) return "notSetUp"; // the OAuth app or the Confluence site isn't set under System Settings
  if (isMessaging(c) || c.kind === "builtin") return c.status || "connecting";
  if (c.authMethod === "shared_token" && !c.authorized) return "noToken";
  // companySecretSet is for administrators: only they are told the service account is missing
  if (c.authMethod === "shared_and_personal" && isAdmin && !c.companySecretSet) return "noServiceAccount";
  return "ready";
}

/** The viewer's own authorization for one connector, with what they can do about it. */
function myAuthorization(c) {
  const box = document.createElement("div");
  box.className = "conn-mine";
  const text = (t, muted) => {
    const s = document.createElement("span");
    s.className = muted ? "conn-mine__muted" : "conn-mine__ok";
    s.textContent = t;
    box.appendChild(s);
  };
  if (!c.needsAuthorization || !c.enabled) {
    text(c.enabled ? L("conn.notNeeded") : "—", true);
    return box;
  }
  if (isMessaging(c)) {
    if (c.authorized) { text(L("conn.feishuLinked")); return box; }
    if (c.bindCode) {
      const hint = document.createElement("span");
      hint.className = "conn-bind";
      hint.append(document.createTextNode(L(c.kind === "dingtalk" ? "conn.bindHintDingtalk" : c.kind === "wecom" ? "conn.bindHintWecom" : "conn.bindHint") + " "));
      const code = document.createElement("code");
      code.textContent = L("conn.bindWord") + " " + c.bindCode;
      hint.appendChild(code);
      box.append(hint, linkBtn(L("conn.newCode"), () => newBindCode(c)));
    } else {
      text(L("conn.autoLink"), true);
      box.appendChild(linkBtn(L("conn.getCode"), () => newBindCode(c)));
    }
    return box;
  }
  if (c.setUp === false && c.authMethod !== "oauth") {
    text(L("conn.notSetUp"), true);
    if (isAdmin) box.appendChild(linkBtn(L("conn.goSetUp"), () => setView("integrations")));
    return box;
  }
  if (c.authMethod === "oauth") {
    if (!c.oauthConfigured) {
      // The company app isn't set up yet: nobody can authorize until an administrator does.
      text(L("conn.notSetUp"), true);
      if (isAdmin) box.appendChild(linkBtn(L("conn.goSetUp"), () => setView("integrations")));
      return box;
    }
    if (c.authorized) {
      text(c.account ? "@" + c.account : L("conn.tokenSet"));
      box.appendChild(linkBtn(L("conn.revoke"), () => revoke(c), "link-btn--muted"));
    } else {
      box.appendChild(primaryBtn(L("conn.authorize"), () => oauthConnect(c)));
    }
    return box;
  }
  if (c.authorized) {
    text(c.account ? "@" + c.account : L("conn.tokenSet"));
    box.append(linkBtn(L("conn.changeToken"), () => openTokenModal(c)), linkBtn(L("conn.revoke"), () => revoke(c), "link-btn--muted"));
  } else {
    if (c.authMethod === "shared_and_personal") text(L("conn.personalMissing"), true);
    box.appendChild(primaryBtn(L("conn.enterToken"), () => openTokenModal(c)));
  }
  return box;
}

function linkBtn(text, onClick, extra) {
  const b = document.createElement("button");
  b.type = "button";
  b.className = "link-btn" + (extra ? " " + extra : "");
  b.textContent = text;
  b.addEventListener("click", onClick);
  return b;
}

function primaryBtn(text, onClick, ghost) {
  const b = document.createElement("button");
  b.type = "button";
  b.className = "btn-connect" + (ghost ? " btn-connect--ghost" : "");
  b.textContent = text;
  b.addEventListener("click", onClick);
  return b;
}

async function connectorAction(fn) {
  try { await fn(); } catch (e) { showToast(e.message, true); }
  await reloadConnectors();
}

const newBindCode = c => connectorAction(() => api.connectorBindCode(c.id));
const revoke = c => connectorAction(() => api.revokeConnector(c.id));

async function deleteConnector(c) {
  if (!window.confirm(L("conn.deleteConfirm", { name: c.name }))) return;
  await connectorAction(() => api.deleteConnector(c.id));
}

// ---------- capabilities: the tools a connector's MCP server lists, under the viewer's own authorization ----------

/** Only once it can work for the viewer: on, set up, and authorized by them (or needing nobody's authorization). */
function canSeeTools(c) {
  if (!c.enabled) return false;
  if (c.kind === "builtin") return true;
  if (c.kind === "dingtalk") return true;
  if (c.kind !== "mcp") return false;
  if (c.authMethod === "oauth" && !c.oauthConfigured) return false;
  if (c.setUp === false) return false;
  return c.authorized;
}

const ctEl = {
  drawer: document.getElementById("connToolsDrawer"),
  title: document.getElementById("connToolsTitle"),
  meta: document.getElementById("connToolsMeta"),
  list: document.getElementById("connToolsList"),
  refresh: document.getElementById("connToolsRefresh"),
};
let ctFor = null;

function openConnTools(c) {
  if (currentView === "connectors") setDetailHash("connectors", c.id);
  ctFor = c;
  ctEl.title.textContent = L("conn.toolsTitle", { name: c.name });
  ctEl.drawer.hidden = false;
  loadConnTools(false);
}

async function loadConnTools(refresh) {
  const c = ctFor;
  ctEl.list.replaceChildren();
  ctEl.meta.classList.remove("is-error");
  // A local server may first download its package: say so instead of looking stuck.
  ctEl.meta.textContent = L(c.transport === "stdio" && c.kind === "mcp" ? "conn.toolsLoadingSlow" : "conn.toolsLoading");
  ctEl.refresh.disabled = true;
  try {
    const r = await api.connectorTools(c.id, refresh);
    if (ctFor !== c) return;
    if (r.error) {
      ctEl.meta.textContent = L("conn.toolsError", { msg: r.error });
      ctEl.meta.classList.add("is-error");
      return;
    }
    ctEl.meta.textContent = r.tools.length
      ? L("conn.toolsCount", { n: r.tools.length, when: formatDateTime(r.fetchedAt) })
      : (r.note || L("conn.toolsNone"));
    ctEl.list.replaceChildren(...r.tools.map(connToolRow));
  } catch (e) {
    if (ctFor !== c) return;
    ctEl.meta.textContent = e.message;
    ctEl.meta.classList.add("is-error");
  } finally {
    if (ctFor === c) ctEl.refresh.disabled = false;
  }
}

function connToolRow(t) {
  const row = document.createElement("div");
  row.className = "ct-tool";
  const head = document.createElement("div");
  head.className = "ct-tool__head";
  const name = document.createElement("span");
  name.className = "ct-tool__name";
  name.textContent = t.name;
  head.appendChild(name);
  if (t.title && t.title !== t.name) {
    const title = document.createElement("span");
    title.className = "ct-tool__title";
    title.textContent = t.title;
    head.appendChild(title);
  }
  // The server's own hints; a tool that gives none is left unmarked rather than guessed at.
  const badge = (key, cls) => {
    const b = document.createElement("span");
    b.className = "ct-badge " + cls;
    b.textContent = L(key);
    b.title = L(key + "Hint");
    head.appendChild(b);
  };
  if (t.readOnly === true) badge("conn.toolRead", "ct-badge--read");
  else if (t.destructive === true) badge("conn.toolDanger", "ct-badge--danger");
  else if (t.readOnly === false) badge("conn.toolWrite", "");
  row.appendChild(head);
  if (t.description) {
    const d = document.createElement("p");
    d.className = "ct-tool__desc";
    d.textContent = t.description;
    d.title = t.description;
    row.appendChild(d);
  }
  if (t.params && t.params.length) {
    const box = document.createElement("details");
    box.className = "ct-params";
    const sum = document.createElement("summary");
    sum.textContent = L("conn.toolParams", { n: t.params.length });
    const ul = document.createElement("ul");
    t.params.forEach(p => {
      const li = document.createElement("li");
      const code = document.createElement("code");
      code.textContent = p.name;
      li.appendChild(code);
      if (p.type) li.appendChild(document.createTextNode(" · " + p.type));
      if (p.required) {
        const req = document.createElement("span");
        req.className = "ct-req";
        req.textContent = L("conn.toolRequired");
        li.appendChild(req);
      }
      if (p.description) li.appendChild(document.createTextNode(" — " + p.description));
      ul.appendChild(li);
    });
    box.append(sum, ul);
    row.appendChild(box);
  }
  return row;
}

ctEl.refresh.addEventListener("click", () => loadConnTools(true));
function closeConnTools() {
  ctEl.drawer.hidden = true;
  ctFor = null;
  if (currentView === "connectors") setDetailHash("connectors", null);
}
ctEl.drawer.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", closeConnTools));

// ---------- the admin's add / edit form ----------

function openConnectorModal(c) {
  editing = c;
  cel.title.textContent = L(c ? "conn.modalEdit" : "conn.modalAdd");
  cel.name.value = c ? c.name : "";
  cel.category.value = c && c.category ? c.category : "other";
  cel.description.value = c && c.description ? c.description : "";
  cel.transport.value = c ? c.transport : "stdio";
  // OAuth exists only for the built-in GitHub connector, so it's offered only while editing that one.
  const oauthOpt = cel.authMethod.querySelector('option[value="oauth"]');
  oauthOpt.hidden = !(c && c.authMethod === "oauth");
  cel.authMethod.value = c ? c.authMethod : "none";
  cel.endpoint.value = c && c.endpoint ? c.endpoint : "";
  cel.tokenEnv.value = c && c.tokenEnv ? c.tokenEnv : "";
  cel.token.value = "";
  cel.secretKept.hidden = !(c && c.companySecretSet);
  cel.enabled.checked = c ? c.enabled : true;
  cel.required.checked = c ? !!c.required : false;
  const jiraType = c ? (c.id.startsWith("jira-cloud-") ? "jira-cloud" : c.id.startsWith("jira-dc-") ? "jira-dc" : "") : "";
  cel.product.value = jiraType;
  cel.product.disabled = !!c; // the type is fixed once created
  cel.site.value = jiraType === "jira-dc" && c.site ? c.site : "";
  cel.error.hidden = true;
  syncConnectorForm();
  cel.modal.hidden = false;
  cel.name.focus();
}

/** Shows the fields that apply to the chosen transport and authorization. */
function syncConnectorForm() {
  const jira = !!cel.product.value;
  cel.mcpSection.hidden = jira; // a Jira connector runs one fixed way: nothing to fill in but the site
  cel.siteField.hidden = cel.product.value !== "jira-dc";
  const auth = cel.authMethod.value;
  cel.tokenField.hidden = auth !== "shared_token" && auth !== "shared_and_personal";
  cel.tokenEnvField.hidden = cel.transport.value !== "stdio" || auth === "none";
}
[cel.transport, cel.authMethod, cel.product].forEach(s => s.addEventListener("change", syncConnectorForm));

function closeConnectorModal() { cel.modal.hidden = true; }

/** A Jira connector's edit takes the site as its endpoint; the rest of the form doesn't apply to it. */
function jiraEdit(body) {
  return body.product ? { name: body.name, description: body.description, enabled: body.enabled, required: body.required,
    endpoint: body.siteUrl,
    category: body.category } : body;
}

cel.form.addEventListener("submit", async e => {
  e.preventDefault();
  const body = { name: cel.name.value.trim(), description: cel.description.value.trim(), transport: cel.transport.value,
    authMethod: cel.authMethod.value, endpoint: cel.endpoint.value.trim(), tokenEnv: cel.tokenEnv.value.trim(),
    secret: cel.token.value, enabled: cel.enabled.checked, required: cel.required.checked, product: cel.product.value || null,
    category: cel.category.value };
  if (cel.product.value === "jira-dc") body.siteUrl = cel.site.value.trim();
  cel.submit.disabled = true;
  cel.error.hidden = true;
  try {
    if (editing) await api.updateConnector(editing.id, jiraEdit(body));
    else if (body.product) await api.createJiraConnector(body);
    else await api.createConnector(body);
    closeConnectorModal();
    showToast(L("conn.saved"), false);
    await reloadConnectors();
  } catch (err) {
    cel.error.textContent = err.message;
    cel.error.hidden = false;
  } finally {
    cel.submit.disabled = false;
  }
});

document.getElementById("addConnectorBtn").addEventListener("click", () => openConnectorModal(null));

// ---------- an employee's own token ----------

function openTokenModal(c) {
  tokenFor = c;
  cel.tokenTitle.textContent = L("conn.tokenTitle", { name: c.name });
  cel.tokenInput.value = "";
  cel.tokenError.hidden = true;
  // Confluence: Cloud signs in with the email and an API token, a self-hosted site with a personal access token.
  const jiraDc = c.id.startsWith("jira-dc-");
  const site = c.site;
  cel.tokenHint.textContent = L(jiraDc ? "conn.jiraHint" : site ? (c.needsAccount ? "conn.confluenceHintCloud" : "conn.confluenceHintServer") : "conn.tokenHint",
    { site: site || "" });
  cel.tokenWhere.hidden = !site;
  if (site) {
    cel.tokenLink.href = c.needsAccount ? "https://id.atlassian.com/manage-profile/security/api-tokens"
      : site + "/plugins/personalaccesstokens/usertokens.action";
    cel.tokenLink.textContent = L(jiraDc ? "conn.jiraLink" : c.needsAccount ? "conn.confluenceLinkCloud" : "conn.confluenceLinkServer");
  }
  // GitLab: the address of the GitLab the token was made on (empty = gitlab.com); the token is only ever sent there.
  const gitlab = c.id === "gitlab";
  if (gitlab) cel.tokenHint.textContent = L("conn.gitlabHint");
  document.getElementById("connTokenAccountLabel").textContent = L(gitlab ? "conn.gitlabSite" : "conn.accountEmail");
  cel.tokenAccount.type = gitlab ? "url" : "email";
  cel.tokenAccount.placeholder = gitlab ? "https://gitlab.com" : "";
  cel.tokenAccountField.hidden = !c.needsAccount;
  cel.tokenAccount.required = !!c.needsAccount && !gitlab;
  cel.tokenAccount.value = c.needsAccount && c.account ? c.account : "";
  cel.tokenModal.hidden = false;
  (c.needsAccount && !gitlab && !cel.tokenAccount.value ? cel.tokenAccount : cel.tokenInput).focus();
}

cel.tokenForm.addEventListener("submit", async e => {
  e.preventDefault();
  try {
    await api.saveConnectorToken(tokenFor.id, cel.tokenInput.value, tokenFor.needsAccount ? cel.tokenAccount.value.trim() : null);
    cel.tokenModal.hidden = true;
    await reloadConnectors();
  } catch (err) {
    cel.tokenError.textContent = err.message;
    cel.tokenError.hidden = false;
  }
});

[cel.modal, cel.tokenModal].forEach(m => m.querySelectorAll("[data-close]")
  .forEach(x => x.addEventListener("click", () => { m.hidden = true; })));
document.addEventListener("keydown", e => {
  if (e.key !== "Escape") return;
  if (!cel.modal.hidden) closeConnectorModal();
  if (!cel.tokenModal.hidden) cel.tokenModal.hidden = true;
  if (!ctEl.drawer.hidden) closeConnTools();
});

// Full-page navigation to the provider's authorize endpoint (the built-in OAuth connectors' id is the provider:
// github, gitee); the server 302s to the provider and back.
function oauthConnect(c) {
  if (!c.oauthConfigured) {
    showToast(L("conn.oauthNotConfigured", { name: c.name }), true);
    return;
  }
  window.location.href = "/api/v1/oauth/" + encodeURIComponent(c.id.startsWith("jira-cloud-") ? "atlassian" : c.id) + "/authorize?connectorId=" + encodeURIComponent(c.id);
}

// ---------- toast + OAuth return ----------

const OAUTH_ERRORS = {
  not_configured: "oauth.err.not_configured",
  invalid_state: "oauth.err.invalid_state",
  exchange_failed: "oauth.err.exchange_failed",
  missing_code: "oauth.err.missing_code",
  access_denied: "oauth.err.access_denied",
  no_oauth_provider: "oauth.err.no_oauth_provider",
  unknown_connector: "oauth.err.unknown_connector",
};

(function handleOAuthReturn() {
  const params = new URLSearchParams(window.location.search);
  if (!params.has("connected") && !params.has("connect_error")) return;
  setView("connectors");
  if (params.has("connected")) {
    showToast(L("conn.oauthConnected"), false);
  } else {
    const code = params.get("connect_error");
    showToast(OAUTH_ERRORS[code] ? L(OAUTH_ERRORS[code]) : L("oauth.err.generic", { code }), true);
  }
  history.replaceState({}, document.title, window.location.pathname + window.location.hash);
})();
