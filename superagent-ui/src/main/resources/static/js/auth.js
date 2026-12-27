// SuperAgent UI — Session guard and user management.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

// ---------- auth (session guard + user management) ----------
Object.assign(api, {
  me: () => fetch("/api/v1/auth/me"),
  logout: () => fetch("/api/v1/auth/logout", { method: "POST" }),
  listUsers: () => fetch("/api/v1/users").then(r => r.json()),
  createUser: body => fetch("/api/v1/users", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(r => r.json()),
  updateUser: (id, body) => fetch("/api/v1/users/" + id, {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(r => r.json()),
  deleteUser: id => fetch("/api/v1/users/" + id, { method: "DELETE" }),
});


/** Who is signed in: their user id, which owners, members and authors record (not their username). */
let currentUserId = null;
let currentMe = null;

async function initAuth() {
  let res;
  try { res = await api.me(); } catch (e) { window.location.href = "/login"; return false; }
  if (res.status === 401) { window.location.href = "/login"; return false; }
  const me = (await res.json()).data;
  currentUserId = me.id;
  currentMe = me;
  renderAccount();
  if (me.mustChangePassword) { openAccount(true); return false; } // nothing else works until they do: don't boot the app
  loadAvatarVersions(); // other people's pictures, for member lists
  loadPeopleNames();
  refreshReplying(); // restore the sidebar spinners at once after a reload, not on the first poll tick
  // Admin-only sections: hide for non-admins.
  const showAdmin = !!me.admin;
  isAdmin = showAdmin;
  document.getElementById("adminTopNav").hidden = !showAdmin;
  document.getElementById("opsTopNav").hidden = !showAdmin;
  const workerTokensNav = document.getElementById("navWorkerTokens");
  if (workerTokensNav) workerTokensNav.hidden = !(showAdmin && me.org === "superagent");
  // Admins reach the audit log from Admin → Analytics; a member gets their own sign-ins in this menu instead.
  document.getElementById("myAuditLink").hidden = showAdmin;
  return true;
}

// The topbar button (name + company short name) and the card atop the account menu.
function renderAccount() {
  const me = currentMe;
  if (!me) return;
  const shown = me.displayName || me.username || "";
  document.getElementById("currentUser").textContent = shown;
  paintAvatar(document.getElementById("userAvatar"), me.id, shown, me.avatarVersion);
  document.getElementById("ucName").textContent = shown;
  const teams = document.getElementById("ucTeams");
  teams.innerHTML = "";
  (me.teams || []).forEach(t => {
    const span = document.createElement("span");
    span.className = "user-card__team";
    span.textContent = t;
    teams.appendChild(span);
  });
  if (!(me.teams || []).length) teams.innerHTML = '<span class="is-empty">' + L("me.noTeam") + "</span>";
  const company = document.getElementById("ucCompany");
  const full = me.companyName || me.companyShortName;
  company.textContent = full || L("me.noCompany");
  company.classList.toggle("is-empty", !full);
}

// ---- avatars: anyone's picture, or their initial ----
// username → version for everyone with an avatar; loaded once, so lists can show pictures without a request each.
let avatarVersions = {};
Object.assign(api, {
  avatarVersions: () => fetch("/api/v1/avatars").then(r => r.json()),
  setAvatar: data => fetch("/api/v1/account/avatar", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ data }),
  }).then(r => r.json()),
  removeAvatar: () => fetch("/api/v1/account/avatar", { method: "DELETE" }).then(r => r.json()),
  changePassword: (current, next) => fetch("/api/v1/account/password", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ current, next }),
  }).then(r => r.json()),
  listSessions: () => fetch("/api/v1/account/sessions").then(r => r.json()),
  revokeSession: id => fetch("/api/v1/account/sessions/" + encodeURIComponent(id),
    { method: "DELETE" }).then(r => r.json()),
  revokeOtherSessions: () => fetch("/api/v1/account/sessions/revoke-others", { method: "POST" }).then(r => r.json()),
  getMfa: () => fetch("/api/v1/account/mfa").then(r => r.json()),
  startMfa: () => fetch("/api/v1/account/mfa/start", { method: "POST" }).then(r => r.json()),
  confirmMfa: code => fetch("/api/v1/account/mfa/confirm", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ code }),
  }).then(r => r.json()),
  disableMfa: code => fetch("/api/v1/account/mfa/disable", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ code }),
  }).then(r => r.json()),
  inviteMember: body => fetch("/api/v1/users/invitations", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(r => r.json()),
  listInvitations: () => fetch("/api/v1/users/invitations").then(r => r.json()),
  revokeInvitation: id => fetch("/api/v1/users/invitations/" + id, { method: "DELETE" }).then(r => r.json()),
});

