// SuperAgent UI — Sidebar routing between views.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

// ---------- views (sidebar routing) ----------
const navItems = Array.from(document.querySelectorAll(".nav__item[data-view]"));
const chatPanes = Array.from(document.querySelectorAll('[data-pane="chat"]'));
const layout = document.querySelector(".layout");
const connectorsPane = document.querySelector('[data-pane="connectors"]');
const tasksPane = document.querySelector('[data-pane="tasks"]');
const usersPane = document.querySelector('[data-pane="users"]');
const orgPane = document.querySelector('[data-pane="org"]');
const orgSettingsPane = document.querySelector('[data-pane="org-settings"]');
const apiKeysPane = document.querySelector('[data-pane="api-keys"]');
const apiTokensPane = document.querySelector('[data-pane="api-tokens"]');
const settingsPane = document.querySelector('[data-pane="settings"]');
const modelSettingsPane = document.querySelector('[data-pane="model-settings"]');
const modelGatewayPane = document.querySelector('[data-pane="model-gateway"]');
const sandboxesPane = document.querySelector('[data-pane="sandboxes"]');
const workerTokensPane = document.querySelector('[data-pane="worker-tokens"]');
const quotaPane = document.querySelector('[data-pane="quota-settings"]');
const chatTasksPane = document.querySelector('[data-pane="chat-tasks"]');
const inboxSettingsPane = document.querySelector('[data-pane="inbox-settings"]');
const requirementSettingsPane = document.querySelector('[data-pane="requirement-settings"]');
const alertsPane = document.querySelector('[data-pane="alerts"]');
const loginConfigPane = document.querySelector('[data-pane="login-config"]');
const smsProviderPane = document.querySelector('[data-pane="sms-provider"]');
const permissionPane = document.querySelector('[data-pane="permission"]');
const companyMcpPane = document.querySelector('[data-pane="company-mcp"]');
const mcpListPane = document.querySelector('[data-pane="mcp-list"]');
const integrationsPane = document.querySelector('[data-pane="integrations"]');
const officeSuitesPane = document.querySelector('[data-pane="office-suites"]');
const fileStoragePane = document.querySelector('[data-pane="file-storage"]');
const placeholderPane = document.querySelector('[data-pane="placeholder"]');
const automationPane = document.querySelector('[data-pane="automation"]');
const dashboardPane = document.querySelector('[data-pane="dashboard"]');
const accountPane = document.querySelector('[data-pane="account"]');
const usageAnalyticsPane = document.querySelector('[data-pane="usage-analytics"]');
const securityAnalyticsPane = document.querySelector('[data-pane="security-analytics"]');
const auditModulePane = document.querySelector('[data-pane="audit"]');
const observabilityPane = document.querySelector('[data-pane="observability"]');
const placeholderText = document.getElementById("placeholderText");
const placeholderLabels = {
  automation: "placeholder.automation",
};

// View state lives in the URL hash (#tasks, #connectors, …) so a refresh or
// back/forward restores the same view. Admin-only views fall back to the default
// for non-admins. See initialView().
const KNOWN_VIEWS = new Set(["todo", "chat", "files", "knowledge", "assets", "knowledge-bases", "tasks", "messages", "projects", "skills", "automation", "requirements", "connectors",
  "users", "org", "org-settings", "settings", "login-config", "sms-provider", "permission", "company-mcp", "mcp-list", "office-suites", "integrations", "file-storage", "workers", "worker-tokens", "sandboxes", "cluster", "analytics", "usage",
  "company-usage", "audit", "observability", "computers", "model-prices", "api-keys", "api-tokens", "proxy-confirm", "account", "dashboard", "usage-analytics", "security-analytics",
  "model-settings", "model-gateway", "quota-settings", "chat-tasks", "inbox-settings", "requirement-settings", "alerts"]);
// The "Workspace" dropdown's pages, and the admin pages (shown with the admin sidebar).
const WORKSPACE_VIEWS = new Set(["knowledge", "assets", "files", "skills", "connectors", "mcp-list"]);
// Two top-level entries split the admin area: 管理 (company: users, analytics) and 运维 (models, cluster, settings).
const MANAGE_VIEWS = new Set(["users", "org", "dashboard", "usage-analytics", "security-analytics", "observability", "audit"]);
const OPS_VIEWS = new Set(["api-keys", "api-tokens", "model-prices", "model-gateway", "model-settings", "cluster", "workers", "worker-tokens", "sandboxes",
  "settings", "login-config", "org-settings", "sms-provider", "permission", "company-mcp", "mcp-list", "quota-settings", "chat-tasks", "inbox-settings", "requirement-settings", "alerts", "knowledge-bases",
  "office-suites", "integrations", "file-storage"]);
