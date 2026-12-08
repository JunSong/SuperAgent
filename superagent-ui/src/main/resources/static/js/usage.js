// SuperAgent UI — My usage: what my work used, the raw cost being tokens. This month by default, then the detail in two
// kinds: agents (chatting and thinking) and tasks. Admins can see everyone's. A task's own runs show in its "Cost"
// tab. Dollar figures are estimates from list prices.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

Object.assign(api, {
  usage: (scope, period) => fetch((scope === "all" ? "/api/v1/admin/usage" : "/api/v1/usage") + "?period=" + period
    + "&tz=" + encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone || "")).then(kbJson),
  taskUsage: id => fetch("/api/v1/tasks/" + encodeURIComponent(id) + "/usage").then(kbJson),
  replyUsage: (agentId, ids) => kbPost("/api/v1/agents/" + encodeURIComponent(agentId) + "/usage", ids),
});

const usEl = {
  title: document.getElementById("usTitle"),
  sub: document.getElementById("usSub"),
  period: document.getElementById("usPeriod"),
  chartBox: document.getElementById("usChartBox"),
  peopleBox: document.getElementById("usPeopleBox"),
  hero: document.getElementById("usHero"),
  cards: document.getElementById("usCards"),
  chart: document.getElementById("usChart"),
  kinds: document.getElementById("usKinds"),
  agentsCount: document.getElementById("usAgentsCount"),
  tasksCount: document.getElementById("usTasksCount"),
  detail: document.getElementById("usDetail"),
  people: document.getElementById("usPeople"),
};
let usScope = "me"; // "all" on the admin's company page (set by setView)
let usKind = "agents";
let usLast = null; // the summary on screen
const US_SOURCES = ["task", "chat", "superagent", "superagent_background", "model_choice", "memory", "file_tags",
  "task_tags", "session_handoff", "transcribe", "requirement", "gateway"];

const usNum = n => Number(n || 0).toLocaleString();
/** Tokens in tables, in 万 (w): 1,074,193,564 → 107,419w; under 10,000 as they are. */
function usW(n) {
  const v = Number(n || 0);
  if (v < 10000) return v.toLocaleString();
  const w = v / 10000;
  return (w >= 100 ? Math.round(w).toLocaleString() : w.toFixed(1)) + "w";
}
/** A model's maker, for its chip colour. */
function usVendor(model) {
  const m = String(model || "").toLowerCase();
  return ["claude", "gpt", "deepseek", "glm", "kimi", "qwen", "gemini", "minimax"].find(v => m.includes(v))
    || (/opus|sonnet|haiku/.test(m) ? "claude" : /codex|o\d/.test(m) ? "gpt" : "other");
}
/** Models as chips, each in its maker's colour: the first by default, the rest in a popup behind a “+N”. */
function usModels(list) {
  const box = document.createElement("span");
  box.className = "us-models";
  if (!list || !list.length) { box.textContent = "—"; return box; }
  const chip = m => {
    const c = document.createElement("span");
    c.className = "us-model us-model--" + usVendor(m);
    c.textContent = m;
    return c;
  };
  box.appendChild(chip(list[0]));
  if (list.length > 1) {
    const more = document.createElement("button");
    more.type = "button";
    more.className = "us-model us-model--more";
    more.textContent = "+" + (list.length - 1);
    more.title = list.join("\n");
    more.addEventListener("click", e => {
      e.stopPropagation(); // the row behind it is a link
      kbOpenModal({
        title: L("us.colModel"),
        submit: L("common.close"),
        message: list.join("\n"),
        action: () => {},
      });
      document.getElementById("kbModalMsg").style.whiteSpace = "pre-line";
    });
    box.appendChild(more);
  }
  return box;
}
/** A token count short enough for a card: 1.2M, 35.3K. */
const usShort = n => n >= 1e6 ? (n / 1e6).toFixed(n >= 1e7 ? 0 : 1) + "M" : n >= 1e3 ? (n / 1e3).toFixed(n >= 1e4 ? 0 : 1) + "K" : String(n);
/**
 * The company's currency for showing money, from the last usage response (the server converts: a total carries its
 * displayAmount, any other USD figure is shown times displayRate).
 */
