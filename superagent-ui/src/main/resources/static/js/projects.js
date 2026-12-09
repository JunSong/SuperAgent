// SuperAgent UI — Projects: a set of agents and the people who use them. Members can use every agent in a project and see
// every task and file made in it; only the owner names it, adds or removes people and archives it. A project also has
// what its agents share: repositories and a brief (the owner's), materials and a memory (every member's). Archived = read-only.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

Object.assign(api, {
  listProjects: () => fetch("/api/v1/projects").then(kbJson),
  getProject: id => fetch("/api/v1/projects/" + id).then(kbJson),
  createProject: body => kbPost("/api/v1/projects", body),
  updateProject: (id, body) => fetch("/api/v1/projects/" + id, {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  archiveProject: id => kbPost("/api/v1/projects/" + id + "/archive", {}),
  reopenProject: id => kbPost("/api/v1/projects/" + id + "/reopen", {}),
  addProjectMembers: (id, usernames) => kbPost("/api/v1/projects/" + id + "/members", { usernames }),
  removeProjectMember: (id, username) => fetch("/api/v1/projects/" + id + "/members/" + encodeURIComponent(username),
    { method: "DELETE" }).then(kbJson),
  projectTasks: id => fetch("/api/v1/tasks?page=1&size=100&project=" + encodeURIComponent(id)).then(kbJson),
  projectFiles: id => fetch("/api/v1/files?project=" + encodeURIComponent(id)).then(kbJson),
  projectRepos: id => fetch("/api/v1/projects/" + id + "/repos").then(kbJson),
  saveProjectRepo: (id, repoId, body) => repoId
    ? fetch("/api/v1/projects/" + id + "/repos/" + repoId, {
      method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
    }).then(kbJson)
    : kbPost("/api/v1/projects/" + id + "/repos", body),
  setMyRepoPath: (id, repoId, path) => fetch("/api/v1/projects/" + id + "/repos/" + repoId + "/my-path", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ path }),
  }).then(kbJson),
  deleteProjectRepo: (id, repoId) => fetch("/api/v1/projects/" + id + "/repos/" + repoId, { method: "DELETE" }).then(kbJson),
  projectBrief: id => fetch("/api/v1/projects/" + id + "/brief").then(kbJson),
  saveProjectBrief: (id, body) => fetch("/api/v1/projects/" + id + "/brief", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  projectMemory: id => fetch("/api/v1/projects/" + id + "/memory").then(kbJson),
  saveProjectMemory: (id, memoryId, body) => memoryId
    ? fetch("/api/v1/projects/" + id + "/memory/" + memoryId, {
      method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
    }).then(kbJson)
    : kbPost("/api/v1/projects/" + id + "/memory", body),
  deleteProjectMemory: (id, memoryId) => fetch("/api/v1/projects/" + id + "/memory/" + memoryId, { method: "DELETE" }).then(kbJson),
});

const projPanes = Array.from(document.querySelectorAll('[data-pane="projects"]'));
const pjel = {
  list: document.getElementById("pjList"),
  archivedList: document.getElementById("pjArchivedList"),
  archivedToggle: document.getElementById("pjArchivedToggle"),
  sideEmpty: document.getElementById("pjSideEmpty"),
  newBtn: document.getElementById("projNewBtn"),
  chatHead: document.getElementById("pjChatHead"),
  headDot: document.getElementById("pjHeadDot"),
  headName: document.getElementById("pjHeadName"),
  headState: document.getElementById("pjHeadState"),
  headWithWrap: document.getElementById("pjHeadWithWrap"),
  headAgent: document.getElementById("pjHeadAgent"),
  headFaces: document.getElementById("pjHeadFaces"),
  settingsBtn: document.getElementById("pjSettingsBtn"),
  panelTabs: document.getElementById("pjTabs"),
  panelBody: document.getElementById("pjPanelBody"),
  settings: document.getElementById("pjSettings"),
  detailView: document.getElementById("projDetailView"),
  name: document.getElementById("projName"),
  state: document.getElementById("projState"),
  desc: document.getElementById("projDesc"),
  editBtn: document.getElementById("projEditBtn"),
  archiveBtn: document.getElementById("projArchiveBtn"),
  inviteBtn: document.getElementById("projInviteBtn"),
  formArchive: document.getElementById("projFormArchive"),
  detailTabs: document.getElementById("projDetailTabs"),
  rows: document.getElementById("projRows"),
  rowsEmpty: document.getElementById("projRowsEmpty"),
  modal: document.getElementById("projModal"),
  form: document.getElementById("projForm"),
  modalTitle: document.getElementById("projModalTitle"),
  formName: document.getElementById("projFormName"),
  formDesc: document.getElementById("projFormDesc"),
  formError: document.getElementById("projFormError"),
  pick: document.getElementById("projPickModal"),
  pickForm: document.getElementById("projPickForm"),
  pickTitle: document.getElementById("projPickTitle"),
  pickHint: document.getElementById("projPickHint"),
  pickSearch: document.getElementById("projPickSearch"),
  pickList: document.getElementById("projPickList"),
  pickError: document.getElementById("projPickError"),
  tabBar: document.getElementById("projTabBar"),
  brief: document.getElementById("projBrief"),
  rowsHead: document.getElementById("projRowsHead"),
  fields: document.getElementById("projFieldsModal"),
  fieldsForm: document.getElementById("projFieldsForm"),
  fieldsTitle: document.getElementById("projFieldsTitle"),
  fieldsBody: document.getElementById("projFieldsBody"),
  fieldsError: document.getElementById("projFieldsError"),
};

/** The user's projects, kept for the agent sidebar and the task filter as well as this page. */
let projectList = [];
let pjCurrent = null;     // the project the page shows
let pjTasks = [];         // its tasks (the panel, the sidebar and the search use them)
let pjAutoTaskIds = new Set(); // its tasks that automations started (they place an automation in the project)
let pjPanelTab = remembered("superagent.projects.tab", "tasks");
let pjArchivedOpen = false;
let pjAgentBeforeProjects = null; // the agent open on the Chat page, given back when leaving this page
let projOpen = null;      // the project in the settings dialog
let projTab = "agents";
let projEditing = null;   // null = creating
let projPickItems = [];   // [{ id, label, sub }]
let projPickAction = null;
const projPicked = new Set();
const PJ_LAST_KEY = () => "superagent.lastProject." + (currentUserId || "");
const PJ_AGENT_KEY = id => "superagent.projectAgent." + id;

/** Reloads the user's projects; their agents are kept out of the chat sidebar (each is talked to on its project). */
async function refreshProjects() {
  try { projectList = (await api.listProjects()) || []; } catch (e) { projectList = []; }
  return projectList;
}

/** The project this agent is the lead of, among the user's projects (null when none): a project has one agent, its lead. */
function projectOfAgentId(agentId) {
  return projectList.find(p => p.leadAgentId === agentId) || null;
}

const projArchived = p => p.status === "archived";

