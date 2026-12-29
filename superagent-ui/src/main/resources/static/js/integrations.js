// SuperAgent UI — System Settings → Integrations: the company's own apps on outside systems (the GitHub OAuth app
// employees authorize through, the Feishu app). Administrators only. Classic script sharing one global scope with
// the others; index.html loads them in order.
"use strict";

Object.assign(api, {
  listIntegrations: () => fetch("/api/v1/admin/integrations").then(kbJson),
  saveIntegration: (key, body) => fetch("/api/v1/admin/integrations/" + key, {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  setIntegrationMode: (key, mode) => fetch("/api/v1/admin/integrations/" + key + "/mode", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ mode }),
  }).then(kbJson),
  testIntegration: (key, body) => kbPost("/api/v1/admin/integrations/" + key + "/test", body),
  channelHealth: () => fetch("/api/v1/admin/channels/health").then(kbJson),
  channelOutbox: (limit = 50) => fetch("/api/v1/admin/channels/outbox?limit=" + encodeURIComponent(limit)).then(kbJson),
  channelSettings: () => fetch("/api/v1/admin/channels/settings").then(kbJson),
  saveChannelSettings: body => fetch("/api/v1/admin/channels/settings", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
});

const intel = {
  tabs: document.getElementById("intTabs"),
  grid: document.getElementById("intGrid"),
  modal: document.getElementById("intModal"),
  form: document.getElementById("intForm"),
  title: document.getElementById("intModalTitle"),
  guideLink: document.getElementById("intGuideLink"),
  guide: document.getElementById("intGuide"),
  guideTitle: document.getElementById("intGuideTitle"),
  guideBody: document.getElementById("intGuideBody"),
  callbackField: document.getElementById("intCallbackField"),
  callback: document.getElementById("intCallback"),
  modeField: document.getElementById("intModeField"),
  mode: document.getElementById("intMode"),
  fields: document.getElementById("intFields"),
  enabled: document.getElementById("intEnabled"),
  error: document.getElementById("intError"),
  testResult: document.getElementById("intTestResult"),
  test: document.getElementById("intTest"),
  submit: document.getElementById("intSubmit"),
};
let intEditing = null;
let intItems = []; // what the page lists: apps and the connectors of their own, one entry each
let intTab = "all";

/** What category an app's card is grouped under; connectors administrators added come with their own. */
const INT_CATEGORY = {
  github: "code", gitee: "code", atlassian: "code",
  notion: "docs", confluence: "docs",
  wechat_mp: "collab", qq_bot: "collab", slack: "collab", wechat_personal: "collab", qq_personal: "collab",
};

async function loadIntegrations() {
  let list = [];
  try { list = (await api.listIntegrations()) || []; } catch (e) { showToast(e.message, true); }
  // Office suites (Feishu, DingTalk, WeCom) have their own page under System Settings, and OIDC is on the login
  // configuration page's SSO tab: neither is listed here.
  list = list.filter(i => i.kind !== "suite" && i.key !== "oidc");
  if (typeof loadConnectors === "function") await loadConnectors();
  intItems = list.map(i => ({ type: "app", category: INT_CATEGORY[i.key] || "other", app: i }));
  if (typeof adminConnectorItems === "function") {
    adminConnectorItems(list).forEach(c => intItems.push({ type: "connector", category: c.category || "other", conn: c }));
  }
  renderIntTabs();
  renderIntGrid();
}

/** One tab per category that has something in it, plus All; each shows how many cards it holds. */
function renderIntTabs() {
  const strip = intel.tabs;
  if (!strip) return;
  const counts = {};
  CONNECTOR_TABS.forEach(key => {
    counts[key] = key === "all" ? intItems.length : intItems.filter(x => x.category === key).length;
  });
  if (intTab !== "all" && !counts[intTab]) intTab = "all";
  strip.hidden = intItems.length === 0;
  strip.replaceChildren();
  CONNECTOR_TABS.forEach(key => {
    if (key !== "all" && !counts[key]) return;
    const b = document.createElement("button");
    b.type = "button";
    b.setAttribute("role", "tab");
    b.className = "t-status-tab" + (key === intTab ? " is-active" : "");
    b.setAttribute("aria-selected", String(key === intTab));
    const name = document.createElement("span");
    name.textContent = L("conn.cat." + key);
    const n = document.createElement("span");
    n.className = "t-status-tab__count";
    n.textContent = counts[key];
    b.append(name, n);
    b.addEventListener("click", () => {
      if (intTab === key) return;
      intTab = key;
      renderIntTabs();
      renderIntGrid();
    });
    strip.appendChild(b);
  });
}

