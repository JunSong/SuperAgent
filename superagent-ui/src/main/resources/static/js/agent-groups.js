// SuperAgent UI — Agent groups: each person's own way of arranging the agents in their sidebar. A label only: a group
// changes no one's access and nothing an agent knows. An agent sits in at most one of a person's groups.
// Classic script sharing one global scope with the others; index.html loads it right after chat.js.
"use strict";

Object.assign(api, {
  listAgentGroups: () => fetch("/api/v1/agents/groups").then(kbJson),
  createAgentGroup: name => kbPost("/api/v1/agents/groups", { name }),
  renameAgentGroup: (id, name) => fetch("/api/v1/agents/groups/" + id, {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ name }),
  }).then(kbJson),
  deleteAgentGroup: id => fetch("/api/v1/agents/groups/" + id, { method: "DELETE" }).then(kbJson),
  placeAgentInGroup: (agentId, groupId) => fetch("/api/v1/agents/" + agentId + "/group", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ groupId }),
  }).then(kbJson),
});

let agentGroups = []; // the signed-in person's groups, in their order

async function refreshAgentGroups() {
  try { agentGroups = (await api.listAgentGroups()) || []; } catch (e) { agentGroups = []; }
  return agentGroups;
}

const groupKey = id => "g:" + id;

/** A group's header in the sidebar: fold, count, and (on hover) rename and remove. */
function agentGroupHeader(g, count) {
  const head = threadGroup(g.name, count, groupKey(g.id));
  head.classList.add("thread-group--mine");
  head.addEventListener("click", () => toggleThreadGroup(groupKey(g.id)));
  const end = head.querySelector(".thread-group__end");
  const more = groupAct("⋯", L("grp.more"), () => openMenu(more, [
    { label: L("grp.rename"), onClick: () => renameGroupInline(head, g) },
    { sep: true },
    { label: L("grp.delete"), danger: true, onClick: () => deleteAgentGroup(g) },
  ]));
  more.classList.add("thread-group__act--always"); // always there, so it's clear the group has actions
  end.prepend(more);
  acceptAgentDrop(head, g.id);
  return head;
}

function groupAct(text, title, fn) {
  const b = document.createElement("button");
  b.type = "button";
  b.className = "thread-group__act";
  b.textContent = text;
  b.title = title;
  b.setAttribute("aria-label", title);
  b.addEventListener("click", e => { e.stopPropagation(); fn(); });
  return b;
}

/** Dropping an agent on a header moves it into that group (null: out of any group). */
function acceptAgentDrop(head, groupId) {
  head.addEventListener("dragover", e => {
    if (!draggedThread || draggedThread.dataset.lead) return;
    e.preventDefault();
    head.classList.add("is-drop");
  });
  head.addEventListener("dragleave", () => head.classList.remove("is-drop"));
  head.addEventListener("drop", e => {
    head.classList.remove("is-drop");
    if (!draggedThread || draggedThread.dataset.lead) return;
    e.preventDefault();
    moveAgentToGroup(draggedThread.dataset.id, groupId);
  });
}

async function moveAgentToGroup(agentId, groupId) {
  try { await api.placeAgentInGroup(agentId, groupId); } catch (e) { showToast(e.message, true); return; }
  await loadAgents();
}

/** A name typed right in the sidebar: Enter saves, Esc or leaving the field gives up. */
function groupNameInput(placeholder, value, onSave) {
  const input = document.createElement("input");
  input.className = "thread__rename-input thread-group__input";
  input.maxLength = 32;
  input.placeholder = placeholder;
  input.value = value || "";
  let done = false;
  const finish = async save => {
    if (done) return;
    done = true;
    const name = input.value.trim();
    if (save && name && name !== value) {
      try { await onSave(name); } catch (e) { showToast(e.message, true); }
    }
    await loadAgents();
  };
  input.addEventListener("keydown", e => {
    if (e.key === "Enter") { e.preventDefault(); finish(true); }
    if (e.key === "Escape") finish(false);
  });
  input.addEventListener("click", e => e.stopPropagation());
  input.addEventListener("blur", () => finish(true));
  return input;
}

function renameGroupInline(head, g) {
  const input = groupNameInput(L("grp.namePlaceholder"), g.name, name => api.renameAgentGroup(g.id, name));
  head.replaceChildren(input);
  input.focus();
  input.select();
}

const grpModal = {
  modal: document.getElementById("groupModal"),
  form: document.getElementById("groupForm"),
  name: document.getElementById("groupName"),
  hint: document.getElementById("groupHint"),
  error: document.getElementById("groupError"),
  submit: document.getElementById("groupSubmit"),
};
let grpModalAgent = null; // the agent to move into the new group once it exists
let groupJustMade = null; // shown in the sidebar even while still empty, until the page reloads

/** The "New group" dialog; {@code agent}: one to put in it right away. */
function openNewGroupModal(agent) {
  grpModalAgent = agent || null;
  grpModal.name.value = "";
  grpModal.error.hidden = true;
  grpModal.hint.hidden = !agent;
  if (agent) grpModal.hint.textContent = L("grp.moveHint", { name: agent.name });
  grpModal.submit.disabled = false;
  grpModal.modal.hidden = false;
  grpModal.name.focus();
}

grpModal.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { grpModal.modal.hidden = true; }));
grpModal.modal.addEventListener("keydown", e => { if (e.key === "Escape") grpModal.modal.hidden = true; });
grpModal.form.addEventListener("submit", async e => {
  e.preventDefault();
  const name = grpModal.name.value.trim();
  if (!name) return;
  grpModal.submit.disabled = true;
  try {
    const g = await api.createAgentGroup(name);
    if (g) groupJustMade = g.id;
    if (grpModalAgent && g) await api.placeAgentInGroup(grpModalAgent.id, g.id);
    grpModal.modal.hidden = true;
    await loadAgents();
  } catch (err) {
    grpModal.error.textContent = err.message;
    grpModal.error.hidden = false;
    grpModal.submit.disabled = false;
  }
});

