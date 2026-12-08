// SuperAgent UI — Admin analytics: platform-wide figures, tasks per day, usage by model.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

let anDays = Number(remembered("superagent.analytics.days", 30)) || 30;

async function loadAnalytics() {
  anPeoplePage = 1;
  anModelsPage = 1;
  document.querySelectorAll("#anPeriods button").forEach(b => b.classList.toggle("is-active", Number(b.dataset.days) === anDays));
  loadAnalyticsPeople();
  loadAnalyticsModels();
  const res = await fetch("/api/v1/admin/analytics?days=" + anDays).then(r => r.json()).catch(() => null);
  const a = res && res.data;
  if (!a) return;
  const pct = a.successRate == null ? "—" : Math.round(a.successRate * 100) + "%";
  const cards = [
    [a.users, L("an.users"), L("an.usersSub", { n: a.enabledUsers })],
    [a.activeUsers, L("an.active", { days: a.activeDays }), ""],
    [a.tasks, L("an.tasksTotal"), L("an.tasksSub", { done: a.tasksDone, failed: a.tasksFailed })],
    [pct, L("an.success"), ""],
    [a.agents, L("an.agents"), ""],
    [a.automations, L("an.automations"), L("an.enabledSub", { n: a.enabledAutomations })],
  ];
  document.getElementById("anCards").replaceChildren(...cards.map(([value, label, sub]) => {
    const card = document.createElement("div");
    card.className = "stat-card";
    const v = document.createElement("span");
    v.className = "stat-card__value";
    v.textContent = value;
    const l = document.createElement("span");
    l.className = "stat-card__label";
    l.textContent = label;
    card.append(v, l);
    if (sub) {
      const s = document.createElement("span");
      s.className = "stat-card__sub";
      s.textContent = sub;
      card.appendChild(s);
    }
    return card;
  }));

  // Tasks per day: three thin bars per day (created / done / failed), scaled to the busiest day.
  const max = Math.max(1, ...a.daily.map(d => Math.max(d.created, d.done, d.failed)));
  const every = Math.ceil(a.daily.length / 14); // a label every so many days, so they don't crowd
  document.getElementById("anChart").replaceChildren(...a.daily.map((d, i) => {
    const col = document.createElement("div");
    col.className = "an-day";
    col.title = d.date + " · " + L("an.created") + " " + d.created + " · " + L("an.done") + " " + d.done
      + " · " + L("an.failed") + " " + d.failed;
    const bars = document.createElement("div");
    bars.className = "an-bars";
    [["is-created", d.created], ["is-done", d.done], ["is-failed", d.failed]].forEach(([cls, n]) => {
      const bar = document.createElement("i");
      bar.className = cls;
      bar.style.height = (n / max * 100) + "%";
      bars.appendChild(bar);
    });
    const label = document.createElement("span");
    label.className = "an-day__label";
    label.textContent = (a.daily.length - 1 - i) % every === 0 ? String(d.date).slice(5) : "";
    col.append(bars, label);
    return col;
  }));
}

document.getElementById("anPeriods").addEventListener("click", e => {
  const b = e.target.closest("button[data-days]");
  if (!b) return;
  anDays = Number(b.dataset.days);
  remember("superagent.analytics.days", anDays);
  loadAnalytics();
});

const anPeriodLabel = () => L("an.p" + anDays);
const anTz = () => encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone || "");
const anMoney = v => v == null ? "—" : usCost({ total: 1, costUsd: v });

/** Fills a table body: numeric columns right-aligned, nodes as they are. */
function anRows(tbody, rows, numeric) {
  tbody.replaceChildren(...rows.map(cells => {
    const tr = document.createElement("tr");
    cells.forEach((c, j) => {
      const td = document.createElement("td");
      if (numeric.has(j)) td.className = "num";
      if (c instanceof window.Node) td.appendChild(c); else td.textContent = c;
      tr.appendChild(td);
    });
    return tr;
  }));
}

function anShare(value, top, all) {
  const share = document.createElement("span");
  share.className = "us-share";
  const bar = document.createElement("i");
  bar.style.width = (value ? Math.max(2, 100 * value / (top || 1)) : 0) + "%";
  const pct = document.createElement("b");
  pct.textContent = all && value ? usPct(value / all) : "—";
  share.append(bar, pct);
  return share;
}

function anPager(key, d, go) {
  const pages = Math.max(1, Math.ceil(d.total / d.size));
  document.getElementById("an" + key + "Pager").hidden = pages <= 1;
  document.getElementById("an" + key + "Info").textContent = L("an." + key.toLowerCase() + "Page", { total: d.total, page: d.page, pages });
  document.getElementById("an" + key + "Prev").disabled = d.page <= 1;
  document.getElementById("an" + key + "Next").disabled = d.page >= pages;
}
// ---------- everyone by what they spent in the period, a page at a time ----------
let anPeoplePage = 1;
const AN_PEOPLE_SIZE = 20;