// ---- people: owners, creators and members are recorded as user ids; show them by name ----
let peopleNames = {}; // user id → display name
async function loadPeopleNames() {
  try {
    const res = await fetch("/api/v1/directory/users").then(r => r.json());
    peopleNames = Object.fromEntries(((res && res.data) || []).map(p => [p.id, p.displayName || p.username]));
  } catch (e) { /* ids show until names arrive */ }
}
/** A person's name from their user id (the id itself if they're unknown, e.g. removed). */
const personName = id => !id ? "" : id === currentUserId && currentMe ? (currentMe.displayName || currentMe.username)
  : peopleNames[id] || id;

async function loadAvatarVersions() {
  try { const res = await api.avatarVersions(); avatarVersions = (res && res.data) || {}; } catch (e) { return; }
  if (typeof activeAgent !== "undefined" && activeAgent) renderMembers(activeAgent); // drawn before they arrived
}

/** Puts the picture of the user with id {@code username} into {@code box}, or their initial when they have none. */
function paintAvatar(box, username, label, version) {
  const v = version !== undefined ? version : avatarVersions[username];
  box.replaceChildren();
  box.classList.toggle("has-image", !!v);
  if (v) {
    const img = document.createElement("img");
    img.src = "/api/v1/avatars/" + encodeURIComponent(username) + "?v=" + v;
    img.alt = "";
    box.appendChild(img);
  } else {
    box.textContent = (label || username || "?").trim().charAt(0).toUpperCase();
  }
}

// ---- account settings ----
const acel = {
  pane: document.querySelector('[data-pane="account"]'),
  tabs: document.getElementById("acTabs"),
  avatar: document.getElementById("acAvatar"),
  input: document.getElementById("acAvatarInput"),
  remove: document.getElementById("acAvatarRemove"),
  suggest: document.getElementById("acSuggestEnabled"),
  form: document.getElementById("acPasswordForm"),
  none: document.getElementById("acPasswordNone"),
  fields: document.getElementById("acPasswordFields"),
  current: document.getElementById("acCurrent"),
  next: document.getElementById("acNext"),
  confirm: document.getElementById("acConfirm"),
  error: document.getElementById("acError"),
  sessionList: document.getElementById("acSessionList"),
  revokeOthers: document.getElementById("acRevokeOthers"),
  mfaStatus: document.getElementById("acMfaStatus"),
  mfaSetup: document.getElementById("acMfaSetup"),
  mfaSecret: document.getElementById("acMfaSecret"),
  mfaCopy: document.getElementById("acMfaCopy"),
  mfaQr: document.getElementById("acMfaQr"),
  mfaCode: document.getElementById("acMfaCode"),
  mfaError: document.getElementById("acMfaError"),
  mfaConfirm: document.getElementById("acMfaConfirm"),
  mfaRecovery: document.getElementById("acMfaRecovery"),
  mfaRecoveryList: document.getElementById("acMfaRecoveryList"),
  mfaEnable: document.getElementById("acMfaEnable"),
  mfaDisable: document.getElementById("acMfaDisable"),
  mfaDisableRow: document.getElementById("acMfaDisableRow"),
  mfaDisableCode: document.getElementById("acMfaDisableCode"),
  mfaDisableConfirm: document.getElementById("acMfaDisableConfirm"),
};

/** Fills the personal settings page from the signed-in user; run each time the page opens. */
function fillAccountPage(forced) {
  const me = currentMe;
  if (!me || !acel.pane) return;
  acel.tabs.hidden = !!forced; // a forced password change comes first
  document.getElementById("acForced").hidden = !forced;
  renderAccountAvatar();
  acel.fields.hidden = !me.canChangePassword;
  acel.none.hidden = me.canChangePassword;
  acel.none.textContent = L("account.passwordNone");
  [acel.current, acel.next, acel.confirm].forEach(i => { i.value = ""; });
  acel.error.hidden = true;
  if (acel.suggest) {
    api.chatSuggestEnabled().then(res => {
      const on = !!(res && res.code === "ok" && res.data && res.data.enabled);
      acel.suggest.checked = on;
      if (typeof chatSuggestSetEnabled === "function") chatSuggestSetEnabled(on);
    }).catch(() => {});
  }
  loadAccountSessions();
  loadMfa();
}

/** Entering the page from the view router; a refresh may name a tab (#account/security). */
function loadAccountPage(tab) {
  const forced = acel.pane.classList.contains("is-forced");
  fillAccountPage(forced);
  showAccountTab(forced ? "account" : (tab || "account"));
}

/**
 * Opens personal settings: a page of its own. {@code forced}: a password someone else set, to be replaced before
 * anything else (only that form shows; the page is visible even before the app boots).
 */