async function deleteAgentGroup(g) {
  if (!window.confirm(L("grp.deleteConfirm", { name: g.name }))) return;
  try { await api.deleteAgentGroup(g.id); } catch (e) { showToast(e.message, true); return; }
  await loadAgents();
}

/** The ⋯ menu on an agent's row: edit, move to a group (a submenu), delete. */
function agentRowMenu(anchor, a, project) {
  const items = [];
  if (isOwner(a)) items.push({ label: L("common.edit"), onClick: () => openAgentModal(a) });
  if (!project) {
    items.push({ label: L("grp.move"), submenu: () => [
      ...agentGroups.map(g => ({ label: g.name, checked: a.groupId === g.id, onClick: () => moveAgentToGroup(a.id, g.id) })),
      { label: L("grp.none"), checked: !a.groupId, onClick: () => moveAgentToGroup(a.id, null) },
      { sep: true },
      { label: L("grp.newAndMove"), onClick: () => openNewGroupModal(a) },
      ...emptyGroupsItem(),
    ] });
  }
  if (isOwner(a) && !project) {
    items.push({ sep: true }, { label: L("common.delete"), danger: true,
      onClick: () => deleteThread(anchor.closest(".thread"), a) });
  }
  return items;
}

/** Empty groups stay out of the sidebar, so this is where they can be removed (all at once). */
function emptyGroupsItem() {
  const empty = agentGroups.filter(g => !agents.some(x => x.groupId === g.id));
  if (!empty.length) return [];
  return [{ label: L("grp.deleteEmpty", { n: empty.length }), danger: true, onClick: async () => {
    if (!window.confirm(L("grp.deleteEmptyConfirm", { names: empty.map(g => g.name).join("、") }))) return;
    try {
      for (const g of empty) await api.deleteAgentGroup(g.id);
    } catch (e) { showToast(e.message, true); }
    await loadAgents();
  } }];
}

/**
 * A small popup menu under {@code anchor}. Items: {label, onClick, danger, checked}, {label, submenu: () => items}
 * (opens beside it on hover or click) or {sep: true}.
 */
function openMenu(anchor, items) {
  closeGroupMenu();
  const root = menuPanel(items, 0);
  document.body.appendChild(root);
  const r = anchor.getBoundingClientRect();
  root.style.top = Math.min(r.bottom + 4, window.innerHeight - root.offsetHeight - 8) + "px";
  root.style.left = Math.min(Math.max(8, r.left), window.innerWidth - root.offsetWidth - 8) + "px";
  anchor.classList.add("is-open");
  root._anchor = anchor;
  setTimeout(() => document.addEventListener("click", closeGroupMenu, { once: true }), 0);
}

function menuPanel(items, depth) {
  const menu = document.createElement("div");
  menu.className = "group-menu";
  menu.dataset.depth = depth;
  menu.setAttribute("role", "menu");
  menu.addEventListener("click", e => e.stopPropagation());
  items.forEach(it => {
    if (it.sep) {
      const hr = document.createElement("div");
      hr.className = "group-menu__sep";
      menu.appendChild(hr);
      return;
    }
    const b = document.createElement("button");
    b.type = "button";
    b.className = "group-menu__item" + (it.danger ? " is-danger" : "") + (it.submenu ? " has-sub" : "");
    b.setAttribute("role", "menuitem");
    const label = document.createElement("span");
    label.textContent = it.label;
    b.appendChild(label);
    if (it.checked || it.submenu) {
      const mark = document.createElement("span");
      mark.className = "group-menu__mark";
      mark.textContent = it.submenu ? "›" : "✓";
      b.appendChild(mark);
    }
    if (it.submenu) {
      const open = () => openSubmenu(b, it.submenu(), depth + 1);
      b.addEventListener("mouseenter", open);
      b.addEventListener("click", open);
    } else {
      b.addEventListener("mouseenter", () => closeMenusFrom(depth + 1));
      b.addEventListener("click", () => { closeGroupMenu(); it.onClick(); });
    }
    menu.appendChild(b);
  });
  return menu;
}

function openSubmenu(item, items, depth) {
  if (item.classList.contains("is-open") && document.querySelector('.group-menu[data-depth="' + depth + '"]')) return;
  closeMenusFrom(depth);
  item.classList.add("is-open");
  const sub = menuPanel(items, depth);
  document.body.appendChild(sub);
  const r = item.getBoundingClientRect();
  const right = r.right + 4;
  sub.style.left = (right + sub.offsetWidth < window.innerWidth - 8 ? right : Math.max(8, r.left - sub.offsetWidth - 4)) + "px";
  sub.style.top = Math.max(8, Math.min(r.top - 5, window.innerHeight - sub.offsetHeight - 8)) + "px";
}

function closeMenusFrom(depth) {
  document.querySelectorAll(".group-menu").forEach(m => {
    if (Number(m.dataset.depth) >= depth) m.remove();
  });
  document.querySelectorAll(".group-menu").forEach(m => {
    if (Number(m.dataset.depth) === depth - 1) m.querySelectorAll(".is-open").forEach(x => x.classList.remove("is-open"));
  });
}

function closeGroupMenu() {
  document.querySelectorAll(".group-menu").forEach(m => {
    if (m._anchor) m._anchor.classList.remove("is-open");
    m.remove();
  });
}

document.addEventListener("keydown", e => { if (e.key === "Escape") closeGroupMenu(); });
