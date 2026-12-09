// SuperAgent UI — Tasks: list, create, detail (prompt / run / session), steering.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

// ---------- tasks ----------
Object.assign(api, {
  listTasks: (page, status, narrow, size) => fetch("/api/v1/tasks?page=" + page + "&size=" + (size || TASK_PAGE_SIZE)
    + (status ? "&status=" + encodeURIComponent(status) : "")
    + ["project", "tag", "agent", "source"].map(k => narrow && narrow[k] ? "&" + k + "=" + encodeURIComponent(narrow[k]) : "").join(""))
    .then(r => r.json()),
  taskFacets: () => fetch("/api/v1/tasks/facets").then(kbJson),
  taskRelations: id => fetch("/api/v1/tasks/" + id + "/relations").then(kbJson),
  setTaskTags: (id, tags) => fetch("/api/v1/tasks/" + id + "/tags", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ tags }),
  }).then(kbJson),
  createTask: body => fetch("/api/v1/tasks", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  taskDetail: async id => {
    // A detail may be a large body: give up rather than hang the page forever, then ask again fresh if the
    // browser's cache answered 304 without a body.
    const r = await taskFetch("/api/v1/tasks/" + id, 30000);
    if (r.status === 304) return (await taskFetch("/api/v1/tasks/" + id + "?v=" + Date.now(), 30000)).json();
    return r.json();
  },
  taskState: id => fetch("/api/v1/tasks/" + id + "/state").then(r => r.json()),
  taskAgents: () => fetch("/api/v1/tasks/agents").then(r => r.json()),
  taskStatus: id => fetch("/api/v1/tasks/" + id + "/status").then(r => r.json()),
  taskModelChoices: id => fetch("/api/v1/tasks/" + id + "/model-choices").then(r => r.json()),
  taskEvents: (id, afterSeq, afterAt, limit) => fetch("/api/v1/tasks/" + id + "/events?after=" + (afterSeq || 0)
    + "&afterAt=" + encodeURIComponent(afterAt || "") + "&limit=" + (limit || 200)).then(r => r.json()),
  taskEventsBefore: (id, beforeSeq, limit) => fetch("/api/v1/tasks/" + id + "/events?before=" + beforeSeq
    + "&limit=" + (limit || 200)).then(r => r.json()),
  taskFiles: id => fetch("/api/v1/files?task=" + encodeURIComponent(id)).then(kbJson),
  /** questionId: the question this answers; refused if the task no longer asks it. */
  taskMessage: (id, content, images, fileIds, questionId) => fetch("/api/v1/tasks/" + id + "/messages", {
    method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ content, images: images || [], fileIds: fileIds || [], questionId: questionId || null }),
  }),
  stopTask: id => fetch("/api/v1/tasks/" + id + "/stop", { method: "POST" }),
  resumeTask: id => fetch("/api/v1/tasks/" + id + "/resume", { method: "POST" }).then(kbJson),
  runTaskNow: id => fetch("/api/v1/tasks/" + id + "/run-now", { method: "POST" }).then(kbJson),
  deleteTask: id => fetch("/api/v1/tasks/" + id, { method: "DELETE" }).then(kbJson),
});

/** fetch with a deadline, so a slow endpoint shows an error instead of leaving the page blank. */
function taskFetch(url, ms) {
  const c = new AbortController();
  const t = setTimeout(() => c.abort(), ms);
  return fetch(url, { signal: c.signal }).finally(() => clearTimeout(t));
}

const TASK_STATUS_LABEL = {
  pending: L("status.pending"), running: L("status.running"), needs_confirmation: L("status.needs_confirmation"),
  waiting: L("status.waiting"),
  done: L("status.done"), error: L("status.error"), stopped: L("status.stopped"),
};
const TASK_SOURCE_LABEL = {
  web_chat: L("tasks.srcWebChat"), task_form: L("tasks.srcTaskForm"), automation: L("tasks.srcAutomation"),
  inbox: L("tasks.srcInbox"),
};

const tel = {
  listView: document.getElementById("taskListView"),
  detailView: document.getElementById("taskDetailView"),
  rows: document.getElementById("taskRows"),
  empty: document.getElementById("tasksEmpty"),
  pager: document.getElementById("taskPager"),
  pagerInfo: document.getElementById("taskPagerInfo"),
  pagerPrev: document.getElementById("taskPagerPrev"),
  pagerNext: document.getElementById("taskPagerNext"),
  back: document.getElementById("taskBackBtn"),
  dTitle: document.getElementById("taskDetailTitle"),
  dMeta: document.getElementById("taskDetailMeta"),
  dStatus: document.getElementById("taskDetailStatus"),
  stopBtn: document.getElementById("taskStopBtn"),
  exportBtn: document.getElementById("taskExportBtn"),
  deleteBtn: document.getElementById("taskDeleteBtn"),
  stream: document.getElementById("taskStream"),
  promptBody: document.getElementById("taskPromptBody"),
  tabs: document.getElementById("taskTabs"),
  runPane: document.getElementById("taskRunPane"),
  live: document.getElementById("taskLive"),
  sessionInfo: document.getElementById("taskSessionInfo"),
  files: document.getElementById("taskFiles"),
  filesEmpty: document.getElementById("taskFilesEmpty"),
  progress: document.querySelector("#taskDetailView .progress"),
  progressBar: document.getElementById("taskProgressBar"),
  progressPct: document.getElementById("taskProgressPct"),
  facts: document.getElementById("taskFacts"),
  phasesPanel: document.getElementById("taskPhasesPanel"),
  phases: document.getElementById("taskPhases"),
  steerForm: document.getElementById("taskSteerForm"),
  confirmBar: document.getElementById("taskConfirmBar"),
  confirmGo: document.getElementById("taskConfirmGo"),
  confirmEdit: document.getElementById("taskConfirmEdit"),
  steerInput: document.getElementById("taskSteerInput"),
  steerBtn: document.getElementById("taskSteerBtn"),
  subtasksTab: document.getElementById("taskSubtasksTab"),
  subtasks: document.getElementById("taskSubtasks"),
  subtasksSum: document.getElementById("taskSubtasksSum"),
  rel: document.getElementById("taskDetailRel"),
  tags: document.getElementById("taskTags"),
  followBtn: document.getElementById("taskFollowBtn"),
  resumeBtn: document.getElementById("taskResumeBtn"),
  followList: document.getElementById("taskFollowList"),
  followUps: document.getElementById("taskFollowUps"),
};

const task = { id: null, renderedEvents: 0, mergeEl: null, mergeType: null, toolGroup: null, pollTimer: null };

// "waiting": a complex task whose subtasks are running; it carries on by itself.
function isActiveStatus(s) { return s === "running" || s === "pending" || s === "waiting"; }
// A task stopped on a question has nothing running to cancel, but the person can still end it.
function canStopStatus(s) { return isActiveStatus(s) || s === "needs_confirmation"; }

function showTaskList() {
  setDetailHash("tasks", null); // back on the list: a refresh stays here
  stopTaskPolling();
  task.id = null;
  taskBack.length = 0;
  enteredTasksFrom = null;
  tel.detailView.hidden = true;
  tel.listView.hidden = false;
}

const TASK_PAGE_SIZE = 20;
let taskPage = 1;
let agentOptions = [];  // [{key, name, models:[ProviderModelDto]}] from /tasks/agents

// Tasks are only ever created by agents and automations, so the list just pages through them.
function renderTaskPager(page) {
  const pages = page ? Math.max(1, Math.ceil(page.total / page.size)) : 1;
  tel.pager.hidden = !page || pages <= 1;
  if (!page) return;
  tel.pagerInfo.textContent = L("tasks.pageInfo", { total: page.total, page: page.page, pages });
  tel.pagerPrev.disabled = page.page <= 1;
  tel.pagerNext.disabled = page.page >= pages;
}

async function loadTasks() {
  if (!agentOptions.length) await loadAgentOptions();
  let list = [];
  let page = null;
  loadTaskFacets();
  renderWorkSide();
  if (!taskStatus) { await renderTaskSections(); return; }
  statusTabsEl.hidden = true;
  try { const res = await api.listTasks(taskPage, taskStatus, taskNarrow); page = res && res.data; } catch (e) { /* ignore */ }
  list = (page && page.items) || [];
  tfEl.sum.textContent = page && taskNarrow.tag
    ? L("tasks.filterSum", { n: page.total, spend: "$" + Number(page.spend || 0).toFixed(2) }) : "";
  if (page) taskPage = page.page; // the server clamps a page past the end (e.g. after deletes)
  renderTaskPager(page);
  tel.rows.innerHTML = "";
  tel.empty.hidden = list.length > 0;
  // Who made it matters only when the page holds more than one person's tasks (a project's, say).
  tel.rows.closest("table").classList.toggle("is-solo", new Set(list.map(t => t.createdBy)).size <= 1);
  list.forEach(t => {
    tel.rows.appendChild(taskRow(t));
    if (taskExpanded.has(t.id)) showSubtaskRows(t); // kept open across reloads
  });
}

// ---------- the side panel: views by status, and projects opening onto their latest tasks ----------
// Outline icons (stroke = currentColor) so the panel stays monochrome.
const WS_ICONS = {
  all: '<path d="M9 4h6v3H9z"/><path d="M7 5H5v15h14V5h-2"/><path d="m9 13 2 2 4-4"/>',
  active: '<circle cx="12" cy="12" r="8"/><path d="M12 7v5l3 2"/>',
  confirm: '<path d="M12 3 2.5 20h19z"/><path d="M12 10v4M12 17v.5"/>',
  done: '<circle cx="12" cy="12" r="8"/><path d="m8.5 12 2.5 2.5 4.5-5"/>',
  folder: '<path d="M3 6.5A1.5 1.5 0 0 1 4.5 5H9l2 2.5h8.5A1.5 1.5 0 0 1 21 9v9.5a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 18.5z"/>',
};
const WORK_VIEWS = [
  { key: "", label: "work.viewAll", icon: "all" },
  { key: "active", label: "work.viewActive", icon: "active" },
  { key: "needs_confirmation", label: "work.viewConfirm", icon: "confirm" },
  { key: "done", label: "work.viewDone", icon: "done" },
];
const WORK_PREVIEW = 5;
let taskStatus = "";
const workOpenProjects = new Set();
const workSide = document.getElementById("workSide");

function wsIcon(name) {
  const span = document.createElement("span");
  span.className = "ws-icon";
  span.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" '
    + 'stroke-linejoin="round" aria-hidden="true">' + (WS_ICONS[name] || SK_CAT_ICONS[name] || "") + "</svg>";
  return span;
}

async function renderWorkSide() {
  if (!projectList.length) await refreshProjects();
  workSide.innerHTML = "";
  workSide.appendChild(wsHead(L("work.views")));
  WORK_VIEWS.forEach(v => workSide.appendChild(
    wsItem(L(v.label), v.icon, !taskNarrow.project && taskStatus === v.key, () => pickWorkView(v.key))));
  const live = projectList.filter(p => p.status !== "archived");
  if (!live.length) return;
  workSide.appendChild(wsHead(L("work.projects")));
  live.forEach(p => {
    const open = workOpenProjects.has(p.id);
    const row = wsItem(p.name, "folder", taskNarrow.project === p.id && !taskStatus, () => pickWorkProject(p.id));
    const caret = document.createElement("button");
    caret.type = "button";
    caret.className = "ws-caret" + (open ? " is-open" : "");
    caret.title = L(open ? "work.collapse" : "work.expand");
    caret.setAttribute("aria-label", caret.title);
    caret.setAttribute("aria-expanded", String(open));
    caret.addEventListener("click", e => {
      e.stopPropagation();
      if (open) workOpenProjects.delete(p.id); else workOpenProjects.add(p.id);
      renderWorkSide();
    });
    row.appendChild(caret);
    workSide.appendChild(row);
    if (open) workSide.appendChild(wsPreview(p.id, row));
  });
}

