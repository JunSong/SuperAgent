// SuperAgent UI — System Settings → Office suites: the company's app on each office software (Feishu / Lark,
// DingTalk, WeCom, Slack), one panel each, with its mark, its settings and its setup guide. Extracted from
// Integrations, where an office suite's credentials shared the table with every other outside system. Administrators
// only. Classic script sharing one global scope with the others; index.html loads it after integrations.js.
"use strict";

const suiteEl = {
  panels: document.getElementById("suitePanels"),
  limitsRows: document.getElementById("suiteLimitsRows"),
  limitsSave: document.getElementById("suiteLimitsSave"),
};
const suiteOutboxRefresh = document.getElementById("suiteOutboxRefresh");
if (suiteOutboxRefresh) suiteOutboxRefresh.addEventListener("click", () => loadSuiteOutbox());

/** Simple brand-coloured marks; a new suite's real logo drops in here as another entry. */
const SUITE_MARKS = {
  feishu: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 11.5 21 4l-7 16-3.2-6.3z"/><path d="m10.8 13.7 10.2-9.7"/></svg>',
  dingtalk: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 4h16v12H9l-5 4z"/><path d="m8.5 9.5 2.2 2.2 4.3-4.3"/></svg>',
  wecom: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 5h11v7H7l-4 3z"/><path d="M9 13v2h7l4 3v-9h-4"/></svg>',
  slack: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9 4v16"/><path d="M15 4v16"/><path d="M4 9h16"/><path d="M4 15h16"/></svg>',
};

function suiteLogo(key) {
  const mark = document.createElement("span");
  mark.className = "suite-logo suite-logo--" + key;
  mark.setAttribute("aria-hidden", "true");
  if (SUITE_MARKS[key]) mark.innerHTML = SUITE_MARKS[key]; // our own constant markup
  else mark.textContent = (key || "?").charAt(0).toUpperCase();
  return mark;
}

function suiteState(status) {
  const st = document.createElement("span");
  const ok = status === "ready" || status === "connected";
  st.className = "status" + (ok ? " is-connected" : "") + (status === "error" ? " is-error" : "");
  const dot = document.createElement("span");
  dot.className = "status__dot";
  st.append(dot, document.createTextNode(L("int.state." + status)));
  return st;
}

function suitePanel(i, health) {
  const card = document.createElement("article");
  card.className = "suite-panel";
  card.dataset.key = i.key;

  const head = document.createElement("div");
  head.className = "suite-panel__head";
  const text = document.createElement("div");
  text.className = "suite-panel__text";
  const name = document.createElement("b");
  name.textContent = i.name;
  const desc = document.createElement("small");
  const description = L("int.desc." + i.key);
  if (description !== "int.desc." + i.key) desc.textContent = description;
  text.append(name, desc);
  head.append(suiteLogo(i.key), text, suiteState(integrationState(i)));

  const fields = document.createElement("dl");
  fields.className = "suite-panel__fields";
  i.fields.forEach(f => {
    const dt = document.createElement("dt");
    dt.textContent = f.label;
    const dd = document.createElement("dd");
    const option = (f.options || []).find(o => o.value === f.value);
    dd.textContent = !f.set ? L("int.notSet") : f.secret ? L("int.secretSet") : option ? option.label : f.value;
    if (!f.set) dd.className = "suite-panel__missing";
    fields.append(dt, dd);
  });
  if (i.modes && i.modes.length) {
    const dt = document.createElement("dt");
    dt.textContent = L("int.mode");
    const dd = document.createElement("dd");
    dd.textContent = L("int.mode." + (i.mode || "auto"));
    fields.append(dt, dd);
  }
  if (health) {
    const dt = document.createElement("dt");
    dt.textContent = L("suite.healthLabel");
    const dd = document.createElement("dd");
    const last = health.lastReceivedAt ? new Date(health.lastReceivedAt).toLocaleString() : L("suite.healthNever");
    dd.textContent = L("suite.health", { inbound: health.inbound, outbound: health.outbound, last });
    fields.append(dt, dd);
  }

  const actions = document.createElement("div");
  actions.className = "suite-panel__actions";
  const configure = document.createElement("button");
  configure.type = "button";
  configure.className = "btn btn--primary btn--sm";
  configure.textContent = L("suite.configure");
  configure.addEventListener("click", () => openIntegration(i));
  actions.appendChild(configure);
  if (hasIntegrationGuide(i)) {
    const guide = document.createElement("button");
    guide.type = "button";
    guide.className = "btn btn--sm";
    guide.textContent = L("int.guide");
    guide.addEventListener("click", () => openIntegrationGuide(i));
    actions.appendChild(guide);
  }

  card.append(head, fields, actions);
  return card;
}

const SUITE_OUTBOX_STATUS = { pending: "is-pending", sending: "is-running", sent: "is-done", failed: "is-error" };