function openAccount(forced, tab) {
  acel.pane.classList.toggle("is-forced", !!forced);
  if (forced) {
    fillAccountPage(true);
    showAccountTab("account");
    setView("account");
    return;
  }
  setView("account");
  if (tab) showAccountTab(tab);
}

async function loadAccountSessions() {
  const res = await api.listSessions().catch(() => null);
  const rows = (res && res.data) || [];
  acel.revokeOthers.hidden = rows.filter(s => !s.current).length === 0;
  acel.sessionList.replaceChildren(...rows.map(accountSessionRow));
}

function accountSessionRow(s) {
  const row = document.createElement("div");
  row.className = "token-row";
  const what = document.createElement("span");
  what.className = "token-row__what";
  const last = s.lastSeen ? new Date(s.lastSeen).toLocaleString() : "—";
  what.textContent = (s.device || "unknown") + " · " + (s.ip || "—") + " · "
    + L("account.sessionLine", { login: new Date(s.loginAt).toLocaleString(), last });
  row.appendChild(what);
  if (s.current) {
    const here = document.createElement("span");
    here.className = "token-row__state";
    here.textContent = L("account.sessionCurrent");
    row.appendChild(here);
  } else {
    const out = document.createElement("button");
    out.type = "button";
    out.className = "link-btn link-btn--danger";
    out.textContent = L("account.signOut");
    out.addEventListener("click", async () => {
      await api.revokeSession(s.id).catch(() => null);
      await loadAccountSessions();
    });
    row.appendChild(out);
  }
  return row;
}

acel.revokeOthers.addEventListener("click", async () => {
  await api.revokeOtherSessions().catch(() => null);
  await loadAccountSessions();
});

function renderAccountAvatar() {
  const me = currentMe;
  paintAvatar(acel.avatar, me.id, me.displayName || me.username, me.avatarVersion);
  acel.remove.hidden = !me.avatarVersion;
}

function avatarChanged(version) {
  currentMe.avatarVersion = version || null;
  if (version) avatarVersions[currentMe.id] = version; else delete avatarVersions[currentMe.id];
  renderAccount();
  renderAccountAvatar();
  if (activeAgent) renderMembers(activeAgent);
}

/** Center-crops to a square and scales to 256px, so any photo becomes a small avatar. */
function squareAvatar(file) {
  return new Promise((resolve, reject) => {
    const img = new Image();
    const url = URL.createObjectURL(file);
    img.onload = () => {
      const side = Math.min(img.naturalWidth, img.naturalHeight);
      const canvas = document.createElement("canvas");
      canvas.width = canvas.height = 256;
      canvas.getContext("2d").drawImage(img, (img.naturalWidth - side) / 2, (img.naturalHeight - side) / 2,
        side, side, 0, 0, 256, 256);
      URL.revokeObjectURL(url);
      resolve(canvas.toDataURL("image/png").split(",")[1]);
    };
    img.onerror = () => { URL.revokeObjectURL(url); reject(new Error(L("account.badImage"))); };
    img.src = url;
  });
}

function showAccountTab(tab) {
  if (!acel.tabs) return;
  showPageTab("acTabs", "data-ac-tab", "data-ac-panel", "account", tab);
  if (tab === "proxy") renderProxyConfirmPanel(document.getElementById("acProxyBody"), "");
  if (tab === "memory") umemLoad();
}
acel.tabs.addEventListener("click", e => {
  const b = e.target.closest("[data-ac-tab]");
  if (b && !acel.pane.classList.contains("is-forced")) showAccountTab(b.dataset.acTab);
});

// My usage and My computer sit in the avatar menu: following a link closes the menu like any other item.
["myUsageLink", "myComputersLink"].forEach(id => document.getElementById(id).addEventListener("click", () => {
  document.getElementById("userMenu").classList.remove("is-open");
  document.activeElement.blur();
}));