function renderIntGrid() {
  const grid = intel.grid;
  if (!grid) return;
  const shown = intTab === "all" ? intItems : intItems.filter(x => x.category === intTab);
  grid.replaceChildren(...shown.map(x => x.type === "app" ? integrationCard(x.app) : connectorCard(x.conn)));
}

/** off · incomplete (enabled but a field is missing) · connected / connecting / error (a live link) · ready */
function integrationState(i) {
  if (!i.enabled) return "off";
  if (!i.configured) return "incomplete";
  return i.status || "ready";
}

function intStatus(text, state, lastError) {
  const box = document.createElement("div");
  box.className = "int-card__status";
  const st = document.createElement("span");
  st.className = "status" + (state === "ready" || state === "connected" ? " is-connected" : "") + (state === "error" ? " is-error" : "");
  const dot = document.createElement("span");
  dot.className = "status__dot";
  st.append(dot, document.createTextNode(text));
  if (lastError) st.title = lastError;
  box.appendChild(st);
  if (state === "error" && lastError) {
    const err = document.createElement("small");
    err.className = "int-error";
    err.textContent = lastError;
    box.appendChild(err);
  }
  return box;
}

function intCardHead(icon, name, desc, status) {
  const head = document.createElement("header");
  head.className = "int-card__head";
  const text = document.createElement("div");
  text.className = "int-card__text";
  const b = document.createElement("b");
  b.textContent = name;
  text.appendChild(b);
  if (desc) {
    const small = document.createElement("small");
    small.textContent = desc;
    text.appendChild(small);
  }
  head.append(icon, text, status);
  return head;
}

function intBtn(label, onClick, primary) {
  const b = document.createElement("button");
  b.type = "button";
  b.className = "btn " + (primary ? "btn--primary" : "btn--ghost");
  b.textContent = label;
  b.addEventListener("click", onClick);
  return b;
}

function intCardActions() {
  const footer = document.createElement("footer");
  footer.className = "int-card__actions";
  return footer;
}

/** One of the company's apps: what it is, what is filled in (never a secret), and its actions. */
function integrationCard(i) {
  const card = document.createElement("article");
  card.className = "int-card";
  card.dataset.key = i.key;
  const desc = L("int.desc." + i.key);
  const state = integrationState(i);
  card.append(intCardHead(connectorIcon({ kind: i.key === "feishu" ? "feishu" : "mcp", id: i.key, name: i.name }),
    i.name, desc !== "int.desc." + i.key ? desc : "",
    intStatus(L("int.state." + state), state, i.lastError)));
  const config = document.createElement("div");
  config.className = "int-config";
  i.fields.forEach(f => {
    const line = document.createElement("div");
    const label = document.createElement("span");
    label.className = "int-config__label";
    label.textContent = f.label + "：";
    const value = document.createElement("span");
    value.className = f.set ? "" : "int-config__missing";
    const option = (f.options || []).find(o => o.value === f.value);
    value.textContent = !f.set ? L("int.notSet") : f.secret ? L("int.secretSet") : option ? option.label : f.value;
    line.append(label, value);
    config.appendChild(line);
  });
  card.appendChild(config);
  const acts = intCardActions();
  if (hasIntegrationGuide(i)) acts.appendChild(intBtn(L("int.guide"), () => openIntegrationGuide(i), false));
  acts.appendChild(intBtn(L("common.edit"), () => openIntegration(i), true));
  card.appendChild(acts);
  return card;
}

/** A connector kept on the Integrations page; office suites (Feishu, DingTalk, WeCom) have their own page. */
function connectorCard(c) {
  const card = document.createElement("article");
  card.className = "int-card";
  card.dataset.id = c.id;
  const note = c.kind === "builtin" ? L("conn.builtinDesc") : c.docs ? L("conn.feishuMergedDesc")
    : c.tools ? L("conn.dingtalkMergedDesc") : c.description;
  const state = connState(c);
  const status = intStatus(L("conn.status." + state), state, c.lastError);
  if (c.needsAuthorization) {
    const n = document.createElement("small");
    n.className = "conn-count";
    n.textContent = L("conn.authorizedCount", { n: c.authorizedCount });
    status.appendChild(n);
  }
  card.append(intCardHead(connectorIcon(c), c.docs ? L("conn.feishuMergedName") : c.name, note, status));
  const config = document.createElement("div");
  config.className = "int-config";
  const kind = document.createElement("div");
  kind.textContent = L(c.kind === "builtin" || c.system ? "conn.sourceBuiltin" : "conn.sourceAdded") + " · "
    + L(c.required ? "conn.required" : "conn.optional");
  config.appendChild(kind);
  if (c.site) {
    const site = document.createElement("div");
    site.textContent = L("conn.fSite") + "：" + c.site;
    config.appendChild(site);
  }
  if (c.endpoint) {
    const code = document.createElement("code");
    code.textContent = c.endpoint;
    config.appendChild(code);
  }
  card.appendChild(config);
  const acts = intCardActions();
  if (canSeeTools(c)) acts.appendChild(intBtn(L("conn.tools"), () => openConnTools(c), false));
  if (c.kind === "mcp" && c.system) {
    acts.appendChild(systemSwitch(c));
  } else if (c.kind === "mcp") {
    acts.appendChild(intBtn(L("common.edit"), () => openConnectorModal(c), true));
    // The default Jira connections come with the product: they can be set up and turned off, not deleted.
    if (!/^jira-(cloud|dc)-default$/.test(c.id || "")) {
      const del = document.createElement("button");
      del.type = "button";
      del.className = "btn btn--danger";
      del.textContent = L("common.delete");
      del.addEventListener("click", () => deleteConnector(c));
      acts.appendChild(del);
    }
  }
  card.appendChild(acts);
  return card;
}

