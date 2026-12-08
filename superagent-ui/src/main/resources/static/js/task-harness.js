// SuperAgent UI — A harness-run task's detail: its steps, findings and review rounds for every flow; for a general task
// (and a complex task's conclusion, a work type's run) a summary card, the checklist, the checks and what it produced.
// A flow a plugin brings draws the rest itself (registerTaskView, in its own script), with hnAddTab for its tabs.
// Classic script sharing one global scope with the others; index.html loads it after tasks.js.
"use strict";

Object.assign(api, {
  /** A piece of a task's flow record its page fetches when opened (a coding task's diff of one file). */
  taskPart: (id, part, arg) => fetch("/api/v1/tasks/" + encodeURIComponent(id) + "/parts/" + encodeURIComponent(part)
    + "?arg=" + encodeURIComponent(arg || "")).then(kbJson),
});

const hnEl = {
  box: document.getElementById("taskHarness"),
  env: document.getElementById("hnEnv"),
  pipe: document.getElementById("hnPipe"),
  stop: document.getElementById("hnStop"),
  criteria: document.getElementById("hnCriteria"),
  check: document.getElementById("hnCheck"),
  gtabs: { gcrit: document.getElementById("hnTabCriteria"), gcheck: document.getElementById("hnTabCheck") },
};
// The tabs in the order the page declares them; a general task follows its own work: criteria, the run, the
// check, then what it produced.
const hnTabOrder = [...tel.tabs.children];
const HN_GENERAL_FIRST = ["gcrit", "run", "gcheck", "output"];
let hnOpenFiles = new Set(); // diffs kept open across refreshes
let hnShown = null; // the harness last drawn, for the Output tab

/**
 * A tab and its pane for a plugin's part of the task page, before 「Output」: {@code key} names both. Built once when the
 * plugin's script loads; hidden until its view shows it.
 */
function hnAddTab(key, label) {
  const tab = hnEl2("button", "model-tab hn-tab", label);
  tab.type = "button";
  tab.dataset.tab = key;
  tab.hidden = true;
  const output = tel.tabs.querySelector('[data-tab="output"]');
  tel.tabs.insertBefore(tab, output);
  hnTabOrder.splice(hnTabOrder.indexOf(output), 0, tab);
  const pane = hnEl2("div", "task-pane");
  pane.dataset.paneTab = key;
  pane.hidden = true;
  const body = hnEl2("div");
  pane.appendChild(body);
  const outputPane = tel.detailView.querySelector('[data-pane-tab="output"]');
  outputPane.parentNode.insertBefore(pane, outputPane);
  return { tab, body };
}

const hnEl2 = (tag, cls, text) => {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  return e;
};
const hnShort = sha => sha ? sha.slice(0, 7) : "";
const hnDuration = (a, b) => {
  if (!a) return "";
  const ms = (b ? new Date(b) : new Date()) - new Date(a);
  return typeof tmDuration === "function" ? tmDuration(Math.max(0, ms)) : Math.round(ms / 1000) + "s";
};

/** Shows (or hides, for any other task) the coding view; {@code h} is the detail's harness, {@code t} the task. */
function renderHarness(h, t) {
  // A flow's own record (its plugin's view) sits beside the common fields.
  if (h && h.extra) h = Object.assign({}, h, h.extra);
  const on = !!h;
  const general = !!(h && h.general);
  const view = on && !general ? taskViews[h.harness] : null;
  hnShown = h || null;
  hnEl.box.hidden = !on;
  hnEl.box.classList.toggle("hn--general", general);
  Object.entries(taskViews).forEach(([kind, v]) => { if (v !== view && v.hide) v.hide(); });
  if (!view) hnEl.env.replaceChildren();
  Object.values(hnEl.gtabs).forEach(b => { b.hidden = !general; });
  hnArrangeTabs(general);
  tel.tabs.querySelector('[data-tab="output"]').textContent = L(general ? "hn.g.tabOutput" : "tasks.tabOutput");
  if (!on) return;
  if (general) { hnEl.stop.hidden = true; renderGeneral(h, t); return; }
  hnEl.stop.hidden = !h.stopReason;
  hnEl.stop.textContent = h.stopReason ? L("hn.stopped", { reason: h.stopReason }) : "";
  renderHarnessPipe(h);
  if (view) view.render(h, t);
  // The run log is where the agent's work shows: name it so for a harness-run task.
  tel.tabs.querySelector('[data-tab="run"]').textContent = L("hn.tabRun");
}

