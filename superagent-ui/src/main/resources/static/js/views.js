// SuperAgent UI — Sidebar routing between views.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

// ---------- views (sidebar routing) ----------
const navItems = Array.from(document.querySelectorAll(".nav__item[data-view]"));
const chatPanes = Array.from(document.querySelectorAll('[data-pane="chat"]'));
const connectorsPane = document.querySelector('[data-pane="connectors"]');
const tasksPane = document.querySelector('[data-pane="tasks"]');
const usersPane = document.querySelector('[data-pane="users"]');
const modelsPane = document.querySelector('[data-pane="models"]');
const apiKeysPane = document.querySelector('[data-pane="api-keys"]');
const reqSourcePane = document.querySelector('[data-pane="req-source"]');
const settingsPane = document.querySelector('[data-pane="settings"]');
const loginConfigPane = document.querySelector('[data-pane="login-config"]');
const integrationsPane = document.querySelector('[data-pane="integrations"]');
const fileStoragePane = document.querySelector('[data-pane="file-storage"]');
const placeholderPane = document.querySelector('[data-pane="placeholder"]');
const automationPane = document.querySelector('[data-pane="automation"]');
const analyticsPane = document.querySelector('[data-pane="analytics"]');
const placeholderText = document.getElementById("placeholderText");
const placeholderLabels = {
  automation: "placeholder.automation",
};

// Declared before setView: setView can run during load (OAuth return) and calls stopModelPolling.
let modelPollTimer = null;
let modelDetailId = null;

// View state lives in the URL hash (#tasks, #connectors, …) so a refresh or
// back/forward restores the same view. Admin-only views fall back to the default
// for non-admins. See initialView().
const KNOWN_VIEWS = new Set(["todo", "chat", "files", "tasks", "messages", "projects", "skills", "automation", "requirements", "connectors", "models",
  "users", "settings", "login-config", "req-source", "integrations", "file-storage", "workers", "analytics", "usage",
  "company-usage", "computers", "model-prices", "api-keys", "proxy-confirm"]);
// The "Workspace" dropdown's pages, and the admin pages (shown with the admin sidebar).
const WORKSPACE_VIEWS = new Set(["files", "skills", "connectors"]);
const ADMIN_VIEWS = new Set(["settings", "login-config", "req-source", "integrations", "file-storage", "workers", "analytics",
  "company-usage", "models", "model-prices", "users", "api-keys"]);
const DEFAULT_VIEW = "todo"; // the to-do list is home: the first thing to look at each day
let isAdmin = false;