/** Called by setView: the Projects page borrows the chat (the middle column) and lends it back on the way out. */
function syncProjectChrome(isProjects, from) {
  projPanes.forEach(x => { x.hidden = !isProjects; });
  document.querySelector(".layout").classList.toggle("layout--project", isProjects);
  pjel.chatHead.hidden = !isProjects;
  if (isProjects) {
    el.composer.closest(".chat").hidden = false;
    if (from !== "projects") pjAgentBeforeProjects = activeAgentId;
    return;
  }
  el.composer.hidden = false;
  if (from === "projects" && pjAgentBeforeProjects && pjAgentBeforeProjects !== activeAgentId) {
    const back = agents.find(a => a.id === pjAgentBeforeProjects);
    if (back) selectAgent(back);
  }
}

async function loadProjects() {
  await Promise.all([refreshProjects(), loadAgents()]);
  let pick = pjCurrent && projectList.find(p => p.id === pjCurrent.id);
  if (!pick) {
    let last = null;
    try { last = localStorage.getItem(PJ_LAST_KEY()); } catch (e) { /* no storage */ }
    pick = projectList.find(p => p.id === last) || projectList.find(p => !projArchived(p)) || null;
  }
  if (pick) openProject(pick); else showNoProject();
}

// ---------- the list on the left ----------

const pjByRecent = (x, y) => String(y.updatedAt || "").localeCompare(String(x.updatedAt || "")) || x.id.localeCompare(y.id);
const PJ_TASK_ORDER = ["needs_confirmation", "error", "running", "waiting", "pending", "stopped", "done"];
const pjNeedsYou = t => t.status === "needs_confirmation" || t.status === "error";

function renderProjectSide() {
  const active = projectList.filter(p => !projArchived(p)).sort(pjByRecent);
  const archived = projectList.filter(projArchived).sort(pjByRecent);
  pjel.list.replaceChildren(...active.map(pjSideItem));
  pjel.archivedList.replaceChildren(...archived.map(pjSideItem));
  pjel.archivedToggle.hidden = !archived.length;
  pjel.archivedToggle.textContent = (pjArchivedOpen ? "▾ " : "▸ ") + L("proj.archivedGroup", { n: archived.length });
  pjel.archivedList.hidden = !pjArchivedOpen;
  pjel.sideEmpty.hidden = active.length + archived.length > 0;
  pjel.sideEmpty.textContent = L("proj.empty");
}

// A project's badge: its first letter on a colour picked from its id, so it keeps the same colour everywhere.
const PJ_COLORS = ["#c2410c", "#1d4ed8", "#047857", "#7c3aed", "#be123c", "#0e7490", "#a16207", "#4338ca"];
function pjBadge(p, className) {
  const b = document.createElement("span");
  b.className = className || "pj-badge";
  let h = 0;
  for (const ch of String(p.id)) h = (h * 31 + ch.charCodeAt(0)) >>> 0;
  b.style.background = projArchived(p) ? "var(--muted-2)" : PJ_COLORS[h % PJ_COLORS.length];
  const first = [...(p.name || "?").trim()][0] || "?";
  b.textContent = first.toUpperCase();
  b.setAttribute("aria-hidden", "true");
  return b;
}

function pjSideItem(p) {
  const li = document.createElement("li");
  const open = pjCurrent && pjCurrent.id === p.id;
  li.className = "pj-item" + (open ? " is-open" : "") + (projArchived(p) ? " is-archived" : "");
  const row = document.createElement("button");
  row.type = "button";
  row.className = "pj-item__row";
  const icon = pjBadge(p);
  const name = document.createElement("span");
  name.className = "pj-item__name";
  name.textContent = p.name;
  row.title = p.name;
  row.append(icon, name);
  const waiting = open ? pjTasks.filter(pjNeedsYou).length : 0;
  if (waiting) {
    const b = document.createElement("span");
    b.className = "pj-count";
    b.textContent = waiting;
    row.appendChild(b);
  }
  row.addEventListener("click", () => openProject(p));
  li.appendChild(row);
  return li;
}

pjel.archivedToggle.addEventListener("click", () => { pjArchivedOpen = !pjArchivedOpen; renderProjectSide(); });

function pjSortTasks(list) {
  const rank = s => { const i = PJ_TASK_ORDER.indexOf(s); return i < 0 ? 99 : i; };
  return [...list].sort((a, b) => rank(a.status) - rank(b.status)
    || String(b.updatedAt || b.createdAt || "").localeCompare(String(a.updatedAt || a.createdAt || "")));
}

function openTaskFromProject(t) {
  setView("tasks");
  openTask(t.id);
}

// ---------- one project: the header, the conversation and the panel ----------

function showNoProject() {
  if (currentView === "projects") setDetailHash("projects", null);
  pjCurrent = null;
  pjTasks = [];
  renderProjectSide();
  pjel.headName.textContent = L("proj.title");
  pjel.headDot.hidden = true;
  pjel.headState.hidden = true;
  pjel.headWithWrap.hidden = true;
  pjel.headFaces.replaceChildren();
  pjel.settingsBtn.hidden = true;
  pjEmptyChat(L("proj.emptyIntro"), L("proj.new"), () => openProjectModal(null));
  pjel.panelBody.replaceChildren(pjNote(L("proj.panelNone")));
  pjPaintTabCounts({});
}

/** Opens one the caller only knows by id (a refresh): the list is already loaded, or read again once. */
async function openProjectById(id) {
  let p = projectList.find(x => x.id === id);
  if (!p) {
    await refreshProjects();
    p = projectList.find(x => x.id === id);
  }
  if (p) openProject(p);
}

async function openProject(p) {
  if (currentView === "projects") setDetailHash("projects", p.id); // the project on screen survives a refresh
  const switching = !pjCurrent || pjCurrent.id !== p.id;
  pjCurrent = p;
  try { localStorage.setItem(PJ_LAST_KEY(), p.id); } catch (e) { /* no storage */ }
  if (switching) pjTasks = [];
  if (switching) {
    rqClose();
    if (pjPanelTab === "requirements") renderProjectPanel();
  }
  renderProjectHead(p);
  renderProjectSide();
  const chatReady = pjBindChat(p); // its conversation, once loaded (undefined: no chat here)
  const page = await api.projectTasks(p.id).catch(() => null);
  await chatReady;
  if (!pjCurrent || pjCurrent.id !== p.id) return;
  const all = (page && page.items) || [];
  pjTasks = all.filter(t => t.source !== "automation"); // an automation's tasks are in its runs, not in the project's work
  pjAutoTaskIds = new Set(all.filter(t => t.source === "automation").map(t => t.id));
  renderProjectSide();
  renderProjectPanel();
  if (projOpen && projOpen.id === p.id && !pjel.settings.hidden) renderProjectSettings(p);
}