/** The office suites whose credentials can be checked against the provider while configuring. */
const TESTABLE_INTEGRATIONS = ["feishu", "dingtalk", "wecom", "slack"];

function openIntegration(i) {
  intEditing = i;
  intel.title.textContent = i.name;
  intel.callbackField.hidden = !i.callbackUrl;
  intel.callback.value = i.callbackUrl || "";
  intel.guideLink.hidden = !hasIntegrationGuide(i);
  intel.fields.innerHTML = "";
  i.fields.forEach(f => {
    const label = document.createElement("label");
    label.className = "field";
    const span = document.createElement("span");
    span.textContent = f.label;
    const choice = (f.options || []).length > 0;
    const input = document.createElement(choice ? "select" : "input");
    if (choice) {
      f.options.forEach(o => input.appendChild(new Option(o.label, o.value)));
    } else {
      input.type = f.secret ? "password" : "text";
      input.autocomplete = f.secret ? "new-password" : "off";
    }
    input.dataset.key = f.key;
    input.value = f.secret ? "" : (f.value || "");
    // A stored secret is never sent to the browser; leaving the field empty keeps it.
    if (f.secret && f.set) input.placeholder = L("int.secretKeep");
    label.append(span, input);
    intel.fields.appendChild(label);
  });
  intel.enabled.checked = i.enabled;
  // A messaging channel says how it receives events; other integrations have no such choice.
  const modes = i.modes || [];
  intel.modeField.hidden = modes.length === 0;
  intel.mode.replaceChildren();
  modes.forEach(m => intel.mode.appendChild(new Option(L("int.mode." + m), m)));
  intel.mode.value = i.mode || "auto";
  intel.error.hidden = true;
  intel.testResult.hidden = true;
  intel.test.hidden = !TESTABLE_INTEGRATIONS.includes(i.key);
  intel.modal.hidden = false;
  const first = intel.fields.querySelector("input");
  if (first) first.focus();
}

intel.callback.addEventListener("focus", () => intel.callback.select());

function intValues() {
  const values = {};
  intel.fields.querySelectorAll("input[data-key], select[data-key]").forEach(inp => { values[inp.dataset.key] = inp.value.trim(); });
  return values;
}

intel.test.addEventListener("click", async () => {
  const label = intel.test.textContent;
  intel.test.disabled = true;
  intel.test.textContent = L("int.testing");
  intel.testResult.hidden = true;
  try {
    const r = await api.testIntegration(intEditing.key, { values: intValues() });
    intel.testResult.hidden = false;
    intel.testResult.classList.toggle("is-ok", !!(r && r.ok));
    intel.testResult.classList.toggle("is-bad", !(r && r.ok));
    intel.testResult.textContent = r && r.ok ? L("int.testOk")
        : L("int.testFailed", { reason: (r && r.error) || L("int.status.error") });
  } catch (e) {
    intel.testResult.hidden = false;
    intel.testResult.classList.add("is-bad");
    intel.testResult.textContent = L("int.testFailed", { reason: e.message });
  } finally {
    intel.test.disabled = false;
    intel.test.textContent = label;
  }
});