function wsHead(text) {
  const h = document.createElement("div");
  h.className = "ws-head";
  h.textContent = text;
  return h;
}

function wsItem(text, icon, active, onClick) {
  const b = document.createElement("div");
  b.className = "ws-item" + (active ? " is-active" : "");
  b.setAttribute("role", "button");
  b.tabIndex = 0;
  const label = document.createElement("span");
  label.className = "ws-item__label";
  label.textContent = text;
  label.title = text;
  b.append(wsIcon(icon), label);
  b.addEventListener("click", onClick);
  b.addEventListener("keydown", e => { if (e.key === "Enter") onClick(); });
  return b;
}

// Under an open project: its tasks by status, each a filter for the list. Empty statuses are left out.
function wsPreview(projectId, row) {
  const ul = document.createElement("ul");
  ul.className = "ws-tasks";
  Promise.all(TASK_SECTIONS.map(sec => api.listTasks(1, sec.key, { project: projectId }, 1)
    .then(res => (res && res.data && res.data.total) || 0).catch(() => 0))).then(counts => {
    const total = counts.reduce((a, b) => a + b, 0);
    const count = document.createElement("span");
    count.className = "ws-item__count";
    count.textContent = total;
    row.insertBefore(count, row.querySelector(".ws-caret"));
    if (!total) {
      const li = document.createElement("li");
      li.className = "ws-tasks__empty";
      li.textContent = L("work.noTasks");
      ul.appendChild(li);
    }
    TASK_SECTIONS.forEach((sec, i) => {
      if (!counts[i]) return;
      const li = document.createElement("li");
      li.className = "ws-task" + (taskNarrow.project === projectId && taskStatus === sec.key ? " is-active" : "");
      const dot = document.createElement("span");
      dot.className = sec.key === "all" ? "" : "ws-dot is-" + (sec.key === "active" ? "running" : sec.key);
      const name = document.createElement("span");
      name.className = "ws-task__title";
      name.textContent = L(sec.label);
      const n = document.createElement("span");
      n.className = "ws-item__count";
      n.textContent = counts[i];
      li.append(dot, name, n);
      li.addEventListener("click", () => pickWorkProject(projectId, sec.key));
      ul.appendChild(li);
    });
  });
  return ul;
}

function pickWorkView(key) {
  taskStatus = key;
  taskTab = null;
  taskNarrow.project = "";
  taskPage = 1;
  loadTasks();
}

function pickWorkProject(id, status) {
  taskNarrow.project = id;
  taskTab = null;
  taskStatus = status || "";
  workOpenProjects.add(id);
  taskPage = 1;
  loadTasks();
}

// ---------- "all tasks" as tabs by status: what needs the user first, finished work last ----------
// Each tab pages through its own status; with none picked, "All" opens.
const TASK_SECTIONS = [
  { key: "needs_confirmation", label: "work.secConfirm" },
  { key: "active", label: "work.secActive" },
  { key: "error", label: "work.secError" },
  { key: "done", label: "work.secDone" },
  { key: "stopped", label: "work.secStopped" },
];
const TASK_TABS = [{ key: "all", label: "work.secAll" }, ...TASK_SECTIONS];
const statusTabsEl = document.getElementById("taskStatusTabs");
let taskTab = null;
let sectionsToken = 0;

async function renderTaskSections() {
  const token = ++sectionsToken;
  const counts = await Promise.all(TASK_TABS.map(sec => api.listTasks(1, sec.key === "all" ? "" : sec.key, taskNarrow, 1)
    .then(res => (res && res.data) || null).catch(() => null)));
  if (token !== sectionsToken) return; // a newer load is drawing the list
  if (!taskTab) taskTab = "all";
  let page = null;
  try { const res = await api.listTasks(taskPage, taskTab === "all" ? "" : taskTab, taskNarrow); page = res && res.data; } catch (e) { /* ignore */ }
  if (token !== sectionsToken) return;
  renderStatusTabs(counts);
  const all = counts[0];
  tfEl.sum.textContent = taskNarrow.tag ? L("tasks.filterSum", { n: (all && all.total) || 0,
    spend: "$" + Number((all && all.spend) || 0).toFixed(2) }) : "";
  if (page) taskPage = page.page;
  renderTaskPager(page);
  const list = (page && page.items) || [];
  tel.rows.innerHTML = "";
  tel.empty.hidden = list.length > 0;
  tel.rows.closest("table").classList.toggle("is-solo", new Set(list.map(t => t.createdBy)).size <= 1);
  list.forEach(t => {
    tel.rows.appendChild(taskRow(t));
    if (taskExpanded.has(t.id)) showSubtaskRows(t);
  });
}

function renderStatusTabs(counts) {
  statusTabsEl.hidden = false;
  statusTabsEl.innerHTML = "";
  TASK_TABS.forEach((sec, i) => {
    const b = document.createElement("button");
    b.type = "button";
    b.setAttribute("role", "tab");
    const active = sec.key === taskTab;
    b.className = "t-status-tab" + (active ? " is-active" : "");
    b.setAttribute("aria-selected", String(active));
    const dot = document.createElement("span");
    dot.className = sec.key === "all" ? "" : "ws-dot is-" + (sec.key === "active" ? "running" : sec.key);
    const name = document.createElement("span");
    name.textContent = L(sec.label);
    const n = document.createElement("span");
    n.className = "t-status-tab__count";
    n.textContent = (counts[i] && counts[i].total) || 0;
    if (sec.key === "all") b.append(name, n); else b.append(dot, name, n);
    b.addEventListener("click", () => {
      if (active) return;
      taskTab = sec.key;
      taskPage = 1;
      renderTaskSections();
    });
    statusTabsEl.appendChild(b);
  });
}

// ---------- a complex task's subtasks, as a tree under it in the list ----------
const taskExpanded = new Set();

function toggleSubtaskRows(t) {
  if (taskExpanded.has(t.id)) {
    taskExpanded.delete(t.id);
    tel.rows.querySelectorAll('tr[data-parent="' + CSS.escape(t.id) + '"]').forEach(r => r.remove());
    setRowOpen(t.id, false);
  } else {
    taskExpanded.add(t.id);
    showSubtaskRows(t);
  }
}

async function showSubtaskRows(t) {
  setRowOpen(t.id, true);
  let r = null;
  try { r = await api.taskRelations(t.id); } catch (e) { return; }
  const parentRow = tel.rows.querySelector('tr[data-id="' + CSS.escape(t.id) + '"]');
  if (!parentRow || !taskExpanded.has(t.id)) return; // the list was redrawn or the row closed meanwhile
  tel.rows.querySelectorAll('tr[data-parent="' + CSS.escape(t.id) + '"]').forEach(x => x.remove());
  const subs = (r && r.subtasks) || [];
  let after = parentRow;
  subs.forEach((s, i) => {
    const row = taskRow(Object.assign({ parentId: t.id }, s), { child: true, last: i === subs.length - 1 });
    after.after(row);
    after = row;
  });
}

function setRowOpen(id, open) {
  const row = tel.rows.querySelector('tr[data-id="' + CSS.escape(id) + '"]');
  if (!row) return;
  row.classList.toggle("is-open", open);
  const btn = row.querySelector(".t-tree");
  if (btn) btn.setAttribute("aria-expanded", String(open));
}

// ---------- narrowing the list by topic tag: one chip per tag, "All" first ----------
const taskNarrow = { project: "", tag: "", agent: "", source: "" };
const tfEl = {
  box: document.getElementById("taskFilter"),
  bar: document.getElementById("taskTagBar"),
  sum: document.getElementById("taskFilterSum"),
};

async function loadTaskFacets() {
  let f = null;
  try { f = await api.taskFacets(); } catch (e) { f = {}; }
  const tags = f.tags || [];
  // Keep a chosen tag even once it has no tasks left, so the filter doesn't silently drop.
  if (taskNarrow.tag && !tags.some(t => t.key === taskNarrow.tag)) tags.push({ key: taskNarrow.tag, label: taskNarrow.tag, count: 0 });
  // Always there, with "All" even before any task is tagged: the list keeps its shape.
  const TOP = 8;
  const sorted = [...tags].sort((a, b) => b.count - a.count);
  const shown = sorted.slice(0, TOP);
  const chosen = sorted.find(t => t.key === taskNarrow.tag);
  if (chosen && !shown.includes(chosen)) shown.push(chosen); // the tag in use always shows
  const rest = sorted.filter(t => !shown.includes(t));
  const chips = [tagBarChip(L("tasks.filterAll"), null, ""), ...shown.map(t => tagBarChip("#" + t.label, t.count, t.key))];
  if (rest.length) {
    const more = document.createElement("button");
    more.type = "button";
    more.className = "tag-bar__chip tag-bar__more";
    more.textContent = (taskTagsOpen ? L("tasks.tagsLess") : L("tasks.tagsMore", { n: rest.length }));
    more.addEventListener("click", () => { taskTagsOpen = !taskTagsOpen; loadTaskFacets(); });
    if (taskTagsOpen) chips.push(...rest.map(t => tagBarChip("#" + t.label, t.count, t.key)));
    chips.push(more);
  }
  tfEl.bar.replaceChildren(...chips);
}
let taskTagsOpen = false;

function tagBarChip(label, count, key) {
  const b = document.createElement("button");
  b.type = "button";
  b.className = "tag-bar__chip" + (taskNarrow.tag === key ? " is-active" : "");
  b.setAttribute("role", "tab");
  b.setAttribute("aria-selected", String(taskNarrow.tag === key));
  const name = document.createElement("span");
  name.textContent = label;
  b.appendChild(name);
  if (count != null) {
    const n = document.createElement("span");
    n.className = "tag-bar__count";
    n.textContent = count;
    b.appendChild(n);
  }
  b.addEventListener("click", () => {
    taskNarrow.tag = taskNarrow.tag === key ? "" : key;
    taskPage = 1;
    loadTasks();
  });
  return b;
}

/** Narrows the list to one tag (from a tag chip). */
function filterByTag(tag) {
  taskNarrow.tag = tag;
  taskPage = 1;
  showTaskList();
  loadTasks();
}

/** What a task's kind is called: a work type task, its work type's own name ("写技术方案"); a plugin's kind, its name. */
function taskKindLabel(t) {
  const kind = taskKind(t);
  return kind === "worktype" && t.workType ? t.workType
    : (kind === "split" || kind === "plugin") && t.kindLabel ? t.kindLabel : L("tasks.kind_" + kind);
}

/** general | worktype | plugin (a kind a plugin brings) | split (one that splits into subtasks) | subtask. */
function taskKind(t) {
  if (t.parentId) return "subtask";
  if (t.splits) return "split";
  if (t.kindLabel) return "plugin";
  return t.flow === "worktype" ? "worktype" : "general";
}

