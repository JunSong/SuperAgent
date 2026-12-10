// Requirement boards share a renderer and detail drawer.
"use strict";

function rqUrl(projectId, key, action) {
  return "/api/v1/requirements"
    + (key == null ? "" : "/" + encodeURIComponent(key))
    + (action == null ? "" : "/" + encodeURIComponent(action))
    + (projectId ? "?project=" + encodeURIComponent(projectId) : "");
}

Object.assign(api, {
  rqBoard: projectId => fetch(rqUrl(projectId)).then(kbJson),
  rqCreate: (projectId, body) => kbPost(rqUrl(projectId), body),
  rqDetail: (projectId, key) => fetch(rqUrl(projectId, key)).then(kbJson),
  rqUpdate: (projectId, key, body) => fetch(rqUrl(projectId, key), {
    method: "PATCH", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  rqAct: (projectId, key, action, note) => kbPost(rqUrl(projectId, key, action), { note: note || null }),
  todoAdd: (title, projectId) => kbPost("/api/v1/inbox/todos", { title, projectId: projectId || null }),
  todoToRequirement: (id, projectId) => kbPost("/api/v1/inbox/todos/" + encodeURIComponent(id) + "/requirement", { projectId }),
});

const rqel = {
  board: document.getElementById("rqBoard"),
  main: document.getElementById("rqMain"),
  scopes: document.getElementById("rqScopes"),
  newProject: document.getElementById("rqNewProject"),
  error: document.getElementById("rqLoadError"),
  cols: document.getElementById("rqCols"),
  tags: document.getElementById("rqTags"),
  working: document.getElementById("rqWorking"),
  needs: document.getElementById("rqNeedsFilter"),
  parked: document.getElementById("rqParkedFilter"),
  source: document.getElementById("rqSource"),
  newForm: document.getElementById("rqNewForm"),
  newInput: document.getElementById("rqNewInput"),
  drawer: document.getElementById("rqDrawer"),
  dTitle: document.getElementById("rqDTitle"),
  dMore: document.getElementById("rqDMore"),
  dBody: document.getElementById("rqDBody"),
};

const RQ_ALL = Symbol("all");
const RQ_COLS = ["todo", "doing", "done"];
let rqFilter = remembered("superagent.rq.filter", RQ_ALL);
let rqProjectChoices = [];
let rqContext = null;
let rqData = null;
let rqLoading = null;
const rqTagFilter = new Set();
let rqDragging = null; // the card being dragged to another column
let rqNeedsOnly = false;
let rqShowParked = false;
let rqDetailRequest = 0;
let rqOpened = null;

async function rqShowSpace() {
  const context = rqMount(rqel.main, rqFilter, false);
  try {
    const projects = await api.listProjects();
    if (currentView !== "requirements" || rqContext !== context) return;
    rqProjectChoices = projects || [];
  } catch (err) {
    if (currentView !== "requirements" || rqContext !== context) return;
    showToast(err.message, true);
  }
  if (rqFilter && rqFilter !== RQ_ALL && !rqProjectChoices.some(p => p.id === rqFilter)) rqFilter = RQ_ALL;
  rqRenderScopes();
  rqMount(rqel.main, rqFilter);
}

function rqRenderScopes() {
  const choices = [[RQ_ALL, L("rq.allScopes")], [null, L("rq.pool")],
    ...rqProjectChoices.map(p => [p.id, p.name])];
  rqel.scopes.replaceChildren(...choices.map(([id, name]) => {
    const button = document.createElement("button");
    button.type = "button";
    button.textContent = name;
    button.title = name;
    button.setAttribute("aria-pressed", String(rqFilter === id));
    button.addEventListener("click", () => {
      if (rqFilter === id) return;
      rqClose();
      rqFilter = id;
      remember("superagent.rq.filter", rqFilter);
      rqRenderScopes();
      rqMount(rqel.main, id);
    });
    return button;
  }));
  const selected = rqel.newProject.value;
  rqel.newProject.replaceChildren(new Option(L("rq.pool"), ""), ...rqProjectChoices
    .filter(p => !projArchived(p)).map(p => new Option(p.name, p.id)));
  if (Array.from(rqel.newProject.options).some(option => option.value === selected)) rqel.newProject.value = selected;
}

function rqMount(host, projectId, load = true) {
  if (rqContext?.host !== host || rqContext.projectId !== projectId || rqel.board.parentElement !== host) {
    rqContext = { host, projectId };
    host.replaceChildren(rqel.board);
    rqel.board.hidden = false;
    rqel.newProject.hidden = host !== rqel.main;
    rqel.newForm.hidden = true;
    rqel.error.hidden = true;
    rqel.cols.replaceChildren();
    rqel.tags.replaceChildren();
    rqel.working.textContent = "";
    rqel.source.textContent = "";
    rqel.needs.hidden = true;
    rqData = null;
    rqTagFilter.clear();
    rqNeedsOnly = false;
    rqShowParked = false;
  }
  if (load) rqLoad();
  return rqContext;
}

function rqVisible(context) {
  return rqContext === context && (context.host === rqel.main ? currentView === "requirements"
    : currentView === "projects" && pjPanelTab === "requirements" && pjCurrent?.id === context.projectId);
}

function rqLoad(refresh = false) {
  const context = rqContext;
  if (!context || !rqVisible(context)) return;
  if (!refresh && rqLoading?.context === context) return rqLoading.promise;
  const request = { context };
  rqLoading = request;
  request.promise = (async () => {
    try {
      const all = context.projectId === RQ_ALL;
      const scopes = all ? [null, ...rqProjectChoices.map(p => p.id)] : [context.projectId];
      const results = await Promise.allSettled(scopes.map(id => api.rqBoard(id)));
      if (rqLoading !== request || !rqVisible(context)) return;
      const boards = results.flatMap(result => result.status === "fulfilled" ? [result.value] : []);
      rqel.error.hidden = boards.length === results.length;
      rqel.error.textContent = L(boards.length ? "rq.partialLoad" : "rq.loadFailed");
      if (!boards.length) return;
      rqData = all ? rqCombineBoards(boards) : boards[0];
      rqRender();
    } finally {
      if (rqLoading === request) rqLoading = null;
    }
  })();
  return request.promise;
}

function rqCombineBoards(boards) {
  const tags = new Map();
  boards.forEach(board => board.tags.forEach(t => tags.set(t.tag, (tags.get(t.tag) || 0) + t.count)));
  const priorities = ["high", "normal", "low"];
  return {
    cards: boards.flatMap(board => board.cards).sort((a, b) => Number(!a.needsYou) - Number(!b.needsYou)
      || priorities.indexOf(a.priority) - priorities.indexOf(b.priority)
      || String(b.updatedAt).localeCompare(String(a.updatedAt))),
    tags: Array.from(tags, ([tag, count]) => ({ tag, count })).sort((a, b) => b.count - a.count),
    agentsWorking: boards.reduce((sum, board) => sum + board.agentsWorking, 0),
  };
}

function rqRender() {
  const d = rqData;
  if (!d) return;
  rqel.newForm.hidden = rqContext.host !== rqel.main && (!d.writable || !d.capabilities.create);
  rqel.working.textContent = d.agentsWorking ? L("rq.working", { n: d.agentsWorking }) : "";
  rqel.working.classList.toggle("is-on", !!d.agentsWorking);
  const source = [];
  if (d.sourceLabel) source.push(L("rq.source", { name: d.sourceLabel }));
  if (d.sourceState === "needs-review") source.push(L("rq.sourceNeedsReview"));
  if (d.sourceState === "unbound") source.push(L("rq.sourceUnbound"));
  if (d.sourceNote) source.push(d.sourceNote);
  if (d.truncated) source.push(L("rq.sourceTruncated"));
  rqel.source.textContent = source.join(" · ");
  rqel.source.classList.toggle("is-review", d.sourceState === "needs-review");
  const needing = d.cards.filter(c => c.needsYou).length;
  rqel.needs.hidden = !needing && !rqNeedsOnly;
  rqel.needs.textContent = L("rq.needsN", { n: needing });
  rqel.needs.classList.toggle("is-on", rqNeedsOnly);
  rqel.parked.classList.toggle("is-on", rqShowParked);
  rqel.tags.replaceChildren(...d.tags.slice(0, 20).map(t => {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "rq-chip" + (rqTagFilter.has(t.tag) ? " is-on" : "");
    b.textContent = t.tag;
    b.addEventListener("click", () => {
      if (rqTagFilter.has(t.tag)) rqTagFilter.delete(t.tag); else rqTagFilter.add(t.tag);
      rqRender();
    });
    return b;
  }));
  rqel.tags.hidden = !d.tags.length;
  const shown = d.cards.filter(c => (!rqNeedsOnly || c.needsYou)
    && (![...rqTagFilter].length || [...rqTagFilter].every(t => c.tags.includes(t))));
  const cols = rqShowParked ? ["parked"] : RQ_COLS;
  rqel.cols.classList.toggle("is-single", rqShowParked);
  rqel.cols.replaceChildren(...cols.map(status => {
    const items = shown.filter(c => c.status === status);
    const col = document.createElement("section");
    col.className = "rq-col rq-col--" + status;
    const head = document.createElement("div");
    head.className = "rq-col__head";
    const name = document.createElement("span");
    name.textContent = L("rq.status." + status);
    const n = document.createElement("b");
    n.textContent = items.length;
    head.append(rqStatusDot(status), name, n);
    col.appendChild(head);
    if (!items.length) {
      const empty = document.createElement("p");
      empty.className = "rq-col__empty";
      empty.textContent = L(status === "todo" && !d.cards.length ? "rq.emptyBoard" : "rq.emptyCol");
      col.appendChild(empty);
    }
    items.forEach(c => col.appendChild(rqCard(c)));
    col.addEventListener("dragover", e => {
      if (!rqDragging || rqDragging.status === status) return;
      e.preventDefault();
      col.classList.add("is-drop");
    });
    col.addEventListener("dragleave", e => { if (!col.contains(e.relatedTarget)) col.classList.remove("is-drop"); });
    col.addEventListener("drop", async e => {
      e.preventDefault();
      col.classList.remove("is-drop");
      const c = rqDragging;
      rqDragging = null;
      if (c && c.status !== status) await rqDo(c, "to-" + status);
    });
    return col;
  }));
}

function rqStatusDot(status) {
  const s = document.createElement("i");
  s.className = "rq-dot rq-dot--" + status;
  s.setAttribute("aria-hidden", "true");
  return s;
}

/** A tag keeps one of a few soft colours, picked from its text, so the same tag looks the same everywhere. */
function rqTagClass(t) {
  let h = 0;
  for (const ch of t) h = (h * 31 + ch.codePointAt(0)) >>> 0;
  return "rq-tag rq-tag--t" + (h % 6);
}

function rqCard(c) {
  const card = document.createElement("article");
  card.className = "rq-card rq-card--" + c.status + (c.needsYou ? " has-needs" : "");
  card.tabIndex = 0;
  const top = document.createElement("div");
  top.className = "rq-card__top";
  const label = document.createElement("span");
  label.className = "rq-card__label";
  label.textContent = c.label;
  top.appendChild(label);
  if (c.priority === "high") {
    const hi = document.createElement("span");
    hi.className = "rq-pri";
    hi.textContent = L("rq.priority.high");
    top.appendChild(hi);
  }
  c.tags.slice(0, 2).forEach(t => {
    const tag = document.createElement("span");
    tag.className = rqTagClass(t);
    tag.textContent = t;
    top.appendChild(tag);
  });
  if (c.tags.length > 2) {
    const more = document.createElement("span");
    more.className = "rq-tag";
    more.textContent = "+" + (c.tags.length - 2);
    top.appendChild(more);
  }
  if (c.writable) {
    // Off the board without opening it: the same confirmed delete the panel offers.
    const del = document.createElement("button");
    del.type = "button";
    del.className = "rq-card__del";
    del.textContent = "×";
    del.title = L("rq.delete");
    del.setAttribute("aria-label", L("rq.delete"));
    del.addEventListener("click", async e => {
      e.stopPropagation();
      await rqDo(c, "delete");
    });
    top.appendChild(del);
  }
  const title = document.createElement("div");
  title.className = "rq-card__title";
  title.textContent = c.title;
  const line = document.createElement("div");
  line.className = "rq-card__line";
  if (c.needsYou) {
    line.classList.add("is-needs");
    line.textContent = L("rq.needs." + c.needsYou) + (c.needsNote ? " · " + c.needsNote : "");
  } else if (c.activity) {
    line.classList.add("is-busy");
    line.textContent = c.activity;
  } else {
    line.textContent = (c.tasks ? L("rq.tasksDone", { done: c.tasksDone, n: c.tasks }) + " · " : "") + relativeTime(c.updatedAt);
  }
  card.append(top, title);
  if (rqContext.host === rqel.main) {
    const scope = document.createElement("div");
    scope.className = "rq-muted rq-card__scope";
    scope.textContent = c.projectName || (c.projectId ? rqProjectChoices.find(p => p.id === c.projectId)?.name : L("rq.pool")) || c.projectId;
    card.appendChild(scope);
  }
  card.appendChild(line);
  const quick = rqQuickActions(c);
  if (quick.length) {
    const actions = document.createElement("div");
    actions.className = "rq-card__actions";
    quick.forEach(([labelKey, action, primary]) => {
      const b = document.createElement("button");
      b.type = "button";
      b.className = "btn btn--sm" + (primary ? " btn--primary" : "");
      b.textContent = L(labelKey);
      b.addEventListener("click", async e => {
        e.stopPropagation();
        await rqDo(c, action);
      });
      actions.appendChild(b);
    });
    card.appendChild(actions);
  }
  if (c.writable) {
    card.draggable = true;
    card.addEventListener("dragstart", e => {
      rqDragging = c;
      e.dataTransfer.effectAllowed = "move";
      e.dataTransfer.setData("text/plain", c.label);
      card.classList.add("is-dragging");
    });
    card.addEventListener("dragend", () => {
      rqDragging = null;
      card.classList.remove("is-dragging");
      rqel.cols.querySelectorAll(".is-drop").forEach(x => x.classList.remove("is-drop"));
    });
  }
  card.addEventListener("click", () => rqOpen(c.projectId, c.key));
  card.addEventListener("keydown", e => { if (e.target === card && e.key === "Enter") rqOpen(c.projectId, c.key); });
  return card;
}

/** The one-click answers a card offers; anything needing words opens the requirement. */
function rqQuickActions(c) {
  if (!c.writable) return [];
  if (c.needsYou === "approve") return [["rq.approve", "approve", true], ["rq.reject", "reject"]];
  if (c.needsYou === "confirm_done") return [["rq.done", "done", true]];
  return [];
}

/**
 * A yes/no in the app's own style, in place of window.confirm: the requirement is named by its title (never just
 * its number), and the choice that destroys something is the red one.
 */
function rqConfirm({ tone, title, name, label, note, confirmKey }) {
  return new Promise(resolve => {
    const wrap = document.createElement("div");
    wrap.className = "modal rq-confirm rq-confirm--" + (tone || "danger");
    wrap.setAttribute("role", "dialog");
    wrap.setAttribute("aria-modal", "true");
    wrap.setAttribute("aria-label", title);
    const backdrop = document.createElement("div");
    backdrop.className = "modal__backdrop";
    const card = document.createElement("div");
    card.className = "modal__card rq-confirm__card";

    const head = document.createElement("div");
    head.className = "rq-confirm__head";
    const mark = document.createElement("span");
    mark.className = "rq-confirm__mark";
    mark.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" '
      + 'stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 6h18M8 6V4h8v2M19 6l-1 14H6L5 6"/>'
      + '<path d="M10 11v6M14 11v6"/></svg>'; // our own constant markup
    const h = document.createElement("h3");
    h.className = "rq-confirm__title";
    h.textContent = title;
    head.append(mark, h);

    const body = document.createElement("div");
    body.className = "rq-confirm__body";
    if (name) {
      const line = document.createElement("p");
      line.className = "rq-confirm__name";
      const chip = document.createElement("span");
      chip.className = "rq-confirm__label";
      chip.textContent = label;
      line.append(chip, document.createTextNode(name));
      body.appendChild(line);
    }
    if (note) {
      const p = document.createElement("p");
      p.className = "rq-confirm__note";
      p.textContent = note;
      body.appendChild(p);
    }

    const actions = document.createElement("div");
    actions.className = "modal__actions";
    const cancel = document.createElement("button");
    cancel.type = "button";
    cancel.className = "btn";
    cancel.textContent = L("common.cancel");
    const ok = document.createElement("button");
    ok.type = "button";
    ok.className = "btn btn--danger";
    ok.textContent = L(confirmKey);
    actions.append(cancel, ok);
    card.append(head, body, actions);
    wrap.append(backdrop, card);

    const close = answer => {
      document.removeEventListener("keydown", onKey, true);
      wrap.remove();
      resolve(answer);
    };
    const onKey = e => {
      if (e.key === "Escape") { e.preventDefault(); close(false); }
      if (e.key === "Enter" && document.activeElement !== ok && document.activeElement !== cancel) {
        e.preventDefault(); close(true);
      }
    };
    cancel.addEventListener("click", () => close(false));
    ok.addEventListener("click", () => close(true));
    backdrop.addEventListener("click", () => close(false));
    document.addEventListener("keydown", onKey, true);
    document.body.appendChild(wrap);
    cancel.focus(); // the safe choice holds the focus
  });
}

async function rqDo(card, action, note) {
  const { projectId, key } = card;
  if (action === "reject" && !(await rqConfirm({
    tone: "warn", title: L("rq.rejectTitle"), name: card.title, label: card.label,
    note: L("rq.rejectBody"), confirmKey: "rq.reject",
  }))) return false;
  if (action === "delete" && !(await rqConfirm({
    tone: "danger", title: L("rq.deleteTitle"), name: card.title, label: card.label,
    note: L("rq.deleteBody"), confirmKey: "rq.delete",
  }))) return false;
  try {
    await api.rqAct(projectId, key, action, note);
  } catch (e) {
    showToast(e.message, true);
    return false;
  }
  rqLoad(true);
  if (rqOpened?.key === key && rqOpened.projectId === projectId) {
    if (action === "reject" || action === "delete") rqClose(); else await rqOpen(projectId, key);
  }
  return true;
}

rqel.needs.addEventListener("click", () => { rqNeedsOnly = !rqNeedsOnly; rqRender(); });
rqel.parked.addEventListener("click", () => { rqShowParked = !rqShowParked; rqRender(); });

rqel.newForm.addEventListener("submit", async e => {
  e.preventDefault();
  const title = rqel.newInput.value.trim();
  if (!title || !rqContext || !rqVisible(rqContext)) return;
  const context = rqContext;
  const projectId = context.host === rqel.main ? rqel.newProject.value || null : context.projectId;
  rqel.newInput.disabled = true;
  try {
    await api.rqCreate(projectId, { title });
    showToast(L("rq.created"), false);
    if (!rqVisible(context)) return;
    rqel.newInput.value = "";
    if (context.host === rqel.main && rqFilter !== RQ_ALL && rqFilter !== projectId) {
      rqFilter = projectId;
      remember("superagent.rq.filter", rqFilter);
      rqRenderScopes();
      rqMount(rqel.main, rqFilter);
    } else {
      await rqLoad(true);
    }
  } catch (err) {
    showToast(err.message, true);
  } finally {
    rqel.newInput.disabled = false;
    if (rqContext && rqVisible(rqContext)) rqel.newInput.focus();
  }
});

// The board follows the agents: a light poll while it is on screen.
setInterval(() => {
  if (rqContext && rqContext.projectId !== RQ_ALL && document.visibilityState === "visible") rqLoad();
}, 5000);

// ---------- one requirement, in a drawer ----------

rqel.drawer.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", rqClose));
document.addEventListener("keydown", e => { if (e.key === "Escape" && !rqel.drawer.hidden) rqClose(); });

function rqClose() {
  if (currentView === "requirements" && rqOpened) setDetailHash("requirements", null);
  rqel.drawer.hidden = true;
  rqOpened = null;
  rqDetailRequest++;
}

async function rqOpen(projectId, key) {
  if (currentView === "requirements") setDetailHash("requirements", (projectId || "") + "/" + key); // a refresh reopens it
  const request = ++rqDetailRequest;
  try {
    const d = await api.rqDetail(projectId, key);
    if (request !== rqDetailRequest) return;
    rqOpened = { projectId, key };
    rqel.drawer.hidden = false;
    rqRenderDetail(d);
  } catch (err) {
    if (request === rqDetailRequest) showToast(err.message, true);
  }
}

function rqOpenIn(projectId, key) {
  setView("requirements");
  return rqOpen(projectId || null, key);
}

async function rqUpdateDetail(card, body) {
  const request = rqDetailRequest;
  try {
    const fresh = await api.rqUpdate(card.projectId, card.key, body);
    if (request === rqDetailRequest) rqRenderDetail(fresh);
    rqLoad(true);
  } catch (err) {
    showToast(err.message, true);
  }
}

function rqRenderDetail(d) {
  const c = d.card;
  const writable = c.writable;
  const label = document.createElement("span");
  label.className = "rq-card__label";
  label.textContent = c.label;
  if (writable) {
    const input = document.createElement("input");
    input.type = "text";
    input.className = "rq-d-title__input";
    input.value = c.title;
    input.maxLength = 200;
    input.setAttribute("aria-label", L("rq.titleLabel"));
    const commit = () => {
      const t = input.value.trim();
      if (!t) { input.value = c.title; return; }
      if (t !== c.title) rqUpdateDetail(c, { title: t });
    };
    input.addEventListener("keydown", e => {
      if (e.key === "Enter" && !e.isComposing) { e.preventDefault(); input.blur(); }
      if (e.key === "Escape") { input.value = c.title; input.blur(); e.stopPropagation(); }
    });
    input.addEventListener("blur", commit);
    rqel.dTitle.replaceChildren(label, input);
  } else {
    rqel.dTitle.replaceChildren(label, document.createTextNode(" " + c.title));
  }
  rqel.dMore.replaceChildren();
  if (writable) {
    // In plain sight, not buried in the ⋯ menu: deleting a requirement is a normal thing people do.
    const del = document.createElement("button");
    del.type = "button";
    del.className = "btn btn--sm btn--danger";
    del.textContent = L("rq.delete");
    del.addEventListener("click", () => rqDo(c, "delete"));
    const start = rqStartDevButton(c);
    if (start) rqel.dMore.append(start);
    rqel.dMore.append(del, rqMoreButton(d));
  }
  const body = [];

  const state = document.createElement("div");
  state.className = "rq-d-state rq-d-state--" + c.status;
  if (writable) {
    const pick = document.createElement("select");
    pick.className = "rq-d-status rq-d-status--" + c.status;
    pick.setAttribute("aria-label", L("rq.statusLabel"));
    ["todo", "doing", "done", "parked"].forEach(s => {
      const o = document.createElement("option");
      o.value = s;
      o.textContent = L("rq.status." + s);
      o.selected = s === c.status;
      pick.appendChild(o);
    });
    pick.addEventListener("change", async () => {
      if (!(await rqDo(c, "to-" + pick.value))) pick.value = c.status;
    });
    state.append(rqStatusDot(c.status), pick);
  } else {
    state.append(rqStatusDot(c.status), document.createTextNode(L("rq.status." + c.status)));
  }
  if (c.priority !== "normal") {
    const pri = document.createElement("span");
    pri.className = "rq-pri";
    pri.textContent = L("rq.priority." + c.priority);
    state.appendChild(pri);
  }
  if (c.activity) {
    const busy = document.createElement("span");
    busy.className = "rq-d-busy";
    busy.textContent = c.activity;
    state.appendChild(busy);
  }
  body.push(state);

  if (c.needsYou && writable) body.push(rqNeedsBox(c));

  const desc = rqSection(L("rq.description"), rqDescription(d, writable));
  desc.classList.add("rq-d-section--main");
  body.push(desc);
  body.push(rqSection(L("rq.tags"), rqTagEditor(d, writable)));

  const work = document.createElement("div");
  work.className = "rq-d-tasks";
  if (!d.tasks.length) {
    const none = document.createElement("p");
    none.className = "rq-muted";
    none.textContent = L("rq.noTasks");
    work.appendChild(none);
  }
  d.tasks.forEach(t => {
    const row = document.createElement("button");
    row.type = "button";
    row.className = "rq-d-task";
    const title = document.createElement("span");
    title.className = "rq-d-task__title";
    title.textContent = t.title;
    const status = document.createElement("span");
    status.className = "rq-d-task__status";
    status.textContent = (TASK_STATUS_LABEL && TASK_STATUS_LABEL[t.status]) || t.status;
    const spend = document.createElement("span");
    spend.className = "rq-muted";
    spend.textContent = t.spend ? "$" + Number(t.spend).toFixed(2) : "";
    row.append(title, status, spend);
    row.addEventListener("click", () => { rqClose(); setView("tasks"); openTask(t.id); });
    work.appendChild(row);
  });
  const workTitle = L("rq.work") + (d.spend && Number(d.spend) > 0 ? " · $" + Number(d.spend).toFixed(2) : "");
  body.push(rqSection(workTitle, work));

  const record = document.createElement("details");
  record.className = "rq-d-record";
  const sum = document.createElement("summary");
  sum.textContent = L("rq.record", { n: d.events.length });
  record.appendChild(sum);
  d.events.forEach(ev => {
    const row = document.createElement("div");
    row.className = "rq-d-event";
    const when = document.createElement("span");
    when.className = "rq-muted";
    when.textContent = relativeTime(ev.at);
    const act = document.createElement("span");
    act.className = "rq-ev rq-ev--" + ev.action.toLowerCase();
    act.textContent = L("rq.ev." + ev.action) !== "rq.ev." + ev.action ? L("rq.ev." + ev.action) : ev.action;
    const who = document.createElement("span");
    who.className = "rq-d-event__who";
    who.textContent = ev.actorName || "";
    const what = document.createElement("span");
    what.className = "rq-d-event__what";
    what.textContent = ev.detail || "";
    row.append(act, who, what, when);
    if (ev.reason) {
      const why = document.createElement("div");
      why.className = "rq-d-event__why";
      why.textContent = ev.reason;
      row.appendChild(why);
    }
    record.appendChild(row);
  });
  body.push(record);
  rqel.dBody.replaceChildren(...body);
}

function rqSection(title, content) {
  const s = document.createElement("section");
  s.className = "rq-d-section";
  const h = document.createElement("h4");
  h.textContent = title;
  s.append(h, content);
  return s;
}

/** What waits on the person, at the top, with the answers it takes. */
function rqNeedsBox(c) {
  const box = document.createElement("div");
  box.className = "rq-needs";
  const head = document.createElement("b");
  head.textContent = L("rq.needs." + c.needsYou);
  box.appendChild(head);
  if (c.needsNote) {
    const note = document.createElement("p");
    note.textContent = c.needsNote;
    box.appendChild(note);
  }
  const input = document.createElement("textarea");
  input.rows = 2;
  input.placeholder = L(c.needsYou === "confirm_done" ? "rq.notDonePh" : "rq.notePh");
  const actions = document.createElement("div");
  actions.className = "rq-needs__actions";
  const button = (labelKey, action, primary, needsText) => {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "btn btn--sm" + (primary ? " btn--primary" : "");
    b.textContent = L(labelKey);
    b.addEventListener("click", async () => {
      const note = input.value.trim();
      if (needsText && !note) { input.focus(); showToast(L("rq.notDoneNeedsText"), true); return; }
      await rqDo(c, action, note);
    });
    return b;
  };
  if (c.needsYou === "approve") actions.append(button("rq.approve", "approve", true), button("rq.reject", "reject"));
  if (c.needsYou === "confirm_done") actions.append(button("rq.done", "done", true), button("rq.notDone", "not-done", false, true));
  if (c.needsYou === "stuck") actions.append(button("rq.continue", "continue", true), button("rq.park", "park"));
  box.append(input, actions);
  return box;
}

function rqDescription(d, writable) {
  const wrap = document.createElement("div");
  const view = document.createElement("div");
  view.className = "bubble rq-d-desc";
  if (d.description) view.innerHTML = renderMarkdown(d.description);
  else view.textContent = L("rq.noDescription");
  wrap.appendChild(view);
  if (!writable) return wrap;
  // Editable in place: click the text to edit it, leave the box to save.
  view.classList.add("is-editable");
  view.title = L("rq.clickToEdit");
  view.tabIndex = 0;
  const startEdit = e => {
    if (e.target.closest("a")) return; // links in it still open
    const area = document.createElement("textarea");
    area.className = "rq-d-edit";
    area.value = d.description || "";
    area.placeholder = L("rq.descriptionPh");
    const fit = () => { area.style.height = "auto"; area.style.height = Math.max(160, area.scrollHeight + 2) + "px"; };
    area.addEventListener("input", fit);
    let cancelled = false;
    area.addEventListener("keydown", ev => {
      if (ev.key === "Escape") { cancelled = true; ev.stopPropagation(); area.blur(); }
      if (ev.key === "Enter" && (ev.metaKey || ev.ctrlKey)) area.blur();
    });
    area.addEventListener("blur", () => {
      if (!cancelled && area.value.trim() !== (d.description || "").trim()) {
        rqUpdateDetail(d.card, { description: area.value });
      } else {
        wrap.replaceChildren(view);
      }
    });
    wrap.replaceChildren(area);
    fit();
    area.focus();
  };
  view.addEventListener("click", startEdit);
  view.addEventListener("keydown", e => { if (e.key === "Enter") { e.preventDefault(); startEdit(e); } });
  return wrap;
}

function rqTagEditor(d, writable) {
  const wrap = document.createElement("div");
  wrap.className = "rq-d-tags";
  const save = tags => rqUpdateDetail(d.card, { tags });
  d.card.tags.forEach(t => {
    const chip = document.createElement("span");
    chip.className = rqTagClass(t);
    chip.textContent = t;
    if (writable) {
      const x = document.createElement("button");
      x.type = "button";
      x.className = "rq-tag__x";
      x.textContent = "×";
      x.setAttribute("aria-label", L("common.delete"));
      x.addEventListener("click", () => save(d.card.tags.filter(o => o !== t)));
      chip.appendChild(x);
    }
    wrap.appendChild(chip);
  });
  if (writable && d.card.tags.length < 5) {
    const input = document.createElement("input");
    input.type = "text";
    input.className = "rq-d-tag-input";
    input.maxLength = 32;
    input.placeholder = L("rq.addTag");
    const listId = "rqTagVocab";
    let list = document.getElementById(listId);
    if (!list) { list = document.createElement("datalist"); list.id = listId; document.body.appendChild(list); }
    list.replaceChildren(...((rqData && rqData.tags) || []).map(t => Object.assign(document.createElement("option"), { value: t.tag })));
    input.setAttribute("list", listId);
    input.addEventListener("keydown", e => {
      if (e.key === "Enter" && input.value.trim()) {
        e.preventDefault();
        save([...d.card.tags, input.value.trim()]);
      }
    });
    wrap.appendChild(input);
  }
  if (!d.card.tags.length && !writable) wrap.textContent = "—";
  return wrap;
}

/** The rarer moves, kept out of the way: reopen, park, resume, priority, talk about it. */
function rqMoreButton(d) {
  const c = d.card;
  const b = document.createElement("button");
  b.type = "button";
  b.className = "thread__act thread__more";
  b.textContent = "⋯";
  b.title = L("grp.more");
  b.addEventListener("click", e => {
    e.stopPropagation();
    const items = [];
    items.push({ label: L("rq.priorityMenu"), submenu: () => ["high", "normal", "low"].map(p => ({
      label: L("rq.priority." + p), checked: c.priority === p,
      onClick: () => rqUpdateDetail(c, { priority: p }),
    })) });
    if (c.projectId) items.push({ sep: true }, { label: L("rq.discuss"), onClick: () => rqToProjectChat(c, c.label + " ", false) });
    openMenu(b, items);
  });
  return b;
}

/** Opens the requirement's project chat with {@code text} in the box; {@code send} sends it right away. */
async function rqToProjectChat(c, text, send) {
  rqClose();
  setView("projects");
  const project = (await refreshProjects()).find(p => p.id === c.projectId);
  if (!project || currentView !== "projects") return;
  await openProject(project);
  if (currentView !== "projects" || pjCurrent?.id !== project.id) return;
  el.input.value = text;
  el.input.focus();
  if (send && !el.composer.hidden) el.composer.requestSubmit(); // hidden: the project has no agent to ask
}

/**
 * Start development: asks the project's SuperAgent for a coding task for this requirement. It still lays out the task's
 * parameters for the person to confirm (repository, delivery, who runs it) before creating it, and links the requirement.
 * Only for an approved requirement nobody has started: once it is being done the button is gone.
 */
function rqStartDevButton(c) {
  if (!c.projectId || c.status !== "todo" || c.needsYou === "approve") return null;
  const b = document.createElement("button");
  b.type = "button";
  b.className = "btn btn--sm btn--primary";
  b.textContent = L("rq.startDev");
  b.title = L("rq.startDevHint");
  b.addEventListener("click", () => rqToProjectChat(c, L("rq.startDevMsg", { label: c.label, title: c.title }), true));
  return b;
}

// ---------- to-dos: write one down, turn one into a requirement ----------

const rqtd = {
  form: document.getElementById("todoAddForm"),
  input: document.getElementById("todoAddInput"),
  project: document.getElementById("todoAddProject"),
  modal: document.getElementById("rqTodoModal"),
  modalForm: document.getElementById("rqTodoForm"),
  modalHint: document.getElementById("rqTodoHint"),
  modalProject: document.getElementById("rqTodoProject"),
};
let rqTodoId = null;

function rqProjectOptions(select, withNone) {
  const active = projectList.filter(p => p.status !== "archived");
  const options = active.map(p => Object.assign(document.createElement("option"), { value: p.id, textContent: p.name }));
  if (withNone) options.unshift(Object.assign(document.createElement("option"), { value: "", textContent: L("rq.noProjectOption") }));
  select.replaceChildren(...options);
}

/** Called when the to-do page opens: the project list for the entry box. */
function rqTodoPageShown() {
  const keep = rqtd.project.value;
  rqProjectOptions(rqtd.project, true);
  rqtd.project.value = keep;
  rqtd.project.hidden = !projectList.length;
}

rqtd.form.addEventListener("submit", async e => {
  e.preventDefault();
  const title = rqtd.input.value.trim();
  if (!title) return;
  try {
    const t = await api.todoAdd(title, rqtd.project.value);
    rqtd.input.value = "";
    showToast(t.requirement ? L("rq.todoBecame", { label: t.requirement }) : L("rq.todoAdded"), false);
    await loadTodos();
  } catch (err) { showToast(err.message, true); }
});

function rqTodoToRequirement(todoId, title) {
  rqTodoId = todoId;
  rqtd.modalHint.textContent = title;
  rqProjectOptions(rqtd.modalProject, false);
  rqtd.modal.hidden = false;
}

rqtd.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { rqtd.modal.hidden = true; }));
rqtd.modalForm.addEventListener("submit", async e => {
  e.preventDefault();
  try {
    const t = await api.todoToRequirement(rqTodoId, rqtd.modalProject.value);
    rqtd.modal.hidden = true;
    showToast(L("rq.todoBecame", { label: t.requirement }), false);
    await loadTodos();
  } catch (err) { showToast(err.message, true); }
});