let usDisplay = { currency: "USD", rate: 1 };
function usTakeDisplay(d) {
  if (d && d.displayCurrency) usDisplay = { currency: d.displayCurrency, rate: d.displayRate ?? 1 };
  return d;
}
const usSymbol = c => c === "CNY" ? "¥" : "$";
const usZero = () => usSymbol(usDisplay.currency) + "0";
/** An estimate; small amounts keep their digits; * when some model had no price. */
function usCost(t) {
  if (!t.total) return usZero();
  if (t.costUsd == null) return "—";
  const own = t.displayAmount != null && t.displayCurrency;
  const v = own ? t.displayAmount : t.costUsd * usDisplay.rate;
  return usSymbol(own ? t.displayCurrency : usDisplay.currency)
    + (v >= 100 ? v.toFixed(0) : v >= 1 ? v.toFixed(2) : v.toFixed(4)) + (t.costPartial ? "*" : "");
}
const usSource = s => US_SOURCES.includes(s) ? L("us.src." + s) : s;

async function loadUsage() {
  if (!isAdmin) usScope = "me";
  const company = usScope === "all";
  usEl.title.textContent = L(company ? "us.companyTitle" : "us.title");
  usEl.sub.textContent = L(company ? "us.companySub" : "us.sub");
  let s;
  try { s = await api.usage(usScope, usEl.period.value); } catch (e) { showToast(e.message, true); return; }
  usLast = usTakeDisplay(s);
  if (typeof usRenderQuota === "function") usRenderQuota();
  const t = s.total;
  // What the period cost, up front: the estimate and the tokens behind it.
  usEl.hero.replaceChildren();
  const what = document.createElement("div");
  what.className = "us-hero__what";
  const mode = s.reportMode || "LEGACY";
  const periodLabel = usEl.period.selectedOptions[0].textContent;
  what.textContent = L(usEl.period.value === "month" ? "us.heroMonth" : "us.heroPeriod",
    { period: periodLabel });
  if (mode === "GATEWAY_PRIMARY") {
    what.textContent += " · " + L("us.reportGateway");
  } else if (mode === "SHADOW") {
    what.textContent += " · " + L("us.reportShadow");
  }
  const big = document.createElement("div");
  big.className = "us-hero__cost";
  big.textContent = t.total ? usCost(t) : usZero();
  const info = document.createElement("span");
  info.className = "us-info";
  info.textContent = "ⓘ";
  info.title = L("us.note") + (t.costPartial ? "\n" + L("us.partial") + "\n" + L("us.partialNote") : "");
  big.appendChild(info);
  const tokens = document.createElement("div");
  tokens.className = "us-hero__tokens";
  tokens.textContent = L("us.heroTokens", { n: usNum(t.total) });
  usEl.hero.append(what, big, tokens);
  const card = (value, label, sub, tip) => {
    const c = document.createElement("div");
    c.className = "stat-card";
    c.innerHTML = '<span class="stat-card__value"></span><span class="stat-card__label"></span>' + (sub ? '<span class="stat-card__sub"></span>' : "");
    c.querySelector(".stat-card__value").textContent = value;
    c.querySelector(".stat-card__label").textContent = label;
    if (sub) c.querySelector(".stat-card__sub").textContent = sub;
    if (tip) c.title = tip;
    return c;
  };
  const a = s.analysis || {};
  const m = a.metrics || {};
  const money = v => v == null ? "—" : usCost({ total: 1, costUsd: v });
  // Against the period before it, and the one thing most of the money went to.
  const prev = a.previous && a.previous.costUsd;
  if (prev && t.costUsd != null) {
    const pct = Math.round(100 * (t.costUsd - prev) / prev);
    const cmp = document.createElement("div");
    cmp.className = "us-hero__cmp " + (pct > 0 ? "is-up" : "is-down");
    cmp.textContent = L(pct >= 0 ? "us.cmpUp" : "us.cmpDown", { pct: Math.abs(pct), prev: money(prev) });
    usEl.hero.appendChild(cmp);
  }
  const lead = usLead(s);
  if (lead) {
    const p = document.createElement("div");
    p.className = "us-hero__lead";
    p.textContent = lead;
    usEl.hero.appendChild(p);
  }
  usEl.cards.replaceChildren(
    card(usCost(s.agentTotal), L("us.cardChat"), L("us.cardChatSub", { n: usNum(m.replies || 0), avg: money(m.costPerReply) })),
    card(usCost(s.taskTotal), L("us.kindTasks"), L("us.cardTaskSub", { n: usNum(m.tasks || 0), avg: money(m.costPerTask) })),
    card(Math.round(100 * (m.cacheHitRate || 0)) + "%", L("us.cardCache"), null, L("us.cardCacheSub")),
    card(Math.round(100 * (m.advancedShare || 0)) + "%", L("us.cardAdvanced"), null, L("us.cardAdvancedSub")),
    ...(company ? [card(usCost(s.systemTotal), L("us.kindSystem"), L("us.runs", { n: usNum(s.systemTotal.runs) }))] : []),
    // Run on employees' own computers, on their own CLI sign-ins: in the totals, not against any quota.
    ...(s.localAccountTotal && s.localAccountTotal.runs
      // Their own account's plan prices it (Qoder: its own credits): tokens only, no estimate in money.
      ? [card(usShort(s.localAccountTotal.total) + " tokens", L("us.localAccount"), L("us.runs", { n: usNum(s.localAccountTotal.runs) }), L("us.localAccountSub"))]
      : []));
  usRenderWhere();
  usRenderTop(a.top || []);
  usEl.chartBox.hidden = !s.byDay.length; // nothing to draw: no empty chart
  usRenderChart(s.byDay);
  usEl.agentsCount.textContent = s.agents.length;
  usEl.tasksCount.textContent = s.tasks.length;
  document.getElementById("usProjectsCount").textContent = (s.byProject || []).length;
  document.getElementById("usSystemTab").hidden = !company;
  document.getElementById("usSystemCount").textContent = (s.system || []).length;
  if (!company && usKind === "system") usKind = "agents";
  usRenderDetail();
  usEl.peopleBox.hidden = !company;
  usEl.people.replaceChildren(...(company ? [usPeopleTable(a.people || [], t.costUsd)] : []));
}