function hnCount(v) {
  const b = hnEl2("b", "hn-count", v === 0 || v === "" ? "" : String(v));
  return b;
}


function renderHarnessPipe(h) {
  hnEl.pipe.replaceChildren(...h.steps.map((s, i) => {
    const li = hnEl2("li", "hn-step is-" + s.status);
    const top = hnEl2("div", "hn-step__top");
    const dot = hnEl2("span", "hn-dot", s.status === "done" ? "✓" : s.status === "failed" ? "✕" : String(i + 1));
    top.append(dot, hnEl2("span", "hn-step__name", hnStepName(h, s)));
    const meta = hnEl2("span", "hn-step__meta");
    meta.textContent = s.status === "waiting" ? L("hn.waiting")
      : s.status === "running" ? L("hn.running") + " · " + hnDuration(s.startedAt)
      : s.status === "done" ? hnDuration(s.startedAt, s.finishedAt)
      : s.status === "failed" ? L("hn.failed") : "";
    if (s.note) li.title = s.note;
    if (s.status === "done" && s.finishedAt) li.title = (s.note ? s.note + "\n" : "") + formatDateTime(s.finishedAt);
    li.append(top, meta);
    if (s.note) {
      // Each step says what it came to, right under its name: a run is read without hovering.
      const note = hnEl2("span", "hn-step__note", s.note);
      note.title = s.note;
      li.appendChild(note);
    }
    return li;
  }));
}

/** A step's name; in a general or writing flow that went back, the round it is on ("执行 · 第 2 轮"). */
function hnStepName(h, s) {
  // A split task's conclusion is checked like a general task's work: its "execute" step is the summing up.
  const summed = h.harness !== "general" && h.harness !== "worktype";
  const key = h.general ? (summed && s.key === "execute" ? "g.sum" : "g." + s.key)
    : s.key;
  const name = L("hn.step." + key) === "hn.step." + key ? s.name : L("hn.step." + key);
  const round = h.general && h.general.round > 1 && (s.key === "execute" || s.key === "check")
    && s.status !== "pending" ? h.general.round : 0;
  return round ? name + " · " + L("hn.g.round", { n: round }) : name;
}

/** A general task follows its work: criteria, the run, the check, then the deliverable; other tasks keep the page's order. */
function hnArrangeTabs(general) {
  const first = general ? HN_GENERAL_FIRST : null;
  const order = first
    ? [...first.map(k => hnTabOrder.find(b => b.dataset.tab === k)),
      ...hnTabOrder.filter(b => !first.includes(b.dataset.tab))]
    : hnTabOrder;
  order.forEach(b => tel.tabs.appendChild(b));
}









function hnFindings(list) {
  const ul = hnEl2("ul", "hn-list");
  list.forEach(f => {
    const li = hnEl2("li", "hn-finding");
    li.append(hnEl2("span", "hn-sev is-" + f.severity, L("hn.sev." + f.severity)));
    const body = hnEl2("div", "hn-finding__body");
    const text = hnEl2("span", null, f.text);
    if (f.id && !/^AC/.test(f.id)) text.prepend(hnEl2("span", "hn-finding__id", "#" + f.id));
    body.appendChild(text);
    if (f.where) body.append(hnEl2("span", "hn-finding__where", f.where));
    li.append(body, hnEl2("span", "hn-state is-" + f.state, L("hn.state." + f.state)));
    ul.appendChild(li);
  });
  return ul;
}

/**
 * The rounds of one kind (review | accept), newest first: who looked, what it found and how the count moved since the
 * look before (of either kind), the developer's objections and the rulings on them; for acceptance, each criterion.
 */