const ADMIN_VIEWS = new Set([...MANAGE_VIEWS, ...OPS_VIEWS]);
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
  const { view, detail } = hashState();
  if (view === "files") {
    // Files is found through the Knowledge search now (the folder page stays only for a project's "manage files");
    // an old file link opens that file there.
    setDetailHash("knowledge", detail);
    return "knowledge";
  }
  // Old pages: overview and company usage merged into usage analytics; the audit log is now a security analytics tab.
  if (view === "analytics" || view === "company-usage") {
    history.replaceState(null, document.title, window.location.pathname + window.location.search + "#usage-analytics");
    return "usage-analytics";
  }
  if (view === "proxy-confirm") { // now a tab of personal settings
    history.replaceState(null, document.title, window.location.pathname + window.location.search + "#account/proxy");
    return "account";
  }
  if (view === "worker-settings") { // now tabs of Worker info and Sandbox info
    const to = detail === "sandbox" ? "sandboxes/settings" : "workers/settings";
    history.replaceState(null, document.title, window.location.pathname + window.location.search + "#" + to);
    return to.split("/")[0];
  }
  if (view === "company-mcp-tools") { // tools belong to each system now: open the systems list
    history.replaceState(null, document.title, window.location.pathname + window.location.search + "#company-mcp");
    return "company-mcp";
  }
  if (view === "company-mcp-calls") { // the call log moved to Manage → Audit → MCP calls
    history.replaceState(null, document.title, window.location.pathname + window.location.search + "#audit/mcp");
    return "audit";
  }
  if (!KNOWN_VIEWS.has(view)) return DEFAULT_VIEW;
  // A member has the audit module (their own sign-ins) and the MCP list, where they authorize MCP servers.
  if (ADMIN_VIEWS.has(view) && !isAdmin && view !== "audit" && view !== "mcp-list") return DEFAULT_VIEW;
  return view;
}

/** The page shown now, and the one shown before it (a task opened from a chat goes back to that chat). */
let currentView = null;
let enteredTasksFrom = null;