/** "Waiting: A, B to finish", or why it can't start on its own; "" for a task that waits for nothing. */
function waitText(t) {
  const w = t.waitingFor || [];
  if (!w.length) return "";
  if (t.blocked) return L("tasks.blockedBy", { reason: t.blocked });
  return L("tasks.waitingFor", { names: w.map(r => r.title).join(L("tasks.waitSep")) });
}

/** "Run now" for a task stuck on one that failed or was stopped: it starts on the scheduler's next pass. */
function runNowButton(t, className) {
  const run = document.createElement("button");
  run.type = "button";
  run.className = className;
  run.textContent = L("tasks.runNow");
  run.title = L("tasks.runNowHint");
  run.addEventListener("click", async e => {
    e.stopPropagation();
    if (!window.confirm(L("tasks.runNowConfirm"))) return;
    run.disabled = true;
    try {
      await api.runTaskNow(t.id);
      if (task.id === t.id) openTask(t.id); else loadTasks();
    } catch (err) {
      run.disabled = false;
      window.alert(err && err.message ? err.message : String(err));
    }
  });
  return run;
}

/** Under the title in the detail view: what the task waits for; once it is stuck, why, and a "run it now" button. */
function renderWait(t) {
  let box = document.getElementById("taskDetailWait");
  if (!box) {
    box = document.createElement("div");
    box.id = "taskDetailWait";
    box.className = "task-detail__wait";
    tel.rel.after(box);
  }
  const w = t.waitingFor || [];
  box.hidden = !w.length;
  box.classList.toggle("is-blocked", !!t.blocked);
  if (!w.length) { box.replaceChildren(); return; }
  const text = document.createElement("span");
  text.append(document.createTextNode(L(t.blocked ? "tasks.waitBlockedLead" : "tasks.waitLead") + " "));
  w.forEach((r, i) => {
    if (i) text.append(document.createTextNode(L("tasks.waitSep")));
    const a = document.createElement("button");
    a.type = "button";
    a.className = "link-btn";
    a.textContent = r.title;
    a.addEventListener("click", () => openTask(r.id));
    text.appendChild(a);
  });
  text.append(document.createTextNode(" " + L("tasks.waitTail")));
  const parts = [text];
  if (t.blocked) {
    const why = document.createElement("span");
    why.className = "task-detail__wait-why";
    why.textContent = L("tasks.blockedBy", { reason: t.blocked });
    parts.push(why);
  }
  if (t.blocked) parts.push(runNowButton(t, "btn btn--sm btn--primary"));
  box.replaceChildren(...parts);
}

/** {@code opts.child}: a subtask drawn under its complex task ({@code opts.last}: the last of them). */
function taskRow(t, opts = {}) {
  const tr = document.createElement("tr");
  tr.dataset.id = t.id;
  if (opts.child) {
    tr.dataset.parent = t.parentId;
    tr.className = "t-row--child" + (opts.last ? " is-last" : "");
  }
  tr.addEventListener("click", () => openTask(t.id));

  const tdTask = document.createElement("td");
  tdTask.className = "t-task";
  const title = document.createElement("div");
  title.className = "t-title";
  const kind = taskKind(t);
  if (kind === "split" && t.subtasks) {
    const tree = document.createElement("button");
    tree.type = "button";
    tree.className = "t-tree";
    tree.setAttribute("aria-expanded", "false");
    tree.title = L("tasks.showSubtasks");
    tree.addEventListener("click", e => { e.stopPropagation(); toggleSubtaskRows(t); });
    title.appendChild(tree);
  } else if (!opts.child) {
    const pad = document.createElement("span");
    pad.className = "t-tree-pad";
    title.appendChild(pad);
  }
  const name = document.createElement("span");
  name.className = "t-title__text";
  name.textContent = t.title;
  name.title = t.title;
  title.appendChild(name);
  // Chat is where tasks usually come from: only another source is marked.
  if (t.source && t.source !== "web_chat") {
    const src = document.createElement("span");
    src.className = "t-src";
    src.textContent = TASK_SOURCE_LABEL[t.source] || t.source;
    title.appendChild(src);
  }
  title.appendChild(taskNumberEl(t));
  if (t.requirement) title.appendChild(taskRequirementEl(t));
  tdTask.appendChild(title);
  const wait = waitText(t);
  if (wait) {
    const w = document.createElement("span");
    w.className = "t-chip t-chip--wait" + (t.blocked ? " is-blocked" : "");
    w.textContent = wait;
    w.title = t.blocked ? L("tasks.blockedHint") : L("tasks.waitHint");
    tdTask.appendChild(w);
    if (t.blocked) tdTask.appendChild(runNowButton(t, "t-chip t-chip--run"));
  }

  const tdKind = document.createElement("td");
  const kindPill = document.createElement("span");
  kindPill.className = "t-kind is-" + kind;
  // A work type task names its work type: that's what the person chose ("写技术方案"), not the engine behind it.
  kindPill.textContent = taskKindLabel(t);
  kindPill.title = L("tasks.kindHint_" + kind);
  // A complex task: how many of its subtasks are over, in the same pill.
  if (kind === "split" && t.subtasks) {
    const n = document.createElement("b");
    n.textContent = t.subtasksFinished + "/" + t.subtasks;
    kindPill.appendChild(n);
    kindPill.title += " · " + L("tasks.colSubtasks") + " " + t.subtasksFinished + "/" + t.subtasks;
  }
  tdKind.appendChild(kindPill);

  const tdAgent = document.createElement("td");
  tdAgent.className = "t-agent";
  const agentName = document.createElement("div");
  // The agent it ran as, when an agent set it off; else the CLI it ran in.
  agentName.textContent = t.agentName || agentLabel(t.agentType);
  if (t.agentName) agentName.title = agentLabel(t.agentType);
  tdAgent.appendChild(agentName);

  const tdModel = document.createElement("td");
  tdModel.className = "t-model";
  tdModel.textContent = taskModelLabel(t);

  const tdCreated = document.createElement("td");
  tdCreated.className = "t-created";
  tdCreated.textContent = shortWhen(t.createdAt);
  tdCreated.title = formatDateTime(t.createdAt);

  const tdBy = document.createElement("td");
  tdBy.className = "t-by t-col-by";
  tdBy.textContent = t.createdBy ? personName(t.createdBy) : "—";

  const tdSpend = document.createElement("td");
  tdSpend.className = "t-spend";
  // A complex task's spend includes its subtasks'.
  tdSpend.textContent = "$" + Number(t.totalSpend != null ? t.totalSpend : t.spend || 0).toFixed(2);
  if (t.subtasks && Number(t.totalSpend) !== Number(t.spend)) tdSpend.title = L("tasks.spendTotalHint");

  const tdStatus = document.createElement("td");
  const cell = document.createElement("div");
  cell.className = "t-status-cell";
  const top = document.createElement("div");
  top.className = "t-status-top";
  top.appendChild(listStatusBadge(t));
  const elapsed = document.createElement("span");
  elapsed.className = "t-elapsed";
  elapsed.textContent = shortElapsed(t);
  elapsed.title = formatElapsed(t);
  top.appendChild(elapsed);
  const bar = document.createElement("div");
  bar.className = "progress" + (t.status === "error" ? " is-error" : isActiveStatus(t.status) ? " is-running" : "");
  const fill = document.createElement("div");
  fill.className = "progress__bar";
  fill.style.width = (t.progress || 0) + "%";
  bar.appendChild(fill);
  // Only a task under way needs a bar: a full green one says what "Done" already does.
  cell.appendChild(top);
  if (isActiveStatus(t.status)) cell.appendChild(bar);
  tdStatus.appendChild(cell);

  const tdActions = document.createElement("td");
  const del = document.createElement("button");
  del.className = "link-btn link-btn--danger";
  del.textContent = "×";
  del.title = L("common.delete");
  del.addEventListener("click", e => { e.stopPropagation(); deleteTask(t); });
  const wrap = document.createElement("div");
  wrap.className = "t-row-actions";
  wrap.appendChild(del);
  tdActions.appendChild(wrap);

  if (opts.child) del.hidden = true; // a subtask goes with its complex task
  tr.append(tdTask, tdKind, tdAgent, tdModel, tdBy, tdCreated, tdSpend, tdStatus, tdActions);
  return tr;
}

function statusBadge(status) {
  const b = document.createElement("span");
  b.className = "status-badge is-" + status;
  b.textContent = TASK_STATUS_LABEL[status] || status;
  return b;
}

/** A complex task whose subtasks are all over and that is at work again: it is writing the summary. */
const summingUp = t => t.splits && t.subtasks > 0 && t.subtasksFinished >= t.subtasks
  && (t.status === "running" || t.status === "pending");

function listStatusBadge(t) {
  const b = statusBadge(t.status);
  if (summingUp(t)) b.textContent = L("tasks.summingUp");
  return b;
}

async function deleteTask(t) {
  if (!await confirmTaskAction(t, "delete")) return;
  try {
    await api.deleteTask(t.id);
    showToast(L("tasks.deleteSuccess"), false);
  } catch (e) {
    showToast(L("tasks.deleteFailed", { reason: e.message }), true);
    return;
  }
  if (task.id === t.id) showTaskList();
  await loadTasks();
}

/** A deliberate task action always gets the same application confirmation, not a browser-native prompt. */
async function confirmTaskAction(t, action) {
  const note = action === "stop"
    ? (t.status === "needs_confirmation" ? L("tasks.stopWaitingConfirm") : L("tasks.stopConfirm", { title: t.title || "" }))
    : action === "resume" ? L("tasks.resumeConfirm")
      : action === "export" ? L("tasks.exportConfirm")
        : L("tasks.deleteConfirm", { name: t.title || "" });
  return uiConfirm({
    tone: action === "delete" || action === "stop" ? "danger" : "warn",
    title: L("tasks." + action), name: t.title || "", label: L("tasks.actionTask"), note,
    confirmText: L("tasks." + action),
  });
}

async function exportTask(t) {
  if (!await confirmTaskAction(t, "export")) return;
  try {
    const response = await fetch("/api/v1/tasks/" + encodeURIComponent(t.id) + "/export?scope=summary");
    if (!response.ok) throw new Error(L("tasks.exportHttpFailed", { status: response.status }));
    const blob = await response.blob();
    const a = document.createElement("a");
    a.href = URL.createObjectURL(blob);
    a.download = "";
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(a.href), 0);
    showToast(L("tasks.exportSuccess"), false);
  } catch (e) {
    showToast(L("tasks.exportFailed", { reason: e.message }), true);
  }
}

// Where the back button goes: the task (and tab) shown before this one, or the page the task was opened from.
const taskBack = []; // [{ task, tab } | { view }]
const currentTaskTab = () => (tel.tabs.querySelector(".model-tab.is-active") || {}).dataset?.tab || null;