function suiteLimitInput(value, max) {
  const input = document.createElement("input");
  input.type = "number";
  input.min = "0";
  input.max = String(max);
  input.step = "1";
  input.value = value == null ? "" : String(value);
  return input;
}

function suiteLimitCell(value, max) {
  const td = document.createElement("td");
  td.append(suiteLimitInput(value, max));
  return td;
}

function suiteLimitsRow(s) {
  const tr = document.createElement("tr");
  tr.dataset.channel = s.channel;
  const name = document.createElement("td");
  name.textContent = L("chan.name." + s.channel);
  tr.append(
    name,
    suiteLimitCell(s.perMinute, 1000),
    suiteLimitCell(s.failureRate, 100),
    suiteLimitCell(s.backlog, 100000),
    suiteLimitCell(s.latencyMs, 600000),
  );
  return tr;
}

function renderSuiteSettings(channels) {
  if (!suiteEl.limitsRows) return;
  suiteEl.limitsRows.replaceChildren(...(channels || []).map(suiteLimitsRow));
}

async function loadSuiteSettings() {
  if (!suiteEl.limitsRows) return;
  try {
    const settings = await api.channelSettings();
    renderSuiteSettings(settings && settings.channels);
  } catch (e) {
    showToast(e.message, true);
  }
}

if (suiteEl.limitsSave) {
  suiteEl.limitsSave.addEventListener("click", async () => {
    if (!suiteEl.limitsRows) return;
    const numberValue = input => {
      const n = Number(input.value);
      return Number.isFinite(n) ? Math.max(0, Math.round(n)) : 0;
    };
    const channels = [...suiteEl.limitsRows.querySelectorAll("tr")].map(tr => {
      const inputs = [...tr.querySelectorAll("input")];
      return {
        channel: tr.dataset.channel,
        perMinute: numberValue(inputs[0]),
        failureRate: numberValue(inputs[1]),
        backlog: numberValue(inputs[2]),
        latencyMs: numberValue(inputs[3]),
      };
    });
    suiteEl.limitsSave.disabled = true;
    try {
      const saved = await api.saveChannelSettings({ channels });
      renderSuiteSettings((saved && saved.channels) || channels);
      showToast(L("common.saved"));
    } catch (e) {
      showToast(e.message, true);
    } finally {
      suiteEl.limitsSave.disabled = false;
    }
  });
}

function suiteOutboxStatus(status) {
  const st = document.createElement("span");
  st.className = "status-badge " + (SUITE_OUTBOX_STATUS[status] || "is-pending");
  st.textContent = L("suite.outbox.status." + status);
  return st;
}

function suiteOutboxRow(m) {
  const tr = document.createElement("tr");
  const time = document.createElement("td");
  time.textContent = m.createdAt ? new Date(m.createdAt).toLocaleString() : "";
  const channel = document.createElement("td");
  channel.textContent = m.channel + (m.format ? " · " + m.format : "");
  const recipient = document.createElement("td");
  recipient.textContent = m.owner || "—";
  const status = document.createElement("td");
  status.append(suiteOutboxStatus(m.status || "pending"));
  const tries = document.createElement("td");
  tries.textContent = m.attempts != null ? String(m.attempts) : "0";
  const content = document.createElement("td");
  content.className = "suite-outbox__content";
  const text = m.body || "";
  content.textContent = text.length > 120 ? text.slice(0, 120) + "…" : text;
  if (m.error) {
    const err = document.createElement("div");
    err.className = "suite-outbox__error";
    err.textContent = m.error;
    content.append(err);
  }
  tr.append(time, channel, recipient, status, tries, content);
  return tr;
}

async function loadSuiteOutbox() {
  const body = document.getElementById("suiteOutboxRows");
  if (!body) return;
  try {
    const list = (await api.channelOutbox(50)) || [];
    body.replaceChildren();
    if (!list.length) {
      const tr = document.createElement("tr");
      const td = document.createElement("td");
      td.colSpan = 6;
      td.className = "suite-outbox__empty";
      td.textContent = L("suite.outboxEmpty");
      tr.append(td);
      body.append(tr);
      return;
    }
    list.forEach(m => body.append(suiteOutboxRow(m)));
  } catch (e) {
    showToast(e.message, true);
  }
}

async function loadOfficeSuites() {
  let list = [];
  try { list = (await api.listIntegrations()) || []; } catch (e) { showToast(e.message, true); }
  let health = [];
  try { health = (await api.channelHealth()) || []; } catch (e) { /* the page works without counters */ }
  const byChannel = new Map(health.map(h => [h.channel, h]));
  const suites = list.filter(i => i.kind === "suite");
  suiteEl.panels.replaceChildren(...suites.map(i => suitePanel(i, byChannel.get(i.key))));
  if (!suites.length) {
    const empty = document.createElement("p");
    empty.className = "admin__empty";
    empty.textContent = L("suite.empty");
    suiteEl.panels.appendChild(empty);
  }
  await loadSuiteSettings();
  await loadSuiteOutbox();
}
