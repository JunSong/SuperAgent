"use strict";

// Two pages share this data:
// - Users → Organisation (org): the department tree and everyone in it. Editable while kept by hand; read-only while
//   synced from a directory.
// - System Settings → Organisation (org-settings): whether the organisation syncs, from where, and the sync policy.

const ogEl = {
  badge: document.getElementById("orgModeBadge"),
  synced: document.getElementById("orgSynced"),
  newDept: document.getElementById("orgNewDept"),
  sub: document.getElementById("orgSub"),
  treeHint: document.getElementById("orgTreeHint"),
  search: document.getElementById("orgDeptSearch"),
  tree: document.getElementById("orgTree"),
  listTitle: document.getElementById("orgListTitle"),
  listCount: document.getElementById("orgListCount"),
  deptActions: document.getElementById("orgDeptActions"),
  renameDept: document.getElementById("orgRenameDept"),
  deleteDept: document.getElementById("orgDeleteDept"),
  rows: document.getElementById("orgRows"),
  empty: document.getElementById("orgEmpty"),
  veil: document.getElementById("orgVeil"),
  drawer: document.getElementById("orgDrawer"),
  drawerWho: document.getElementById("orgDrawerWho"),
  drawerDepts: document.getElementById("orgDrawerDepts"),
  drawerTitle: document.getElementById("orgDrawerTitle"),
  drawerManager: document.getElementById("orgDrawerManager"),
  drawerRole: document.getElementById("orgDrawerRole"),
  drawerSave: document.getElementById("orgDrawerSave"),
  drawerCancel: document.getElementById("orgDrawerCancel"),
  modal: document.getElementById("orgDeptModal"),
  modalTitle: document.getElementById("orgDeptModalTitle"),
  deptName: document.getElementById("orgDeptName"),
  deptParent: document.getElementById("orgDeptParent"),
  deptManager: document.getElementById("orgDeptManager"),
  deptSave: document.getElementById("orgDeptSave"),
  deptCancel: document.getElementById("orgDeptCancel"),
};

const osEl = {
  provider: document.getElementById("orgProvider"),
  enabled: document.getElementById("orgSyncEnabled"),
  status: document.getElementById("orgSyncStatus"),
  syncNow: document.getElementById("orgSyncNow"),
};

let ogData = { syncMode: "manual", departments: [], members: [], lastSyncAt: null };
let ogSel = "all";                 // "all" | "unassigned" | department id
let ogCollapsed = new Set();
let ogQuery = "";
let ogEditing = null;              // member being edited (user id)
let ogDrawerDepts = [];            // department ids ticked in the drawer
let ogDrawerPrimary = null;
let ogDeptMode = "new";            // "new" | "rename"
let ogDeptId = null;

let osData = { provider: null, autoSyncEnabled: false, syncMode: "manual" };
let osReadySuites = new Set(); // office suites configured and switched on: only they can be a sync source

const ogManual = () => ogData.syncMode !== "auto";
const ogLabel = u => (u.displayName || u.username || "");

async function ogFetch(path, options) {
  const res = await fetch("/api/v1/org" + path, options).then(r => r.json().catch(() => null));
  if (!res || res.code !== "ok") {
    showToast((res && res.message) || L("org.failed"), true);
    throw new Error("org request failed");
  }
  return res.data;
}

async function orgShow() {
  try {
    ogData = await ogFetch("");
  } catch (e) {
    return;
  }
  ogRender();
}

async function orgSettingsShow() {
  try {
    const [data, list] = await Promise.all([
      ogFetch(""),
      fetch("/api/v1/admin/integrations").then(kbJson).catch(() => []),
    ]);
    osData = data;
    osReadySuites = new Set((list || [])
      .filter(i => i.kind === "suite" && i.enabled && i.configured)
      .map(i => i.key));
  } catch (e) {
    return;
  }
  osRender();
}

// ---- shared ----