function renderProjectHead(p) {
  const archived = projArchived(p);
  pjel.headDot.replaceWith(pjel.headDot = pjBadge(p, "pj-badge pj-badge--head"));
  pjel.headDot.id = "pjHeadDot";
  pjel.headName.textContent = p.name;
  pjel.headState.hidden = false;
  pjel.headState.textContent = L(archived ? "proj.archived" : "proj.active");
  pjel.headState.classList.toggle("is-archived", archived);
  pjel.settingsBtn.hidden = false;
  pjel.headFaces.replaceChildren(...(p.members || []).slice(0, 5).map(m => {
    const f = document.createElement("span");
    f.className = "pj-face" + (m.owner ? " is-owner" : "");
    f.textContent = (m.displayName || "?").trim().slice(0, 1).toUpperCase();
    f.title = m.displayName + (m.owner ? " · " + L("proj.ownerTag") : "");
    return f;
  }));
  if ((p.members || []).length > 5) {
    const more = document.createElement("span");
    more.className = "pj-face pj-face--more";
    more.textContent = "+" + (p.members.length - 5);
    pjel.headFaces.appendChild(more);
  }
}

/** The project's agent the user talks to: its lead, the one agent a project has. */
function pjAgents(p) {
  return agents.filter(a => a.id === p.leadAgentId);
}

function pjDefaultAgent(p, list) {
  let picked = null;
  try { picked = localStorage.getItem(PJ_AGENT_KEY(p.id)); } catch (e) { /* no storage */ }
  return list.find(a => a.id === picked) || list.find(a => /协调|coordinator/i.test(a.name)) || list[0] || null;
}

function pjBindChat(p) {
  if (currentView !== "projects") return;
  const list = pjAgents(p);
  const agent = pjDefaultAgent(p, list);
  pjel.headAgent.replaceChildren(...list.map(a => new Option((a.avatar || "🙂") + " " + a.name, a.id)));
  pjel.headWithWrap.hidden = list.length < 2;
  if (!agent) {
    pjEmptyChat(L(projArchived(p) ? "proj.archivedNoChat" : "proj.noCoordinator"), null, null);
    return;
  }
  pjel.headAgent.value = agent.id;
  el.composer.hidden = false;
  return selectAgent(agent).then(() => {
    if (!agent.sessionId && activeAgentId === agent.id) {
      el.messages.replaceChildren(pjNote(L("proj.chatStart", { name: agent.name })));
      el.messages.firstChild.className = "empty-state pj-empty";
    }
  });
}

pjel.headAgent.addEventListener("change", () => {
  if (!pjCurrent) return;
  const a = agents.find(x => x.id === pjel.headAgent.value);
  if (!a) return;
  try { localStorage.setItem(PJ_AGENT_KEY(pjCurrent.id), a.id); } catch (e) { /* no storage */ }
  selectAgent(a);
});

/** No one to talk to yet: an explanation in the conversation and, when it can be done, the one button that fixes it. */
function pjEmptyChat(text, actionLabel, action) {
  activeAgentId = null;
  activeAgent = null;
  el.composer.hidden = true;
  const box = document.createElement("div");
  box.className = "empty-state pj-empty";
  const t = document.createElement("p");
  t.textContent = text;
  box.appendChild(t);
  if (actionLabel) {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "btn btn--primary";
    b.textContent = actionLabel;
    b.addEventListener("click", action);
    box.appendChild(b);
  }
  el.messages.replaceChildren(box);
}

// ---------- the panel on the right ----------

pjel.panelTabs.addEventListener("click", e => {
  const t = e.target.closest(".pj-tab");
  if (t) showPanelTab(t.dataset.pjtab);
});

function showPanelTab(tab) {
  if (pjPanelTab === "requirements" && tab !== pjPanelTab) rqClose();
  pjPanelTab = tab;
  remember("superagent.projects.tab", pjPanelTab);
  pjel.panelTabs.querySelectorAll(".pj-tab").forEach(x => x.classList.toggle("is-active", x.dataset.pjtab === tab));
  renderProjectPanel();
}

function pjPaintTabCounts(counts) {
  pjel.panelTabs.querySelectorAll(".pj-tab").forEach(t => {
    const n = counts[t.dataset.pjtab];
    const b = t.querySelector("b");
    b.textContent = n || "";
    b.classList.toggle("is-alert", t.dataset.pjtab === "tasks" && !!counts.waiting);
  });
}

function pjNote(text) {
  const p = document.createElement("p");
  p.className = "pj-note";
  p.textContent = text;
  return p;
}

async function renderProjectPanel() {
  const p = pjCurrent;
  if (!p) return;
  pjPaintTabCounts({ tasks: pjTasks.filter(pjNeedsYou).length || pjTasks.length, waiting: pjTasks.filter(pjNeedsYou).length,
    materials: p.fileCount });
  pjel.panelTabs.querySelectorAll(".pj-tab").forEach(x => x.classList.toggle("is-active", x.dataset.pjtab === pjPanelTab));
  if (pjPanelTab === "tasks") renderPanelTasks(p);
  else if (pjPanelTab === "requirements") rqMount(pjel.panelBody, p.id);
  else if (pjPanelTab === "outputs") await renderPanelOutputs(p);
  else if (pjPanelTab === "materials") await renderPanelMaterials(p);
  else await renderPanelAutomations(p);
}

let pjTaskFilter = "";
const pjFoldedGroups = new Set(["stopped", "done"]);

function renderPanelTasks(p) {
  const body = pjel.panelBody;
  const waiting = pjTasks.filter(pjNeedsYou).length;
  const running = pjTasks.filter(t => t.status === "running").length;
  const summary = document.createElement("div");
  summary.className = "pj-summary";
  const h = document.createElement("h3");
  h.textContent = waiting ? L("proj.waitingOnYou", { n: waiting }) : L(pjTasks.length ? "proj.nothingWaiting" : "proj.noTasksYet");
  const sub = document.createElement("p");
  sub.textContent = L("proj.taskSummary", { running, total: pjTasks.length });
  summary.append(h, sub);

  const tools = document.createElement("div");
  tools.className = "pj-tools";
  const filter = document.createElement("input");
  filter.type = "search";
  filter.className = "pj-search";
  filter.placeholder = L("proj.filterTasks");
  filter.value = pjTaskFilter;
  const add = document.createElement("button");
  add.type = "button";
  add.className = "btn btn--sm";
  add.textContent = L("proj.newTask");
  add.disabled = projArchived(p) || !activeAgentId;
  add.title = activeAgentId ? "" : L("proj.newTaskNeedsAgent");
  add.addEventListener("click", () => {
    el.input.value = L("proj.newTaskPrefill");
    el.input.focus();
    el.input.setSelectionRange(el.input.value.length, el.input.value.length);
    el.input.dispatchEvent(new Event("input"));
  });
  tools.append(filter, add);

  const groups = document.createElement("div");
  groups.className = "pj-groups";
  const paint = () => {
    const q = pjTaskFilter.trim().toLowerCase();
    const shown = pjTasks.filter(t => !q || (t.title || "").toLowerCase().includes(q) || (t.agentName || "").toLowerCase().includes(q));
    groups.replaceChildren();
    PJ_TASK_ORDER.forEach(status => {
      const items = pjSortTasks(shown.filter(t => t.status === status));
      if (!items.length) return;
      groups.appendChild(pjTaskGroup(status, items));
    });
    if (!groups.children.length) groups.appendChild(pjNote(L(q ? "sk.noMatch" : "proj.noTasksHint")));
  };
  filter.addEventListener("input", () => { pjTaskFilter = filter.value; paint(); });
  paint();
  body.replaceChildren(summary, tools, groups);
}