async function openTask(id, opts = {}) {
  if (!opts.back) {
    if (enteredTasksFrom) { // opened from a chat, to-do, projects…: back returns there
      taskBack.length = 0;
      taskBack.push({ view: enteredTasksFrom });
      enteredTasksFrom = null;
    } else if (task.id && task.id !== id && !tel.detailView.hidden) {
      taskBack.push({ task: task.id, tab: currentTaskTab() });
    }
  }
  task.id = id;
  setDetailHash("tasks", id);
  task.renderedEvents = 0;
  task.lastSeq = 0;
  task.lastAt = "";
  task.firstSeq = 0;
  task.loadedEvents = 0;
  task.eventsTotal = 0;
  task.idlePolls = 0;
  task.mergeEl = null;
  task.mergeType = null;
  task.toolGroup = null;
  tel.listView.hidden = true;
  tel.detailView.hidden = false;
  tel.stream.innerHTML = "";
  tel.dTitle.textContent = L("tasks.loadingDetail");
  const waiting = document.createElement("p");
  waiting.className = "task-stream__empty task-stream__loading";
  waiting.textContent = L("tasks.loadingDetail");
  tel.stream.appendChild(waiting);
  let res;
  try {
    res = await api.taskDetail(id);
  } catch (e) {
    if (task.id === id) renderDetailError(id);
    return;
  }
  const d = res && res.data;
  if (!d) {
    if (task.id === id) renderDetailError(id);
    return;
  }
  if (task.id !== id) return; // another task was opened meanwhile
  renderDetail(d);
}

/** A detail that could not be loaded stays on the page, says so, and offers another try. */
function renderDetailError(id) {
  tel.stream.innerHTML = "";
  const box = document.createElement("div");
  box.className = "task-stream__empty task-stream__error";
  const p = document.createElement("p");
  p.textContent = L("tasks.detailFailed");
  const retry = document.createElement("button");
  retry.type = "button";
  retry.className = "btn btn--sm";
  retry.textContent = L("common.retry");
  retry.addEventListener("click", () => openTask(id));
  box.append(p, retry);
  tel.stream.appendChild(box);
  tel.dTitle.textContent = L("tasks.detailFailedShort");
}

function renderDetail(d) {
  const t = d.task;
  task.title = t.title;
  task.general = !!(d.harness && d.harness.general); // before the run log is drawn: its tool calls start folded
  tel.dTitle.replaceChildren(t.title, taskNumberEl(t));
  if (t.requirement) tel.dTitle.appendChild(taskRequirementEl(t));
  const meta = [taskKindLabel(t), TASK_SOURCE_LABEL[t.source] || t.source, t.repo, t.branch].filter(Boolean).join(" · ");
  tel.dMeta.textContent = meta;
  if (t.source === "automation") linkScheduledTask(t.id);

  // Interleave agent events with the user's steering messages by time.
  const timeline = [];
  (d.events || []).forEach(e => timeline.push({ kind: e.type, payload: e.payload, at: e.createdAt }));
  (d.messages || []).forEach(m => {
    if (m.role === "user") timeline.push({ kind: "cmd", payload: m.content, images: m.images, at: m.createdAt });
  });
  timeline.sort((a, b) => new Date(a.at || 0) - new Date(b.at || 0));
  tel.stream.innerHTML = "";
  task.mergeEl = null;
  task.mergeType = null;
  task.toolGroup = null;
  coalesce(timeline).forEach(appendStreamItem);
  task.renderedEvents = (d.events || []).length;
  task.eventsTotal = d.eventsTotal || task.renderedEvents;
  task.loadedEvents = task.renderedEvents;
  task.firstSeq = task.renderedEvents ? d.events[0].seq : 0;
  task.lastSeq = task.renderedEvents ? d.events[task.renderedEvents - 1].seq : 0;
  task.lastAt = task.renderedEvents ? d.events[task.renderedEvents - 1].createdAt : "";
  renderLoadEarlier();
  if (timeline.length === 0) {
    const empty = document.createElement("p");
    empty.className = "task-stream__empty";
    empty.textContent = L("tasks.streamWaiting");
    tel.stream.appendChild(empty);
  }

  // Where a task really works when that isn't its pooled workspace: a coding task's worktree, perhaps on a Worker.
  const w = d.harness && d.harness.extra && d.harness.extra.workspace;
  task.workplace = w && w.dir ? { taskId: t.id, dir: w.dir, machine: w.machine || null } : null;
  updateStatusUi(t);
  renderWait(t);
  renderFacts(t);
  renderSessionInfo(t);
  renderTaskTags(t);
  task.current = t;
  task.relKey = null;
  tel.subtasksTab.hidden = !t.splits;
  tel.subtasksTab.textContent = L("tasks.tabSubtasks", { n: t.subtasks || 0 });
  loadTaskRelations(t);
  task.harness = !!d.harness;
  renderPhases(d.harness ? [] : d.phases); // a harness-run task shows its steps in the pipeline above instead
  task.hasPhases = !!(d.phases && d.phases.length);
  // Only a task with a flow of its own (coding) has phases; the rest just run.
  tel.tabs.querySelector('[data-tab="run"]').textContent = task.hasPhases
    ? L("tasks.tabRunPhased", { n: d.phases.length }) : L("tasks.tabRun");
  if (task.harnessFor !== t.id) { hnOpenFiles = new Set(); task.harnessFor = t.id; }
  renderHarness(d.harness, t);
  if (tel.promptBody) tel.promptBody.innerHTML = renderMarkdown(d.brief || t.title || "");
  // A finished task opens on what it came up with; one still at work on its run log.
  const last = [...(d.events || [])].reverse().find(e => e.type === "result");
  renderTaskOutput(task.general ? generalNote(d) : last ? last.payload : null, t);
  // A complex task still at work opens on its subtasks: that is where its progress is. A general task opens on
  // its run while it is still at work, and on what it produced once it is done.
  const answered = last || (d.harness && d.harness.delivery);
  const defaultTab = task.general
    ? (t.splits && t.subtasks && isActiveStatus(t.status) ? "subtasks" : t.status === "done" ? "output" : "run")
    : answered && t.status === "done" ? "output" : t.splits && t.subtasks ? "subtasks" : "run";
  // The tab this browser last used, when this task has it (a subtask tab only exists for a complex one); the saved
  // value is read before the default is applied, or the default would overwrite it.
  const savedTab = remembered("superagent.task.tab", null);
  const savedBtn = savedTab && tel.tabs.querySelector('[data-tab="' + savedTab + '"]');
  setTaskTab(savedBtn && !savedBtn.hidden ? savedTab : defaultTab);
  loadTaskFiles(t.id);
  task.choiceKey = t.status + "|" + t.model;
  loadModelChoices(t);
  loadTaskTiming(t.id);
  loadTaskUsage(t.id);
  task.lastPhaseKey = t.status + "|" + t.progress;
  if (isActiveStatus(t.status)) startTaskPolling(); else stopTaskPolling();
}

// The "model choice" tab: before the task runs, how hard it was judged, what it could have run on and what was
// picked, and why; then one more entry each time it failed and moved to a dearer model.
const CHOICE_BY = ["judge", "user", "fallback", "escalation", "default", "fixed", "reviewer"];

async function loadModelChoices(t) {
  const box = document.getElementById("taskModelChoices");
  let list = [];
  try { list = ((await api.taskModelChoices(t.id)) || {}).data || []; } catch (e) { /* keep what's shown */ return; }
  if (task.id !== t.id) return;
  box.replaceChildren();
  if (!list.length) {
    const p = document.createElement("p");
    p.className = "model-choices__empty";
    p.textContent = t.status === "pending" ? L("tasks.choicePending") : L("tasks.choiceNone", { model: t.model || L("tasks.modelDefault") });
    box.appendChild(p);
    return;
  }
  list.forEach(c => box.appendChild(modelChoiceCard(c)));
}

function modelChoiceCard(c) {
  const card = document.createElement("section");
  card.className = "model-choice is-" + c.by;
  const head = document.createElement("div");
  head.className = "model-choice__head";
  const by = document.createElement("span");
  by.className = "model-choice__by";
  by.textContent = CHOICE_BY.includes(c.by) ? L("tasks.choiceBy." + c.by) : c.by;
  const when = document.createElement("span");
  when.className = "model-choice__when";
  when.textContent = formatDateTime(c.createdAt);
  head.append(by, when);
  const facts = document.createElement("dl");
  facts.className = "model-choice__facts";
  const row = (k, v) => { if (!v) return; const dt = document.createElement("dt"); dt.textContent = k;
    const dd = document.createElement("dd"); dd.textContent = v; facts.append(dt, dd); };
  row(L("tasks.choiceDifficulty"), c.difficulty ? L("tasks.difficulty." + c.difficulty) : null);
  row(L("tasks.choiceModel"), [c.model, c.cli].filter(Boolean).join(" · "));
  row(L("tasks.choiceJudge"), c.judge);
  card.append(head, facts);
  if (c.reasoning) {
    const why = document.createElement("p");
    why.className = "model-choice__why";
    why.textContent = c.reasoning;
    card.appendChild(why);
  }
  if (c.candidates) {
    const more = document.createElement("details");
    more.className = "model-choice__candidates";
    const sum = document.createElement("summary");
    sum.textContent = L("tasks.choiceCandidates", { n: c.candidates.split("\n").length });
    const pre = document.createElement("pre");
    pre.textContent = c.candidates;
    more.append(sum, pre);
    card.appendChild(more);
  }
  return card;
}

// The task's output: its final reply (what it came up with). Not a file: files are what it saved on purpose.
function renderTaskOutput(text, t) {
  const box = document.getElementById("taskOutput");
  task.outputText = text;
  // A coding task's answer is its delivery, not the reviewer's last words.
  if (task.harness && renderHarnessOutput(box, text, t)) return;
  if (text) { box.innerHTML = renderMarkdown(text); return; }
  box.innerHTML = "";
  const p = document.createElement("p");
  p.className = "task-output__empty";
  p.textContent = L(t && (t.status === "error" || t.status === "stopped") ? "tasks.outputNone" : "tasks.outputWaiting");
  box.appendChild(p);
}

/**
 * What a general task's Output shows under its files: once delivered, what it delivered (its last message); before
 * that, the agent's own summary of its last round — never the checker's verdict or the question it waits on, which
 * are messages too.
 */
function generalNote(d) {
  const delivered = d.harness.steps.every(s => s.status === "done");
  if (!delivered) return d.harness.general.reply || null;
  const last = [...(d.messages || [])].reverse().find(m => m.role === "assistant" && m.content);
  return last ? last.content : d.harness.general.reply || null;
}

// Detail tabs: Prompt / Model choice / Conversation (run log + coding phases) / Output / Session.
function setTaskTab(tab) {
  remember("superagent.task.tab", tab);
  tel.tabs.querySelectorAll(".model-tab").forEach(b => b.classList.toggle("is-active", b.dataset.tab === tab));
  tel.detailView.querySelectorAll("[data-pane-tab]").forEach(p => { p.hidden = p.dataset.paneTab !== tab; });
  if (tab === "run") scrollRunToEnd();
  if (tab === "usage" && task.id) loadTaskUsage(task.id); // a running task keeps adding up
}
tel.tabs.addEventListener("click", e => {
  const b = e.target.closest(".model-tab");
  if (b) setTaskTab(b.dataset.tab);
});

// After a full render the pane's height is only final once layout runs (markdown, phases),
// so scroll on the next frame as well as now.
function scrollRunToEnd() {
  scrollStream();
  requestAnimationFrame(scrollStream);
}