document.getElementById("accountBtn").addEventListener("click", () => {
  document.getElementById("userMenu").classList.remove("is-open");
  document.activeElement.blur(); // the menu stays open while it holds focus
  setView("account");
});
acel.input.addEventListener("change", async () => {
  const file = acel.input.files && acel.input.files[0];
  acel.input.value = "";
  if (!file) return;
  try {
    const res = await api.setAvatar(await squareAvatar(file));
    if (!res || res.data == null) throw new Error((res && res.message) || L("account.avatarFailed"));
    avatarChanged(res.data);
    showToast(L("account.avatarSaved"), false);
  } catch (e) { showToast(e.message, true); }
});
acel.remove.addEventListener("click", async () => {
  const res = await api.removeAvatar().catch(() => null);
  if (!res || res.code !== "ok") { showToast((res && res.message) || L("account.avatarFailed"), true); return; }
  avatarChanged(null);
});
if (acel.suggest) {
  acel.suggest.addEventListener("change", async () => {
    const want = acel.suggest.checked;
    try {
      const res = await api.chatSuggestEnabledSave(want);
      if (!res || res.code !== "ok" || !res.data) throw new Error("save failed");
      const on = !!res.data.enabled;
      acel.suggest.checked = on;
      if (typeof chatSuggestSetEnabled === "function") chatSuggestSetEnabled(on);
    } catch (e) {
      acel.suggest.checked = !want;
    }
  });
}
acel.form.addEventListener("submit", async e => {
  e.preventDefault();
  const fail = msg => { acel.error.textContent = msg; acel.error.hidden = false; };
  acel.error.hidden = true;
  if (acel.next.value.length < 8) return fail(L("account.tooShort"));
  if (acel.next.value !== acel.confirm.value) return fail(L("account.mismatch"));
  const res = await api.changePassword(acel.current.value, acel.next.value).catch(() => null);
  if (!res || res.code !== "ok") return fail((res && res.message) || L("account.passwordFailed"));
  [acel.current, acel.next, acel.confirm].forEach(i => { i.value = ""; });
  if (acel.pane.classList.contains("is-forced")) { window.location.reload(); return; } // now the app opens
  showToast(L("account.passwordSaved"), false);
});

document.getElementById("logoutBtn").addEventListener("click", async () => {
  try { await api.logout(); } catch (e) { /* ignore */ }
  window.location.href = "/login";
});

// --- users admin ---
// Two tabs: everyone who can sign in, and the organisation (read-only — it's kept by an external directory and
// recorded on the users). Adding someone is just a username + password, or a pre-registered phone number.
const ROLE_LABEL = { ADMIN: "users.roleAdmin", USER: "users.roleUser", GUEST: "users.roleGuest" };
const uel = {
  rows: document.getElementById("userRows"),
  empty: document.getElementById("usersEmpty"),
  search: document.getElementById("userSearch"),
  addBtn: document.getElementById("addUserBtn"),
  modal: document.getElementById("userModal"),
  form: document.getElementById("userForm"),
  title: document.getElementById("userModalTitle"),
  username: document.getElementById("ufUsername"),
  displayName: document.getElementById("ufDisplayName"),
  phone: document.getElementById("ufPhone"),
  email: document.getElementById("ufEmail"),
  password: document.getElementById("ufPassword"),
  passwordLabel: document.getElementById("ufPasswordLabel"),
  role: document.getElementById("ufRole"),
  hint: document.getElementById("ufHint"),
  submit: document.getElementById("ufSubmit"),
  identitiesField: document.getElementById("ufIdentitiesField"),
  identities: document.getElementById("ufIdentities"),
  identityProvider: document.getElementById("ufIdentityProvider"),
  identityExternalId: document.getElementById("ufIdentityExternalId"),
  identityBind: document.getElementById("ufIdentityBind"),
};
let allUsers = [];
let userIdentities = [];
let editingUser = null;      // null = adding

Object.assign(api, {
  handoverPreview: body => fetch("/api/v1/admin/handover/preview", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body)
  }).then(r => r.json()),
  handoverExecute: body => fetch("/api/v1/admin/handover", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body)
  }).then(r => r.json()),
  listIdentities: userId => fetch("/api/v1/users/" + userId + "/identities").then(r => r.json()),
  bindIdentity: (userId, body) => fetch("/api/v1/users/" + userId + "/identities", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body)
  }).then(r => r.json()),
  unbindIdentity: (userId, provider) => fetch("/api/v1/users/" + userId + "/identities?provider="
    + encodeURIComponent(provider), { method: "DELETE" }).then(r => r.json()),
});

async function loadUsers() {
  const [usersRes] = await Promise.all([api.listUsers().catch(() => null), loadUserQuotas()]);
  allUsers = (usersRes && usersRes.data) || [];
  renderUsers();
}

const userLabel = u => u.displayName || u.username;

function renderUsers() {
  const q = uel.search.value.trim().toLowerCase();
  const shown = allUsers.filter(u => !q || [u.username, u.displayName, u.phone].some(v => (v || "").toLowerCase().includes(q)));
  uel.rows.replaceChildren(...shown.map(userRow));
  uel.empty.hidden = shown.length > 0;
  uel.empty.textContent = L(allUsers.length ? "users.noMatch" : "users.empty");
}
uel.search.addEventListener("input", renderUsers);

// ---- external identities (edit mode) ----

function renderIdentities() {
  if (!userIdentities.length) {
    const empty = document.createElement("span");
    empty.className = "identity-list__empty";
    empty.textContent = L("users.identityEmpty");
    uel.identities.replaceChildren(empty);
    return;
  }
  uel.identities.replaceChildren(...userIdentities.map(i => {
    const row = document.createElement("div");
    row.className = "identity-list__row";
    const id = document.createElement("span");
    id.textContent = i.displayName ? i.displayName + " · " + i.externalId : i.externalId;
    id.title = i.externalId;
    const provider = document.createElement("span");
    provider.className = "identity-list__provider";
    provider.textContent = i.provider;
    row.append(id, provider, linkBtn(L("users.identityUnbind"), () => unbindIdentity(i), "link-btn--danger"));
    return row;
  }));
}

