// SuperAgent UI — System Settings → Office suites: the company's app on each office software (Feishu / Lark,
// DingTalk, WeCom, Slack), one panel each, with its mark, its settings and its setup guide. Extracted from
// Integrations, where an office suite's credentials shared the table with every other outside system. Administrators
// only. Classic script sharing one global scope with the others; index.html loads it after integrations.js.
"use strict";

const suiteEl = { panels: document.getElementById("suitePanels") };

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
}