/** The hash as a page and, when a detail is open, its id: {@code #tasks/<id>}. */
function hashState() {
  const raw = (window.location.hash || "").replace(/^#/, "");
  const slash = raw.indexOf("/");
  if (slash < 0) return { view: raw, detail: null };
  try {
    return { view: raw.slice(0, slash), detail: decodeURIComponent(raw.slice(slash + 1)) || null };
  } catch (e) {
    return { view: raw.slice(0, slash), detail: raw.slice(slash + 1) || null };
  }
}

/** Writes {@code #view} or {@code #view/id}: what a refresh comes back to. */
function setDetailHash(view, id) {
  const next = id ? "#" + view + "/" + encodeURIComponent(id) : "#" + view;
  if (window.location.hash !== next) {
    history.replaceState(history.state, document.title, window.location.pathname + window.location.search + next);
  }
}

function initialView() {
  const { view } = hashState();
  if (!KNOWN_VIEWS.has(view)) return DEFAULT_VIEW;
  if (ADMIN_VIEWS.has(view) && !isAdmin) return DEFAULT_VIEW;
  return view;
}

/** The page shown now, and the one shown before it (a task opened from a chat goes back to that chat). */
let currentView = null;
let enteredTasksFrom = null;

function setView(view) {
  if (view === "proxy-confirm") { // now in personal settings; old links open it there
    openAccount(false, "proxy");
    view = currentView && currentView !== "proxy-confirm" ? currentView : "todo";
  }
  if (view === "messages") { // the message stream is a tab of the to-do page (old links still land on it)
    todoFilter = "messages";
    view = "todo";
  }
  const from = currentView;
  currentView = view;
  // A detail open under this very view survives a reload or a browser jump; but clicking the nav item for the page
  // you are already on means "back to its list", so only an entry from elsewhere honours it.
  const state = hashState();
  const pendingDetail = state.view === view && from !== view ? state.detail : null;
  if (state.view !== view) {
    setDetailHash(view, null);
  }
  navItems.forEach(a => a.classList.toggle("is-active", a.dataset.view === view));
  document.getElementById("myUsageLink").classList.toggle("is-active", view === "usage");
  document.getElementById("myComputersLink").classList.toggle("is-active", view === "computers");
  // Top menu: the dropdown and "Admin" light up for any of their pages; the dropdown also says which one.
  const inWorkspace = WORKSPACE_VIEWS.has(view);
  const inAdmin = ADMIN_VIEWS.has(view);
  document.getElementById("workspaceMenu").classList.toggle("is-active", inWorkspace);
  const wsItem = inWorkspace ? navItems.find(a => a.dataset.view === view) : null;
  document.getElementById("workspaceCurrent").textContent = wsItem ? " · " + wsItem.textContent.trim() : "";
  document.getElementById("adminTopNav").classList.toggle("is-active", inAdmin);
  document.getElementById("adminSide").hidden = !inAdmin;
  document.querySelector(".layout").classList.toggle("layout--admin", inAdmin);
  document.querySelector(".layout").classList.toggle("layout--admin-collapsed", inAdmin && adminSideCollapsed);
  if (inAdmin) renderNavGroups();
  closeWorkspaceMenu();
  const isChat = view === "chat";
  const isConnectors = view === "connectors";
  const isTasks = view === "tasks";
  const isUsers = view === "users";
  const isModels = view === "models";
  const isApiKeys = view === "api-keys";
  const isModelPrices = view === "model-prices";
  const isSettings = view === "settings";
  const isReqSource = view === "req-source";
  const isLoginConfig = view === "login-config";
  const isIntegrations = view === "integrations";
  const isFileStorage = view === "file-storage";
  const isWorkers = view === "workers";
  const isComputers = view === "computers";
  const isAutomation = view === "automation";
  const isRequirements = view === "requirements";
  const isSkills = view === "skills";
  const isProjects = view === "projects";
  const isAnalytics = view === "analytics";
  const isUsage = view === "usage" || view === "company-usage"; // one page: mine, or (admins) the company's
  const isTodo = view === "todo";
  const isFiles = view === "files";
  todoPane.hidden = !isTodo;
  filesPane.hidden = !isFiles;
  if (!flel.drawer.hidden) closeFile(); // a preview belongs to the page it was opened from
  chatPanes.forEach(p => { p.hidden = !isChat; });
  analyticsPane.hidden = !isAnalytics;
  document.querySelector('[data-pane="usage"]').hidden = !isUsage;
  automationPane.hidden = !isAutomation;
  document.querySelector('[data-pane="requirements"]').hidden = !isRequirements;
  if (from !== view) rqClose();
  if (isRequirements) {
    rqShowSpace().then(() => {
      if (!pendingDetail) return;
      const cut = pendingDetail.indexOf("/");
      const projectId = cut < 0 ? pendingDetail : pendingDetail.slice(0, cut) || null;
      const key = cut < 0 ? null : pendingDetail.slice(cut + 1);
      if (key) rqOpen(projectId, key); // the requirement that was open before the refresh
    });
  }
  connectorsPane.hidden = !isConnectors;
  tasksPane.hidden = !isTasks;
  usersPane.hidden = !isUsers;
  if (modelsPane) modelsPane.hidden = !isModels;
  if (apiKeysPane) apiKeysPane.hidden = !isApiKeys;
  document.querySelector('[data-pane="model-prices"]').hidden = !isModelPrices;
  settingsPane.hidden = !isSettings;
  if (reqSourcePane) reqSourcePane.hidden = !isReqSource;
  if (loginConfigPane) loginConfigPane.hidden = !isLoginConfig;
  integrationsPane.hidden = !isIntegrations;
  fileStoragePane.hidden = !isFileStorage;
  document.querySelector('[data-pane="workers"]').hidden = !isWorkers;
  document.querySelector('[data-pane="computers"]').hidden = !isComputers;
  skPane.hidden = !isSkills;
  syncProjectChrome(isProjects, from);
  if (!isSkills && !skel.drawer.hidden) closeSkillDrawer();
  placeholderPane.hidden = isChat || isConnectors || isTasks || isUsers || isModels || isModelPrices
    || isSettings || isReqSource || isLoginConfig || isIntegrations || isFileStorage || isRequirements || isAutomation
    || isSkills || isProjects || isAnalytics || isTodo || isFiles || isUsage || isWorkers || isComputers || isApiKeys;
  if (!placeholderPane.hidden) placeholderText.textContent = L(placeholderLabels[view] || "placeholder.default");
  // Integrations loads the connectors itself, to join the apps in one list; here a refresh may reopen one.
  if (isConnectors) loadConnectors().then(() => {
    const c = pendingDetail && (connList || []).find(x => x.id === pendingDetail);
    if (c) openConnTools(c);
  });
  if (isUsers) loadUsers();
  if (isApiKeys) {
    // Like the other list/detail pages: entering shows the list, and only a refresh reopens the key in the hash.
    akDetailId = null;
    ak.detailView.hidden = true;
    ak.listView.hidden = false;
    loadApiKeys().then(() => { if (pendingDetail) openApiKeyDetail(pendingDetail); });
  }
  if (isSettings) {
    loadSettingsForm();
    if (pendingDetail && document.querySelector('[data-settings-tab="' + pendingDetail + '"]')) {
      showSettingsTab(pendingDetail);
    }
  }
  if (isReqSource && typeof renderRequirementSourcePanel === "function") renderRequirementSourcePanel();
  if (isLoginConfig && typeof loadLoginConfig === "function") loadLoginConfig();
  if (isIntegrations) loadIntegrations();
  if (isFileStorage) loadFileStorage();
  if (isWorkers) loadWorkers();
  if (isComputers) loadMyComputers();
  if (isSkills) loadSkills().then(() => { if (pendingDetail) openSkillDrawer(pendingDetail); });
  if (isProjects) loadProjects().then(() => { if (pendingDetail) openProjectById(pendingDetail); });
  if (isAnalytics) loadAnalytics();
  if (isUsage) { usScope = view === "company-usage" ? "all" : "me"; loadUsage(); }
  if (isTodo) loadTodos();
  if (isFiles) loadFiles().then(() => { if (pendingDetail) openFile(pendingDetail); });
  if (isAutomation) {
    showAutoList();
    loadAutomations().then(() => { if (pendingDetail) openAutomation(pendingDetail); });
  }
  if (isTasks) {
    showTaskList();
    loadTasks();
    if (pendingDetail) openTask(pendingDetail); // a task opened before the refresh stays open
  } else { stopTaskPolling(); }
  // Set after showTaskList (which forgets where the list was entered from): a task opened next can go back there.
  // Only for a task opened right away (setView("tasks"); openTask(id)): entering the list from the nav and then
  // picking a task must go back to the list, not to the page before it.
  enteredTasksFrom = isTasks && from && from !== "tasks" ? from : null;
  if (enteredTasksFrom) setTimeout(() => { enteredTasksFrom = null; }, 0);
  if (isModels) {
    showModelList();
    startModelPolling();
    if (pendingDetail) openModelDetail(pendingDetail);
  } else { stopModelPolling(); }
  if (isModelPrices) mpLoad().then(() => { if (pendingDetail) openModelDetailById(pendingDetail); });
}

// The admin sidebar folds down to a narrow strip (open by default); the choice is remembered on this browser.
const ADMIN_SIDE_KEY = "superagent.adminSideCollapsed";
let adminSideCollapsed = (() => { try { return localStorage.getItem(ADMIN_SIDE_KEY) === "1"; } catch (e) { return false; } })();
const adminSideToggle = document.getElementById("adminSideToggle");
function renderAdminSide() {
  const layout = document.querySelector(".layout");
  layout.classList.toggle("layout--admin-collapsed", layout.classList.contains("layout--admin") && adminSideCollapsed);
  adminSideToggle.setAttribute("aria-expanded", String(!adminSideCollapsed));
  adminSideToggle.title = L(adminSideCollapsed ? "nav.expand" : "nav.collapse");
  adminSideToggle.firstElementChild.textContent = adminSideCollapsed ? "»" : "«";
}
adminSideToggle.addEventListener("click", () => {
  adminSideCollapsed = !adminSideCollapsed;
  try { localStorage.setItem(ADMIN_SIDE_KEY, adminSideCollapsed ? "1" : "0"); } catch (e) { /* not remembered */ }
  renderAdminSide();
});
renderAdminSide();

// Each group in the admin sidebar folds its sub-items; the page on screen keeps its group open.
const NAV_GROUPS_KEY = "superagent.navGroupsFolded";
const foldedGroups = new Set((() => { try { return JSON.parse(localStorage.getItem(NAV_GROUPS_KEY) || "[]"); } catch (e) { return []; } })());
function renderNavGroups() {
  document.querySelectorAll(".nav__group").forEach(g => {
    const holdsCurrent = !!g.querySelector(".nav__item.is-active");
    const folded = foldedGroups.has(g.dataset.group) && !holdsCurrent;
    g.classList.toggle("is-folded", folded);
    g.querySelector(".nav__group-label").setAttribute("aria-expanded", String(!folded));
  });
}
document.querySelectorAll(".nav__group-label").forEach(label => label.addEventListener("click", () => {
  const g = label.closest(".nav__group");
  if (g.classList.contains("is-folded")) foldedGroups.delete(g.dataset.group); else foldedGroups.add(g.dataset.group);
  try { localStorage.setItem(NAV_GROUPS_KEY, JSON.stringify([...foldedGroups])); } catch (e) { /* not remembered */ }
  renderNavGroups();
}));
renderNavGroups();

navItems.forEach(a => a.addEventListener("click", e => {
  e.preventDefault();
  setView(a.dataset.view);
  closeUserMenu();
  if (a.dataset.view === "chat") scrollToBottom();
}));

// The account menu opens on hover; a click (touch screens) toggles it, and choosing an item or
// clicking elsewhere closes it. Blurring the focused item matters: :focus-within would keep it open.
const userMenu = document.getElementById("userMenu");
const userMenuBtn = document.getElementById("userMenuBtn");
function closeUserMenu() {
  userMenu.classList.remove("is-open");
  userMenuBtn.setAttribute("aria-expanded", "false");
  if (userMenu.contains(document.activeElement)) document.activeElement.blur();
}
userMenuBtn.addEventListener("click", e => {
  e.stopPropagation();
  const open = !userMenu.classList.contains("is-open");
  userMenu.classList.toggle("is-open", open);
  userMenuBtn.setAttribute("aria-expanded", String(open));
});
document.addEventListener("click", e => {
  if (!userMenu.contains(e.target)) closeUserMenu();
  if (!workspaceMenu.contains(e.target)) closeWorkspaceMenu();
});

// The "Workspace" dropdown in the top menu: same behaviour as the account menu (hover, or click on touch).
const workspaceMenu = document.getElementById("workspaceMenu");
const workspaceBtn = document.getElementById("workspaceBtn");
function closeWorkspaceMenu() {
  workspaceMenu.classList.remove("is-open");
  workspaceBtn.setAttribute("aria-expanded", "false");
  if (workspaceMenu.contains(document.activeElement)) document.activeElement.blur();
}
workspaceBtn.addEventListener("click", e => {
  e.stopPropagation();
  const open = !workspaceMenu.classList.contains("is-open");
  workspaceMenu.classList.toggle("is-open", open);
  workspaceBtn.setAttribute("aria-expanded", String(open));
});

// "Admin" opens the first admin page; the admin sidebar takes it from there.
document.getElementById("adminTopNav").addEventListener("click", e => { e.preventDefault(); setView("users"); });

// The logo goes home: the Agent page with the user's SuperAgent open.
document.getElementById("brandHome").addEventListener("click", e => {
  e.preventDefault();
  setView("chat");
  const home = agents.find(a => a.kind === "super") || agents[0];
  if (home && home.id !== activeAgentId) selectAgent(home);
});
document.addEventListener("keydown", e => { if (e.key === "Escape") { closeUserMenu(); closeWorkspaceMenu(); } });

// Back/forward (and manual hash edits) re-drive the view from the URL.
window.addEventListener("hashchange", () => setView(initialView()));

// ---------- chat sidebar width (drag the right edge; double-click resets) ----------
(function threadsResizer() {
  const handle = document.getElementById("threadsResizer");
  const layout = handle && handle.parentElement;
  if (!layout) return;
  const KEY = "sa.threadsWidth", MIN = 200, MAX = 420;
  const clamp = w => Math.min(MAX, Math.max(MIN, Math.round(w)));
  const apply = w => {
    if (w) layout.style.setProperty("--threads-w", clamp(w) + "px");
    else layout.style.removeProperty("--threads-w");
  };
  apply(Number(localStorage.getItem(KEY)) || 0);

  handle.addEventListener("pointerdown", e => {
    e.preventDefault();
    handle.setPointerCapture(e.pointerId);
    handle.classList.add("is-dragging");
    document.body.classList.add("is-resizing-threads");
    const left = layout.getBoundingClientRect().left;
    const move = ev => apply(ev.clientX - left);
    const up = ev => {
      handle.removeEventListener("pointermove", move);
      handle.removeEventListener("pointerup", up);
      handle.classList.remove("is-dragging");
      document.body.classList.remove("is-resizing-threads");
      localStorage.setItem(KEY, String(clamp(ev.clientX - left)));
    };
    handle.addEventListener("pointermove", move);
    handle.addEventListener("pointerup", up);
  });
  handle.addEventListener("dblclick", () => { localStorage.removeItem(KEY); apply(0); });
})();