function pjTaskGroup(status, items) {
  const box = document.createElement("section");
  box.className = "pj-group";
  const head = document.createElement("button");
  head.type = "button";
  head.className = "pj-group__head";
  const folded = pjFoldedGroups.has(status) && items.length > 0;
  head.innerHTML = '<span class="pj-group__caret"></span><span class="pj-group__label"></span><span class="pj-group__n"></span>';
  head.querySelector(".pj-group__caret").textContent = folded ? "▸" : "▾";
  head.querySelector(".pj-group__label").textContent = L("proj.group_" + status);
  head.querySelector(".pj-group__n").textContent = items.length;
  head.addEventListener("click", () => {
    if (pjFoldedGroups.has(status)) pjFoldedGroups.delete(status); else pjFoldedGroups.add(status);
    renderProjectPanel();
  });
  box.appendChild(head);
  if (!folded) {
    const ul = document.createElement("ul");
    ul.className = "pj-tasks";
    items.forEach(t => ul.appendChild(pjTaskRow(t)));
    box.appendChild(ul);
  }
  return box;
}

function pjTaskRow(t) {
  const li = document.createElement("li");
  const b = document.createElement("button");
  b.type = "button";
  b.className = "pj-task";
  const dot = document.createElement("span");
  dot.className = "pj-sdot is-" + t.status;
  const main = document.createElement("span");
  main.className = "pj-task__main";
  const title = document.createElement("span");
  title.className = "pj-task__title";
  title.textContent = t.title;
  const sub = document.createElement("span");
  sub.className = "pj-task__sub";
  const st = document.createElement("span");
  st.className = "pj-task__status is-" + t.status;
  st.textContent = TASK_STATUS_LABEL[t.status] || t.status;
  const rest = [t.agentName, t.status === "error" && t.error ? t.error : null,
    t.subtasks ? L("proj.subtaskProgress", { done: t.subtasksFinished, n: t.subtasks }) : null].filter(Boolean).join(" · ");
  sub.append(st, document.createTextNode(rest ? " · " + rest : ""));
  main.append(title, sub);
  const when = document.createElement("span");
  when.className = "pj-task__when";
  when.textContent = pjAgo(t.updatedAt || t.createdAt);
  b.append(dot, main, when);
  b.title = t.title;
  b.addEventListener("click", () => openTaskFromProject(t));
  li.appendChild(b);
  return li;
}

function pjAgo(iso) {
  if (!iso) return "";
  const s = Math.max(0, (Date.now() - new Date(iso).getTime()) / 1000);
  if (s < 60) return L("proj.agoNow");
  if (s < 3600) return L("proj.agoMin", { n: Math.floor(s / 60) });
  if (s < 86400) return L("proj.agoHour", { n: Math.floor(s / 3600) });
  if (s < 86400 * 30) return L("proj.agoDay", { n: Math.floor(s / 86400) });
  return formatDateTime(iso).slice(0, 10);
}

function pjFileRow(f, extra) {
  const li = document.createElement("li");
  const b = document.createElement("button");
  b.type = "button";
  b.className = "pj-file";
  const icon = document.createElement("span");
  icon.className = "pj-file__icon";
  icon.textContent = fileIcon(f);
  const main = document.createElement("span");
  main.className = "pj-task__main";
  const name = document.createElement("span");
  name.className = "pj-task__title";
  name.textContent = f.name;
  const sub = document.createElement("span");
  sub.className = "pj-task__sub";
  sub.textContent = [extra, f.taskTitle, f.agentName || f.ownerName].filter(Boolean).join(" · ");
  main.append(name, sub);
  const when = document.createElement("span");
  when.className = "pj-task__when";
  when.textContent = pjAgo(f.updatedAt);
  b.append(icon, main, when);
  b.addEventListener("click", () => openFile(f));
  li.appendChild(b);
  return li;
}

async function renderPanelOutputs(p) {
  const files = await api.projectFiles(p.id).catch(() => []);
  if (pjCurrent !== p || pjPanelTab !== "outputs") return;
  const made = (files || []).filter(f => f.taskId || f.agentId)
    .sort((a, b) => String(b.updatedAt).localeCompare(String(a.updatedAt)));
  const head = document.createElement("p");
  head.className = "pj-hint";
  head.textContent = L("proj.outputsHint");
  const ul = document.createElement("ul");
  ul.className = "pj-files";
  made.forEach(f => ul.appendChild(pjFileRow(f, "")));
  pjel.panelBody.replaceChildren(head, made.length ? ul : pjNote(L("proj.noOutputs")));
}

async function renderPanelMaterials(p) {
  const [files, trees, repos] = await Promise.all([
    api.projectFiles(p.id).catch(() => []),
    api.pfList().catch(() => []),
    api.projectRepos(p.id).catch(() => []),
  ]);
  if (pjCurrent !== p || pjPanelTab !== "materials") return;
  const tree = (trees || []).find(t => t.projectId === p.id);
  const folderOf = f => {
    const at = tree ? tree.placements[f.id] : undefined;
    return at ? ((tree.folders.find(x => x.id === at) || {}).path || "") : "";
  };
  const bar = document.createElement("div");
  bar.className = "pj-tools";
  const hint = document.createElement("span");
  hint.className = "pj-hint";
  hint.textContent = L("proj.materialsHint");
  const manage = document.createElement("button");
  manage.type = "button";
  manage.className = "btn btn--sm";
  manage.textContent = L("proj.manageFiles");
  manage.addEventListener("click", () => openProjectInFiles(p.id));
  bar.append(hint, manage);

  const out = [bar];
  const byFolder = new Map();
  (files || []).forEach(f => {
    const k = folderOf(f);
    if (!byFolder.has(k)) byFolder.set(k, []);
    byFolder.get(k).push(f);
  });
  [...byFolder.keys()].sort().forEach(k => {
    const sec = document.createElement("section");
    sec.className = "pj-group";
    const h = document.createElement("div");
    h.className = "pj-group__head pj-group__head--static";
    h.textContent = "📁 " + (k || L("proj.rootFolder"));
    const ul = document.createElement("ul");
    ul.className = "pj-files";
    byFolder.get(k).sort((a, b) => a.name.localeCompare(b.name)).forEach(f => ul.appendChild(pjFileRow(f, "")));
    sec.append(h, ul);
    out.push(sec);
  });
  if (!(files || []).length) out.push(pjNote(L("proj.noFiles")));

  const rh = document.createElement("div");
  rh.className = "pj-subhead";
  rh.textContent = L("proj.tabRepos");
  out.push(rh);
  if ((repos || []).length) {
    const ul = document.createElement("ul");
    ul.className = "pj-files";
    repos.forEach(r => {
      const li = document.createElement("li");
      const row = document.createElement("div");
      row.className = "pj-file pj-file--static";
      row.innerHTML = '<span class="pj-file__icon">⑂</span><span class="pj-task__main"><span class="pj-task__title"></span><span class="pj-task__sub"></span></span>';
      row.querySelector(".pj-task__title").textContent = r.name;
      row.querySelector(".pj-task__sub").textContent = [r.location, r.defaultBranch, r.purpose].filter(Boolean).join(" · ");
      li.appendChild(row);
      ul.appendChild(li);
    });
    out.push(ul);
  } else {
    out.push(pjNote(L("proj.noReposShort")));
  }
  pjel.panelBody.replaceChildren(...out);
}