// ---------- reading the period: the lead, what to change, where it went, the dearest turns ----------

const usPct = x => Math.round(100 * (x || 0)) + "%";

/** The company view's people: what each spent, against before, how, and where most of it went. */
function usPeopleTable(people, all) {
  const money = v => v == null ? "—" : usCost({ total: 1, costUsd: v });
  return usTable(null, people, {
    textCols: 0,
    head: [L("us.colPerson"), L("us.cost"), L("us.colShare"), L("us.colVsBefore"), L("us.colReplies"), L("us.colTasks"),
      L("us.colTopAgent"), L("us.colAdvanced"), L("us.colHeavy"), L("us.colLast")],
    cells: p => {
      const share = document.createElement("span");
      share.className = "us-share";
      const bar = document.createElement("i");
      bar.style.width = Math.max(2, 100 * (p.costUsd || 0) / (people[0].costUsd || 1)) + "%";
      const pct = document.createElement("b");
      pct.textContent = all ? usPct((p.costUsd || 0) / all) : "—";
      share.append(bar, pct);
      let vs = "—";
      if (p.previousUsd) {
        const d = Math.round(100 * ((p.costUsd || 0) - p.previousUsd) / p.previousUsd);
        vs = (d > 0 ? "+" : "") + d + "%";
      } else if (p.costUsd) vs = L("us.new");
      const vsEl = document.createElement("span");
      vsEl.className = "us-vs" + (vs.startsWith("+") && parseInt(vs, 10) >= 100 ? " is-up" : "");
      vsEl.textContent = vs;
      const heavy = document.createElement("span");
      heavy.className = p.heavy ? "us-chip" : "";
      heavy.textContent = p.heavy ? String(p.heavy) : "0";
      if (p.heavy) heavy.title = L("us.heavyHint");
      return [p.name || p.user, money(p.costUsd), share, vsEl,
        p.replies ? p.replies + " · " + money(p.costPerReply) : "—", p.tasks ? p.tasks + " · " + money(p.costPerTask) : "—",
        p.topAgent ? p.topAgent + " " + usPct(p.topAgentShare) : "—", usPct(p.advancedShare), heavy,
        p.lastAt ? relativeTime(p.lastAt) : "—"];
    },
  });
}