async function loadIdentities(userId) {
  const res = await api.listIdentities(userId).catch(() => null);
  if (!editingUser || editingUser.id !== userId) return; // another user was opened meanwhile
  userIdentities = (res && res.data) || [];
  renderIdentities();
}

async function unbindIdentity(identity) {
  if (!editingUser) return;
  const res = await api.unbindIdentity(editingUser.id, identity.provider).catch(() => null);
  if (!res || res.code !== "ok") {
    showToast((res && res.message) || L("users.identityUnbindFailed"), true);
    return;
  }
  await loadIdentities(editingUser.id);
}

uel.identityBind.addEventListener("click", async () => {
  if (!editingUser) return;
  const provider = uel.identityProvider.value.trim();
  const externalId = uel.identityExternalId.value.trim();
  if (!provider || !externalId) { showToast(L("users.identityRequired"), true); return; }
  uel.identityBind.disabled = true;
  try {
    const res = await api.bindIdentity(editingUser.id, { provider, externalId }).catch(() => null);
    if (!res || !res.data) { showToast((res && res.message) || L("users.identityBindFailed"), true); return; }
    uel.identityExternalId.value = "";
    await loadIdentities(editingUser.id);
  } finally {
    uel.identityBind.disabled = false;
  }
});

function userRow(u) {
  const tr = document.createElement("tr");
  const builtIn = u.source === "CONFIG";

  const tdUser = document.createElement("td");
  tdUser.className = "c-name";
  tdUser.textContent = userLabel(u);
  const sub = u.source === "PHONE" ? u.phone : u.displayName ? u.username : null;
  if (sub) { const d = document.createElement("small"); d.textContent = sub; tdUser.appendChild(d); }

  const tdLogin = document.createElement("td");
  tdLogin.className = "kb-list__meta";
  tdLogin.textContent = L(builtIn ? "users.loginConfig" : u.source === "PHONE" ? "users.loginPhone" : "users.loginLocal");
  if (u.lastLoginMethod === "phone" || u.lastLoginMethod === "password") {
    const last = document.createElement("small");
    last.style.display = "block";
    last.textContent = L("users.lastLogin." + u.lastLoginMethod);
    tdLogin.appendChild(last);
  }

  const tdRole = document.createElement("td");
  tdRole.textContent = L((u.roles || []).includes("ADMIN") ? ROLE_LABEL.ADMIN : ROLE_LABEL.USER);

  const tdStatus = document.createElement("td");
  const st = document.createElement("span");
  st.className = "status" + (u.enabled ? " is-connected" : "");
  const dot = document.createElement("span"); dot.className = "status__dot";
  st.append(dot, document.createTextNode(L(!u.enabled ? "users.disabled" : "users.enabled")));
  tdStatus.appendChild(st);

  const tdActions = document.createElement("td");
  const cell = document.createElement("div");
  cell.className = "cell-actions";
  if (!builtIn) {
    cell.append(
      linkBtn(L("common.edit"), () => openUserModal(u), "link-btn--muted"),
      linkBtn(L("users.handover"), () => openHandoverModal(u), "link-btn--muted"),
      linkBtn(u.enabled ? L("users.disable") : L("users.enable"), () => toggleUser(u), "link-btn--muted"),
      linkBtn(L("common.delete"), () => deleteUser(u), "link-btn--danger"));
  }
  tdActions.appendChild(cell);

  tr.append(tdUser, tdLogin, tdRole, tdStatus, quotaCell(u), tdActions);
  return tr;
}

async function toggleUser(u) {
  try { await api.updateUser(u.id, { enabled: !u.enabled }); } catch (e) { /* ignore */ }
  await loadUsers();
}
async function deleteUser(u) {
  if (!window.confirm(L("users.deleteConfirm", { name: userLabel(u) }))) return;
  try { await api.deleteUser(u.id); } catch (e) { /* ignore */ }
  await loadUsers();
}

// ---- add / edit ----

// The admin hands a new user a generated password; the user replaces it at the first sign-in.
function generatePassword() {
  const letters = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
  const digits = "23456789";
  const all = letters + digits;
  const rnd = n => {
    const a = new Uint32Array(1);
    crypto.getRandomValues(a);
    return a[0] % n;
  };
  const chars = [letters[rnd(letters.length)], digits[rnd(digits.length)]];
  while (chars.length < 12) chars.push(all[rnd(all.length)]);
  for (let i = chars.length - 1; i > 0; i--) {
    const j = rnd(i + 1);
    [chars[i], chars[j]] = [chars[j], chars[i]];
  }
  return chars.join("");
}