// Automations don't belong to a project yet; the ones whose last run made a task here are shown.
async function renderPanelAutomations(p) {
  let list = [];
  try { list = ((await api.listAutomations()) || {}).data || []; } catch (e) { list = []; }
  if (pjCurrent !== p || pjPanelTab !== "automations") return;
  const mine = list.filter(a => a.lastTaskId && pjAutoTaskIds.has(a.lastTaskId));
  const hint = document.createElement("p");
  hint.className = "pj-hint";
  hint.textContent = L("proj.automationsHint");
  const ul = document.createElement("ul");
  ul.className = "pj-files";
  mine.forEach(a => {
    const li = document.createElement("li");
    const b = document.createElement("button");
    b.type = "button";
    b.className = "pj-file";
    b.innerHTML = '<span class="pj-file__icon">⏱</span><span class="pj-task__main"><span class="pj-task__title"></span><span class="pj-task__sub"></span></span>';
    b.querySelector(".pj-task__title").textContent = a.name;
    b.querySelector(".pj-task__sub").textContent = [a.cron || a.type, a.enabled ? "" : L("proj.paused")].filter(Boolean).join(" · ");
    b.addEventListener("click", () => setView("automation"));
    li.appendChild(b);
    ul.appendChild(li);
  });
  pjel.panelBody.replaceChildren(hint, mine.length ? ul : pjNote(L("proj.noAutomations")));
  pjPaintTabCounts({ tasks: pjTasks.filter(pjNeedsYou).length || pjTasks.length, waiting: pjTasks.filter(pjNeedsYou).length,
    materials: p.fileCount, automations: mine.length });
}

// ---------- settings (who and which agents, repositories, brief and memory) ----------

pjel.settingsBtn.addEventListener("click", () => { if (pjCurrent) { projTab = "agents"; renderProjectSettings(pjCurrent); pjel.settings.hidden = false; } });
pjel.settings.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { pjel.settings.hidden = true; }));

function renderProjectSettings(p) {
  projOpen = p;
  pjel.name.textContent = p.name;
  const archived = p.status === "archived";
  pjel.state.textContent = L(archived ? "proj.archived" : "proj.active");
  pjel.state.classList.toggle("is-archived", archived);
  pjel.desc.textContent = p.description || "";
  pjel.desc.hidden = !p.description;
  pjel.editBtn.hidden = !p.mine;
  pjel.inviteBtn.hidden = !p.mine || archived;
  pjel.archiveBtn.hidden = !p.mine || !archived; // archiving is in the edit dialog; reopening is right here
  const counts = { agents: p.leadAgentId ? 1 : 0, members: (p.members || []).length };
  pjel.detailTabs.querySelectorAll(".model-tab").forEach(t => {
    t.classList.toggle("is-active", t.dataset.tab === projTab);
    t.querySelector("b").textContent = counts[t.dataset.tab] || "";
  });
  renderProjectTab();
}

pjel.detailTabs.addEventListener("click", e => {
  const t = e.target.closest(".model-tab");
  if (!t || !projOpen) return;
  projTab = t.dataset.tab;
  pjel.detailTabs.querySelectorAll(".model-tab").forEach(x => x.classList.toggle("is-active", x === t));
  renderProjectTab();
});

async function renderProjectTab() {
  const p = projOpen;
  pjel.rows.replaceChildren();
  pjel.rowsEmpty.hidden = true;
  pjel.tabBar.replaceChildren();
  pjel.tabBar.hidden = true;
  pjel.brief.replaceChildren();
  pjel.brief.hidden = true;
  pjel.rowsHead.hidden = true;
  let rows = [];
  if (projTab === "agents") {
    const all = await api.listAgents().then(r => (r && r.data) || []).catch(() => []);
    rows = all.filter(a => a.id === p.leadAgentId).map(projectAgentRow);
    pjel.rowsEmpty.textContent = L("proj.noAgents");
  } else if (projTab === "repos") {
    const repos = await api.projectRepos(p.id).catch(e => { showToast(e.message, true); return []; });
    if (p.mine && !projArchived(p)) projTabButtons([[L("proj.addRepo"), () => editProjectRepo(null)]]);
    rows = (repos || []).map(projectRepoRow);
    pjel.rowsEmpty.textContent = L("proj.noRepos");
  } else if (projTab === "context") {
    const [brief, memory] = await Promise.all([
      api.projectBrief(p.id).catch(e => { showToast(e.message, true); return null; }),
      api.projectMemory(p.id).catch(e => { showToast(e.message, true); return []; }),
    ]);
    if (projOpen !== p) return;
    renderProjectBrief(p, brief || {});
    const pcBox = document.createElement("div");
    pcBox.className = "proxy-confirm";
    pjel.brief.append(pcBox);
    if (p.mine !== false) renderProxyConfirmPanel(pcBox, p.id);
    pjel.rowsHead.textContent = L("proj.memoryTitle");
    pjel.rowsHead.hidden = false;
    if (!projArchived(p)) projTabButtons([[L("proj.addMemory"), () => editProjectMemory(null)]]);
    rows = (memory || []).map(projectMemoryRow);
    pjel.rowsEmpty.textContent = L("proj.noMemory");
  } else if (projTab === "reqsource") {
    await renderProjectRequirementSource(p);
    return;
  } else {
    rows = (p.members || []).map(projectMemberRow);
  }
  if (projOpen !== p) return; // switched away while loading
  pjel.rows.replaceChildren(...rows);
  pjel.rowsEmpty.hidden = rows.length > 0;
}