/** One sentence: the biggest place the money went. */
function usLead(s) {
  const all = s.total.costUsd;
  if (!all) return "";
  const people = (s.analysis && s.analysis.people) || [];
  if (usScope === "all" && people.length > 1 && people[0].costUsd) {
    return L("us.leadPeople", { n: people.length, name: people[0].name, pct: usPct(people[0].costUsd / all) });
  }
  const pick = [...(s.agents || []).map(x => ({ x, kind: "agent" })), ...(s.tasks || []).map(x => ({ x, kind: "task" }))]
    .filter(o => o.x.costUsd != null).sort((p, q) => q.x.costUsd - p.x.costUsd)[0];
  if (!pick) return "";
  const name = pick.x.label || L(pick.kind === "agent" ? "us.noAgent" : "us.goneTask");
  return L(pick.kind === "agent" ? "us.leadAgent" : "us.leadTask", { pct: usPct(pick.x.costUsd / all), name });
}

let usWhereDim = "source";
let usWhereScope = null; // the scope the dimension was picked for: the company view opens on projects
const US_DIMS = ["source", "agent", "task", "model", "project", "person"];

function usRenderWhere() {
  const s = usLast;
  const a = (s && s.analysis) || {};
  const company = usScope === "all";
  const dims = US_DIMS.filter(d => d !== "person" || company);
  if (usWhereScope !== usScope) { usWhereScope = usScope; usWhereDim = company ? "project" : "source"; }
  if (!dims.includes(usWhereDim)) usWhereDim = "source";
  const bar = document.getElementById("usWhereDims");
  bar.replaceChildren(...dims.map(d => {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "model-tab" + (d === usWhereDim ? " is-active" : "");
    b.textContent = L("us.dim." + d);
    b.addEventListener("click", () => { usWhereDim = d; usRenderWhere(); });
    return b;
  }));
  const rows = {
    source: (a.bySource || []).map(x => ({ x, name: usSource(x.key) })),
    agent: (s.agents || []).map(x => ({ x, name: x.label || L("us.noAgent"), open: x.key ? () => usOpenAgent(x.key) : null })),
    task: (s.tasks || []).map(x => ({ x, name: x.label || L("us.goneTask"), open: () => { setView("tasks"); openTask(x.key); } })),
    model: (s.byModel || []).map(x => ({ x, name: x.key })),
    project: (a.byProject || []).map(x => ({ x, name: x.key ? x.label : L("us.noProject") })),
    person: (s.byUser || []).map(x => ({ x, name: x.label || x.key })),
  }[usWhereDim].filter(r => r.x.costUsd != null && r.x.costUsd > 0)
    .sort((p, q) => q.x.costUsd - p.x.costUsd).slice(0, 12);
  const top = rows.length ? rows[0].x.costUsd : 1;
  const all = s.total.costUsd || 1;
  document.getElementById("usWhereBox").hidden = !(s.total.costUsd > 0);
  document.getElementById("usWhere").replaceChildren(...rows.map(r => {
    const li = document.createElement("li");
    li.className = "us-barrow";
    const name = document.createElement(r.open ? "button" : "span");
    name.className = "us-barrow__name" + (r.open ? " is-link" : "");
    if (r.open) { name.type = "button"; name.addEventListener("click", r.open); }
    name.textContent = r.name;
    name.title = r.name;
    const track = document.createElement("span");
    track.className = "us-barrow__track";
    const fill = document.createElement("i");
    fill.style.width = Math.max(2, 100 * r.x.costUsd / top) + "%";
    track.appendChild(fill);
    const fig = document.createElement("span");
    fig.className = "us-barrow__fig";
    fig.textContent = usCost(r.x) + " · " + usPct(r.x.costUsd / all);
    li.append(name, track, fig);
    return li;
  }));
}

const US_REASON = ["many_calls", "big_context", "pricey_simple", "stopped"];