/** Older events load a page at a time; the button sits at the top of the run log. */
function renderLoadEarlier() {
  const old = tel.stream.querySelector(".task-load-earlier");
  if (old) old.remove();
  if (!task.id || !task.eventsTotal || task.loadedEvents >= task.eventsTotal) return;
  const btn = document.createElement("button");
  btn.type = "button";
  btn.className = "task-load-earlier";
  btn.textContent = L("tasks.loadEarlier", { n: task.eventsTotal - task.loadedEvents });
  btn.addEventListener("click", async () => {
    if (btn.disabled) return;
    btn.disabled = true;
    const id = task.id;
    try {
      const res = await api.taskEventsBefore(id, task.firstSeq, 200);
      const list = (res && res.data) || [];
      if (task.id !== id) return;
      if (!list.length) { btn.remove(); return; }
      // Draw the older items into a detached box (appendStreamItem writes to tel.stream), then put them under
      // the button so the log keeps its order.
      const box = document.createElement("div");
      const real = tel.stream;
      const group = task.toolGroup;
      const at = task.lastEventAt;
      task.toolGroup = null;
      tel.stream = box;
      try {
        coalesce(list.map(e => ({ kind: e.type, payload: e.payload, at: e.createdAt }))).forEach(appendStreamItem);
      } finally {
        tel.stream = real;
        task.toolGroup = group;
        task.lastEventAt = at;
      }
      const frag = document.createDocumentFragment();
      while (box.firstChild) frag.appendChild(box.firstChild);
      tel.stream.insertBefore(frag, btn.nextSibling);
      task.firstSeq = list[0].seq;
      task.loadedEvents += list.length;
      btn.disabled = false;
      if (task.loadedEvents >= task.eventsTotal || list.length < 200) { btn.remove(); return; }
      btn.textContent = L("tasks.loadEarlier", { n: task.eventsTotal - task.loadedEvents });
    } catch (e) {
      btn.disabled = false;
      showToast(e.message || L("tasks.detailFailedShort"), true);
    }
  });
  tel.stream.insertBefore(btn, tel.stream.firstChild);
}

/**
 * The agent's reply is stored as it streamed, a few characters per event: a long task has thousands. Rendering each
 * one re-parsed the whole reply as Markdown every time (quadratic: one task here parsed 55 million characters on
 * open and froze the page). Runs of text or thinking are joined first, so each block renders once.
 */
function coalesce(items) {
  const out = [];
  items.forEach(item => {
    const prev = out[out.length - 1];
    if (prev && (item.kind === "text" || item.kind === "thinking") && prev.kind === item.kind) {
      prev.payload = (prev.payload || "") + (item.payload || "");
    } else {
      out.push({ ...item });
    }
  });
  return out;
}

// What the task produced, from Files: its delivery and anything its agent saved. A click opens the preview.
async function loadTaskFiles(id) {
  const list = await api.taskFiles(id).catch(() => []);
  if (task.id !== id) return; // another task was opened meanwhile
  task.filesList = list || [];
  if (task.general) renderTaskOutput(task.outputText, task.current); // its Output tab shows them as cards
  tel.files.replaceChildren(...(list || []).map(f => {
    const li = document.createElement("li");
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "task-file";
    btn.title = f.name;
    const icon = document.createElement("span");
    icon.className = "task-file__icon";
    icon.textContent = fileIcon(f);
    const name = document.createElement("span");
    name.className = "task-file__name";
    name.textContent = f.name;
    const size = document.createElement("span");
    size.className = "task-file__size";
    size.textContent = f.kind === "link" ? "" : formatBytes(f.size);
    btn.append(icon, name, size);
    btn.addEventListener("click", () => openFile(f));
    li.appendChild(btn);
    return li;
  }));
  tel.filesEmpty.hidden = (list || []).length > 0;
}

function formatBytes(n) {
  if (n < 1024) return n + " B";
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + " KB";
  return (n / 1024 / 1024).toFixed(1) + " MB";
}

function formatDateTime(iso) {
  if (!iso) return "—";
  const d = new Date(iso);
  if (isNaN(d.getTime())) return "—";
  const p = n => String(n).padStart(2, "0");
  return d.getFullYear() + "/" + p(d.getMonth() + 1) + "/" + p(d.getDate())
    + " " + p(d.getHours()) + ":" + p(d.getMinutes()) + ":" + p(d.getSeconds());
}

/** The requirement of its project the task is done for ("需求 #12"). */
function taskRequirementEl(t) {
  const el = document.createElement("span");
  el.className = "t-req";
  el.textContent = L("rq.taskOf", { label: t.requirement });
  el.title = L("rq.taskOfHint");
  return el;
}

/** The task's number ("#12"), what people quote; a click copies it. Before numbering existed: the short uuid. */
function taskNumberEl(t) {
  const label = t.number ? "#" + t.number : t.id.slice(0, 8);
  const el = document.createElement("button");
  el.type = "button";
  el.className = "t-id";
  el.textContent = label;
  el.title = label + " · " + t.id + "\n" + L("hn.clickCopy");
  el.addEventListener("click", e => {
    e.stopPropagation();
    navigator.clipboard.writeText(label).then(() => showToast(L("hn.copied"))).catch(() => {});
  });
  return el;
}

/** "14:15" today, "11/11 13:31" this year, "2025/11/11" before. */
function shortWhen(iso) {
  const d = new Date(iso);
  if (isNaN(d)) return "—";
  const now = new Date();
  const hm = String(d.getHours()).padStart(2, "0") + ":" + String(d.getMinutes()).padStart(2, "0");
  if (d.toDateString() === now.toDateString()) return hm;
  if (d.getFullYear() === now.getFullYear()) return (d.getMonth() + 1) + "/" + d.getDate() + " " + hm;
  return d.getFullYear() + "/" + (d.getMonth() + 1) + "/" + d.getDate();
}

/** The list's elapsed time: the two largest units ("1h 30m", "21m 40s"). */
function shortElapsed(task) {
  const full = formatElapsed(task);
  return full.split(" ").slice(0, 2).join(" ");
}

function formatElapsed(task) {
  if (!task || !task.startedAt) return "—";
  const start = new Date(task.startedAt).getTime();
  if (isNaN(start)) return "—";
  const end = task.finishedAt ? new Date(task.finishedAt).getTime() : Date.now();
  let s = Math.max(0, Math.floor((end - start) / 1000));
  const h = Math.floor(s / 3600); s -= h * 3600;
  const m = Math.floor(s / 60); s -= m * 60;
  if (h) return h + "h " + m + "m " + s + "s";
  if (m) return m + "m " + s + "s";
  return s + "s";
}

// text/result are agent natural-language output → render markdown. Everything
// else (thinking/tool/cmd/error) is technical text and stays plain.
const MD_KINDS = { text: 1, result: 1 };

// Fill an event body. Markdown kinds keep the full source in dataset.md and
// re-render sanitized HTML each tick (like renderStreamText) to avoid flicker;
// other kinds stay plain text.
// How a task agent marks the question it stops on: the platform reads it, people needn't see it.
const ASK_MARKER = /^[ \t]*NEEDS_CONFIRMATION[ \t]*[:：][ \t]*/gm;

function setEvBody(bodyEl, kind, fullRaw) {
  if (MD_KINDS[kind]) {
    bodyEl.dataset.raw = fullRaw;
    const shown = fullRaw.replace(ASK_MARKER, "");
    if (shown !== fullRaw) bodyEl.dataset.ask = "1"; else delete bodyEl.dataset.ask;
    bodyEl.dataset.md = shown;
    bodyEl.innerHTML = renderMarkdown(shown);
  } else {
    bodyEl.textContent = fullRaw;
  }
}

function appendStreamItem(item) {
  task.lastEventAt = item.at ? Math.min(Date.now(), new Date(item.at).getTime()) : Date.now(); // replayed: when it happened
  const type = item.kind;
  // The CLI's own system events carry just its session id: noise. SuperAgent's notes (moving to a stronger
  // model after a failure) are worth showing.
  if (type === "system" && (!item.payload || /^[0-9a-f-]{36}$/i.test(item.payload.trim()))) return;
  // Thinking is not kept (and thinking stored before this rule is not shown): the log says what was done,
  // not what was considered.
  if (type === "thinking") return;

  // A run of tool calls folds into one compact, collapsible block (one row per call).
  if (type === "tool_use" || type === "tool_result") { appendToolEvent(item); return; }
  // Any non-tool event ends the current tool group, so the next call starts a fresh one. The agent has moved on, so a
  // call still showing as running is done (MCP tools often send no result event of their own).
  if (task.toolGroup && task.toolGroup.pendingRow) finishToolRow(task.toolGroup.pendingRow, "");
  task.toolGroup = null;

  const mergeable = type === "text" || type === "thinking";
  if (mergeable && task.mergeType === type && task.mergeEl) {
    const bodyEl = task.mergeEl.querySelector(".ev__body");
    const prev = MD_KINDS[type] ? (bodyEl.dataset.raw || "") : bodyEl.textContent;
    setEvBody(bodyEl, type, prev + (item.payload || ""));
    if (bodyEl.dataset.ask) refreshConfirmChoices();
    scrollStream();
    return;
  }
  // The final answer comes twice (as the text streamed in, then as the run's result): show it once.
  if (type === "result") {
    const said = [...tel.stream.querySelectorAll(".ev--text .ev__body")].pop();
    if (said && (said.dataset.raw || "").trim() === (item.payload || "").trim()) {
      task.mergeEl = null;
      task.mergeType = null;
      return;
    }
  }
  const placeholder = tel.stream.querySelector(".task-stream__empty");
  if (placeholder) placeholder.remove();

  const ev = document.createElement("div");
  const label = EV_LABEL[type];
  const kind = type === "thinking" ? "think" : (type === "tool_use" || type === "tool_result") ? "tool" : type;
  ev.className = "ev ev--" + kind;
  ev.dataset.type = type === "thinking" ? "think" : (type === "tool_use" || type === "tool_result") ? "tool"
    : type === "result" ? "result" : type; // filter group
  if (label) {
    const lab = document.createElement("div");
    lab.className = "ev__label";
    lab.textContent = label;
    ev.appendChild(lab);
  }
  if (item.images && item.images.length) ev.appendChild(imageStrip(item.images));
  if (item.files && item.files.length) ev.appendChild(fileNameChips(item.files));
  const body = document.createElement("div");
  body.className = "ev__body";
  setEvBody(body, type, item.payload || "");
  body.hidden = type === "cmd" && !item.payload && !!((item.images && item.images.length) || (item.files && item.files.length));
  ev.appendChild(body);
  // A harness's step heading ("── 执行 · 第 2 轮 ──") opens a section of the log; a click folds it.
  if (type === "system" && /^── .+ ──$/.test((item.payload || "").trim())) ev.classList.add("ev--step");
  tel.stream.appendChild(ev);

  if (mergeable) { task.mergeEl = ev; task.mergeType = type; }
  else { task.mergeEl = null; task.mergeType = null; }
  if (body.dataset.ask) refreshConfirmChoices();
  scrollStream();
}

const EV_LABEL = {
  thinking: L("ev.think"), tool_use: L("ev.tool"), tool_result: L("ev.toolResult"),
  result: L("ev.result"), error: L("ev.error"), cmd: "",
};