function walkDepts(nodes, fn, depth = 0) {
  (nodes || []).forEach(n => { fn(n, depth); walkDepts(n.children, fn, depth + 1); });
}

function deptNameIn(data, id) {
  let name = null;
  walkDepts(data.departments, d => { if (d.id === id) name = d.name; });
  return name;
}

function subtreeIdsIn(data, id) {
  const ids = new Set();
  walkDepts(data.departments, d => {
    if (d.id === id) {
      const collect = node => { ids.add(node.id); (node.children || []).forEach(collect); };
      collect(d);
    }
  });
  return ids;
}

const ogDeptName = id => deptNameIn(ogData, id);
const ogSubtreeIds = id => subtreeIdsIn(ogData, id);

/** The last sync, or that there hasn't been one. */
function syncText(data) {
  if (data.lastSyncAt && data.lastSyncStatus === "failed") {
    const text = L("suite.failed", {
      time: new Date(data.lastSyncAt).toLocaleString(), error: data.lastSyncError || "" });
    if (data.syncRetryAt) {
      return text + " · " + L("org.syncRetryAt", { time: new Date(data.syncRetryAt).toLocaleTimeString() });
    }
    return (data.syncFailures || 0) >= 3 ? text + " · " + L("org.syncRetryPaused") : text;
  }
  if (data.lastSyncAt) {
    return L("org.lastSync", {
      time: new Date(data.lastSyncAt).toLocaleString(),
      added: data.lastSyncAdded == null ? 0 : data.lastSyncAdded,
      updated: data.lastSyncUpdated == null ? 0 : data.lastSyncUpdated,
    });
  }
  return L("org.neverSynced");
}

// ---- Users → Organisation: the tree and everyone in it ----

function ogRender() {
  const manual = ogManual();
  ogEl.badge.textContent = L(manual ? "org.manual" : "org.autoSync");
  ogEl.badge.classList.toggle("is-auto", !manual);
  ogEl.sub.textContent = L(manual ? "org.subManual" : "org.subAuto");
  ogEl.treeHint.textContent = L(manual ? "org.editable" : "org.readOnly");
  ogEl.newDept.hidden = !manual;
  ogEl.synced.textContent = syncText(ogData);
  if (ogSel !== "all" && ogSel !== "unassigned" && !ogDeptName(ogSel)) ogSel = "all";
  ogRenderTree();
  ogRenderMembers();
}

function ogTreeRow(label, key, depth, count, opts = {}) {
  const row = document.createElement("div");
  row.className = "org-tree__row" + (key === ogSel ? " is-selected" : "");
  row.style.paddingLeft = (10 + depth * 16) + "px";
  row.dataset.key = key;
  const caret = document.createElement("span");
  caret.className = "org-tree__caret";
  const hasKids = !!opts.children;
  if (hasKids) {
    const folded = ogCollapsed.has(key);
    caret.textContent = folded ? "▸" : "▾";
    caret.classList.add("is-clickable");
    caret.addEventListener("click", e => {
      e.stopPropagation();
      if (folded) ogCollapsed.delete(key); else ogCollapsed.add(key);
      ogRenderTree();
    });
  }
  const dot = document.createElement("span");
  dot.className = "org-tree__dot";
  const name = document.createElement("span");
  name.className = "org-tree__name";
  name.textContent = label;
  const n = document.createElement("span");
  n.className = "org-tree__count";
  n.textContent = count;
  row.append(caret, dot, name, n);
  row.addEventListener("click", () => { ogSel = key; ogRender(); });
  if (opts.drop && ogManual()) {
    row.addEventListener("dragover", e => { e.preventDefault(); row.classList.add("is-drop"); });
    row.addEventListener("dragleave", () => row.classList.remove("is-drop"));
    row.addEventListener("drop", async e => {
      e.preventDefault();
      row.classList.remove("is-drop");
      const userId = e.dataTransfer.getData("text/plain");
      if (userId) await ogDrop(userId, key);
    });
  }
  return row;
}