function usRenderTop(list) {
  document.getElementById("usTopBox").hidden = !list.length;
  document.getElementById("usTop").replaceChildren(...list.map(sp => {
    const li = document.createElement("li");
    li.className = "us-spend";
    const main = document.createElement("button");
    main.type = "button";
    main.className = "us-spend__main";
    const title = document.createElement("span");
    title.className = "us-spend__title";
    title.textContent = sp.kind === "task"
      ? (sp.taskTitle || L("us.goneTask")) + (sp.step ? " · " + usStepName(sp.step) : "")
      : sp.kind === "agent" ? (sp.agentName || L("us.noAgent")) : L("us.spendReply", { agent: sp.agentName || L("us.noAgent") });
    const when = document.createElement("span");
    when.className = "us-spend__when";
    when.textContent = formatDateTime(sp.at);
    // The counts behind the cost are the hover tip, not another line in the row.
    const detail = [
      sp.requests ? L("us.lineRequests", { n: sp.requests }) : null, sp.toolCalls ? L("us.lineTools", { n: sp.toolCalls }) : null,
      sp.contextTokens ? L("us.lineContext", { n: usShort(sp.contextTokens) }) : null].filter(Boolean).join(" · ");
    if (detail) when.title = detail;
    const models = document.createElement("span");
    models.className = "us-spend__models";
    models.appendChild(usModels(sp.models || []));
    const cost = document.createElement("span");
    cost.className = "us-spend__cost";
    cost.textContent = usCost({ total: sp.total, costUsd: sp.costUsd });
    main.append(title);
    if (usScope === "all" && sp.userName) {
      const who = document.createElement("span");
      who.className = "us-spend__user";
      who.textContent = sp.userName;
      main.appendChild(who);
    }
    main.append(when, models, cost);
    main.addEventListener("click", () => {
      if (sp.kind === "task" && sp.taskId) {
        // Open the task on its cost tab: that is what the row is about.
        setView("tasks");
        openTask(sp.taskId).then(() => setTaskTab("usage"));
      } else if (sp.agentId) {
        usOpenAgent(sp.agentId, sp.messageId);
      }
    });
    li.appendChild(main);
    const why = (sp.reasons || []).filter(r => US_REASON.includes(r));
    if (why.length) {
      const chips = document.createElement("div");
      chips.className = "us-spend__why";
      why.forEach(r => {
        const c = document.createElement("span");
        c.className = "us-chip";
        c.textContent = L("us.reason." + r);
        c.title = L("us.insHow." + r, { detail: "" });
        chips.appendChild(c);
      });
      li.appendChild(chips);
    }
    return li;
  }));
}

/** Opens an agent's chat, and the reply when given (it may be in an older part of the conversation). */
async function usOpenAgent(agentId, messageId) {
  setView("chat");
  await loadAgents();
  const a = agents.find(x => x.id === agentId);
  if (!a) { showToast(L("us.goneAgent"), true); return; }
  await selectAgent(a);
  if (!messageId) return;
  const msg = el.messages.querySelector('.msg[data-mid="' + CSS.escape(messageId) + '"]');
  if (!msg) return;
  msg.scrollIntoView({ block: "center" });
  msg.classList.add("is-flash");
  setTimeout(() => msg.classList.remove("is-flash"), 2000);
}

/** The detail in the kind picked: one row per agent, or per task. */
function usRenderDetail() {
  const s = usLast;
  if (!s) return;
  usEl.kinds.querySelectorAll(".model-tab").forEach(b => b.classList.toggle("is-active", b.dataset.kind === usKind));
  if (usKind === "system") {
    // The background's own checks, per kind and model: what keeping the model statuses current costs.
    usEl.detail.replaceChildren(usTable(null, s.system || [], {
      textCols: 1,
      head: [L("us.colCheck"), L("us.colModel"), L("us.cost"), L("us.input"), L("us.colCache"), L("us.output"),
        L("us.colTotal"), L("us.colRuns"), L("us.colLast")],
      cells: r => { const [kind, model] = r.key.split("|"); return [L("us.src." + kind), usModels(model ? [model] : []),
        usCost(r), usW(r.input), usCacheCell(r), usOutputCell(r), usW(r.total), usNum(r.runs), r.lastAt ? relativeTime(r.lastAt) : "—"]; },
    }));
    return;
  }
  if (usKind === "projects") {
    usEl.detail.replaceChildren(usTable(null, s.byProject || [], {
      textCols: 1,
      head: [L("us.colProject"), L("us.colModel"), L("us.cost"), L("us.input"), L("us.colCache"), L("us.output"),
        L("us.colTotal"), L("us.colRuns"), L("us.colLast")],
      cells: r => [r.key ? (r.label || L("us.hiddenProject")) : L("us.noProject"), usModels(r.models), usCost(r),
        usNum(r.input), usCacheCell(r), usOutputCell(r), usNum(r.total), usNum(r.runs), r.lastAt ? relativeTime(r.lastAt) : "—"],
    }));
    return;
  }
  const agents = usKind === "agents";
  const rows = agents ? s.agents : s.tasks;
  usEl.detail.replaceChildren(usTable(null, rows, {
    textCols: 1,
    head: [L(agents ? "us.colAgent" : "us.colTask"), L("us.colModel"), L("us.cost"), L("us.input"),
      L("us.colCache"), L("us.output"), L("us.colTotal"), L("us.colRuns"), L("us.colLast")],
    cells: r => [usLink(r, agents), usModels(r.models), usCost(r), usW(r.input),
      usCacheCell(r), usOutputCell(r), usW(r.total), usNum(r.runs), r.lastAt ? relativeTime(r.lastAt) : "—"],
  }));
}