/** Which of the external tool's projects this one corresponds to; only the project's owner can change it. */
async function renderProjectRequirementSource(p) {
  const board = await api.rqBoard(p.id).catch(e => { showToast(e.message, true); return null; });
  if (projOpen !== p) return;
  pjel.brief.hidden = false;
  const box = document.createElement("div");
  box.className = "rqsrc-project";
  const title = document.createElement("h4");
  title.className = "proj-subhead";
  title.textContent = L("rqsrc.projectTitle");
  box.appendChild(title);
  if (!board || board.sourceState === "builtin") {
    const note = document.createElement("p");
    note.className = "field-hint";
    note.textContent = L("rqsrc.projectBuiltin");
    box.appendChild(note);
    pjel.brief.replaceChildren(box);
    return;
  }
  const state = document.createElement("p");
  state.className = "field-hint";
  state.textContent = board.sourceState === "unbound" ? L("rqsrc.projectUnbound") : L("rqsrc.projectBound");
  box.appendChild(state);

  let binding = null;
  let options = [];
  let authNote = null;
  try { binding = await api.projectRequirementSource(p.id); } catch (e) { /* say it below */ }
  try { options = await api.projectExternalProjects(p.id) || []; } catch (e) { authNote = e.message; }
  if (projOpen !== p) return;

  const current = binding && binding.externalProject;
  if (!p.mine || projArchived(p)) {
    const now = document.createElement("p");
    now.textContent = (binding && (binding.externalProjectLabel || binding.externalProject)) || L("rqsrc.projectNone");
    box.appendChild(now);
    pjel.brief.replaceChildren(box);
    return;
  }

  let pick = null;
  if (options.length) {
    const field = document.createElement("label");
    field.className = "field";
    const caption = document.createElement("span");
    caption.textContent = L("rqsrc.projectPick");
    pick = document.createElement("select");
    pick.appendChild(new Option(L("rqsrc.projectNone"), ""));
    options.forEach(o => pick.appendChild(new Option(o.name || o.key, o.key)));
    if (current && !options.some(o => o.key === current)) pick.appendChild(new Option(current, current));
    pick.value = current || "";
    field.append(caption, pick);
    box.appendChild(field);
  } else {
    if (authNote) {
      const note = document.createElement("p");
      note.className = "field-hint is-warn";
      note.textContent = authNote;
      box.appendChild(note);
    }
    for (const [key, value] of [["rqsrc.projectKey", current], ["rqsrc.projectLabel", binding && binding.externalProjectLabel]]) {
      const field = document.createElement("label");
      field.className = "field";
      const caption = document.createElement("span");
      caption.textContent = L(key);
      const input = document.createElement("input");
      input.type = "text";
      input.value = value || "";
      input.dataset.rqsrc = key;
      field.append(caption, input);
      box.appendChild(field);
    }
  }
  const save = document.createElement("button");
  save.type = "button";
  save.className = "btn btn--primary btn--sm";
  save.textContent = L("common.save");
  save.addEventListener("click", async () => {
    save.disabled = true;
    try {
      let externalProject;
      let externalProjectLabel = null;
      if (pick) {
        externalProject = pick.value || null;
        externalProjectLabel = pick.selectedOptions[0] && pick.value ? pick.selectedOptions[0].textContent : null;
      } else {
        externalProject = (box.querySelector('[data-rqsrc="rqsrc.projectKey"]') || {}).value || null;
        externalProjectLabel = (box.querySelector('[data-rqsrc="rqsrc.projectLabel"]') || {}).value || null;
      }
      await api.setProjectRequirementSource(p.id, { externalProject, externalProjectLabel });
      showToast(L("rqsrc.projectSaved"), false);
      renderProjectTab();
    } catch (e) {
      showToast(e.message, true);
      save.disabled = false;
    }
  });
  box.appendChild(save);
  pjel.brief.replaceChildren(box);
}

/** A table row: a main cell (title + small line), a meta cell, and actions. */
function projRow(title, sub, meta, actions, onOpen) {
  const tr = document.createElement("tr");
  const main = document.createElement("td");
  const t = document.createElement("div");
  t.className = "proj-row__title";
  t.append(...(Array.isArray(title) ? title : [title]));
  main.appendChild(t);
  if (sub) {
    const s = document.createElement("div");
    s.className = "proj-row__sub";
    s.textContent = sub;
    main.appendChild(s);
  }
  const m = document.createElement("td");
  m.className = "proj-row__meta";
  m.append(...(Array.isArray(meta) ? meta : [meta || ""]));
  const act = document.createElement("td");
  act.className = "ctable__actions-col proj-row__actions";
  (actions || []).forEach(([label, fn, cls]) => {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "link-btn" + (cls ? " " + cls : "");
    b.textContent = label;
    b.addEventListener("click", e => { e.stopPropagation(); fn(); });
    act.appendChild(b);
  });
  tr.append(main, m, act);
  if (onOpen) {
    tr.classList.add("is-link");
    tr.addEventListener("click", onOpen);
  }
  return tr;
}

function projectAgentRow(a) {
  const mineAgent = isOwner(a);
  const actions = [[L("proj.openChat"), () => openAgentFromProject(a)]];
  return projRow([(a.avatar || "🙂") + " " + a.name], a.persona ? a.persona.split("\n")[0] : "",
    mineAgent ? L("proj.yourAgent") : L("proj.ownedBy", { name: agentOwnerName(a) }), actions,
    () => openAgentFromProject(a));
}

const agentOwnerName = a => ((a.members || []).find(m => m.username === a.owner) || {}).displayName || personName(a.owner);

async function openAgentFromProject(a) {
  pjel.settings.hidden = true;
  await loadAgents();
  const fresh = agents.find(x => x.id === a.id);
  if (!fresh || !pjCurrent) return;
  try { localStorage.setItem(PJ_AGENT_KEY(pjCurrent.id), fresh.id); } catch (e) { /* no storage */ }
  pjBindChat(pjCurrent);
}

function projectTaskRow(t) {
  return projRow(t.title, [t.agentName, personName(t.createdBy)].filter(Boolean).join(" · "),
    [statusBadge(t.status)], [], () => { setView("tasks"); openTask(t.id); });
}

function projectFileRow(f, tree) {
  const at = tree ? tree.placements[f.id] : undefined;
  const folder = at ? (tree.folders.find(x => x.id === at) || {}).path : "";
  const actions = tree && tree.writable && at !== undefined
    ? [[L("proj.takeOut"), () => takeFileOutOfProject(f), "link-btn--muted"]] : [];
  return projRow(fileIcon(f) + " " + f.name, [folder ? "📁 " + folder : L("proj.rootFolder"), f.agentName, f.ownerName]
    .filter(Boolean).join(" · "), formatDateTime(f.updatedAt), actions, () => openFile(f));
}

async function takeFileOutOfProject(f) {
  try { await api.pfUnmount(f.id, projOpen.id); } catch (e) { showToast(e.message, true); return; }
  showToast(L("ff.unmounted", { name: projOpen.name }));
  await reloadOpenProject();
}

function openProjectInFiles(projectId) {
  setView("files");
  ffChosen = FF_PROJECT + projectId;
  loadFiles();
}

/** Buttons above the table for what the current tab can add. */
function projTabButtons(buttons) {
  pjel.tabBar.replaceChildren(...buttons.map(([label, fn]) => {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "btn btn--sm";
    b.textContent = label;
    b.addEventListener("click", fn);
    return b;
  }));
  pjel.tabBar.hidden = !buttons.length;
}

// ---------- repositories ----------