// Consecutive tool calls collapse into one block: a "N tool calls" header over one row per call
// (✓ Used tool: name, or a spinner + Using tool while it runs). Clicking a row reveals its result.
function ensureToolGroup() {
  if (task.toolGroup) return task.toolGroup;
  const placeholder = tel.stream.querySelector(".task-stream__empty");
  if (placeholder) placeholder.remove();
  const el = document.createElement("div");
  el.className = "ev ev--tools";
  el.dataset.type = "tool";
  const head = document.createElement("button");
  head.type = "button";
  head.className = "evtools__head";
  head.setAttribute("aria-expanded", "false"); // folded: a long run's calls would fill the page; the header sums them up
  const chev = document.createElement("span");
  chev.className = "evtools__chev";
  const count = document.createElement("span");
  count.className = "evtools__count";
  head.append(chev, count);
  const list = document.createElement("div");
  list.className = "evtools__list";
  head.addEventListener("click", () => {
    const open = head.getAttribute("aria-expanded") === "true";
    head.setAttribute("aria-expanded", String(!open));
    list.hidden = open;
  });
  list.hidden = true;
  el.append(head, list);
  tel.stream.appendChild(el);
  task.mergeEl = null;
  task.mergeType = null;
  task.toolGroup = { list, count, n: 0, done: 0, names: {}, pendingRow: null };
  refreshToolHeader(task.toolGroup);
  return task.toolGroup;
}

/** "Bash: /bin/zsh -lc 'git status'" -> name Bash, command the rest; "Bash" -> just the name. */
function splitTool(payload) {
  const text = (payload || "").trim();
  const m = /^([A-Za-z][\w.-]*)\s*[:：]\s*([\s\S]*)$/.exec(text);
  return m ? { name: m[1], command: m[2].trim() } : { name: text.split(/\s+/)[0] || "", command: "" };
}

function appendToolEvent(item) {
  const g = ensureToolGroup();
  if (item.kind === "tool_use") {
    // Its result never came (some tools send none): don't leave that row spinning while the next one runs.
    if (g.pendingRow) finishToolRow(g.pendingRow, "");
    const t = splitTool(item.payload);
    g.pendingRow = addToolRow(g, "using", t.name, t.command, "");
  } else { // tool_result: fill in the call it belongs to, or stand alone if orphaned
    if (g.pendingRow) finishToolRow(g.pendingRow, item.payload || "");
    else addToolRow(g, "done", "", "", item.payload || "");
    g.pendingRow = null;
  }
  scrollStream();
}

function addToolRow(g, state, name, command, result) {
  const row = document.createElement("div");
  row.className = "evtool is-" + state;
  const btn = document.createElement("button");
  btn.type = "button";
  btn.className = "evtool__row";
  const icon = document.createElement("span");
  icon.className = "evtool__icon";
  const text = document.createElement("span");
  text.className = "evtool__text";
  const lead = document.createElement("span");
  lead.className = "evtool__lead";
  lead.textContent = L(state === "using" ? "ev.usingTool" : "ev.usedTool");
  const nameEl = document.createElement("b");
  nameEl.textContent = name;
  text.append(lead, nameEl);
  if (command) {
    const cmd = document.createElement("span");
    cmd.className = "evtool__cmd";
    cmd.textContent = command; // one line, ellipsized; the whole thing is in the detail
    text.append(cmd);
  }
  const chev = document.createElement("span");
  chev.className = "evtool__chev";
  btn.append(icon, text, chev);
  const detail = document.createElement("div");
  detail.className = "evtool__detail";
  detail.hidden = true;
  if (command) {
    const full = document.createElement("div");
    full.className = "evtool__cmd-full";
    full.textContent = command;
    detail.appendChild(full);
    row.dataset.hasDetail = "1";
  }
  const body = document.createElement("div");
  body.className = "ev__body";
  detail.appendChild(body);
  btn.addEventListener("click", () => {
    if (row.dataset.hasDetail !== "1") return;
    const open = row.dataset.open === "1";
    row.dataset.open = open ? "0" : "1";
    detail.hidden = open;
  });
  row.append(btn, detail);
  g.list.appendChild(row);
  g.n += 1;
  const tool = name || "";
  g.names[tool] = (g.names[tool] || 0) + 1;
  const handle = { row, lead, body, g, name: tool };
  row._handle = handle;
  if (result) finishToolRow(handle, result);
  refreshToolHeader(g);
  return handle;
}

/** The header line: how many calls of each tool, and how many have finished — the same command isn't repeated. */
function refreshToolHeader(g) {
  const parts = Object.entries(g.names).sort((a, b) => b[1] - a[1])
      .map(([name, n]) => name ? L("ev.toolCount", { name, n }) : L("ev.toolCalls", { n }));
  const summary = parts.join(" · ") || L("ev.toolCalls", { n: g.n });
  g.count.textContent = g.n === 0 ? summary : summary + " · " + L("ev.doneCount", { done: g.done, n: g.n });
}

function finishToolRow(handle, result) {
  if (handle.row.dataset.done === "1") return;
  handle.row.dataset.done = "1";
  handle.row.className = "evtool is-done";
  handle.lead.textContent = L("ev.usedTool");
  if ((result || "").trim()) {
    handle.body.textContent = result;
    handle.row.dataset.hasDetail = "1";
  }
  if (handle.g) {
    handle.g.done += 1;
    refreshToolHeader(handle.g);
  }
}

/** The run is over: nothing is still being called, whatever events went missing. */
function finishAllToolRows() {
  tel.stream.querySelectorAll(".evtool.is-using").forEach(row => {
    row.className = "evtool is-done";
    const lead = row.querySelector(".evtool__lead");
    if (lead) lead.textContent = L("ev.usedTool");
    const h = row._handle;
    if (h && h.g && row.dataset.done !== "1") {
      row.dataset.done = "1";
      h.g.done += 1;
    }
  });
  if (task.toolGroup) {
    refreshToolHeader(task.toolGroup);
    task.toolGroup.pendingRow = null;
  }
}

// While a task runs, a line under its log says it's still at work and how long since the last thing it showed: some
// CLIs (Codex) only show a reply once it's written, so a long summary otherwise looks stuck.
setInterval(() => {
  const t = task.current;
  const on = !!t && t.status === "running" && !document.hidden;
  tel.live.hidden = !on;
  if (!on) return;
  const quiet = Math.max(0, Math.round((Date.now() - (task.lastEventAt || Date.now())) / 1000));
  const what = L(summingUp(t) ? "tasks.liveSumming" : "tasks.liveWorking");
  tel.live.textContent = quiet >= 10 ? L("tasks.liveQuiet", { what, d: tmDuration(quiet * 1000) }) : what;
}, 1000);

// The run pane is the scrolling container (the stream itself never overflows).
function scrollStream() { tel.runPane.scrollTop = tel.runPane.scrollHeight; }

function updateStatusUi(t) {
  tel.dStatus.className = "status-badge is-" + t.status;
  tel.dStatus.textContent = summingUp(t) ? L("tasks.summingUp") : TASK_STATUS_LABEL[t.status] || t.status;
  tel.progress.className = "progress" + (t.status === "error" ? " is-error" : isActiveStatus(t.status) ? " is-running" : "");
  tel.progressBar.style.width = (t.progress || 0) + "%";
  tel.progressPct.textContent = (t.progress || 0) + "%";
  const busy = isActiveStatus(t.status);
  if (!busy) finishAllToolRows();
  tel.steerInput.disabled = busy;
  tel.steerBtn.disabled = busy;
  taskImages.setDisabled(busy);
  // PENDING with a session = a steering message queued until that session is free (another task's
  // agent is running in it); say so instead of "running".
  const waiting = t.status === "pending" && !!t.sessionId;
  tel.steerInput.placeholder = waiting ? L("tasks.steerWaiting") : busy ? L("tasks.steerBusy") : L("tasks.steer");
  tel.stopBtn.disabled = !canStopStatus(t.status);
  // Carrying on: once it has come to something, and not for a subtask (its complex task carries on instead).
  // A failed or stopped task goes on as itself; "carry on" starts new work from a finished one.
  tel.resumeBtn.hidden = !!t.parentId || !["error", "stopped"].includes(t.status);
  tel.followBtn.hidden = !!t.parentId || t.status !== "done";
  renderConfirmBar(t);
}

// ---------- a decision the task is waiting for ----------
// The agent stops with a "NEEDS_CONFIRMATION:" question (the last message in the stream); small buttons in the
// reply box answer it in one click, and anything more goes in the box itself.
function renderConfirmBar(t) {
  const waiting = t.status === "needs_confirmation";
  if (waiting) {
    tel.confirmGo.disabled = false;
    refreshConfirmChoices();
  }
  syncConfirmBar();
  if (waiting) loadTaskQuestion(t); else task.question = null;
}

// The one-click buttons are a shortcut, not the only way in: once you start typing an instruction they step
// aside, and clearing the box brings them back. The box itself always reaches the task.
function syncConfirmBar(t) {
  const current = t || task.current;
  const waiting = !!current && current.status === "needs_confirmation";
  const typing = tel.steerInput.value.trim() !== "";
  tel.confirmBar.hidden = !waiting || typing;
  tel.steerForm.classList.toggle("has-confirm", waiting && !typing);
}

/** What the open task asks, so an answer names it; once per stop, so it is the question that was on the page. */
async function loadTaskQuestion(t) {
  const key = t.id + "|" + t.updatedAt;
  if (task.question && task.question.key === key) return;
  task.question = { key, id: null };
  const cards = await api.taskCards([t.id]).catch(() => null);
  if (task.question && task.question.key === key) task.question.id = cards && cards[0] && cards[0].question && cards[0].question.id;
}

const askedQuestionId = () => (task.question && task.question.id) || null;

// The answers the task's question offers ("👉 下一步：回复「A」或「B」") become the buttons; without any, the
// generic "confirm and continue".
function refreshConfirmChoices() {
  tel.confirmBar.querySelectorAll(".task-confirm__choice").forEach(b => b.remove());
  const asked = [...tel.stream.querySelectorAll('.ev__body[data-ask]')].pop();
  const replies = asked ? nextReplies(asked.dataset.raw) : [];
  tel.confirmGo.hidden = replies.length > 0;
  replies.forEach((reply, i) => {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "task-confirm__btn task-confirm__choice" + (i === 0 ? " task-confirm__btn--go" : "");
    b.textContent = reply;
    b.addEventListener("click", () => sendConfirm(reply, b));
    tel.confirmBar.insertBefore(b, tel.confirmEdit);
  });
}

tel.confirmGo.addEventListener("click", () => sendConfirm(L("tasks.confirmReply"), tel.confirmGo));

async function sendConfirm(text, btn) {
  if (!task.id) return;
  btn.disabled = true;
  const res = await api.taskMessage(task.id, text, [], [], askedQuestionId()).catch(() => null);
  if (!res || !res.ok) {
    const body = res && await res.json().catch(() => null);
    showToast((body && body.message) || L("tasks.steerFailed"), true);
    btn.disabled = false;
    if (res && res.status === 409) openTask(task.id); // it moved on: show where it stands now
    return;
  }
  tel.confirmBar.hidden = true;
  tel.steerForm.classList.remove("has-confirm");
  setTaskTab("run");
  appendStreamItem({ kind: "cmd", payload: text });
  startTaskPolling();
}
tel.confirmEdit.addEventListener("click", () => {
  tel.steerInput.focus();
  tel.steerInput.placeholder = L("tasks.confirmEditPh");
});

// The model a task ran on (chosen for it before it started).
function taskModelLabel(t) {
  const model = t.model || L("tasks.modelDefault");
  return model;
}

function renderFacts(t) {
  fillFacts(tel.facts, factsOf(t));
  renderTaskRequirement(t);
}

