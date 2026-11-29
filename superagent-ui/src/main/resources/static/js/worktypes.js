// SuperAgent UI — Work types: the way one kind of work is done (its steps, the standards each follows, how each
// counts as done). Read only: people have the agent make and change them in a chat.
// Classic script sharing one global scope with the others; index.html loads it after skills.js.
"use strict";

Object.assign(api, {
  listWorkTypes: () => fetch("/api/v1/worktypes").then(kbJson),
});

const wtEl = {
  tabs: document.getElementById("wtTabs"),
  view: document.getElementById("wtView"),
  list: document.getElementById("wtList"),
  detail: document.getElementById("wtDetail"),
  skills: document.getElementById("skView"),
};
let workTypes = [];
let wtSelected = null; // the work type shown on the right (its id)

const WT_ACTIONS = { confirm: "wt.doConfirm", work: "wt.doWork", write: "wt.doWrite", review: "wt.doReview", deliver: "wt.doDeliver" };

async function loadWorkTypes() {
  try { workTypes = (await api.listWorkTypes()) || []; } catch (e) { workTypes = []; showToast(e.message, true); }
  if (!workTypes.some(w => w.id === wtSelected)) wtSelected = workTypes.length ? workTypes[0].id : null;
  renderWorkTypes();
}

function wtEl2(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  return e;
}

function wtLayer(w) {
  return w.builtIn ? L("sk.builtIn") : w.space === "company" ? L("sk.layerCompany") : L("sk.layerPersonal");
}

function renderWorkTypes() {
  wtEl.list.replaceChildren();
  if (!workTypes.length) {
    wtEl.list.append(wtEl2("p", "kb-empty", L("wt.empty")));
    wtEl.detail.replaceChildren();
    return;
  }
  workTypes.forEach(w => {
    const b = wtEl2("button", "wt-item" + (w.id === wtSelected ? " is-active" : "") + (w.enabled ? "" : " is-off"));
    b.type = "button";
    b.setAttribute("role", "listitem");
    const top = wtEl2("div", "wt-item__top");
    top.append(wtEl2("b", null, w.name), wtEl2("span", "wt-badge" + (w.builtIn ? " is-builtin" : ""), wtLayer(w)));
    b.append(top, wtEl2("span", "wt-item__desc", w.error ? "⚠️ " + w.error : (w.description || "")));
    if (!w.error) b.append(wtEl2("span", "wt-item__steps", L("wt.stepsN", { n: w.steps.length })));
    b.addEventListener("click", () => { wtSelected = w.id; renderWorkTypes(); });
    wtEl.list.appendChild(b);
  });
  renderWorkTypeDetail(workTypes.find(w => w.id === wtSelected));
}