function hnRounds(all, kind) {
  const box = hnEl2("div", "hn-box");
  const rows = [];
  all.forEach((r, i) => { if (r.kind === kind) rows.push({ r, before: i > 0 ? all[i - 1] : null }); });
  rows.reverse().forEach(({ r, before }) => {
    const round = hnEl2("div", "hn-round hn-look");
    const top = hnEl2("div", "hn-round__head hn-look__head " + (r.passed ? "is-ok" : "is-bad"));
    top.append(hnEl2("span", null, L("hn.roundN", { n: r.round }) + " · " + L(r.passed ? "hn.lookPassed" : "hn.lookIssues", { n: r.blocking })));
    if (r.model) top.append(hnEl2("span", "hn-model", r.model));
    if (before) top.append(hnEl2("span", "hn-trend", L("hn.delta", { from: before.blocking, to: r.blocking })));
    top.append(hnEl2("span", "hn-verdict is-" + (r.verdict === "PASS" ? "ok" : "bad"), "VERDICT: " + (r.verdict || "—")));
    round.appendChild(top);
    if (r.reverted) round.appendChild(hnEl2("div", "hn-fix", L("hn.reverted")));
    (r.rebuttals || []).forEach(b => {
      const d = hnEl2("div", "hn-rebuttal");
      d.append(hnEl2("span", "hn-rebuttal__who", L("hn.rebuttal", { id: b.id.replace(/^AC/, L("hn.criterionShort")) })),
        hnEl2("span", null, b.reason));
      const rule = hnEl2("span", "hn-ruling is-" + (b.ruling || "none"),
        L("hn.ruling." + (b.ruling || "none")) + (b.rulingReason ? "：" + b.rulingReason : ""));
      d.appendChild(rule);
      round.appendChild(d);
    });
    // The review checks the criteria too (since acceptance was merged into it); older rounds of either kind show what they have.
    const shownCriteria = r.criteria && r.criteria.length;
    if (shownCriteria) {
      const ul = hnEl2("ul", "hn-list");
      r.criteria.forEach((c, i) => {
        const li = hnEl2("li", "hn-ac");
        li.append(hnEl2("span", "hn-ac__mark " + (c.met ? "is-ok" : "is-bad"), c.met ? "✓" : "✕"));
        const t = hnEl2("div", "hn-ac__text", (i + 1) + ". " + c.text);
        if (c.evidence) t.append(hnEl2("span", "hn-ac__evidence", c.evidence));
        li.appendChild(t);
        ul.appendChild(li);
      });
      round.appendChild(ul);
    }
    const issues = (r.findings || []).filter(f => !shownCriteria || !/^AC\d+$/.test(f.id || ""));
    if (issues.length) {
      round.appendChild(hnFindings(issues));
    } else if (!shownCriteria) {
      round.appendChild(hnEl2("p", "hn-look__none", L("hn.noIssues")));
    }
    box.appendChild(round);
  });
  return box;
}

/**
 * The Output tab of a coding task: what was delivered (the merge commit or the PR), then what changed, what it was
 * held to and how the platform checked it. Without a delivery yet, false (the caller shows its usual text).
 */