function ogRenderTree() {
  const q = ogQuery.trim().toLowerCase();
  const rows = [];
  const loose = ogData.members.filter(m => !(m.departments || []).length).length;
  rows.push(ogTreeRow(L("org.allMembers"), "all", 0, ogData.members.length));
  const walk = (nodes, depth) => {
    (nodes || []).forEach(d => {
      const matches = !q || d.name.toLowerCase().includes(q);
      const kidMatches = (d.children || []).some(c => c.name.toLowerCase().includes(q));
      if (!matches && !kidMatches && q) return;
      const kids = d.children && d.children.length ? d.children : null;
      rows.push(ogTreeRow(d.name, d.id, depth, d.memberCount, { children: kids, drop: true }));
      if (kids && !ogCollapsed.has(d.id)) walk(kids, depth + 1);
    });
  };
  walk(ogData.departments, 1);
  rows.push(ogTreeRow(L("org.unassigned"), "unassigned", 0, loose));
  ogEl.tree.replaceChildren(...rows);
  if (!ogData.departments.length) {
    const hint = document.createElement("p");
    hint.className = "org-tree__hint";
    hint.textContent = L(ogManual() ? "org.noDepartments" : "org.noDepartmentsView");
    ogEl.tree.append(hint);
  }
}

function ogShownMembers() {
  if (ogSel === "unassigned") return ogData.members.filter(m => !(m.departments || []).length);
  if (ogSel !== "all") {
    const ids = ogSubtreeIds(ogSel);
    return ogData.members.filter(m => (m.departments || []).some(d => ids.has(d.departmentId)));
  }
  return ogData.members;
}

function ogRenderMembers() {
  const shown = ogShownMembers();
  const title = ogSel === "all" ? L("org.allMembers") : ogSel === "unassigned" ? L("org.unassigned") : ogDeptName(ogSel);
  ogEl.listTitle.textContent = title;
  ogEl.listCount.textContent = L("org.people", { n: shown.length });
  const isDept = ogSel !== "all" && ogSel !== "unassigned";
  const manual = ogManual();
  ogEl.deptActions.hidden = !(isDept && manual);
  ogEl.rows.replaceChildren(...shown.map(m => ogMemberRow(m, manual)));
  ogEl.empty.hidden = shown.length > 0;
  ogEl.empty.textContent = L(manual ? (isDept ? "org.emptyDept" : "org.noMatch")
    : (isDept ? "org.emptyDeptView" : "org.noMatch"));
}

function ogMemberRow(m, manual) {
  const tr = document.createElement("tr");
  tr.classList.toggle("is-editable", manual);
  if (manual) {
    tr.draggable = true;
    tr.addEventListener("dragstart", e => e.dataTransfer.setData("text/plain", m.userId));
    tr.addEventListener("click", () => ogOpenDrawer(m));
  }

  const who = document.createElement("td");
  who.innerHTML = '<div class="org-who"><span class="org-ava"></span><span class="org-who__text"><b></b><small></small></span></div>';
  const ava = who.querySelector(".org-ava");
  if (typeof paintAvatar === "function") paintAvatar(ava, m.userId, ogLabel(m));
  else ava.textContent = ogLabel(m).slice(0, 1);
  who.querySelector("b").textContent = ogLabel(m);
  who.querySelector("small").textContent = m.username || "";
  tr.append(who);

  const depts = document.createElement("td");
  const list = m.departments || [];
  if (!list.length) {
    const none = document.createElement("span");
    none.className = "org-muted";
    none.textContent = L("org.unassigned");
    depts.append(none);
  } else {
    const main = document.createElement("span");
    main.className = "org-dept";
    main.textContent = list[0].name;
    depts.append(main);
    if (list.length > 1) {
      const chip = document.createElement("span");
      chip.className = "org-chip";
      chip.textContent = "+" + (list.length - 1);
      chip.title = list.slice(1).map(d => d.name).join("、");
      depts.append(chip);
    }
  }
  tr.append(depts);

  const title = document.createElement("td");
  title.textContent = m.title || "—";
  if (!m.title) title.className = "org-muted";
  tr.append(title);

  const boss = document.createElement("td");
  const manager = m.managerUserId && ogData.members.find(x => x.userId === m.managerUserId);
  boss.textContent = manager ? ogLabel(manager) : "—";
  if (!manager) boss.className = "org-muted";
  tr.append(boss);

  const role = document.createElement("td");
  const tag = document.createElement("span");
  tag.className = "org-tag";
  tag.textContent = L((m.roles || []).includes("ADMIN") ? "org.roleAdmin" : "org.roleMember");
  role.append(tag);
  tr.append(role);

  const status = document.createElement("td");
  status.textContent = m.enabled ? L("org.active") : L("org.left");
  if (!m.enabled) status.className = "org-muted";
  tr.append(status);
  return tr;
}