function projectRepoRow(r) {
  const open = !projArchived(projOpen);
  const actions = [
    // Any member: where they keep it on their own computer, for coding tasks run there.
    ...(open ? [[L("proj.myPathSet"), () => editMyRepoPath(r)]] : []),
    ...(projOpen.mine && open ? [
      [L("common.edit"), () => editProjectRepo(r)],
      [L("common.delete"), () => deleteProjectRepo(r), "link-btn--danger"],
    ] : []),
  ];
  const meta = [r.defaultBranch || L("proj.repoDefaultBranch"), L(r.delivery === "pr" ? "proj.deliveryPr" : "proj.deliveryMerge"),
    r.myPath ? L("proj.myPath", { path: r.myPath }) : null, projUpdatedBy(r)].filter(Boolean).join(" · ");
  return projRow(r.name, [r.location, r.purpose].filter(Boolean).join(" — "), meta, actions);
}

// Who last changed a brief or repository: an agent acting for someone, or the person themselves.
function projUpdatedBy(x) {
  if (!x || !x.updatedAt) return "";
  const when = formatDateTime(x.updatedAt);
  if (x.agentId) return L("proj.updatedByAgent", { agent: x.agentName || x.agentId, name: x.updatedByName || "", when });
  return x.updatedBy ? L("proj.updatedByPerson", { name: x.updatedByName || x.updatedBy, when }) : "";
}

function editProjectRepo(r) {
  openProjectFields(L(r ? "proj.editRepo" : "proj.addRepoTitle"), [
    { key: "name", label: L("proj.repoName"), value: r && r.name, required: true, max: 80 },
    { key: "location", label: L("proj.repoLocation"), value: r && r.location, required: true, ph: L("proj.repoLocationPh") },
    { key: "defaultBranch", label: L("proj.repoBranch"), value: r && r.defaultBranch, ph: "main" },
    { key: "delivery", label: L("proj.repoDelivery"), value: (r && r.delivery) || "merge",
      options: [["merge", L("proj.deliveryMerge")], ["pr", L("proj.deliveryPr")]] },
    { key: "purpose", label: L("proj.repoPurpose"), value: r && r.purpose, area: true, ph: L("proj.repoPurposePh") },
  ], body => api.saveProjectRepo(projOpen.id, r && r.id, body));
}

function editMyRepoPath(r) {
  openProjectFields(L("proj.myPathTitle", { name: r.name }), [
    { key: "path", label: L("proj.myPathLabel"), value: r.myPath, ph: L("proj.myPathPh") },
  ], body => api.setMyRepoPath(projOpen.id, r.id, body.path || ""));
}

async function deleteProjectRepo(r) {
  if (!window.confirm(L("proj.deleteRepoConfirm", { name: r.name }))) return;
  try { await api.deleteProjectRepo(projOpen.id, r.id); } catch (e) { showToast(e.message, true); return; }
  renderProjectTab();
}

// ---------- brief and memory ----------

const PROJ_BRIEF_FIELDS = ["goal", "background", "norms", "glossary"];

function renderProjectBrief(p, brief) {
  const editable = p.mine && !projArchived(p);
  const head = document.createElement("h4");
  head.className = "proj-subhead";
  head.textContent = L("proj.briefTitle");
  const hint = document.createElement("p");
  hint.className = "field-hint";
  hint.textContent = L(editable ? "proj.briefHint" : "proj.briefReadOnly");
  pjel.brief.append(head, hint);
  const inputs = {};
  PROJ_BRIEF_FIELDS.forEach(k => {
    const label = document.createElement("label");
    label.className = "field";
    const span = document.createElement("span");
    span.textContent = L("proj.brief_" + k);
    const area = document.createElement("textarea");
    area.rows = 3;
    area.value = brief[k] || "";
    area.readOnly = !editable;
    area.placeholder = editable ? L("proj.brief_" + k + "Ph") : "";
    inputs[k] = area;
    label.append(span, area);
    pjel.brief.appendChild(label);
  });
  if (editable) {
    const save = document.createElement("button");
    save.type = "button";
    save.className = "btn btn--primary btn--sm";
    save.textContent = L("common.save");
    save.addEventListener("click", async () => {
      const body = {};
      PROJ_BRIEF_FIELDS.forEach(k => { body[k] = inputs[k].value.trim(); });
      try { await api.saveProjectBrief(p.id, body); showToast(L("proj.briefSaved")); } catch (e) { showToast(e.message, true); }
    });
    pjel.brief.appendChild(save);
  }
  if (brief.updatedAt) {
    const meta = document.createElement("p");
    meta.className = "proj-meta";
    meta.textContent = projUpdatedBy(brief);
    pjel.brief.appendChild(meta);
  }
  pjel.brief.hidden = false;
}

function projectMemoryRow(m) {
  const source = m.agentId
    ? L("proj.memoryByAgent", { agent: m.agentName || m.agentId, name: m.createdByName || "" })
      + (m.taskId ? " · " + L("proj.memoryInTask") : m.sessionId ? " · " + L("proj.memoryInChat") : "")
    : L("proj.memoryByPerson", { name: m.createdByName || "" });
  const actions = projArchived(projOpen) ? [] : [
    [L("common.edit"), () => editProjectMemory(m)],
    [L("common.delete"), () => deleteProjectMemory(m), "link-btn--danger"],
  ];
  return projRow(m.title, m.content || "", [source + " · " + formatDateTime(m.updatedAt)], actions);
}

function editProjectMemory(m) {
  openProjectFields(L(m ? "proj.editMemory" : "proj.addMemoryTitle"), [
    { key: "title", label: L("proj.memoryTitleField"), value: m && m.title, required: true, max: 120 },
    { key: "content", label: L("proj.memoryContent"), value: m && m.content, area: true, ph: L("proj.memoryContentPh") },
  ], body => api.saveProjectMemory(projOpen.id, m && m.id, body));
}

async function deleteProjectMemory(m) {
  if (!window.confirm(L("proj.deleteMemoryConfirm", { name: m.title }))) return;
  try { await api.deleteProjectMemory(projOpen.id, m.id); } catch (e) { showToast(e.message, true); return; }
  renderProjectTab();
}

// ---------- the small form dialog ----------

let projFieldsSave = null;
let projFieldsInputs = {};