function openUserModal(u) {
  editingUser = u;
  uel.title.textContent = L(u ? "users.modalEdit" : "users.modalAdd");
  uel.username.value = u ? u.username : "";
  uel.username.disabled = !!u;
  uel.displayName.value = u && u.displayName ? u.displayName : "";
  uel.phone.value = u && u.phone ? u.phone : "";
  uel.email.value = u && u.email ? u.email : "";
  uel.phone.disabled = false; // an admin may correct or add the number here
  uel.password.type = u ? "password" : "text";
  uel.password.readOnly = !u;
  uel.password.value = u ? "" : generatePassword();
  uel.passwordLabel.textContent = L(u ? "users.fNewPassword" : "users.fPassword");
  uel.password.placeholder = u ? L("users.fNewPasswordPh") : "";
  uel.role.value = u && (u.roles || []).includes("ADMIN") ? "ADMIN" : "USER";
  userIdentities = [];
  uel.identitiesField.hidden = !u;
  uel.identityProvider.value = u ? "wecom" : "";
  uel.identityExternalId.value = "";
  renderIdentities();
  if (u) loadIdentities(u.id);
  uel.hint.textContent = L(u ? "users.phoneEditHint" : "users.addHint");
  uel.hint.hidden = false;
  uel.modal.hidden = false;
  (u ? uel.displayName : uel.username).focus();
}
function closeUserModal() { uel.modal.hidden = true; }
uel.addBtn.addEventListener("click", () => openUserModal(null));
uel.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", closeUserModal));

uel.form.addEventListener("submit", async e => {
  e.preventDefault();
  let body;
  if (editingUser) {
    const phone = uel.phone.value.replace(/[\s\-()（）]/g, "");
    if (phone && !/^\+?\d{6,15}$/.test(phone)) { showToast(L("users.phoneInvalid"), true); return; }
    body = { displayName: uel.displayName.value.trim(), roles: [uel.role.value], phone,
      email: uel.email.value.trim() };
    if (uel.password.value) body.password = uel.password.value;
  } else {
    const username = uel.username.value.trim();
    const phone = uel.phone.value.replace(/[\s\-()（）]/g, "");
    if (!username) { showToast(L("users.usernameRequired"), true); return; }
    if (!/^\+?\d{6,15}$/.test(phone)) { showToast(L("users.phoneInvalid"), true); return; }
    if (!uel.password.value) { showToast(L("users.passwordRequired"), true); return; }
    body = { username, displayName: uel.displayName.value.trim(), phone, password: uel.password.value,
      email: uel.email.value.trim(), roles: [uel.role.value] };
  }
  uel.submit.disabled = true;
  try {
    const res = editingUser ? await api.updateUser(editingUser.id, body) : await api.createUser(body);
    if (!res || !res.data) { showToast((res && res.message) || L("users.saveFailed"), true); return; }
    closeUserModal();
    await loadUsers();
  } catch (err) { showToast(L("users.saveFailed"), true); } finally { uel.submit.disabled = false; }
});

// ---- employee handover ----
const ho = {
  modal: document.getElementById("handoverModal"),
  form: document.getElementById("handoverForm"),
  fromLabel: document.getElementById("hoFromLabel"),
  to: document.getElementById("hoTo"),
  disable: document.getElementById("hoDisable"),
  preview: document.getElementById("hoPreview"),
  warnings: document.getElementById("hoWarnings"),
  error: document.getElementById("hoError"),
  previewBtn: document.getElementById("hoPreviewBtn"),
  submit: document.getElementById("hoSubmit"),
};
let handoverFrom = null;

function openHandoverModal(u) {
  handoverFrom = u;
  ho.fromLabel.textContent = userLabel(u) + " (" + u.username + ")";
  ho.to.replaceChildren();
  const ph = document.createElement("option");
  ph.value = "";
  ph.textContent = L("users.handoverToPh");
  ho.to.appendChild(ph);
  allUsers.filter(x => x.id !== u.id && x.enabled !== false).forEach(x => {
    const o = document.createElement("option");
    o.value = x.username;
    o.textContent = userLabel(x) + " (" + x.username + ")";
    ho.to.appendChild(o);
  });
  ho.disable.checked = true;
  ho.preview.hidden = true;
  ho.warnings.hidden = true;
  ho.warnings.replaceChildren();
  ho.error.hidden = true;
  ho.modal.hidden = false;
}

function closeHandoverModal() {
  ho.modal.hidden = true;
  handoverFrom = null;
}

ho.modal?.querySelectorAll("[data-close]").forEach(el => el.addEventListener("click", closeHandoverModal));