// ---- drag onto a department ----

async function ogDrop(userId, departmentId) {
  if (!ogManual()) return;
  try {
    await ogFetch("/members/" + encodeURIComponent(userId) + "/departments/" + encodeURIComponent(departmentId),
      { method: "POST" });
  } catch (e) {
    return;
  }
  showToast(L("org.memberAdded"), false);
  await orgShow();
}

// ---- drawer: one person's placement ----

function ogOpenDrawer(m) {
  if (!ogManual()) return;
  ogEditing = m.userId;
  ogDrawerDepts = (m.departments || []).map(d => d.departmentId);
  const primary = (m.departments || []).find(d => d.primary);
  ogDrawerPrimary = primary ? primary.departmentId : (ogDrawerDepts[0] || null);
  ogEl.drawerWho.textContent = ogLabel(m) + (m.username ? " · " + m.username : "");
  ogEl.drawerTitle.value = m.title || "";
  ogRenderDrawerDepts();

  ogEl.drawerManager.replaceChildren(ogOption("", L("org.none")));
  ogData.members.filter(x => x.userId !== m.userId).forEach(x => {
    ogEl.drawerManager.append(ogOption(x.userId, ogLabel(x)));
  });
  ogEl.drawerManager.value = (m.managerUserId && ogData.members.some(x => x.userId === m.managerUserId))
    ? m.managerUserId : "";
  ogEl.drawerRole.value = (m.roles || []).includes("ADMIN") ? "ADMIN" : "USER";
  ogEl.veil.hidden = false;
  ogEl.drawer.hidden = false;
}

function ogOption(value, label) {
  const o = document.createElement("option");
  o.value = value;
  o.textContent = label;
  return o;
}

function ogRenderDrawerDepts() {
  const items = [];
  walkDepts(ogData.departments, (d, depth) => {
    const on = ogDrawerDepts.includes(d.id);
    const item = document.createElement("div");
    item.className = "org-multi__item" + (on ? " is-on" : "");
    item.style.paddingLeft = (8 + depth * 14) + "px";
    const box = document.createElement("input");
    box.type = "checkbox";
    box.checked = on;
    box.addEventListener("change", () => {
      if (box.checked) {
        ogDrawerDepts.push(d.id);
        if (!ogDrawerPrimary) ogDrawerPrimary = d.id;
      } else {
        ogDrawerDepts = ogDrawerDepts.filter(x => x !== d.id);
        if (ogDrawerPrimary === d.id) ogDrawerPrimary = ogDrawerDepts[0] || null;
      }
      ogRenderDrawerDepts();
    });
    const star = document.createElement("button");
    star.type = "button";
    star.className = "org-star" + (ogDrawerPrimary === d.id ? " is-on" : "");
    star.textContent = ogDrawerPrimary === d.id ? "★" : "☆";
    star.title = L("org.setPrimary");
    star.disabled = !on;
    star.addEventListener("click", () => { ogDrawerPrimary = d.id; ogRenderDrawerDepts(); });
    const name = document.createElement("span");
    name.textContent = d.name;
    item.append(box, star, name);
    if (ogDrawerPrimary === d.id) {
      const tag = document.createElement("span");
      tag.className = "org-multi__tag";
      tag.textContent = L("org.primary");
      item.append(tag);
    }
    items.push(item);
  });
  if (!items.length) {
    const p = document.createElement("p");
    p.className = "org-field__hint";
    p.textContent = L("org.noDepartments");
    items.push(p);
  }
  ogEl.drawerDepts.replaceChildren(...items);
}