function renderWorkTypeDetail(w) {
  const d = wtEl.detail;
  d.replaceChildren();
  if (!w) return;
  const head = wtEl2("header", "wt-detail__head");
  const title = wtEl2("h2", null, w.name);
  head.append(title);
  const meta = wtEl2("div", "wt-detail__meta");
  meta.append(wtEl2("span", "wt-badge" + (w.builtIn ? " is-builtin" : ""), wtLayer(w)));
  if (!w.enabled) meta.append(wtEl2("span", "wt-badge is-off", L("sk.stateOff")));
  if (w.repo && w.repo !== "none") meta.append(wtEl2("span", "wt-badge", L(w.repo === "required" ? "wt.repoRequired" : "wt.repoOptional")));
  if (w.steps.length) meta.append(wtEl2("span", "wt-detail__flow", w.steps.map(s => s.name).join(" → ")));
  head.append(meta);
  d.append(head);
  if (w.error) {
    d.append(wtEl2("p", "wt-error", w.error));
    return;
  }
  if (w.overview) d.append(wtEl2("p", "wt-detail__overview", w.overview));
  if (w.deliverable) {
    const p = wtEl2("p", "wt-detail__deliver");
    p.append(wtEl2("b", null, L("wt.deliverable") + "："), w.deliverable);
    d.append(p);
  }

  d.append(wtEl2("h3", "wt-h3", L("wt.steps")));
  const ol = wtEl2("ol", "wt-steps");
  w.steps.forEach((s, i) => {
    const li = wtEl2("li", "wt-step is-" + s.action);
    const num = wtEl2("span", "wt-step__num", String(i + 1));
    const body = wtEl2("div", "wt-step__body");
    const line = wtEl2("div", "wt-step__line");
    line.append(wtEl2("b", null, s.name), wtEl2("span", "wt-action", L(WT_ACTIONS[s.action] || s.action)));
    body.append(line);
    if (s.done) {
      const done = wtEl2("p", "wt-step__done");
      done.append(wtEl2("span", null, L("wt.done") + "："), s.done);
      body.append(done);
    }
    if (s.standards.length) {
      const row = wtEl2("div", "wt-step__standards");
      row.append(wtEl2("span", "wt-step__label", L("wt.standards")));
      s.standards.forEach(name => {
        const chip = wtEl2("button", "wt-chip", name);
        chip.type = "button";
        chip.title = L("wt.openStandard");
        chip.addEventListener("click", () => openStandard(name));
        row.append(chip);
      });
      body.append(row);
    }
    const chips = (label, items, name) => {
      const row = wtEl2("div", "wt-step__standards");
      row.append(wtEl2("span", "wt-step__label", L(label)));
      items.forEach(x => row.append(wtEl2("span", "wt-chip is-plain", name(x))));
      body.append(row);
    };
    if (s.evidence) chips("wt.keeps", ["evidence"], () => L("wt.evidence"));
    if (s.checks && s.checks.length) chips("wt.checks", s.checks, c => L("wt.check." + c));
    if (s.reviewers && s.reviewers.length) chips("wt.reviewers", s.reviewers, r => L("wt.role." + r));
    if (s.sections && s.sections.length) {
      const row = wtEl2("div", "wt-step__standards");
      row.append(wtEl2("span", "wt-step__label", L("wt.sections")));
      s.sections.forEach(n => row.append(wtEl2("span", "wt-chip is-plain", n)));
      body.append(row);
    }
    if (s.guide) {
      const more = wtEl2("details", "wt-step__guide");
      more.append(wtEl2("summary", null, L("wt.howTo")));
      const md = wtEl2("div", "markdown");
      md.innerHTML = renderMarkdown(s.guide);
      more.append(md);
      body.append(more);
    }
    li.append(num, body);
    ol.append(li);
  });
  d.append(ol);

  if (w.acceptance.length) {
    d.append(wtEl2("h3", "wt-h3", L("wt.acceptance")));
    const ul = wtEl2("ul", "wt-accept");
    w.acceptance.forEach(a => ul.append(wtEl2("li", null, a)));
    d.append(ul);
  }
  const hint = wtEl2("p", "wt-hint", L(w.canWrite || !w.builtIn ? "wt.hintChat" : "wt.hintChatAdmin", { name: w.name }));
  d.append(hint);
}

/** A standard a step names: shown in the Standards tab with its text open. */
function openStandard(name) {
  const s = skills.find(x => x.name.trim().toLowerCase() === name.trim().toLowerCase());
  showWorkTypeTab("standards");
  if (s) openSkillDrawer(s.id);
  else showToast(L("wt.standardMissing", { name }), true);
}

function showWorkTypeTab(tab) {
  wtEl.tabs.querySelectorAll("[data-wt-tab]").forEach(b => b.classList.toggle("is-active", b.dataset.wtTab === tab));
  wtEl.view.hidden = tab !== "types";
  wtEl.skills.hidden = tab !== "standards";
}

wtEl.tabs.addEventListener("click", e => {
  const b = e.target.closest("[data-wt-tab]");
  if (b) showWorkTypeTab(b.dataset.wtTab);
});