function renderHarnessOutput(box, said, t) {
  const h = hnShown;
  if (h && h.general) return renderGeneralOutput(box, h, said, t);
  if (!h || !h.delivery) return false;
  box.replaceChildren();
  const out = hnEl2("div", "hn-out");
  const merged = h.delivery.result && !/^https?:/.test(h.delivery.result);
  const head = hnEl2("div", "hn-out__head");
  head.append(hnEl2("span", "hn-out__icon", "✓"));
  const text = hnEl2("div");
  text.append(hnEl2("p", "hn-out__title", L("hn.outDelivered")));
  const note = hnEl2("p", "hn-out__note", h.delivery.note || "");
  if (h.delivery.result && /^https?:/.test(h.delivery.result)) {
    note.append(" · ");
    const a = hnEl2("a", null, L("hn.openPr"));
    a.href = h.delivery.result;
    a.target = "_blank";
    a.rel = "noopener";
    note.appendChild(a);
  }
  text.appendChild(note);
  const add = h.files.reduce((n, f) => n + f.added, 0), del = h.files.reduce((n, f) => n + f.removed, 0);
  const met = h.criteria.filter(c => c.met).length;
  const last = h.rounds[h.rounds.length - 1];
  const stats = hnEl2("div", "hn-out__stats");
  const stat = (label, value) => {
    const s = hnEl2("span", null, label + " ");
    s.appendChild(hnEl2("b", null, value));
    stats.appendChild(s);
  };
  stat(L("hn.tabDiff"), L("hn.filesShort", { n: h.files.length }) + " · +" + add + " −" + del);
  if (h.criteria.length) stat(L("hn.criteria"), met + " / " + h.criteria.length);
  if (last) stat(L("hn.tabVerify"), L(last.passed ? "hn.outPassed" : "hn.outFailed", { n: last.round }));
  if (merged) stat(L("hn.commit"), hnShort(h.delivery.result));
  text.appendChild(stats);
  head.appendChild(text);
  out.appendChild(head);

  if (h.criteria.length) {
    const sec = hnEl2("section");
    const sh = hnEl2("div", "hn-section__head");
    sh.append(hnEl2("h3", null, L("hn.criteria")), hnEl2("span", "hn-section__sum", L("hn.criteriaMet", { met, n: h.criteria.length })));
    const ul = hnEl2("ul", "hn-list");
    h.criteria.forEach(c => {
      const li = hnEl2("li", "hn-ac");
      li.append(hnEl2("span", "hn-ac__mark " + (c.met ? "is-ok" : "is-wait"), c.met ? "✓" : "…"));
      const t = hnEl2("div", "hn-ac__text", c.text);
      if (c.evidence) t.append(hnEl2("span", "hn-ac__evidence", c.evidence));
      li.appendChild(t);
      ul.appendChild(li);
    });
    sec.append(sh, ul);
    out.appendChild(sec);
  }
  if (h.files.length) {
    const sec = hnEl2("section");
    const sh = hnEl2("div", "hn-section__head");
    const sum = hnEl2("span", "hn-delta");
    sum.append(hnEl2("span", "a", "+" + add), hnEl2("span", "d", "−" + del));
    sh.append(hnEl2("h3", null, L("hn.filesN", { n: h.files.length })), sum);
    const ul = hnEl2("ul", "hn-list");
    h.files.forEach(f => {
      const li = hnEl2("li", "hn-file hn-file--static");
      const slash = f.path.lastIndexOf("/");
      const path = hnEl2("span", "hn-path");
      if (slash >= 0) path.append(hnEl2("span", "hn-dir", f.path.slice(0, slash + 1)));
      path.append(f.path.slice(slash + 1));
      const d = hnEl2("span", "hn-delta");
      d.append(hnEl2("span", "a", "+" + f.added), hnEl2("span", "d", "−" + f.removed));
      li.append(hnEl2("span", "hn-chev", "·"), path, d);
      ul.appendChild(li);
    });
    sec.append(sh, ul);
    out.appendChild(sec);
  }
  if (last) {
    const sec = hnEl2("section");
    const sh = hnEl2("div", "hn-section__head");
    sh.append(hnEl2("h3", null, L("hn.lastChecks", { n: last.round })), hnEl2("span", "hn-section__sum", L("hn.verifyHint")));
    const box2 = hnEl2("div", "hn-box");
    last.checks.forEach((c, i) => {
      const row = hnEl2("div", "hn-check");
      if (i === 0) row.style.borderTop = "0";
      row.append(hnEl2("code", null, c.command),
        hnEl2("span", "hn-exit " + (c.exitCode === 0 ? "is-ok" : "is-bad"), L(c.exitCode === 0 ? "hn.passed" : "hn.exitFailed", { code: c.exitCode })),
        hnEl2("span", "hn-check__time", tmDuration(c.millis)));
      box2.appendChild(row);
    });
    sec.append(sh, box2);
    out.appendChild(sec);
  }
  box.appendChild(out);
  return true;
}

// --- a general task (and a complex task's conclusion) ---