/** Cache read and write in one column; the split is the hover tip. */
function usCacheCell(r) {
  const s = document.createElement("span");
  s.textContent = usW(r.cacheRead + r.cacheWrite);
  s.title = L("us.cacheRead") + " " + usNum(r.cacheRead) + "\n" + L("us.cacheWrite") + " " + usNum(r.cacheWrite);
  return s;
}

/** Output, with what the model thought on hover (thinking is part of the total, not of output). */
function usOutputCell(r) {
  const s = document.createElement("span");
  s.textContent = usW(r.output);
  if (r.reasoning) s.title = L("us.reasoning") + " " + usNum(r.reasoning);
  return s;
}

/** The row's name, opening the agent's chat or the task when there's one to open. */
function usLink(r, agent) {
  const name = agent ? (r.key ? r.label || L("us.goneAgent") : L("us.system")) : (r.label || L("us.goneTask"));
  const target = agent ? (r.key && typeof agents !== "undefined" ? agents.find(a => a.id === r.key) : null) : r.key;
  if (!target || (!agent && !r.label)) return name;
  const b = document.createElement("button");
  b.type = "button";
  b.className = "us-link";
  b.textContent = name;
  b.addEventListener("click", () => {
    if (agent) { setView("chat"); selectAgent(target); } else { setView("tasks"); openTask(target); }
  });
  return b;
}

/** One stacked bar per day (input, cache read, cache write, output), scaled to the busiest day. */
function usRenderChart(days) {
  const max = Math.max(1, ...days.map(d => d.total));
  usEl.chart.replaceChildren(...days.map(d => {
    const col = document.createElement("div");
    col.className = "us-day";
    col.title = d.key + "\n" + L("us.input") + " " + usNum(d.input) + "\n" + L("us.cacheRead") + " " + usNum(d.cacheRead)
      + "\n" + L("us.cacheWrite") + " " + usNum(d.cacheWrite) + "\n" + L("us.output") + " " + usNum(d.output) + "\n" + usCost(d);
    const bar = document.createElement("div");
    bar.className = "us-bar";
    bar.style.height = Math.max(2, Math.round(100 * d.total / max)) + "%";
    [["is-output", d.output], ["is-cache-write", d.cacheWrite], ["is-cache-read", d.cacheRead], ["is-input", d.input]]
      .forEach(([cls, n]) => {
        if (!n) return;
        const seg = document.createElement("i");
        seg.className = cls;
        seg.style.flexGrow = String(n);
        bar.appendChild(seg);
      });
    const label = document.createElement("span");
    label.className = "us-day__label";
    label.textContent = d.key.slice(5);
    col.append(bar, label);
    return col;
  }));
  if (!days.length) {
    const p = document.createElement("p");
    p.className = "kb-empty";
    p.textContent = L("us.empty");
    usEl.chart.appendChild(p);
  }
}