/** fields: [{ key, label, value, required, max, ph, area, options: [[value, label]] }]; save(body) returns a promise. */
function openProjectFields(title, fields, save) {
  pjel.fieldsTitle.textContent = title;
  pjel.fieldsError.hidden = true;
  projFieldsInputs = {};
  pjel.fieldsBody.replaceChildren(...fields.map(f => {
    const label = document.createElement("label");
    label.className = "field";
    const span = document.createElement("span");
    span.textContent = f.label;
    let input;
    if (f.options) {
      input = document.createElement("select");
      f.options.forEach(([v, t]) => input.appendChild(new Option(t, v)));
    } else {
      input = document.createElement(f.area ? "textarea" : "input");
      if (f.area) input.rows = 3; else input.type = "text";
      if (f.max) input.maxLength = f.max;
      if (f.ph) input.placeholder = f.ph;
    }
    input.value = f.value || (f.options ? f.options[0][0] : "");
    input.required = !!f.required;
    projFieldsInputs[f.key] = input;
    label.append(span, input);
    return label;
  }));
  projFieldsSave = save;
  pjel.fields.hidden = false;
  const first = Object.values(projFieldsInputs)[0];
  if (first) first.focus();
}
pjel.fields.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { pjel.fields.hidden = true; }));
pjel.fieldsForm.addEventListener("submit", async e => {
  e.preventDefault();
  const body = {};
  Object.entries(projFieldsInputs).forEach(([k, input]) => { body[k] = input.value.trim(); });
  try {
    await projFieldsSave(body);
    pjel.fields.hidden = true;
    renderProjectTab();
  } catch (err) {
    pjel.fieldsError.textContent = err.message;
    pjel.fieldsError.hidden = false;
  }
});

function projectMemberRow(m) {
  const actions = projOpen.mine && !m.owner && projOpen.status !== "archived"
    ? [[L("proj.removeMember"), () => removeProjectMember(m.username), "link-btn--danger"]] : [];
  return projRow(m.displayName, "", m.owner ? L("proj.ownerTag") : "", actions); // m.username is the user id
}

async function removeProjectMember(username) {
  try { await api.removeProjectMember(projOpen.id, username); } catch (e) { showToast(e.message, true); return; }
  await reloadOpenProject();
}

async function reloadOpenProject() {
  await Promise.all([refreshProjects(), loadAgents()]);
  const fresh = projectList.find(p => p.id === projOpen.id);
  if (fresh) { renderProjectSettings(fresh); openProject(fresh); } else { pjel.settings.hidden = true; loadProjects(); }
}

async function setProjectArchived(p, archiving) {
  if (archiving && !window.confirm(L("proj.archiveConfirm", { name: p.name }))) return false;
  try {
    await (archiving ? api.archiveProject(p.id) : api.reopenProject(p.id));
  } catch (e) { showToast(e.message, true); return false; }
  await Promise.all([refreshProjects(), loadAgents()]);
  const fresh = projectList.find(x => x.id === p.id);
  if (fresh) {
    if (projOpen && projOpen.id === p.id) renderProjectSettings(fresh);
    openProject(fresh);
  }
  return true;
}
pjel.archiveBtn.addEventListener("click", () => { if (projOpen) setProjectArchived(projOpen, false); });
pjel.inviteBtn.addEventListener("click", () => { if (projOpen) pickMembersForProject(); });
pjel.formArchive.addEventListener("click", async () => {
  const p = projEditing;
  if (!p) return;
  const archiving = p.status !== "archived";
  if (await setProjectArchived(p, archiving)) pjel.modal.hidden = true;
});

// ---------- create / edit ----------

function openProjectModal(p) {
  projEditing = p || null;
  pjel.modalTitle.textContent = L(p ? "proj.editTitle" : "proj.newTitle");
  pjel.formName.value = p ? p.name : "";
  pjel.formDesc.value = p ? (p.description || "") : "";
  pjel.formError.hidden = true;
  pjel.formArchive.hidden = !p || !p.mine;
  pjel.formArchive.textContent = L(p && p.status === "archived" ? "proj.reopen" : "proj.archiveProject");
  pjel.modal.hidden = false;
  pjel.formName.focus();
}
pjel.newBtn.addEventListener("click", () => openProjectModal(null));
pjel.editBtn.addEventListener("click", () => openProjectModal(projOpen));
pjel.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { pjel.modal.hidden = true; }));
pjel.form.addEventListener("submit", async e => {
  e.preventDefault();
  const body = { name: pjel.formName.value.trim(), description: pjel.formDesc.value.trim() };
  try {
    const saved = projEditing ? await api.updateProject(projEditing.id, body) : await api.createProject(body);
    pjel.modal.hidden = true;
    await refreshProjects();
    const fresh = projectList.find(p => p.id === saved.id) || saved;
    if (projEditing && projOpen && projOpen.id === fresh.id) renderProjectSettings(fresh);
    openProject(fresh);
  } catch (err) {
    pjel.formError.textContent = err.message;
    pjel.formError.hidden = false;
  }
});

// ---------- picking agents or people to add ----------

async function pickMembersForProject() {
  let people = [];
  try { people = (await api.directory()) || []; } catch (e) { showToast(e.message, true); return; }
  const already = new Set((projOpen.members || []).map(m => m.username));
  openProjectPick(L("proj.addMemberTitle", { name: projOpen.name }), L("proj.addMemberHint"),
    people.filter(p => !already.has(p.id)).map(p => ({ id: p.id, label: p.displayName, sub: p.username })), // members carry user ids
    L("co.noOneElse"), ids => api.addProjectMembers(projOpen.id, ids));
}

function openProjectPick(title, hint, items, emptyText, action) {
  projPickItems = items;
  projPickAction = action;
  projPicked.clear();
  pjel.pickTitle.textContent = title;
  pjel.pickHint.textContent = hint;
  pjel.pickSearch.value = "";
  pjel.pickError.hidden = true;
  pjel.pickList.dataset.empty = emptyText;
  renderProjectPick();
  pjel.pick.hidden = false;
  pjel.pickSearch.focus();
}

function renderProjectPick() {
  const q = pjel.pickSearch.value.trim().toLowerCase();
  const shown = projPickItems.filter(i => !q || i.label.toLowerCase().includes(q) || (i.sub || "").toLowerCase().includes(q));
  pjel.pickList.replaceChildren();
  if (!shown.length) {
    const p = document.createElement("p");
    p.className = "kb-empty";
    p.textContent = projPickItems.length ? L("sk.noMatch") : pjel.pickList.dataset.empty;
    pjel.pickList.appendChild(p);
    return;
  }
  shown.forEach(i => {
    const label = document.createElement("label");
    const cb = document.createElement("input");
    cb.type = "checkbox";
    cb.checked = projPicked.has(i.id);
    cb.addEventListener("change", () => { if (cb.checked) projPicked.add(i.id); else projPicked.delete(i.id); });
    const sub = document.createElement("span");
    sub.className = "invite-user";
    sub.textContent = i.sub || "";
    label.append(cb, document.createTextNode(i.label), sub);
    pjel.pickList.appendChild(label);
  });
}
pjel.pickSearch.addEventListener("input", renderProjectPick);
pjel.pick.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { pjel.pick.hidden = true; }));
pjel.pickForm.addEventListener("submit", async e => {
  e.preventDefault();
  if (!projPicked.size || !projPickAction) { pjel.pick.hidden = true; return; }
  try {
    await projPickAction([...projPicked]);
    pjel.pick.hidden = true;
    await reloadOpenProject();
  } catch (err) {
    pjel.pickError.textContent = err.message;
    pjel.pickError.hidden = false;
  }
});