/** The requirements the task serves, under the facts: each one's title, and a click opens it. */
function renderTaskRequirement(t) {
  const box = document.getElementById("taskReq");
  const list = document.getElementById("taskReqList");
  const refs = (t.requirements && t.requirements.length)
    ? t.requirements
    : (t.requirement ? [{ label: t.requirement, title: t.requirementTitle || "", link: t.requirementLink }] : []);
  box.hidden = refs.length === 0;
  list.textContent = "";
  refs.forEach(r => {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "task-req__link";
    const label = document.createElement("span");
    label.className = "task-req__label";
    label.textContent = r.label;
    btn.append(label, document.createTextNode(r.title || ""));
    btn.onclick = r.link ? () => {
      const [projectId, key] = r.link.split("|");
      rqOpenIn(projectId || null, key);
    } : null;
    btn.disabled = !r.link;
    list.append(btn);
  });
}

function factsOf(t) {
  const facts = [
    [L("tasks.kind"), taskKindLabel(t), L("tasks.kindHint_" + taskKind(t))],
    [L("tasks.agent"), agentLabel(t.agentType)],
    [L("tasks.model"), taskModelLabel(t)],
    // No effort setting exists yet: tasks run at the CLI's default.
    [L("tasks.effort"), L("tasks.effortDefault"), L("tasks.effortHint")],
    [L("tasks.session"), t.sessionId ? t.sessionId.slice(0, 8) : "—", t.sessionId || ""],
    [L("tasks.created"), formatDateTime(t.createdAt)],
    [L("tasks.by"), personName(t.createdBy) || "—"],
    [L("tasks.spend"), "$" + Number(t.spend || 0).toFixed(2)],
    [L("tasks.elapsed"), formatElapsed(t)],
  ];
  // A complex task costs what it spent plus what its subtasks did (from its relations, fetched alongside).
  if (t.subtasks && task.relTotal && task.relTotal.id === t.id) {
    facts.push([L("tasks.spendTotal"), "$" + Number(task.relTotal.spend || 0).toFixed(2), L("tasks.spendTotalHint")]);
  }
  if (t.error) facts.push([L("tasks.error"), t.error]);
  return facts;
}

function workplaceText(t) {
  const w = task.workplace && task.workplace.taskId === t.id ? task.workplace : null;
  if (!w) return t.workspaceDir || "—";
  return w.dir + " (" + (w.machine ? L("hn.onWorker", { name: w.machine }) : L("hn.thisServer")) + ")";
}

function renderSessionInfo(t) {
  const state = t.sessionState ? L("tasks.sessionState." + t.sessionState) : "—";
  fillFacts(tel.sessionInfo, [
    [L("tasks.sessionId"), t.sessionId || L("tasks.sessionNone")],
    [L("tasks.sessionState"), state],
    [L("tasks.workspace"), workplaceText(t)],
    [L("tasks.agentType"), t.agentType ? agentLabel(t.agentType) + " (" + t.agentType + ")" : "—"],
    [L("tasks.model"), taskModelLabel(t)],
    [L("tasks.effort"), L("tasks.effortDefault"), L("tasks.effortHint")],
  ]);
}

/** Renders [label, value, title?] rows into a <dl>. */
function fillFacts(dl, rows) {
  dl.innerHTML = "";
  rows.forEach(([k, v, title]) => {
    const dt = document.createElement("dt"); dt.textContent = k;
    const dd = document.createElement("dd"); dd.textContent = v;
    if (title) dd.title = title;
    dl.append(dt, dd);
  });
}

// The coding flow's three steps: a status chip per step, plus the PRD markdown
// and the acceptance evidence inline. Hidden entirely for non-coding tasks.
function renderPhases(phases) {
  if (!tel.phasesPanel || !tel.phases) return;
  if (!phases || !phases.length) { tel.phasesPanel.hidden = true; tel.phases.innerHTML = ""; return; }
  tel.phasesPanel.hidden = false;
  tel.phases.innerHTML = "";
  phases.forEach(p => {
    const li = document.createElement("li");
    li.className = "phase phase--" + p.status;
    const head = document.createElement("div");
    head.className = "phase__head";
    const name = document.createElement("span");
    name.className = "phase__name";
    name.textContent = p.name;
    const chip = document.createElement("span");
    chip.className = "phase__status";
    chip.textContent = L("tasks.phaseStatus." + p.status) || p.status;
    head.append(name, chip);
    li.appendChild(head);
    if (p.content) {
      const body = document.createElement("div");
      body.className = "phase__doc";
      body.innerHTML = renderMarkdown(p.content);
      li.appendChild(body);
    }
    if (p.evidence) {
      const ev = document.createElement("div");
      ev.className = "phase__doc";
      ev.innerHTML = renderMarkdown(p.evidence);
      li.appendChild(ev);
    }
    tel.phases.appendChild(li);
  });
}

// One poll at a time: the next is scheduled when this one is done, so a slow answer never overlaps the next
// (overlapping polls read the same offset and drew the same events twice).
function startTaskPolling() {
  stopTaskPolling();
  task.polling = true;
  task.pollTimer = setTimeout(pollLoop, taskPollDelay());
}
function stopTaskPolling() {
  task.polling = false;
  if (task.pollTimer) { clearTimeout(task.pollTimer); task.pollTimer = null; }
}
/** Busy tasks poll often; a quiet or hidden page backs off rather than asking every 1.5s. */
function taskPollDelay() {
  if (document.hidden) return 15000;
  return (task.idlePolls || 0) > 3 ? 5000 : 1500;
}
async function pollLoop() {
  await pollTask();
  if (task.polling) task.pollTimer = setTimeout(pollLoop, taskPollDelay());
}
document.addEventListener("visibilitychange", () => {
  if (!document.hidden && task.polling) { // back on screen: catch up at once, then keep the normal cadence
    if (task.pollTimer) clearTimeout(task.pollTimer);
    task.pollTimer = setTimeout(pollLoop, 0);
  }
});

async function pollTask() {
  const id = task.id;
  if (!id) { stopTaskPolling(); return; }
  try {
    // Only what came after the newest event the page holds: the server reads a page, not the whole stream.
    const [evRes, stRes] = await Promise.all([api.taskEvents(id, task.lastSeq, task.lastAt, 200), api.taskStatus(id)]);
    if (task.id !== id) return; // another task was opened meanwhile
    const newEvents = (evRes && evRes.data) || [];
    task.idlePolls = newEvents.length ? 0 : (task.idlePolls || 0) + 1;
    coalesce(newEvents.map(e => ({ kind: e.type, payload: e.payload, at: e.createdAt }))).forEach(appendStreamItem);
    task.renderedEvents += newEvents.length;
    task.loadedEvents += newEvents.length;
    task.eventsTotal = Math.max(task.eventsTotal || 0, task.loadedEvents);
    if (newEvents.length) {
      task.lastSeq = Math.max(task.lastSeq, newEvents[newEvents.length - 1].seq);
      task.lastAt = newEvents[newEvents.length - 1].createdAt || task.lastAt;
    }
    const result = [...newEvents].reverse().find(e => e.type === "result");
    // A general task's Output comes from its record (refetched below), not whatever turn answered last (the checker).
    if (result && !task.general) renderTaskOutput(result.payload, null);
    const t = stRes && stRes.data;
    if (!t) return;
    updateStatusUi(t);
    renderWait(t);
    renderFacts(t);
    renderSessionInfo(t);
    task.current = t;
    loadTaskRelations(t); // refetched only when its subtasks or its status moved on
    // The model is decided before the task starts, and again whenever it moves to a dearer one after failing.
    if (task.choiceKey !== t.status + "|" + t.model) { task.choiceKey = t.status + "|" + t.model; loadModelChoices(t); loadTaskUsage(t.id); }
    // Phases only change when the task moves on: refetch the (small) flow state then, not the whole detail. A
    // harness-run task also records each check as it runs, so new events mean its checks may have moved on.
    const phaseKey = t.status + "|" + t.progress;
    const harnessMoved = task.harness && newEvents.length && Date.now() - (task.harnessAt || 0) > 4000;
    if (task.hasPhases && (phaseKey !== task.lastPhaseKey || harnessMoved)) {
      task.lastPhaseKey = phaseKey;
      task.harnessAt = Date.now();
      try {
        const sRes = await api.taskState(id);
        if (sRes && sRes.data && task.id === id) {
          renderPhases(sRes.data.harness ? [] : (sRes.data.phases || []));
          renderHarness(sRes.data.harness, t);
          if (task.general && sRes.data.generalReply != null) renderTaskOutput(sRes.data.generalReply, t);
        }
      } catch (e) { /* ignore */ }
    }
    if (task.timingKey !== t.status) { task.timingKey = t.status; loadTaskTiming(id); } // a turn ended or the task moved on
    if (!isActiveStatus(t.status)) { stopTaskPolling(); loadTaskFiles(id); }
  } catch (e) { /* ignore transient poll errors */ }
}

// steering: always resumes this task's own session (see TaskService.sendMessage)
const taskImages = imageAttacher({
  button: document.getElementById("taskAttachBtn"),
  fileInput: document.getElementById("taskImageInput"),
  tray: document.getElementById("taskImageTray"),
  pasteTarget: tel.steerInput,
  dropZone: tel.steerForm,
});

tel.steerForm.addEventListener("submit", async e => {
  e.preventDefault();
  const text = tel.steerInput.value.trim();
  if ((!text && taskImages.count() === 0) || !task.id) return;
  let res;
  try {
    // Attachments go to Files first (under this task); the message then carries their ids.
    const fileIds = taskImages.count() ? await taskImages.upload({ task: task.id }) : [];
    res = await api.taskMessage(task.id, text, [], fileIds, askedQuestionId());
  } catch (err) { showToast(err.message || L("tasks.steerFailed"), true); return; }
  if (!res || !res.ok) {
    const body = res && await res.json().catch(() => null);
    showToast((body && body.message) || L("tasks.steerFailed"), true); // keep the text and files so they can be resent
    return;
  }
  const urls = taskImages.previewUrls();
  const names = taskImages.fileNames();
  tel.steerInput.value = "";
  autoGrowSteer();
  taskImages.clear();
  // The reply was the answer: stop offering the fixed pair of buttons, whatever was typed.
  tel.confirmBar.hidden = true;
  tel.steerForm.classList.remove("has-confirm");
  task.question = null;
  setTaskTab("run");
  appendStreamItem({ kind: "cmd", payload: text, images: urls, files: names });
  startTaskPolling();
});
tel.steerInput.addEventListener("keydown", e => {
  // Enter is a newline; sending takes Ctrl+Enter (Windows/Linux) or ⌘+Enter (macOS), so a multi-line
  // instruction or an accidental Enter never sends half a sentence.
  if (e.key === "Enter" && (e.ctrlKey || e.metaKey)) { e.preventDefault(); tel.steerForm.requestSubmit(); }
});
tel.steerInput.addEventListener("input", autoGrowSteer);
function autoGrowSteer() {
  tel.steerInput.style.height = "auto";
  tel.steerInput.style.height = Math.min(tel.steerInput.scrollHeight, 160) + "px";
  syncConfirmBar();
}