async function loadAnalyticsPeople() {
  const tz = encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone || "");
  const res = await fetch("/api/v1/admin/usage/people?period=" + anDays + "&tz=" + tz + "&page=" + anPeoplePage + "&size=" + AN_PEOPLE_SIZE)
    .then(r => r.json()).catch(() => null);
  const d = usTakeDisplay(res && res.data);
  if (!d) return;
  anPeoplePage = d.page;
  // The period's cost, up front: every model call people made, from the usage records.
  document.getElementById("anHeroLabel").textContent = L("an.heroLabel", { period: anPeriodLabel() });
  document.getElementById("anHeroCost").textContent = d.costUsd == null ? usZero() : anMoney(d.costUsd);
  document.getElementById("anHeroSub").textContent = L("an.heroSub", { n: d.total });
  const money = v => v == null ? "—" : usCost({ total: 1, costUsd: v });
  const top = d.items.length && d.items[0].costUsd ? d.items[0].costUsd : 1;
  document.getElementById("anPeople").replaceChildren(...d.items.map((p, i) => {
    const tr = document.createElement("tr");
    const share = document.createElement("span");
    share.className = "us-share";
    const bar = document.createElement("i");
    bar.style.width = (p.costUsd ? Math.max(2, 100 * p.costUsd / top) : 0) + "%";
    const pct = document.createElement("b");
    pct.textContent = d.costUsd && p.costUsd ? usPct(p.costUsd / d.costUsd) : "—";
    share.append(bar, pct);
    let vs = "—";
    if (p.previousUsd && p.costUsd != null) {
      const x = Math.round(100 * (p.costUsd - p.previousUsd) / p.previousUsd);
      vs = (x > 0 ? "+" : "") + x + "%";
    } else if (p.costUsd) vs = L("us.new");
    const cells = [(d.page - 1) * d.size + i + 1, p.name || p.user, money(p.costUsd), share, vs,
      p.replies ? p.replies + " · " + money(p.costPerReply) : "—", p.tasks ? p.tasks + " · " + money(p.costPerTask) : "—",
      p.topAgent ? p.topAgent + " " + usPct(p.topAgentShare) : "—", p.lastAt ? relativeTime(p.lastAt) : "—"];
    const numeric = new Set([0, 2, 4, 5, 6, 8]);
    cells.forEach((c, j) => {
      const td = document.createElement("td");
      if (numeric.has(j)) td.className = "num";
      if (c instanceof window.Node) td.appendChild(c); else td.textContent = c;
      tr.appendChild(td);
    });
    if (!p.costUsd) tr.classList.add("is-idle");
    return tr;
  }));
  anPager("People", d);
}
document.getElementById("anPeoplePrev").addEventListener("click", () => { anPeoplePage--; loadAnalyticsPeople(); });
document.getElementById("anPeopleNext").addEventListener("click", () => { anPeoplePage++; loadAnalyticsPeople(); });

// ---------- every model by what was spent on it in the period, a page at a time ----------
let anModelsPage = 1;

async function loadAnalyticsModels() {
  const res = await fetch("/api/v1/admin/usage/models?period=" + anDays + "&tz=" + anTz() + "&page=" + anModelsPage
    + "&size=" + AN_PEOPLE_SIZE).then(r => r.json()).catch(() => null);
  const d = usTakeDisplay(res && res.data);
  if (!d) return;
  anModelsPage = d.page;
  const top = d.items.length ? d.items[0].costUsd : 0;
  anRows(document.getElementById("anModels"), d.items.map((m, i) => [(d.page - 1) * d.size + i + 1, usModels([m.key]),
    anMoney(m.costUsd), anShare(m.costUsd, top, d.costUsd), usW(m.total), usW(m.input), usW(m.cacheRead), usW(m.output),
    usNum(m.runs), m.lastAt ? relativeTime(m.lastAt) : "—"]), new Set([0, 2, 4, 5, 6, 7, 8, 9]));
  [...document.getElementById("anModels").rows].forEach((tr, i) => tr.classList.toggle("is-idle", !d.items[i].total));
  anPager("Models", d);
}
document.getElementById("anModelsPrev").addEventListener("click", () => { anModelsPage--; loadAnalyticsModels(); });
document.getElementById("anModelsNext").addEventListener("click", () => { anModelsPage++; loadAnalyticsModels(); });