intel.form.addEventListener("submit", async e => {
  e.preventDefault();
  const values = {};
  intel.fields.querySelectorAll("input[data-key], select[data-key]").forEach(inp => { values[inp.dataset.key] = inp.value.trim(); });
  const mode = intel.modeField.hidden ? null : intel.mode.value;
  intel.submit.disabled = true;
  intel.error.hidden = true;
  try {
    await api.saveIntegration(intEditing.key, { enabled: intel.enabled.checked, values });
    if (mode && mode !== intEditing.mode) await api.setIntegrationMode(intEditing.key, mode);
    intel.modal.hidden = true;
    showToast(L("int.saved"), false);
    await loadIntegrations();
    if (typeof loadOfficeSuites === "function") await loadOfficeSuites(); // the same modal edits an office suite
    // A live link (Feishu) reports in a few seconds.
    if (intEditing.key === "feishu") setTimeout(() => { if (!integrationsPane.hidden) loadIntegrations(); }, 5000);
  } catch (err) {
    intel.error.textContent = err.message;
    intel.error.hidden = false;
  } finally {
    intel.submit.disabled = false;
  }
});

intel.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { intel.modal.hidden = true; }));
document.addEventListener("keydown", e => { if (e.key === "Escape" && !intel.modal.hidden) intel.modal.hidden = true; });

// ---------- setup guide: how to create the app on the other side ----------
// Steps are i18n strings ("int.guide.<key>.<n>"), read until one is missing. The callback URL (when the system
// has one) is shown where a step needs it, with a copy button: it must be entered there exactly.

/** Whether a guide was written for this system (its first step exists); new systems may not have one yet. */
const hasIntegrationGuide = i => L("int.guide." + i.key + ".1") !== "int.guide." + i.key + ".1";

function openIntegrationGuide(i) {
  intel.guideTitle.textContent = L("int.guideTitle", { name: i.name });
  const body = intel.guideBody;
  body.replaceChildren();
  const introKey = "int.guide." + i.key + ".intro";
  if (L(introKey) !== introKey) {
    const intro = document.createElement("p");
    intro.className = "int-guide__intro";
    intro.textContent = L(introKey);
    body.appendChild(intro);
  }

  const ol = document.createElement("ol");
  ol.className = "int-guide__steps";
  for (let n = 1; ; n++) {
    const k = "int.guide." + i.key + "." + n;
    const text = L(k);
    if (text === k) break; // no such step
    const li = document.createElement("li");
    const p = document.createElement("p");
    p.textContent = text;
    li.appendChild(p);
    if (i.callbackUrl && L(k + ".callback") === "1") li.appendChild(guideCallback(i.callbackUrl));
    ol.appendChild(li);
  }
  body.appendChild(ol);

  const note = L("int.guide." + i.key + ".note");
  if (note !== "int.guide." + i.key + ".note") {
    const n = document.createElement("p");
    n.className = "int-guide__note";
    n.textContent = note;
    body.appendChild(n);
  }
  const link = guideConsoleUrl(i);
  if (!/^https:\/\//.test(link)) { intel.guide.hidden = false; return; }
  const open = document.createElement("a");
  open.className = "btn btn--sm";
  open.href = link;
  open.target = "_blank";
  open.rel = "noopener noreferrer";
  open.textContent = L("int.guideGo", { name: i.name });
  body.appendChild(open);
  intel.guide.hidden = false;
}

/**
 * Where the provider's app console is. Feishu's "domain" choice (feishu | lark) picks the platform: the one in the
 * open edit form when it's this integration (it may not be saved yet), else the saved value.
 */
function guideConsoleUrl(i) {
  const url = L("int.guide." + i.key + ".url");
  if (i.key !== "feishu") return url;
  const open = intEditing && intEditing.key === i.key && !intel.modal.hidden
    ? intel.fields.querySelector('[data-key="domain"]') : null;
  const saved = (i.fields || []).find(f => f.key === "domain");
  const domain = open ? open.value : saved ? saved.value : null;
  return domain === "lark" ? "https://open.larksuite.com/app" : url;
}

/** The callback URL, copyable, with where to change it if it's wrong. */
function guideCallback(url) {
  const box = document.createElement("div");
  box.className = "int-guide__callback";
  const code = document.createElement("code");
  code.textContent = url;
  const copy = document.createElement("button");
  copy.type = "button";
  copy.className = "btn btn--sm";
  copy.textContent = L("int.copy");
  copy.addEventListener("click", async () => {
    try { await navigator.clipboard.writeText(url); showToast(L("int.copied"), false); }
    catch (e) { showToast(url, false); }
  });
  const hint = document.createElement("small");
  hint.textContent = L("int.callbackHint");
  box.append(code, copy, hint);
  return box;
}

intel.guideLink.addEventListener("click", () => { if (intEditing) openIntegrationGuide(intEditing); });
intel.guide.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { intel.guide.hidden = true; }));
document.addEventListener("keydown", e => { if (e.key === "Escape" && !intel.guide.hidden) intel.guide.hidden = true; });