/** Rows as a table; a cell may be text or an element. {@code title} null: no heading. */
function usTable(title, rows, opts = {}) {
  const box = document.createElement("section");
  box.className = "us-table";
  if (title) {
    const h = document.createElement("h3");
    h.className = "panel__title panel__title--spaced";
    h.textContent = title;
    box.appendChild(h);
  }
  const scroll = document.createElement("div");
  scroll.className = "us-scroll";
  const table = document.createElement("table");
  table.className = "ctable us-ctable";
  const head = opts.head || [L("us.colModel"), L("us.input"), L("us.cacheRead"), L("us.cacheWrite"), L("us.output"),
    L("us.colTotal"), L("us.cost"), L("us.colRuns")];
  const thead = document.createElement("thead");
  const htr = document.createElement("tr");
  head.forEach((x, i) => {
    const th = document.createElement("th");
    if (i > (opts.textCols || 0)) th.className = "num";
    th.textContent = x;
    htr.appendChild(th);
  });
  thead.appendChild(htr);
  const body = document.createElement("tbody");
  rows.forEach(r => {
    const tr = document.createElement("tr");
    const cells = opts.cells ? opts.cells(r) : [opts.models ? usModels([r.key]) : r.label || r.key || "—", usW(r.input), usW(r.cacheRead),
      usW(r.cacheWrite), usW(r.output), usW(r.total), usCost(r), usNum(r.runs)];
    cells.forEach((c, i) => {
      const td = document.createElement("td");
      if (i > (opts.textCols || 0)) td.className = "num";
      if (c instanceof window.Node) td.appendChild(c); else td.textContent = c;
      tr.appendChild(td);
    });
    body.appendChild(tr);
  });
  if (!rows.length) {
    const tr = document.createElement("tr");
    const td = document.createElement("td");
    td.colSpan = head.length;
    td.className = "kb-empty";
    td.textContent = L("us.empty");
    tr.appendChild(td);
    body.appendChild(tr);
  }
  table.append(thead, body);
  scroll.appendChild(table);
  box.appendChild(scroll);
  return box;
}

usEl.period.value = remembered("superagent.usage.period", usEl.period.value);
usEl.period.addEventListener("change", () => {
  remember("superagent.usage.period", usEl.period.value);
  loadUsage();
});
usEl.kinds.addEventListener("click", e => {
  const b = e.target.closest(".model-tab");
  if (!b) return;
  usKind = b.dataset.kind;
  usRenderDetail();
});

// ---------- a task's cost tab ----------

async function loadTaskUsage(taskId) {
  const box = document.getElementById("taskUsage");
  let u;
  try { u = usTakeDisplay(await api.taskUsage(taskId)); } catch (e) { return; }
  if (task.id !== taskId) return; // another task was opened meanwhile
  box.replaceChildren();
  if (!u.rows.length) {
    const p = document.createElement("p");
    p.className = "kb-empty";
    p.textContent = L("us.taskEmpty");
    box.appendChild(p);
    return;
  }
  const t = u.total;
  const sum = document.createElement("p");
  sum.className = "task-usage__sum";
  // The line says the two numbers that matter; the token split is the hover tip.
  sum.textContent = L("us.taskSumShort", { total: usNum(t.total), cost: usCost(t) });
  sum.title = L("us.taskSum", { total: usNum(t.total), input: usNum(t.input), read: usNum(t.cacheRead),
    write: usNum(t.cacheWrite), output: usNum(t.output), cost: usCost(t) });
  const info = document.createElement("span");
  info.className = "us-info";
  info.textContent = " ⓘ";
  info.title = L("us.note") + (t.costPartial ? "\n" + L("us.partial") : "");
  sum.appendChild(info);
  box.appendChild(sum);
  // A complex task: what it cost itself (planning, summing up) and what each subtask cost.
  if ((u.byTask || []).length) {
    box.appendChild(usTable(L("us.bySubtask"), u.byTask.map(x => Object.assign({}, x,
      { label: x.key === taskId ? L("us.mainTask") : x.label }))));
  }
  // Which step the money went to: development, review, acceptance, the fix rounds…
  if ((u.byStep || []).length) {
    box.appendChild(usTable(L("us.byStep"), u.byStep.map(x => Object.assign({}, x, { label: usStepName(x.key) }))));
  }
  box.appendChild(usTable(L("us.byModel"), u.byModel, { models: true }));
  // Every run, oldest first: when, which step, which model, how many calls, its tokens and cost.
  box.appendChild(usTable(L("us.runsTitle"), u.rows, {
    textCols: 2,
    head: [L("us.colWhen"), L("us.colStep"), L("us.colModel"), L("us.colCalls"), L("us.colContext"), L("us.input"),
      L("us.cacheRead"), L("us.cacheWrite"), L("us.output"), L("us.cost")],
    cells: r => [formatDateTime(r.at), r.step ? usStepName(r.step) : usSource(r.source), usModels(r.model ? [r.model] : []),
      usCalls(r), r.contextTokens ? usShort(r.contextTokens) : "—", usW(r.input), usW(r.cacheRead),
      usW(r.cacheWrite), usW(r.output), usCost(r)],
  }));
}

/** A task step's name as the task page shows it; "" = runs outside the steps. */
function usStepName(key) {
  if (!key) return L("us.stepOther");
  const k = "hn.step." + key;
  return L(k) === k ? key : L(k);
}