tel.back.addEventListener("click", async () => {
  const prev = taskBack.pop();
  if (prev && prev.task) {
    await openTask(prev.task, { back: true });
    if (prev.tab && task.id === prev.task) setTaskTab(prev.tab);
  } else if (prev && prev.view) {
    const view = prev.view;
    showTaskList();
    setView(view);
  } else {
    showTaskList();
    loadTasks();
  }
});
tel.pagerPrev.addEventListener("click", () => { taskPage = Math.max(1, taskPage - 1); loadTasks(); });
tel.pagerNext.addEventListener("click", () => { taskPage += 1; loadTasks(); });
tel.resumeBtn.addEventListener("click", async () => {
  if (!task.id) return;
  if (!await confirmTaskAction(task, "resume")) return;
  tel.resumeBtn.disabled = true;
  try {
    await api.resumeTask(task.id);
    await openTask(task.id);
    showToast(L("tasks.resumeSuccess"), false);
  } catch (e) { showToast(L("tasks.resumeFailed", { reason: e.message }), true); }
  tel.resumeBtn.disabled = false;
});
tel.exportBtn.addEventListener("click", () => {
  if (!task.id) return;
  exportTask(task);
});
tel.stopBtn.addEventListener("click", async () => {
  if (!task.id) return;
  if (!await confirmTaskAction(task, "stop")) return;
  try {
    await api.stopTask(task.id).then(kbJson);
    showToast(L("tasks.stopSuccess"), false);
    await openTask(task.id);
  } catch (e) { showToast(L("tasks.stopFailed", { reason: e.message }), true); }
});
tel.deleteBtn.addEventListener("click", async () => {
  if (!task.id || !await confirmTaskAction(task, "delete")) return;
  const id = task.id;
  try {
    await api.deleteTask(id);
    showToast(L("tasks.deleteSuccess"), false);
  } catch (e) {
    showToast(L("tasks.deleteFailed", { reason: e.message }), true);
    return;
  }
  showTaskList();
  await loadTasks();
});

async function loadAgentOptions() {
  try { const res = await api.taskAgents(); agentOptions = (res && res.data) || []; } catch (e) { agentOptions = []; }
  return agentOptions;
}

function agentLabel(key) {
  const opt = agentOptions.find(a => a.key === key);
  return opt ? opt.name : (key || "—");
}

// A task a scheduled task started links back to it.
async function linkScheduledTask(taskId) {
  let a = null;
  try { a = (await fetch("/api/v1/automations/by-task/" + encodeURIComponent(taskId)).then(r => r.json())).data; }
  catch (e) { return; }
  if (!a || tel.detailView.hidden || task.id !== taskId) return; // the user moved on meanwhile
  const link = document.createElement("button");
  link.type = "button";
  link.className = "link-btn task-detail__origin";
  link.textContent = L("tasks.fromScheduled", { name: a.name });
  link.addEventListener("click", () => { setView("automation"); openAutomation(a.id); });
  tel.dMeta.append(" · ", link);
}

// ---------- how a task stands to others: its complex task, its subtasks, what it carries on ----------

/** Refetches only when something that changes them moved: the status, or how far the subtasks are. */
async function loadTaskRelations(t) {
  // While its subtasks run, look again every ten seconds so their own states show too.
  const key = t.status + "|" + (t.subtasks || 0) + "|" + (t.subtasksFinished || 0)
    + (t.status === "waiting" ? "|" + Math.floor(Date.now() / 10000) : "");
  if (task.relKey === key) return;
  task.relKey = key;
  let r = null;
  try { r = await api.taskRelations(t.id); } catch (e) { return; }
  if (task.id !== t.id) return;
  renderRelationLine(r);
  renderSubtasks(t, r);
  renderFollowUps(r);
  task.relTotal = { id: t.id, spend: r.totalSpend };
  renderFacts(task.current && task.current.id === t.id ? task.current : t);
}

/** Under the title: the complex task this is part of, or the task it carries on from, as links. */
function renderRelationLine(r) {
  const bits = [];
  const link = (label, other) => {
    const wrap = document.createElement("span");
    wrap.append(document.createTextNode(label + " "));
    const a = document.createElement("button");
    a.type = "button";
    a.className = "link-btn";
    a.textContent = other.title;
    a.addEventListener("click", () => openTask(other.id));
    wrap.appendChild(a);
    bits.push(wrap);
  };
  if (r.parent) link(L("tasks.relParent"), r.parent);
  if (r.continuesFrom) link(L("tasks.relFrom"), r.continuesFrom);
  tel.rel.replaceChildren(...bits);
  tel.rel.hidden = !bits.length;
}

function renderSubtasks(t, r) {
  const subs = r.subtasks || [];
  tel.subtasksTab.textContent = L("tasks.tabSubtasks", { n: subs.length });
  if (!t.splits) return;
  const finished = subs.filter(s => ["done", "error", "stopped"].includes(s.status)).length;
  const spent = subs.reduce((n, s) => n + Number(s.spend || 0), 0);
  tel.subtasksSum.textContent = subs.length
    ? L("tasks.subtasksSum", { done: finished, n: subs.length, spend: "$" + spent.toFixed(2) })
    : L(t.status === "done" ? "tasks.subtasksNone" : "tasks.subtasksPlanning");
  tel.subtasks.replaceChildren(...subs.map(subtaskRow));
}

function subtaskRow(s) {
  const row = document.createElement("button");
  row.type = "button";
  row.className = "subtask";
  row.addEventListener("click", () => openTask(s.id));
  const title = document.createElement("span");
  title.className = "subtask__title";
  title.textContent = s.title;
  const model = document.createElement("span");
  model.className = "subtask__meta";
  model.textContent = taskModelLabel(s);
  const spend = document.createElement("span");
  spend.className = "subtask__meta subtask__num";
  spend.textContent = "$" + Number(s.spend || 0).toFixed(2);
  const time = document.createElement("span");
  time.className = "subtask__meta subtask__num";
  time.textContent = formatElapsed(s);
  row.append(statusBadge(s.status), title, model, spend, time);
  if (s.error) row.title = s.error;
  return row;
}

function renderFollowUps(r) {
  const list = r.followUps || [];
  tel.followList.hidden = !list.length;
  tel.followUps.replaceChildren(...list.map(f => {
    const li = document.createElement("li");
    const a = document.createElement("button");
    a.type = "button";
    a.className = "link-btn";
    a.textContent = f.title;
    a.addEventListener("click", () => openTask(f.id));
    li.append(statusBadge(f.status), a);
    return li;
  }));
}

// ---------- tags: set automatically when a task is done; the owner can change them ----------

function renderTaskTags(t) {
  const box = tel.tags;
  box.replaceChildren();
  (t.tags || []).forEach(tag => {
    const chip = document.createElement("button");
    chip.type = "button";
    chip.className = "t-chip t-chip--tag";
    chip.textContent = "#" + tag;
    chip.title = L("tasks.tagFilterHint");
    chip.addEventListener("click", () => filterByTag(tag));
    box.appendChild(chip);
  });
  if (!(t.tags || []).length) {
    const none = document.createElement("span");
    none.className = "task-tags__none";
    none.textContent = L(t.parentId ? "tasks.tagsSubtask" : t.status === "done" ? "tasks.tagsNone" : "tasks.tagsLater");
    box.appendChild(none);
  }
  if (!t.parentId) {
    const edit = document.createElement("button");
    edit.type = "button";
    edit.className = "link-btn link-btn--muted";
    edit.textContent = L("common.edit");
    edit.addEventListener("click", () => editTaskTags(t));
    box.appendChild(edit);
  }
}

/** The tags as one line of text, separated by spaces or commas. */
function editTaskTags(t) {
  const box = tel.tags;
  const input = document.createElement("input");
  input.type = "text";
  input.className = "task-tags__input";
  input.value = (t.tags || []).join(" ");
  input.placeholder = L("tasks.tagsPh");
  input.setAttribute("aria-label", L("tasks.tags"));
  const save = async () => {
    const tags = input.value.split(/[\s,，、#]+/).filter(Boolean);
    try {
      const res = await api.setTaskTags(t.id, tags);
      t.tags = res.tags;
      if (task.current && task.current.id === t.id) task.current.tags = res.tags;
    } catch (e) { showToast(e.message, true); }
    renderTaskTags(t);
  };
  input.addEventListener("keydown", e => {
    if (e.key === "Enter") { e.preventDefault(); save(); }
    else if (e.key === "Escape") renderTaskTags(t);
  });
  input.addEventListener("blur", save);
  box.replaceChildren(input);
  input.focus();
}

// ---------- carrying on: a new task that starts from this one's conclusion ----------
const tflEl = {
  modal: document.getElementById("taskFollowModal"),
  form: document.getElementById("taskFollowForm"),
  hint: document.getElementById("taskFollowHint"),
  name: document.getElementById("taskFollowName"),
  brief: document.getElementById("taskFollowBrief"),
  complex: document.getElementById("taskFollowComplex"),
  runOnWrap: document.getElementById("taskFollowRunOnWrap"),
  runOn: document.getElementById("taskFollowRunOn"),
  error: document.getElementById("taskFollowError"),
  submit: document.getElementById("taskFollowSubmit"),
};

tel.followBtn.addEventListener("click", () => {
  const t = task.current;
  if (!t) return;
  tflEl.hint.textContent = L("tasks.followUpHintFor", { name: t.title });
  tflEl.name.value = L("tasks.followUpDefaultName", { name: t.title });
  tflEl.brief.value = "";
  // Offered when a plugin brings a kind that splits its work (complex tasks), named as it names it.
  const split = pluginKinds.find(p => p.splits);
  tflEl.complex.checked = false;
  tflEl.complex.closest("label").hidden = !split;
  if (split) tflEl.complex.closest("label").querySelector("span").textContent = L("tasks.followUpSplit", { name: split.label });
  tflEl.error.hidden = true;
  // Where it runs: offered once the company lets employees connect their own computers.
  tflEl.runOn.value = "";
  tflEl.runOnWrap.hidden = true;
  fetch("/api/v1/my-computers").then(kbJson).then(d => { tflEl.runOnWrap.hidden = !(d && d.allowed); }).catch(() => {});
  tflEl.modal.hidden = false;
  tflEl.brief.focus();
});

tflEl.form.addEventListener("submit", async e => {
  e.preventDefault();
  const from = task.current;
  if (!from) return;
  tflEl.submit.disabled = true;
  tflEl.error.hidden = true;
  try {
    const created = await api.createTask({ title: tflEl.name.value.trim(), brief: tflEl.brief.value.trim(),
      kind: tflEl.complex.checked ? (pluginKinds.find(p => p.splits) || {}).kind || "general" : "general", continuesFrom: from.id,
      runOn: tflEl.runOn.value || null });
    tflEl.modal.hidden = true;
    openTask(created.id);
  } catch (err) {
    tflEl.error.textContent = err.message;
    tflEl.error.hidden = false;
  } finally {
    tflEl.submit.disabled = false;
  }
});
tflEl.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { tflEl.modal.hidden = true; }));
document.addEventListener("keydown", e => { if (e.key === "Escape" && !tflEl.modal.hidden) tflEl.modal.hidden = true; });

tel.stream.addEventListener("click", e => {
  const head = e.target.closest(".ev--step");
  if (!head) return;
  const fold = !head.classList.contains("is-folded");
  head.classList.toggle("is-folded", fold);
  for (let n = head.nextElementSibling; n && !n.classList.contains("ev--step"); n = n.nextElementSibling) n.hidden = fold;
});