function ogCloseDrawer() {
  ogEditing = null;
  ogEl.drawer.hidden = true;
  ogEl.veil.hidden = true;
}

async function ogSaveDrawer() {
  if (!ogEditing || !ogManual()) return;
  const body = {
    departmentIds: [...ogDrawerDepts],
    primaryDepartmentId: ogDrawerPrimary,
    title: ogEl.drawerTitle.value,
    managerUserId: ogEl.drawerManager.value,
    roles: [ogEl.drawerRole.value],
  };
  try {
    await ogFetch("/members/" + encodeURIComponent(ogEditing), {
      method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
    });
  } catch (e) {
    return;
  }
  showToast(L("org.saved"), false);
  ogCloseDrawer();
  await orgShow();
}

// ---- department create / rename / delete ----

function ogOpenDeptModal(mode) {
  if (!ogManual()) return;
  ogDeptMode = mode;
  ogDeptId = mode === "rename" ? ogSel : null;
  const existing = mode === "rename" ? { name: ogDeptName(ogSel) } : null;
  ogEl.modalTitle.textContent = L(mode === "rename" ? "org.renameTitle" : "org.newTitle");
  ogEl.deptName.value = existing ? existing.name : "";
  ogEl.deptParent.replaceChildren(ogOption("", L("org.noParent")));
  const excluded = mode === "rename" ? ogSubtreeIds(ogSel) : new Set();
  walkDepts(ogData.departments, (d, depth) => {
    if (!excluded.has(d.id)) ogEl.deptParent.append(ogOption(d.id, "— ".repeat(depth) + d.name));
  });
  if (mode === "rename") {
    const dept = (() => { let found = null; walkDepts(ogData.departments, d => { if (d.id === ogSel) found = d; }); return found; })();
    ogEl.deptParent.value = dept && dept.parentId ? dept.parentId : "";
  } else {
    ogEl.deptParent.value = ogSel !== "all" && ogSel !== "unassigned" ? ogSel : "";
  }
  ogEl.deptManager.replaceChildren(ogOption("", L("org.none")));
  ogData.members.forEach(m => ogEl.deptManager.append(ogOption(m.userId, ogLabel(m))));
  ogEl.deptManager.value = "";
  ogEl.modal.hidden = false;
  ogEl.deptName.focus();
}

async function ogSaveDept() {
  const body = {
    name: ogEl.deptName.value,
    parentId: ogEl.deptParent.value,
    managerUserId: ogEl.deptManager.value,
  };
  try {
    if (ogDeptMode === "rename") {
      await ogFetch("/departments/" + encodeURIComponent(ogDeptId), {
        method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
      });
    } else {
      await ogFetch("/departments", {
        method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
      });
    }
  } catch (e) {
    return;
  }
  ogEl.modal.hidden = true;
  showToast(L("org.saved"), false);
  await orgShow();
}

async function ogDeleteDept() {
  if (!ogManual() || ogSel === "all" || ogSel === "unassigned") return;
  if (!window.confirm(L("org.deleteDeptConfirm", { name: ogDeptName(ogSel) }))) return;
  try {
    await ogFetch("/departments/" + encodeURIComponent(ogSel), { method: "DELETE" });
  } catch (e) {
    return;
  }
  ogSel = "all";
  showToast(L("org.saved"), false);
  await orgShow();
}

// ---- System Settings → Organisation: sync settings only ----