function renderGeneral(h, t) {
  renderGeneralCard(h, t);
  renderHarnessPipe(h);
  const g = h.general;
  const met = h.criteria.filter(c => c.met).length;
  hnEl.gtabs.gcrit.replaceChildren(L("hn.g.tabCriteria"), hnCount(h.criteria.length ? met + "/" + h.criteria.length : ""));
  hnEl.gtabs.gcheck.replaceChildren(L("hn.g.tabCheck"), hnCount(g.checks.length || ""));
  tel.tabs.querySelector('[data-tab="run"]').textContent = L("hn.g.tabRun");
  renderGeneralCriteria(h);
  renderGeneralChecks(h);
}

/** Status, model (and the one that checked), time, spend and the step it is on. */
function renderGeneralCard(h, t) {
  hnEl.env.replaceChildren();
  const kv = (label, value, tip) => {
    const d = hnEl2("div", "hn-kv");
    d.append(hnEl2("span", null, label), hnEl2("b", null, value || "—"));
    if (tip) d.dataset.tip = tip;
    hnEl.env.appendChild(d);
  };
  const checks = h.general.checks;
  const checker = [...checks].reverse().map(c => c.checker).find(Boolean);
  const current = h.steps.find(s => s.status !== "done");
  kv(L("hn.g.status"), TASK_STATUS_LABEL[t.status] || t.status);
  kv(L("tasks.model"), taskModelLabel(t) + (checker ? " · " + L("hn.g.checkedOn", { m: checker }) : ""),
    checker ? L("hn.g.checkerTip") : null);
  kv(L("tasks.elapsed"), formatElapsed(t));
  kv(L("tasks.spend"), "$" + Number(t.spend || 0).toFixed(2));
  kv(L("hn.g.current"), current ? hnStepName(h, current) + (current.status === "waiting" ? " · " + L("hn.waiting") : "")
    : L("hn.g.delivered"));
}

function hnCriterionRow(c, i) {
  const li = hnEl2("li", "hn-ac");
  const judged = !!c.evidence;
  li.append(hnEl2("span", "hn-ac__mark " + (c.met ? "is-ok" : judged ? "is-bad" : "is-wait"), c.met ? "✅" : judged ? "❌" : "…"));
  const txt = hnEl2("div", "hn-ac__text", (i + 1) + ". " + c.text);
  if (c.agentAdded) txt.append(hnEl2("span", "hn-added", L("hn.g.agentAdded")));
  if (c.evidence) txt.append(hnEl2("span", "hn-ac__evidence", c.evidence));
  li.appendChild(txt);
  return li;
}

function renderGeneralCriteria(h) {
  const box = hnEl.criteria;
  box.replaceChildren();
  const g = h.general;
  if (!h.criteria.length) {
    box.append(hnEl2("p", "kb-empty", L("hn.g.noCriteria")));
    return;
  }
  if (g.deliverables.length) {
    const sec = hnEl2("section", "hn-section");
    const head = hnEl2("div", "hn-section__head");
    head.append(hnEl2("h3", null, L("hn.g.deliverables")));
    const ul = hnEl2("ul", "hn-list");
    g.deliverables.forEach(d => {
      const li = hnEl2("li", "hn-ac");
      li.append(hnEl2("span", "hn-ac__mark", "·"),
        hnEl2("div", "hn-ac__text", d.name + " · " + (d.type === "reply" ? L("hn.g.typeReply") : d.type)));
      ul.appendChild(li);
    });
    sec.append(head, ul);
    box.appendChild(sec);
  }
  const sec = hnEl2("section", "hn-section");
  const head = hnEl2("div", "hn-section__head");
  const met = h.criteria.filter(c => c.met).length;
  const added = h.criteria.filter(c => c.agentAdded).length;
  head.append(hnEl2("h3", null, L("hn.criteria")), hnEl2("span", "hn-section__sum",
    L("hn.criteriaMet", { met, n: h.criteria.length }) + (added ? " · " + L("hn.g.addedN", { n: added }) : "")));
  const ul = hnEl2("ul", "hn-list");
  h.criteria.forEach((c, i) => ul.appendChild(hnCriterionRow(c, i)));
  sec.append(head, ul);
  box.appendChild(sec);
}

