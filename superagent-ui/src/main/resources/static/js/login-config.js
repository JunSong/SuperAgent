// SuperAgent UI — System Settings → Login Configuration (admin).
"use strict";

// Four views: sign-in methods, two-step verification and code limits share one form and Save; SSO (OIDC) is its own form.
const loginTabBar = document.getElementById("loginTabs");

function showLoginTab(tab) {
  loginTabBar.querySelectorAll("[data-login-tab]").forEach(button => {
    const on = button.dataset.loginTab === tab;
    button.classList.toggle("is-active", on);
    button.setAttribute("aria-selected", String(on));
  });
  document.querySelectorAll("[data-login-panel]").forEach(panel => {
    panel.hidden = panel.dataset.loginPanel !== tab;
  });
  // The login form holds the methods and limits panels; the SSO panel is its own form underneath.
  if (lcel.form) lcel.form.hidden = tab === "sso";
  if (ssoEl.form) ssoEl.form.hidden = tab !== "sso";
}

loginTabBar.addEventListener("click", event => {
  const button = event.target.closest("[data-login-tab]");
  if (button) showLoginTab(button.dataset.loginTab);
});

Object.assign(api, {
  getLoginSettings: () => fetch("/api/v1/settings/login").then(r => r.json()),
  updateLoginSettings: body => fetch("/api/v1/settings/login", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(async r => {
    const d = await r.json().catch(() => ({}));
    if (!r.ok) throw new Error(d.message || L("common.saveFailed"));
    return d;
  }),
  getSsoSettings: () => fetch("/api/v1/settings/login/sso").then(r => r.json()),
  saveSsoOidc: body => fetch("/api/v1/settings/login/sso/oidc", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(async r => {
    const d = await r.json().catch(() => ({}));
    if (!r.ok) throw new Error(d.message || L("common.saveFailed"));
    return d;
  }),
});

const lcel = {
  form: document.getElementById("loginConfigForm"),
  passwordEnabled: document.getElementById("lcPasswordEnabled"),
  phoneEnabled: document.getElementById("lcPhoneEnabled"),
  phoneHint: document.getElementById("lcPhoneHint"),
  forceSso: document.getElementById("lcForceSso"),
  ssoHint: document.getElementById("lcSsoHint"),
  goSso: document.getElementById("lcGoSso"),
  forceMfa: document.getElementById("lcForceMfa"),
  codeTtl: document.getElementById("lcCodeTtl"),
  resendInterval: document.getElementById("lcResendInterval"),
  dailyLimit: document.getElementById("lcDailyLimit"),
  error: document.getElementById("lcError"),
  saveBtn: document.getElementById("lcSaveBtn"),
  status: document.getElementById("lcStatus"),
};

const ssoEl = {
  form: document.getElementById("ssoForm"),
  methods: document.getElementById("ssoMethods"),
  fields: document.getElementById("ssoOidcFields"),
  callbackField: document.getElementById("ssoCallbackField"),
  callback: document.getElementById("ssoCallback"),
  enabled: document.getElementById("ssoEnabled"),
  enableHint: document.getElementById("ssoEnableHint"),
  error: document.getElementById("ssoError"),
  saveBtn: document.getElementById("ssoSaveBtn"),
  status: document.getElementById("ssoStatus"),
};

let loginData = null;
let ssoData = null;

/** Whether any SSO method is configured, switched on and usable now. */
function ssoReady() {
  return !!(ssoData && (ssoData.methods || []).some(m => m.ready));
}

function renderLoginConfig(data) {
  if (!data || !lcel.form) return;
  loginData = data;
  const smsVerified = data.smsVerified === true;
  lcel.passwordEnabled.checked = data.passwordEnabled !== false;
  lcel.phoneEnabled.checked = data.phoneEnabled === true;
  // Phone sign-in sends through the SMS provider: it can only be turned on once a test message went through.
  lcel.phoneEnabled.disabled = !smsVerified && !(data.phoneEnabled === true);
  lcel.phoneHint.hidden = smsVerified;
  // Only SSO sign-in can be turned on once some SSO method is configured (and stays clickable to turn it off).
  const ready = ssoReady();
  lcel.forceSso.checked = data.ssoForced === true;
  lcel.forceSso.disabled = !ready && !(data.ssoForced === true);
  lcel.ssoHint.hidden = ready;
  lcel.forceMfa.checked = data.mfaForced === true;
  lcel.codeTtl.value = data.codeTtlMinutes ?? 5;
  lcel.resendInterval.value = data.resendIntervalSeconds ?? 60;
  lcel.dailyLimit.value = data.dailyLimit ?? 10;
}

/** One SSO method in the SSO tab: its name, where it is configured and whether it is ready. */
function ssoMethodRow(m) {
  const row = document.createElement("div");
  row.className = "sso-method";
  const name = document.createElement("b");
  name.textContent = m.label || m.provider;
  row.appendChild(name);
  if (m.inOfficeSuite) {
    const link = document.createElement("a");
    link.href = "#office-suites";
    link.className = "link-btn";
    link.textContent = L("lc.ssoInOfficeSuites");
    row.appendChild(link);
  } else {
    const note = document.createElement("span");
    note.className = "sso-method__note";
    note.textContent = L("lc.ssoBelow");
    row.appendChild(note);
  }
  const state = document.createElement("span");
  state.className = "sso-method__state" + (m.ready ? " is-ready" : "");
  state.textContent = L(m.ready ? "lc.ssoReady" : "lc.ssoNotReady");
  row.appendChild(state);
  return row;
}

function renderSsoFields(fields) {
  ssoEl.fields.replaceChildren();
  (fields || []).forEach(f => {
    const label = document.createElement("label");
    label.className = "field";
    const span = document.createElement("span");
    span.textContent = f.label;
    const input = document.createElement("input");
    input.type = f.secret ? "password" : "text";
    input.autocomplete = f.secret ? "new-password" : "off";
    input.dataset.key = f.key;
    input.dataset.required = String(!!f.required);
    input.dataset.secret = String(!!f.secret);
    input.dataset.set = String(!!f.set);
    input.value = f.secret ? "" : (f.value || "");
    if (f.secret && f.set) input.placeholder = L("int.secretKeep");
    input.addEventListener("input", syncSsoEnabled);
    label.append(span, input);
    ssoEl.fields.appendChild(label);
  });
}

/** All required fields filled (a stored secret counts, since the browser never gets it to send back). */
function oidcFieldsComplete() {
  if (!ssoEl.fields) return false;
  return [...ssoEl.fields.querySelectorAll("input[data-key]")].every(inp => {
    if (inp.dataset.required !== "true") return true;
    if (inp.value.trim() !== "") return true;
    return inp.dataset.secret === "true" && inp.dataset.set === "true";
  });
}

function syncSsoEnabled() {
  if (!ssoEl.enabled) return;
  const complete = oidcFieldsComplete();
  // SSO can only be switched on once configured; once on it stays clickable so it can be switched off.
  ssoEl.enabled.disabled = !complete && !ssoEl.enabled.checked;
  ssoEl.enableHint.hidden = complete;
}

function renderSso(data) {
  ssoData = data || null;
  if (!ssoEl.form) return;
  const methods = (data && data.methods) || [];
  ssoEl.methods.replaceChildren(...methods.map(ssoMethodRow));
  const oidc = (data && data.oidc) || { fields: [], enabled: false, callbackUrl: null };
  renderSsoFields(oidc.fields);
  ssoEl.callbackField.hidden = !oidc.callbackUrl;
  ssoEl.callback.value = oidc.callbackUrl || "";
  ssoEl.enabled.checked = oidc.enabled === true;
  syncSsoEnabled();
}

async function loadLoginConfig() {
  if (!lcel.form) return;
  lcel.error.hidden = true;
  lcel.status.textContent = "";
  if (ssoEl.status) ssoEl.status.textContent = "";
  if (ssoEl.error) ssoEl.error.hidden = true;
  try {
    const [res, ssoRes] = await Promise.all([api.getLoginSettings(), api.getSsoSettings()]);
    ssoData = (ssoRes && ssoRes.data) || null;
    renderLoginConfig(res && res.data);
    renderSso(ssoData);
  } catch (e) {
    lcel.error.textContent = e.message || L("common.loadFailed");
    lcel.error.hidden = false;
  }
}

if (lcel.goSso) {
  lcel.goSso.addEventListener("click", () => showLoginTab("sso"));
}

if (lcel.form) {
  lcel.form.addEventListener("submit", async e => {
    e.preventDefault();
    lcel.error.hidden = true;
    lcel.status.textContent = "";
    if (!lcel.passwordEnabled.checked && !lcel.phoneEnabled.checked && !lcel.forceSso.checked) {
      lcel.error.textContent = L("lc.errBothOff");
      lcel.error.hidden = false;
      return;
    }
    lcel.saveBtn.disabled = true;
    try {
      const body = {
        passwordEnabled: lcel.passwordEnabled.checked,
        phoneEnabled: lcel.phoneEnabled.checked,
        ssoForced: lcel.forceSso.checked,
        mfaForced: lcel.forceMfa.checked,
        codeTtlMinutes: Number(lcel.codeTtl.value),
        resendIntervalSeconds: Number(lcel.resendInterval.value),
        dailyLimit: Number(lcel.dailyLimit.value),
      };
      const res = await api.updateLoginSettings(body);
      renderLoginConfig(res && res.data);
      lcel.status.textContent = L("settings.saved");
    } catch (err) {
      lcel.error.textContent = err.message;
      lcel.error.hidden = false;
    } finally {
      lcel.saveBtn.disabled = false;
    }
  });
}

if (ssoEl.form) {
  ssoEl.form.addEventListener("submit", async e => {
    e.preventDefault();
    ssoEl.error.hidden = true;
    ssoEl.status.textContent = "";
    const values = {};
    ssoEl.fields.querySelectorAll("input[data-key]").forEach(inp => { values[inp.dataset.key] = inp.value.trim(); });
    ssoEl.saveBtn.disabled = true;
    try {
      const res = await api.saveSsoOidc({ enabled: ssoEl.enabled.checked, values });
      renderSso(res && res.data);
      if (loginData) renderLoginConfig(loginData); // SSO ready now: "only SSO sign-in" may be turned on
      ssoEl.status.textContent = L("settings.saved");
    } catch (err) {
      ssoEl.error.textContent = err.message;
      ssoEl.error.hidden = false;
    } finally {
      ssoEl.saveBtn.disabled = false;
    }
  });
}