/** "12 / 30": model calls / tool calls, as far as they're known. */
function usCalls(r) {
  if (!r.requests && !r.toolCalls) return "—";
  return (r.requests || "—") + " / " + (r.toolCalls || 0);
}

// ---------- under each chat reply: what it cost, and a word when it cost more than it had to ----------

// Past these a reply is worth a second look: each tool call re-reads the whole conversation.
const US_MANY_CALLS = 40, US_BIG_CONTEXT = 200000;

/** One reply's cost line; {@code t} from the reply usage API. */
function usReplyLine(t) {
  const line = document.createElement("div");
  line.className = "us-line";
  const calls = Math.max(t.requests || 0, t.toolCalls || 0);
  const bits = [t.costUsd == null ? L("us.noPrice") : usCost({ total: t.total, costUsd: t.costUsd, displayAmount: t.displayAmount, displayCurrency: t.displayCurrency })
    + (t.costPartial ? "*" : "")];
  if (t.requests) bits.push(L("us.lineRequests", { n: t.requests }));
  if (t.toolCalls) bits.push(L("us.lineTools", { n: t.toolCalls }));
  if (t.contextTokens) bits.push(L("us.lineContext", { n: usShort(t.contextTokens) }));
  bits.push(usShort(t.total) + " tokens");
  const parts = usReplyParts(t.parts);
  if (parts.most) bits.push(parts.most);
  const main = document.createElement("span");
  main.textContent = bits.join(" · ");
  line.appendChild(main);
  const why = [];
  if (calls >= US_MANY_CALLS) why.push(L("us.whyCalls"));
  if (t.contextTokens >= US_BIG_CONTEXT) why.push(L("us.whyContext"));
  if (t.outcome === "stopped") why.push(L("us.whyStopped"));
  if (why.length) {
    line.classList.add("is-warn");
    const w = document.createElement("span");
    w.className = "us-line__why";
    w.textContent = why.join(" ");
    line.appendChild(w);
  }
  line.title = [(t.models || []).join(", "), ...parts.lines].filter(Boolean).join("\n");
  return line;
}

/** Where a reply's money went, by kind of token: one line each for the tooltip, and the biggest share. */
function usReplyParts(p) {
  if (!p) return { lines: [], most: null };
  const rows = [["input", p.input, p.inputUsd], ["cacheWrite", p.cacheWrite, p.cacheWriteUsd],
    ["cacheRead", p.cacheRead, p.cacheReadUsd], ["output", p.output, p.outputUsd]];
  const lines = rows.filter(r => r[1]).map(([k, n, usd]) =>
    L("us.part." + k) + "：" + usShort(n) + (usd == null ? "" : " · " + usCost({ total: 1, costUsd: usd })));
  const sum = rows.reduce((s, r) => s + (r[2] || 0), 0);
  const top = rows.reduce((a, b) => (b[2] || 0) > (a[2] || 0) ? b : a);
  const most = sum > 0 && top[2] / sum >= 0.5
    ? L("us.partMost", { part: L("us.part." + top[0]), pct: usPct(top[2] / sum) }) : null;
  return { lines, most };
}

async function attachReplyUsage(agentId) {
  if (!agentId) return;
  const ids = [...el.messages.querySelectorAll(".msg--agent[data-mid]")].map(m => m.dataset.mid).slice(-200);
  if (!ids.length) return;
  const list = await api.replyUsage(agentId, ids).catch(() => null);
  if (!list || activeAgentId !== agentId) return;
  const pinned = atMessageBottom(240); // the cost line adds height under the last reply
  list.forEach(t => {
    const msg = el.messages.querySelector('.msg[data-mid="' + CSS.escape(t.messageId) + '"]');
    if (!msg || msg.querySelector(".us-line")) return;
    msg.appendChild(usReplyLine(t));
  });
  if (pinned) scrollToBottomSoon();
}

// Every record of the period as a spreadsheet, for checking against a provider's bill.
document.getElementById("usExport").addEventListener("click", () => {
  const base = usScope === "all" && isAdmin ? "/api/v1/admin/usage/export" : "/api/v1/usage/export";
  window.location.href = base + "?period=" + encodeURIComponent(usEl.period.value)
    + "&tz=" + encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone || "");
});