function setView(view) {
  if (view === "proxy-confirm") { // now a tab of personal settings; old links land there
    setDetailHash("account", "proxy");
    view = "account";
  }
  if (view === "worker-settings") { // now tabs of Worker info and Sandbox info; old links land there
    const sandbox = hashState().detail === "sandbox";
    view = sandbox ? "sandboxes" : "workers";
    setDetailHash(view, "settings");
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
  const viewDetail = state.view === view ? state.detail : pendingDetail;
  navItems.forEach(a => {
    if (a.dataset.view !== view) { a.classList.remove("is-active"); return; }
    const href = (a.getAttribute("href") || "").replace(/^#/, "");
    const slash = href.indexOf("/");
    // A page reached through sub-items (#audit/signins): only the sub-item for the panel on screen is active.
    const on = slash < 0 || href.slice(slash + 1) === (viewDetail || "signins");
    a.classList.toggle("is-active", on);
  });
  document.getElementById("myUsageLink").classList.toggle("is-active", view === "usage");
  document.getElementById("myComputersLink").classList.toggle("is-active", view === "computers");
  document.getElementById("accountBtn").classList.toggle("is-active", view === "account");
  // Top menu: the dropdown and "Admin" light up for any of their pages; the dropdown also says which one.
  const inWorkspace = WORKSPACE_VIEWS.has(view);
  const inAdmin = ADMIN_VIEWS.has(view);
  document.getElementById("workspaceMenu").classList.toggle("is-active", inWorkspace);
  const wsItem = inWorkspace ? navItems.find(a => a.dataset.view === view) : null;
  document.getElementById("workspaceCurrent").textContent = wsItem ? " · " + wsItem.textContent.trim() : "";
  const inManage = MANAGE_VIEWS.has(view);
  const inOps = OPS_VIEWS.has(view);
  // The MCP list is a workspace page for a member (its admin sidebar entry is for administrators only).
  const withAdminSide = inAdmin && (isAdmin || view === "audit");
  document.getElementById("adminTopNav").classList.toggle("is-active", inManage);
  document.getElementById("opsTopNav").classList.toggle("is-active", inOps);
  document.getElementById("adminSide").hidden = !withAdminSide;
  document.querySelector(".layout").classList.toggle("layout--admin", withAdminSide);
  document.querySelector(".layout").classList.toggle("layout--admin-collapsed", withAdminSide && adminSideCollapsed);
  if (withAdminSide) {
    renderNavGroups();
    const section = inOps ? "ops" : "manage";
    // A member only has the audit page here: the other admin groups would bounce them back anyway.
    document.querySelectorAll(".admin-side .nav__group, .admin-side .nav__item--top").forEach(g => {
      g.hidden = isAdmin ? g.dataset.section !== section
          : g.dataset.group !== "analytics" && g.dataset.group !== "audit";
    });
  }
  closeWorkspaceMenu();
  const isChat = view === "chat";
  const isConnectors = view === "connectors";
  const isTasks = view === "tasks";
  const isUsers = view === "users";
  const isOrg = view === "org";
  const isOrgSettings = view === "org-settings";
  const isApiKeys = view === "api-keys";
  const isApiTokens = view === "api-tokens";
  const isModelPrices = view === "model-prices";
  const isSettings = view === "settings";
  const isModelSettings = view === "model-settings";
  const isModelGateway = view === "model-gateway";
  const isQuotaSettings = view === "quota-settings";
  const isChatTasks = view === "chat-tasks";
  const isInboxSettings = view === "inbox-settings";
  const isRequirementSettings = view === "requirement-settings";
  const isAlerts = view === "alerts";
  const isLoginConfig = view === "login-config";
  const isSmsProvider = view === "sms-provider";
  const isPermission = view === "permission";
  const isCompanyMcp = view === "company-mcp";
  const isMcpList = view === "mcp-list";
  const isOfficeSuites = view === "office-suites";
  const isIntegrations = view === "integrations";
  const isFileStorage = view === "file-storage";
  const isWorkers = view === "workers";
  const isWorkerTokens = view === "worker-tokens";
  const isSandboxes = view === "sandboxes";
  const isCluster = view === "cluster";
  const isComputers = view === "computers";
  const isAutomation = view === "automation";
  const isRequirements = view === "requirements";
  const isSkills = view === "skills";
  const isProjects = view === "projects";
  const isDashboard = view === "dashboard";
  const isUsageAnalytics = view === "usage-analytics";
  const isSecurityAnalytics = view === "security-analytics";
  const isAuditModule = view === "audit";
  const isObservability = view === "observability";
  const isUsage = view === "usage"; // the personal page; the company's is usage analytics
  const isAccount = view === "account";
  const isTodo = view === "todo";
  const isFiles = view === "files";
  const isKnowledge = view === "knowledge";
  const isAssets = view === "assets";
  const isKnowledgeBases = view === "knowledge-bases";
  todoPane.hidden = !isTodo;
  filesPane.hidden = !isFiles;
  knPane.hidden = !isKnowledge;
  const assetsPane = document.querySelector('[data-pane="assets"]');
  if (assetsPane) assetsPane.hidden = !isAssets;
  kbaPane.hidden = !isKnowledgeBases;
  if (!flel.drawer.hidden) closeFile(); // a preview belongs to the page it was opened from
  chatPanes.forEach(p => { p.hidden = !isChat; });
  if (accountPane) accountPane.hidden = !isAccount;
  if (dashboardPane) dashboardPane.hidden = !isDashboard;
  if (usageAnalyticsPane) usageAnalyticsPane.hidden = !isUsageAnalytics;
  if (securityAnalyticsPane) securityAnalyticsPane.hidden = !isSecurityAnalytics;
  if (auditModulePane) auditModulePane.hidden = !isAuditModule;
  if (observabilityPane) observabilityPane.hidden = !isObservability;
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
  orgPane.hidden = !isOrg;
  if (orgSettingsPane) orgSettingsPane.hidden = !isOrgSettings;
  if (apiKeysPane) apiKeysPane.hidden = !isApiKeys;
  if (apiTokensPane) apiTokensPane.hidden = !isApiTokens;
  document.querySelector('[data-pane="model-prices"]').hidden = !isModelPrices;
  settingsPane.hidden = !isSettings;
  if (modelSettingsPane) modelSettingsPane.hidden = !isModelSettings;
  if (modelGatewayPane) modelGatewayPane.hidden = !isModelGateway;
  if (quotaPane) quotaPane.hidden = !isQuotaSettings;
  if (chatTasksPane) chatTasksPane.hidden = !isChatTasks;
  if (inboxSettingsPane) inboxSettingsPane.hidden = !isInboxSettings;
  if (requirementSettingsPane) requirementSettingsPane.hidden = !isRequirementSettings;
  if (alertsPane) alertsPane.hidden = !isAlerts;
  if (loginConfigPane) loginConfigPane.hidden = !isLoginConfig;
  if (smsProviderPane) smsProviderPane.hidden = !isSmsProvider;
  if (permissionPane) permissionPane.hidden = !isPermission;
  if (companyMcpPane) companyMcpPane.hidden = !isCompanyMcp;
  if (mcpListPane) mcpListPane.hidden = !isMcpList;
  if (officeSuitesPane) officeSuitesPane.hidden = !isOfficeSuites;
  integrationsPane.hidden = !isIntegrations;
  fileStoragePane.hidden = !isFileStorage;
  document.querySelector('[data-pane="workers"]').hidden = !isWorkers;
  if (workerTokensPane) workerTokensPane.hidden = !isWorkerTokens;
  if (sandboxesPane) sandboxesPane.hidden = !isSandboxes;
  document.querySelector('[data-pane="cluster"]').hidden = !isCluster;
  document.querySelector('[data-pane="computers"]').hidden = !isComputers;
  skPane.hidden = !isSkills;
  syncProjectChrome(isProjects, from);
  // Back on the Agent page with no agent open (a project had no agent to restore, say): open the SuperAgent so the
  // composer has somewhere to send. No-op when one is already open or still loading.
  if (isChat && !activeAgentId && typeof openDefaultAgent === "function") openDefaultAgent();
  if (!isSkills && !skel.drawer.hidden) closeSkillDrawer();
  placeholderPane.hidden = isChat || isConnectors || isTasks || isUsers || isModelPrices
    || isSettings || isRequirementSettings || isLoginConfig || isSmsProvider || isPermission || isOfficeSuites || isIntegrations || isFileStorage || isRequirements || isAutomation
    || isSkills || isProjects || isDashboard || isUsageAnalytics || isSecurityAnalytics || isAuditModule || isObservability || isTodo || isFiles || isKnowledge || isAssets || isKnowledgeBases || isUsage || isWorkers || isWorkerTokens || isSandboxes || isCluster || isComputers || isApiKeys || isApiTokens || isCompanyMcp || isMcpList
    || isModelSettings || isModelGateway || isQuotaSettings || isChatTasks || isInboxSettings || isAlerts || isAccount || isOrgSettings;
  if (!placeholderPane.hidden) placeholderText.textContent = L(placeholderLabels[view] || "placeholder.default");
  // Integrations loads the connectors itself, to join the apps in one list; here a refresh may reopen one.
  if (isConnectors) loadConnectors().then(() => {
    const c = pendingDetail && (connList || []).find(x => x.id === pendingDetail);
    if (c) openConnTools(c);
  });
  if (isUsers) loadUsers();
  if (isOrg) orgShow();
  if (isOrgSettings && typeof orgSettingsShow === "function") orgSettingsShow();
  if (isApiKeys) {
    // Like the other list/detail pages: entering shows the list, and only a refresh reopens the key in the hash.
    akDetailId = null;
    ak.detailView.hidden = true;
    ak.listView.hidden = false;
    loadApiKeys().then(() => { if (pendingDetail) openApiKeyDetail(pendingDetail); });
  }
  if (isSettings) {
    loadCompanyPage();
    if (pendingDetail && document.querySelector('[data-company-tab="' + pendingDetail + '"]')) showSettingsTab(pendingDetail);
  }
  if (isModelSettings) {
    loadModelSettingsPage();
    if (pendingDetail && document.querySelector('[data-model-tab="' + pendingDetail + '"]')) showModelSettingsTab(pendingDetail);
  }
  if (isModelGateway) {
    loadModelGatewayPage();
    if (pendingDetail && document.querySelector('[data-gw-tab="' + pendingDetail + '"]')) showGatewayTab(pendingDetail);
  }
  if (isQuotaSettings) {
    loadQuotaPage();
    if (pendingDetail && document.querySelector('[data-quota-tab="' + pendingDetail + '"]')) showQuotaTab(pendingDetail);
  }
  if (isChatTasks) {
    loadChatTasksPage();
    if (pendingDetail && document.querySelector('[data-ct-tab="' + pendingDetail + '"]')) showChatTasksTab(pendingDetail);
  }
  if (isInboxSettings) {
    loadInboxSettingsPage();
    if (pendingDetail && document.querySelector('[data-inbox-tab="' + pendingDetail + '"]')) showInboxTab(pendingDetail);
  }
  if (isRequirementSettings) loadRequirementSettingsPage();
  if (isAlerts) {
    loadAlertsPage();
    if (pendingDetail && document.querySelector('[data-alert-tab="' + pendingDetail + '"]')) showAlertsTab(pendingDetail);
  }
  if (isLoginConfig && typeof loadLoginConfig === "function") loadLoginConfig();
  if (isSmsProvider && typeof loadSmsProviderPage === "function") loadSmsProviderPage();
  if (isCompanyMcp && typeof loadCompanyMcpPage === "function") loadCompanyMcpPage(pendingDetail);
  if (isMcpList && typeof loadMcpList === "function") loadMcpList().then(() => {
    const c = pendingDetail && (typeof mcpListFind === "function" ? mcpListFind(pendingDetail) : null);
    if (c) openConnTools(c);
  });
  if (isPermission && typeof loadPermissionPage === "function") {
    loadPermissionPage();
    if (pendingDetail && document.querySelector('[data-perm-tab="' + pendingDetail + '"]'))
      showPageTab("permTabs", "data-perm-tab", "data-perm-panel", "permission", pendingDetail);
  }
  if (isIntegrations) loadIntegrations();
  if (isOfficeSuites && typeof loadOfficeSuites === "function") loadOfficeSuites();
  if (isFileStorage) {
    loadFileStorage();
    if (pendingDetail && document.querySelector('[data-fs-tab="' + pendingDetail + '"]'))
      showPageTab("fsTabs", "data-fs-tab", "data-fs-panel", "file-storage", pendingDetail);
  }
  if (isApiTokens) loadApiTokens();
  if (isKnowledge) loadKnowledge().then(() => { if (pendingDetail) openFile(pendingDetail); });
  if (isAssets && typeof loadAssets === "function") loadAssets(pendingDetail);
  if (isKnowledgeBases) loadKnowledgeBases().then(() => {
    if (!pendingDetail || typeof openKba !== "function") return;
    const base = (kbaList || []).find(x => x.id === pendingDetail);
    if (base) openKba(base);
  });
  if (isWorkers) {
    loadWorkers();
    loadWorkerSettings();
    const workerTab = pendingDetail && document.querySelector('[data-worker-tab="' + pendingDetail + '"]') ? pendingDetail : "list";
    showPageTab("workerTabs", "data-worker-tab", "data-worker-panel", "workers", workerTab);
  }
  if (isWorkerTokens) loadWorkerTokens();
  if (isSandboxes && typeof loadSandboxes === "function") {
    loadSandboxes();
    loadWkSandbox();
    const sandboxTab = pendingDetail && document.querySelector('[data-sandbox-tab="' + pendingDetail + '"]') ? pendingDetail : "list";
    showPageTab("sandboxTabs", "data-sandbox-tab", "data-sandbox-panel", "sandboxes", sandboxTab);
  }
  if (isCluster && typeof loadCluster === "function") loadCluster();
  if (isComputers) {
    loadMyComputers();
    const mcTab = pendingDetail && document.querySelector('[data-mc-tab="' + pendingDetail + '"]') ? pendingDetail : "settings";
    showPageTab("mcTabs", "data-mc-tab", "data-mc-panel", "computers", mcTab);
  }
  if (isSkills) loadSkills().then(() => { if (pendingDetail) openSkillDrawer(pendingDetail); });
  if (isProjects) loadProjects().then(() => { if (pendingDetail) openProjectById(pendingDetail); });
  if (isDashboard && typeof loadDashboard === "function") loadDashboard();
  if (isObservability && typeof loadObservability === "function") loadObservability();
  if (isUsageAnalytics && typeof loadUsageAnalytics === "function") loadUsageAnalytics(pendingDetail);
  if (isSecurityAnalytics && typeof loadSecurityAnalytics === "function") loadSecurityAnalytics(pendingDetail);
  if (isAuditModule && typeof loadAuditModule === "function") loadAuditModule(pendingDetail);
  if (isUsage) { usScope = "me"; loadUsage(); }
  if (isAccount && typeof loadAccountPage === "function") loadAccountPage(pendingDetail);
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
  if (isModelPrices) mpLoad().then(() => { if (pendingDetail) openPriceDetailById(pendingDetail); });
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
  const view = a.dataset.view;
  const href = (a.getAttribute("href") || "").replace(/^#/, "");
  const slash = href.indexOf("/");
  if (slash > 0) {
    const detail = href.slice(slash + 1);
    setDetailHash(view, detail);
    setView(view);
  } else {
    setView(view);
  }
  closeUserMenu();
  if (view === "chat") scrollToBottom();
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

// 管理 and 运维 each open their first page; the admin sidebar takes it from there.
document.getElementById("adminTopNav").addEventListener("click", e => { e.preventDefault(); setView("dashboard"); });
document.getElementById("opsTopNav").addEventListener("click", e => { e.preventDefault(); setView("api-keys"); });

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