function renderGeneralChecks(h) {
  const box = hnEl.check;
  box.replaceChildren();
  const head = hnEl2("div", "hn-section__head");
  head.append(hnEl2("h3", null, L("hn.g.tabCheck")), hnEl2("span", "hn-section__sum", L("hn.g.checkHint")));
  box.appendChild(head);
  const checks = h.general.checks;
  if (!checks.length) {
    box.append(hnEl2("p", "kb-empty", L("hn.noRounds")));
    return;
  }
  const list = hnEl2("div", "hn-box");
  [...checks].reverse().forEach(c => {
    const round = hnEl2("div", "hn-round");
    const verdict = c.verdict ? " · " + L("hn.g.verdict", { v: c.verdict }) + (c.checker ? "（" + c.checker + "）" : "")
      : " · " + L("hn.g.noModel");
    round.append(hnEl2("div", "hn-round__head " + (c.passed ? "is-ok" : "is-bad"),
      L(c.passed ? "hn.g.roundPassed" : "hn.g.roundFailed", { n: c.round, time: formatDateTime(c.at).slice(11, 16) }) + verdict));
    c.platform.forEach(p => {
      const row = hnEl2("div", "hn-check");
      row.append(hnEl2("span", "hn-exit " + (p.passed ? "is-ok" : "is-bad"), p.passed ? (p.warning ? "⚠️" : "✅") : "❌"),
        hnEl2("b", null, p.name), hnEl2("span", "hn-check__time", p.detail));
      round.appendChild(row);
    });
    if (!c.passed && c.issues.length) {
      const ul = hnEl2("ul", "hn-issues");
      c.issues.forEach(i => ul.appendChild(hnEl2("li", null, i)));
      round.appendChild(ul);
    }
    list.appendChild(round);
  });
  box.appendChild(list);
}

/** What it produced: file cards (preview, download), then its closing note; a stop for the user says why first. */
function renderGeneralOutput(box, h, text, t) {
  box.replaceChildren();
  const out = hnEl2("div", "hn-out");
  const waiting = h.steps.find(s => s.status === "waiting");
  if (waiting && waiting.note) {
    const note = hnEl2("div", "hn-gnote is-wait markdown");
    note.innerHTML = renderMarkdown(waiting.note);
    out.appendChild(note);
  }
  const files = task.filesList || [];
  if (files.length) {
    const sec = hnEl2("section");
    const sh = hnEl2("div", "hn-section__head");
    sh.append(hnEl2("h3", null, L("hn.g.files", { n: files.length })));
    const grid = hnEl2("div", "hn-cards");
    files.forEach(f => {
      const card = hnEl2("div", "hn-card");
      const name = hnEl2("div", "hn-card__name");
      name.append(hnEl2("span", "hn-card__icon", fileIcon(f)), hnEl2("span", null, f.name));
      const meta = hnEl2("div", "hn-card__meta", f.kind === "link" ? L("hn.g.link") : formatBytes(f.size));
      const acts = hnEl2("div", "hn-card__acts");
      const view = hnEl2("button", "link-btn", L("hn.g.preview"));
      view.type = "button";
      view.addEventListener("click", () => openFile(f));
      acts.appendChild(view);
      if (f.kind !== "link") {
        const dl = hnEl2("a", "link-btn", L("hn.g.download"));
        dl.href = fileContentUrl(f.id, true);
        acts.appendChild(dl);
      }
      card.append(name, meta, acts);
      grid.appendChild(card);
    });
    sec.append(sh, grid);
    out.appendChild(sec);
  }
  const sec = hnEl2("section");
  const sh = hnEl2("div", "hn-section__head");
  sh.append(hnEl2("h3", null, L("hn.g.note")));
  sec.appendChild(sh);
  if (text) {
    const body = hnEl2("div", "hn-gnote markdown");
    body.innerHTML = renderMarkdown(text);
    sec.appendChild(body);
  } else {
    sec.appendChild(hnEl2("p", "task-output__empty",
      L(t && (t.status === "error" || t.status === "stopped") ? "tasks.outputNone" : "tasks.outputWaiting")));
  }
  out.appendChild(sec);
  box.appendChild(out);
  return true;
}