async function runHandoverPreview() {
  if (!handoverFrom || !ho.to.value) {
    showToast(L("users.handoverPickTo"), true);
    return null;
  }
  ho.error.hidden = true;
  const res = await api.handoverPreview({ fromUsername: handoverFrom.username, toUsername: ho.to.value });
  if (!res || !res.data) {
    ho.error.textContent = (res && res.message) || L("users.handoverFailed");
    ho.error.hidden = false;
    return null;
  }
  const d = res.data;
  const tasks = (d.tasks && (d.tasks.running + d.tasks.pending + d.tasks.waiting + d.tasks.needsConfirmation + d.tasks.terminal)) || 0;
  ho.preview.textContent = L("users.handoverSummary", {
    agents: d.agents || 0,
    tasks,
    files: d.files || 0,
    folders: d.folders || 0,
    projects: d.projects || 0,
    skills: d.personalSkills || 0,
    automations: d.automations || 0,
  });
  ho.preview.hidden = false;
  ho.warnings.replaceChildren();
  (d.warnings || []).forEach(w => {
    const li = document.createElement("li");
    li.textContent = w;
    ho.warnings.appendChild(li);
  });
  ho.warnings.hidden = !(d.warnings && d.warnings.length);
  return d;
}

ho.previewBtn?.addEventListener("click", () => { runHandoverPreview().catch(() => showToast(L("users.handoverFailed"), true)); });

ho.form?.addEventListener("submit", async e => {
  e.preventDefault();
  if (!handoverFrom || !ho.to.value) {
    showToast(L("users.handoverPickTo"), true);
    return;
  }
  ho.submit.disabled = true;
  try {
    await runHandoverPreview();
    const res = await api.handoverExecute({
      fromUsername: handoverFrom.username,
      toUsername: ho.to.value,
      disableFromUser: !!ho.disable.checked,
    });
    if (!res || !res.data) {
      showToast((res && res.message) || L("users.handoverFailed"), true);
      return;
    }
    showToast(L("users.handoverDone"));
    closeHandoverModal();
    await loadUsers();
  } catch (err) {
    showToast(L("users.handoverFailed"), true);
  } finally {
    ho.submit.disabled = false;
  }
});

// language switcher
const langSwitch = document.getElementById("langSwitch");
if (langSwitch) {
  const cur = window.I18N.getLang();
  langSwitch.querySelectorAll("[data-lang]").forEach(b => {
    b.classList.toggle("is-active", b.dataset.lang === cur);
    b.addEventListener("click", () => window.I18N.switchTo(b.dataset.lang));
  });
}

// Guard first, then load the app only when authenticated.

// ---- invitations: a one-time link instead of a password the admin invents ----
const ivel = {
  btn: document.getElementById("inviteMemberBtn"),
  modal: document.getElementById("inviteMemberModal"),
  form: document.getElementById("inviteMemberForm"),
  username: document.getElementById("ivUsername"),
  displayName: document.getElementById("ivDisplayName"),
  phone: document.getElementById("ivPhone"),
  error: document.getElementById("ivError"),
  list: document.getElementById("ivList"),
  submit: document.getElementById("ivSubmit"),
};

function openInviteModal() {
  ivel.error.hidden = true;
  ivel.username.value = "";
  ivel.displayName.value = "";
  ivel.phone.value = "";
  ivel.list.replaceChildren();
  ivel.modal.hidden = false;
  ivel.username.focus();
  loadInvitations();
}

async function loadInvitations() {
  const res = await api.listInvitations().catch(() => null);
  const rows = (res && res.data) || [];
  ivel.list.replaceChildren(...rows.map(invitationRow));
}

function invitationRow(inv) {
  const row = document.createElement("div");
  row.className = "token-row";
  const what = document.createElement("span");
  what.className = "token-row__what";
  what.textContent = L("users.inviteListLine", {
    who: inv.displayName || inv.username,
    time: new Date(inv.expiresAt).toLocaleDateString(),
  });
  row.appendChild(what);
  const revoke = document.createElement("button");
  revoke.type = "button";
  revoke.className = "link-btn link-btn--danger";
  revoke.textContent = L("account.revoke");
  revoke.addEventListener("click", async () => {
    await api.revokeInvitation(inv.id).catch(() => null);
    await loadInvitations();
  });
  row.appendChild(revoke);
  return row;
}