function osRender() {
  const current = osData.provider || "";
  osEl.provider.value = current;
  // A suite that isn't configured under Office suites can't feed the organisation: grey its option out (the one
  // already chosen stays reachable so the page still shows what it is following).
  [...osEl.provider.options].forEach(opt => {
    if (!opt.value) return;
    const ready = osReadySuites.has(opt.value);
    opt.disabled = !ready && opt.value !== current;
    opt.title = ready ? "" : L("org.sourceNotConfigured");
  });
  osEl.enabled.checked = !!osData.autoSyncEnabled;
  osEl.enabled.disabled = !osData.provider;
  osEl.syncNow.hidden = !(osData.provider && osData.autoSyncEnabled);
  osEl.status.textContent = osData.provider && osData.autoSyncEnabled
    ? syncText(osData)
    : L("org.syncOffHint");
}

async function osSave(body) {
  const res = await fetch("/api/v1/org/suite", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(r => r.json().catch(() => null));
  if (!res || res.code !== "ok") {
    showToast((res && res.message) || L("org.failed"), true);
    throw new Error("org suite failed");
  }
  return res.data;
}

async function osReload() {
  try {
    osData = await ogFetch("");
  } catch (e) {
    return;
  }
  osRender();
}

osEl.provider.addEventListener("change", async () => {
  const provider = osEl.provider.value;
  if (provider && !osReadySuites.has(provider)) {
    showToast(L("org.sourceNotConfigured"), true);
    osEl.provider.value = osData.provider || "";
    return;
  }
  if (osData.autoSyncEnabled && provider && provider !== (osData.provider || "")
      && !window.confirm(L("org.confirmToAuto"))) {
    osEl.provider.value = osData.provider || "";
    return;
  }
  const auto = !!provider && !!osData.autoSyncEnabled;
  try {
    await osSave({ provider, autoSync: auto });
    showToast(L("org.saved"), false);
  } catch (e) { /* already toasted */ }
  await osReload();
});

osEl.enabled.addEventListener("change", async () => {
  const on = osEl.enabled.checked;
  if (on && !osEl.provider.value) {
    showToast(L("org.pickSourceFirst"), true);
    osEl.enabled.checked = false;
    return;
  }
  if (on && !window.confirm(L("org.confirmToAuto"))) {
    osEl.enabled.checked = false;
    return;
  }
  try {
    await osSave({ provider: osEl.provider.value, autoSync: on });
    showToast(L("org.saved"), false);
  } catch (e) { /* already toasted */ }
  await osReload();
});

osEl.syncNow.addEventListener("click", async () => {
  osEl.syncNow.disabled = true;
  try {
    const run = await ogFetch("/sync", { method: "POST" });
    showToast(run.status === "ok" ? L("org.syncDone") : L("org.syncFailed", { error: run.error || "" }), run.status !== "ok");
    await osReload();
  } catch (e) { /* already toasted */ } finally { osEl.syncNow.disabled = false; }
});

// ---- wiring: the organisation page ----

ogEl.search.addEventListener("input", () => { ogQuery = ogEl.search.value; ogRenderTree(); });
ogEl.newDept.addEventListener("click", () => ogOpenDeptModal("new"));
ogEl.renameDept.addEventListener("click", () => ogOpenDeptModal("rename"));
ogEl.deleteDept.addEventListener("click", ogDeleteDept);
ogEl.drawerSave.addEventListener("click", ogSaveDrawer);
ogEl.drawerCancel.addEventListener("click", ogCloseDrawer);
ogEl.veil.addEventListener("click", ogCloseDrawer);
ogEl.deptSave.addEventListener("click", ogSaveDept);
ogEl.deptCancel.addEventListener("click", () => { ogEl.modal.hidden = true; });
document.addEventListener("keydown", e => {
  if (e.key !== "Escape") return;
  if (!ogEl.drawer.hidden) ogCloseDrawer();
  if (!ogEl.modal.hidden) ogEl.modal.hidden = true;
});