ivel.btn.addEventListener("click", openInviteModal);
ivel.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { ivel.modal.hidden = true; }));
ivel.form.addEventListener("submit", async e => {
  e.preventDefault();
  ivel.error.hidden = true;
  ivel.submit.disabled = true;
  try {
    const res = await api.inviteMember({
      username: ivel.username.value.trim(),
      displayName: ivel.displayName.value.trim(),
      phone: ivel.phone.value.trim(),
    }).catch(() => null);
    if (!res || !res.data) {
      ivel.error.textContent = (res && res.message) || L("users.inviteFailed");
      ivel.error.hidden = false;
      return;
    }
    const link = location.origin + "/login#invite=" + encodeURIComponent(res.data.token);
    const row = document.createElement("div");
    row.className = "token-row token-row--secret";
    const input = document.createElement("input");
    input.type = "text";
    input.readOnly = true;
    input.className = "token-row__secret";
    input.value = link;
    const copy = document.createElement("button");
    copy.type = "button";
    copy.className = "btn btn--sm";
    copy.textContent = L("account.copy");
    copy.addEventListener("click", async () => {
      try { await navigator.clipboard.writeText(link); copy.textContent = L("account.copied"); } catch (err) { input.select(); }
    });
    row.append(input, copy);
    ivel.list.prepend(row);
    ivel.username.value = "";
    ivel.displayName.value = "";
    ivel.phone.value = "";
    await loadInvitations();
  } finally {
    ivel.submit.disabled = false;
  }
});

// ---- two-step verification (authenticator app) ----
let mfaRequired = false; // the company requires everyone to have it: it can't be turned off here
async function loadMfa() {
  const res = await api.getMfa().catch(() => null);
  const status = (res && res.data) || { enabled: false, pending: false, required: false };
  mfaRequired = !!status.required;
  acel.mfaStatus.textContent = L(status.enabled
    ? (mfaRequired ? "account.mfaOnRequired" : "account.mfaOn")
    : (mfaRequired ? "account.mfaOffRequired" : "account.mfaOff"));
  acel.mfaEnable.hidden = status.enabled;
  acel.mfaDisable.hidden = !status.enabled || mfaRequired;
  acel.mfaSetup.hidden = true;
  if (acel.mfaQr) {
    acel.mfaQr.hidden = true;
    acel.mfaQr.replaceChildren();
  }
  acel.mfaDisableRow.hidden = true;
  acel.mfaError.hidden = true;
}

acel.mfaEnable.addEventListener("click", async () => {
  acel.mfaError.hidden = true;
  const res = await api.startMfa().catch(() => null);
  if (!res || !res.data) {
    acel.mfaError.textContent = L("account.mfaFailed");
    acel.mfaError.hidden = false;
    return;
  }
  acel.mfaSecret.value = res.data.secret || "";
  const uri = res.data.otpauthUri || "";
  acel.mfaQr.innerHTML = typeof qrSvg === "function" && uri ? qrSvg(uri) : "";
  acel.mfaQr.hidden = !acel.mfaQr.innerHTML;
  acel.mfaRecovery.hidden = true;
  acel.mfaRecoveryList.replaceChildren();
  acel.mfaSetup.hidden = false;
  acel.mfaCode.value = "";
  acel.mfaCode.focus();
});

acel.mfaCopy.addEventListener("click", async () => {
  try {
    await navigator.clipboard.writeText(acel.mfaSecret.value);
    acel.mfaCopy.textContent = L("account.copied");
  } catch (e) {
    acel.mfaSecret.select();
  }
});

acel.mfaConfirm.addEventListener("click", async () => {
  acel.mfaError.hidden = true;
  const res = await api.confirmMfa(acel.mfaCode.value.trim()).catch(() => null);
  if (!res || !res.data) {
    acel.mfaError.textContent = L("account.mfaFailed");
    acel.mfaError.hidden = false;
    return;
  }
  acel.mfaRecoveryList.replaceChildren(...((res.data.recoveryCodes || []).map(code => {
    const row = document.createElement("div");
    row.className = "token-row";
    const span = document.createElement("span");
    span.className = "token-row__what";
    span.textContent = code;
    row.appendChild(span);
    return row;
  })));
  acel.mfaRecovery.hidden = false;
  acel.mfaStatus.textContent = L(mfaRequired ? "account.mfaOnRequired" : "account.mfaOn");
  acel.mfaEnable.hidden = true;
  acel.mfaDisable.hidden = mfaRequired;
});

acel.mfaDisable.addEventListener("click", () => {
  acel.mfaDisableRow.hidden = !acel.mfaDisableRow.hidden;
  if (!acel.mfaDisableRow.hidden) {
    acel.mfaDisableCode.value = "";
    acel.mfaDisableCode.focus();
  }
});

acel.mfaDisableConfirm.addEventListener("click", async () => {
  const res = await api.disableMfa(acel.mfaDisableCode.value.trim()).catch(() => null);
  if (!res || res.code !== "ok") {
    acel.mfaError.textContent = L("account.mfaFailed");
    acel.mfaError.hidden = false;
    return;
  }
  await loadMfa();
});
