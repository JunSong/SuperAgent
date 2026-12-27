// SuperAgent login — phone verification code (default tab) and username/password.
(function () {
  "use strict";

  const t = (k, v) => window.I18N.t(k, v);

  // The bundled mark is a static file, so editing it shows at once; a company's own logo replaces it when one is set.
  const brandLogo = document.getElementById("brandLogo");
  if (brandLogo) {
    fetch("/api/v1/branding/custom", { credentials: "same-origin" })
      .then(r => (r.ok ? r.json() : null))
      .then(j => { if (j && j.data === true) brandLogo.src = "/api/v1/branding/logo"; })
      .catch(() => {});
  }

  // language switcher
  const langSwitch = document.getElementById("langSwitch");
  if (langSwitch) {
    const cur = window.I18N.getLang();
    langSwitch.querySelectorAll("[data-lang]").forEach(b => {
      b.classList.toggle("is-active", b.dataset.lang === cur);
      b.addEventListener("click", () => window.I18N.switchTo(b.dataset.lang));
    });
  }

  const tabs = document.getElementById("methodTabs");
  const tabPhone = document.getElementById("tabPhone");
  const tabPassword = document.getElementById("tabPassword");
  const allDisabledHint = document.getElementById("allDisabledHint");
  const panels = document.querySelectorAll("[data-panel]");

  const phNumber = document.getElementById("phNumber");
  const phCode = document.getElementById("phCode");
  const phSend = document.getElementById("phSend");
  const phSentHint = document.getElementById("phSentHint");
  const pwOrg = document.getElementById("pwOrg");
  const pwUsername = document.getElementById("pwUsername");
  const pwPassword = document.getElementById("pwPassword");
  const rsNumber = document.getElementById("rsNumber");
  const rsCode = document.getElementById("rsCode");
  const rsNext = document.getElementById("rsNext");
  const rsSend = document.getElementById("rsSend");
  const rsSentHint = document.getElementById("rsSentHint");
  const rsError = document.getElementById("rsError");

  const fieldErrors = {
    phNumber: { input: phNumber, el: document.getElementById("phNumberError") },
    phCode: { input: phCode, el: document.getElementById("phCodeError") },
    pwOrg: { input: pwOrg, el: document.getElementById("pwOrgError") },
    pwUsername: { input: pwUsername, el: document.getElementById("pwUsernameError") },
    pwPassword: { input: pwPassword, el: document.getElementById("pwPasswordError") },
    rsNumber: { input: rsNumber, el: document.getElementById("rsNumberError") },
    rsCode: { input: rsCode, el: document.getElementById("rsCodeError") },
    rsNext: { input: rsNext, el: document.getElementById("rsNextError") },
  };

  function setFieldError(key, msg) {
    const f = fieldErrors[key];
    if (!f || !f.el) return;
    f.el.textContent = msg || "";
    f.el.hidden = !msg;
    if (f.input) f.input.classList.toggle("is-invalid", !!msg);
  }

  function clearFieldErrors() {
    Object.keys(fieldErrors).forEach(k => setFieldError(k, ""));
    if (phSentHint) { phSentHint.textContent = ""; phSentHint.hidden = true; }
  }

  Object.entries(fieldErrors).forEach(([key, f]) => {
    if (f.input) f.input.addEventListener("input", () => setFieldError(key, ""));
  });

  let activeMethod = "phone";
  let enabledMethods = { phone: true, password: true };

  function setMethod(method) {
    activeMethod = method;
    tabs.querySelectorAll(".tab").forEach(b => b.classList.toggle("is-active", b.dataset.method === method));
    panels.forEach(p => { p.hidden = p.dataset.panel !== method; });
    clearFieldErrors();
  }

  function applyLoginOptions(opts) {
    const phoneOn = opts ? opts.phoneEnabled !== false : true;
    const passwordOn = opts ? opts.passwordEnabled !== false : true;
    enabledMethods = { phone: phoneOn, password: passwordOn };
    tabPhone.hidden = !phoneOn;
    tabPassword.hidden = !passwordOn;
    const none = !phoneOn && !passwordOn;
    methodsNone = none;
    tabs.hidden = none;
    ssoOrgField.hidden = !none;
    if (none) {
      panels.forEach(p => { p.hidden = true; });
      allDisabledHint.hidden = true;
      loadSso();
      return;
    }
    allDisabledHint.hidden = true;
    // Phone tab is default when enabled; fall back to password when phone is turned off.
    if (phoneOn) {
      setMethod("phone");
      phNumber.focus();
    } else {
      setMethod("password");
      (pwOrg.value ? pwUsername : pwOrg).focus();
    }
  }

  tabs.addEventListener("click", e => {
    const b = e.target.closest(".tab");
    if (b && !b.hidden) setMethod(b.dataset.method);
  });

  // Default to phone sign-in tab on load, then refine from the server's login configuration switches.
  setMethod("phone");

  const ORG_KEY = "sa.org";
  const remembered = (() => { try { return localStorage.getItem(ORG_KEY) || ""; } catch (e) { return ""; } })();
  pwOrg.value = new URLSearchParams(window.location.search).get("org") || remembered;

  const orgQuery = pwOrg.value.trim() ? "?org=" + encodeURIComponent(pwOrg.value.trim().toLowerCase()) : "";
  fetch("/api/v1/auth/login-options" + orgQuery)
    .then(r => r.json())
    .then(d => { if (d && d.data) applyLoginOptions(d.data); })
    .catch(() => { /* keep both tabs visible when unreachable */ });

  // --- phone code sign-in ---
  phSend.addEventListener("click", async () => {
    clearFieldErrors();
    const phone = phNumber.value.trim();
    if (!phone) {
      setFieldError("phNumber", t("login.errNoPhone"));
      phNumber.focus();
      return;
    }
    try {
      const res = await fetch("/api/v1/auth/phone/code", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ phone }),
      });
      const d = await res.json().catch(() => ({}));
      if (res.ok) {
        if (phSentHint) {
          phSentHint.textContent = d.message || (d.data && d.data.message) || t("login.codeSentHint");
          phSentHint.hidden = false;
        }
        startCountdown(phSend);
        phCode.focus();
      } else {
        setFieldError("phNumber", d.message || t("login.errSendFailed"));
      }
    } catch (e) {
      setFieldError("phNumber", t("login.errNetwork"));
    }
  });

  document.getElementById("phoneForm").addEventListener("submit", async e => {
    e.preventDefault();
    clearFieldErrors();
    const phone = phNumber.value.trim();
    const code = phCode.value.trim();
    if (!phone) {
      setFieldError("phNumber", t("login.errNoPhone"));
      phNumber.focus();
      return;
    }
    if (!code) {
      setFieldError("phCode", t("login.errNoCode"));
      phCode.focus();
      return;
    }
    const btn = document.getElementById("phSubmit");
    btn.disabled = true;
    try {
      const res = await fetch("/api/v1/auth/phone/login", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ phone, code }),
      });
      if (res.ok) {
        const d = await res.json().catch(() => ({}));
        if (d && d.data && d.data.mfaRequired) {
          showMfa();
          return;
        }
        if (d && d.data && d.data.mfaEnrollRequired) {
          showMfaEnroll();
          return;
        }
        window.location.href = "/";
        return;
      }
      const d = await res.json().catch(() => ({}));
      const msg = d.message || t("login.errCode");
      if (msg.includes("手机号") && !msg.includes("验证码")) {
        setFieldError("phNumber", msg);
      } else {
        setFieldError("phCode", msg);
      }
    } catch (e) {
      setFieldError("phCode", t("login.errNetwork"));
    } finally {
      btn.disabled = false;
    }
  });

  // --- username / password, within an organization (remembered on this browser) ---
  document.getElementById("passwordForm").addEventListener("submit", async e => {
    e.preventDefault();
    clearFieldErrors();
    const org = pwOrg.value.trim().toLowerCase();
    const username = pwUsername.value.trim();
    const password = pwPassword.value;
    if (!org) { setFieldError("pwOrg", t("login.errNoOrg")); pwOrg.focus(); return; }
    if (!username) { setFieldError("pwUsername", t("login.errNoUsername")); pwUsername.focus(); return; }
    if (!password) { setFieldError("pwPassword", t("login.errNoPassword")); pwPassword.focus(); return; }

    const btn = document.getElementById("pwSubmit");
    btn.disabled = true;
    const body = new URLSearchParams();
    body.set("org", org);
    body.set("username", username);
    body.set("password", password);
    try {
      const res = await fetch("/api/v1/auth/login", {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body,
      });
      if (res.ok) {
        try { localStorage.setItem(ORG_KEY, org); } catch (e) { /* not remembered */ }
        const d = await res.json().catch(() => ({}));
        if (d && d.mfaRequired) {
          showMfa();
          return;
        }
        if (d && d.mfaEnrollRequired) {
          showMfaEnroll();
          return;
        }
        window.location.href = "/";
        return;
      }
      const d = await res.json().catch(() => ({}));
      setFieldError("pwPassword", d.message || t("login.errFailed"));
    } catch (e) {
      setFieldError("pwPassword", t("login.errNetwork"));
    } finally {
      btn.disabled = false;
    }
  });

  // --- SSO: what this organization offers besides password and phone ---
  const ssoBox = document.getElementById("ssoBox");
  const ssoButtons = document.getElementById("ssoButtons");
  const ssoError = document.getElementById("ssoError");
  const ssoOrgField = document.getElementById("ssoOrgField");
  const ssoOrgInput = document.getElementById("ssoOrg");
  ssoOrgInput.value = pwOrg.value; // the remembered address, or the one from the URL

  let methodsNone = false; // SSO-only mode: password and phone are both off

  function ssoOrg() {
    return (ssoOrgInput.value || "").trim().toLowerCase();
  }

  async function loadSso() {
    const org = ssoOrg();
    ssoError.hidden = true;
    if (!org) {
      ssoButtons.replaceChildren();
      ssoBox.hidden = !methodsNone;
      if (methodsNone) {
        allDisabledHint.textContent = t("login.ssoNeedsOrg");
        allDisabledHint.hidden = false;
      } else {
        allDisabledHint.hidden = true;
      }
      return;
    }
    try {
      const res = await fetch("/api/v1/auth/sso/providers?org=" + encodeURIComponent(org)).then(r => r.json());
      const providers = (res && res.data) || [];
      ssoButtons.replaceChildren(...providers.map(p => {
        const link = document.createElement("a");
        link.className = "btn sso-btn";
        link.href = "/api/v1/auth/sso/" + encodeURIComponent(p.provider) + "/start?org=" + encodeURIComponent(org);
        link.textContent = p.label || p.provider;
        return link;
      }));
      const has = providers.length > 0;
      ssoBox.hidden = !(has || methodsNone);
      if (methodsNone) {
        allDisabledHint.textContent = has ? "" : t("login.ssoNone");
        allDisabledHint.hidden = has;
      }
    } catch (e) {
      ssoButtons.replaceChildren();
      ssoBox.hidden = !methodsNone;
      if (methodsNone) {
        allDisabledHint.textContent = t("login.ssoNone");
        allDisabledHint.hidden = false;
      }
    }
  }

  const ssoOutcome = new URLSearchParams(window.location.search).get("sso");
  if (ssoOutcome) {
    const key = { unlinked: "login.ssoUnlinked", disabled: "login.ssoDisabled", failed: "login.ssoFailed",
      nopublic: "login.ssoNoPublic" }[ssoOutcome];
    if (key) {
      ssoError.textContent = t(key);
      ssoError.hidden = false;
      ssoBox.hidden = false;
    }
  }
  pwOrg.addEventListener("change", () => { ssoOrgInput.value = pwOrg.value; loadSso(); });
  pwOrg.addEventListener("blur", () => { ssoOrgInput.value = pwOrg.value; loadSso(); });
  ssoOrgInput.addEventListener("input", loadSso);
  setTimeout(loadSso, 0);

  // --- accepting an invitation: #invite=<token> names the account and asks for a password ---
  (function acceptInvite() {
    const hash = window.location.hash || "";
    const fromHash = hash.startsWith("#invite=") ? decodeURIComponent(hash.substring(8)) : "";
    const token = fromHash || new URLSearchParams(window.location.search).get("invite") || "";
    if (!token) return;
    const form = document.getElementById("inviteForm");
    const who = document.getElementById("inviteWho");
    const next = document.getElementById("ivAcceptNext");
    const confirm = document.getElementById("ivAcceptConfirm");
    const error = document.getElementById("ivAcceptError");
    let username = "";
    fetch("/api/v1/auth/invitations/" + encodeURIComponent(token))
      .then(r => r.json())
      .then(d => {
        const data = d && d.data;
        if (!data) {
          who.textContent = t("login.inviteInvalid");
          return;
        }
        username = data.username;
        who.textContent = t("login.inviteFor", { company: data.company, user: data.displayName || data.username });
        show("invite");
        next.focus();
      })
      .catch(() => { who.textContent = t("login.inviteInvalid"); });
    document.getElementById("ivAcceptBack").addEventListener("click", e => { e.preventDefault(); show("signIn"); });
    form.addEventListener("submit", async e => {
      e.preventDefault();
      error.hidden = true;
      if (!next.value || next.value.length < 8) {
        error.textContent = t("login.errPassword");
        error.hidden = false;
        next.focus();
        return;
      }
      if (next.value !== confirm.value) {
        error.textContent = t("login.inviteMismatch");
        error.hidden = false;
        confirm.focus();
        return;
      }
      const btn = document.getElementById("ivAcceptSubmit");
      btn.disabled = true;
      try {
        const res = await fetch("/api/v1/auth/invitations/accept", {
          method: "POST", headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ token, password: next.value }),
        });
        const d = await res.json().catch(() => null);
        if (!res.ok) {
          error.textContent = (d && d.message) || t("login.inviteFailed");
          error.hidden = false;
          return;
        }
        show("signIn");
        setMethod(enabledMethods.password ? "password" : "phone");
        pwUsername.value = username;
        if (phSentHint) { phSentHint.textContent = t("login.inviteDone"); phSentHint.hidden = false; }
        (pwPassword || next).focus();
      } catch (err) {
        error.textContent = t("login.errNetwork");
        error.hidden = false;
      } finally {
        btn.disabled = false;
      }
    });
  })();

  // --- resetting a forgotten password: the SMS code proves the phone, then a new password ---
  document.getElementById("toReset").addEventListener("click", e => {
    e.preventDefault();
    show("reset");
    clearFieldErrors();
    if (rsError) rsError.hidden = true;
    rsNumber.focus();
  });
  document.getElementById("rsBack").addEventListener("click", e => { e.preventDefault(); show("signIn"); });

  rsSend.addEventListener("click", async () => {
    setFieldError("rsNumber", "");
    const phone = rsNumber.value.trim();
    if (!phone) {
      setFieldError("rsNumber", t("login.errNoPhone"));
      rsNumber.focus();
      return;
    }
    const btn = rsSend;
    btn.disabled = true;
    try {
      const res = await fetch("/api/v1/auth/phone/code", {
        method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ phone }),
      });
      const d = await res.json().catch(() => null);
      if (res.ok) {
        if (rsSentHint) { rsSentHint.textContent = t("login.codeSent"); rsSentHint.hidden = false; }
        startCountdown(btn);
        rsCode.focus();
      } else {
        btn.disabled = false;
        setFieldError("rsNumber", (d && (d.message || (d.data && d.data.message))) || t("login.errSendFailed"));
      }
    } catch (e) {
      btn.disabled = false;
      setFieldError("rsNumber", t("login.errNetwork"));
    }
  });

  document.getElementById("resetForm").addEventListener("submit", async e => {
    e.preventDefault();
    clearFieldErrors();
    if (rsError) rsError.hidden = true;
    const phone = rsNumber.value.trim();
    const code = rsCode.value.trim();
    const next = rsNext.value;
    let bad = false;
    if (!phone) { setFieldError("rsNumber", t("login.errNoPhone")); bad = true; }
    if (!code) { setFieldError("rsCode", t("login.errNoCode")); bad = true; }
    if (!next || next.length < 8) { setFieldError("rsNext", t("login.errPassword")); bad = true; }
    if (bad) return;
    const btn = document.getElementById("rsSubmit");
    btn.disabled = true;
    try {
      const res = await fetch("/api/v1/auth/password/reset", {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ phone, code, next }),
      });
      const d = await res.json().catch(() => null);
      if (res.ok) {
        show("signIn");
        setMethod(enabledMethods.phone ? "phone" : "password");
        phNumber.value = phone;
        if (rsError) rsError.hidden = true;
        if (phSentHint) { phSentHint.textContent = t("login.resetDone"); phSentHint.hidden = false; }
      } else if (rsError) {
        rsError.textContent = (d && d.message) || t("login.resetFailed");
        rsError.hidden = false;
      }
    } catch (err) {
      if (rsError) { rsError.textContent = t("login.errNetwork"); rsError.hidden = false; }
    } finally {
      btn.disabled = false;
    }
  });

  // --- registering an organization ---
  const views = { signIn: document.getElementById("signInView"), reset: document.getElementById("resetView"),
    invite: document.getElementById("inviteView"), mfa: document.getElementById("mfaView"),
    mfaEnroll: document.getElementById("mfaEnrollView"),
    register: document.getElementById("registerView"), done: document.getElementById("registeredView") };
  const show = name => Object.entries(views).forEach(([k, v]) => { v.hidden = k !== name; });

  // --- second factor: a code from the authenticator app (or a recovery code) completes the sign-in ---
  const mfaForm = document.getElementById("mfaForm");
  const mfaCode = document.getElementById("mfaCode");
  const mfaError = document.getElementById("mfaError");
  function showMfa() {
    clearFieldErrors();
    mfaCode.value = "";
    mfaError.hidden = true;
    show("mfa");
    mfaCode.focus();
  }
  mfaForm.addEventListener("submit", async e => {
    e.preventDefault();
    mfaError.hidden = true;
    const code = mfaCode.value.trim();
    if (!code) {
      mfaError.textContent = t("login.mfaCodeRequired");
      mfaError.hidden = false;
      return;
    }
    const btn = document.getElementById("mfaSubmit");
    btn.disabled = true;
    try {
      const res = await fetch("/api/v1/auth/mfa/verify", {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ code }),
      });
      if (res.ok) {
        window.location.href = "/";
        return;
      }
      const d = await res.json().catch(() => ({}));
      mfaError.textContent = d.message || t("login.mfaInvalid");
      mfaError.hidden = false;
      mfaCode.select();
    } catch (err) {
      mfaError.textContent = t("login.errNetwork");
      mfaError.hidden = false;
    } finally {
      btn.disabled = false;
    }
  });
  document.getElementById("mfaCancel").addEventListener("click", async e => {
    e.preventDefault();
    await fetch("/api/v1/auth/mfa/cancel", { method: "POST" }).catch(() => null);
    show("signIn");
  });
  // --- forced MFA: no second factor yet, so set one up as part of signing in ---
  const mfaEnrollForm = document.getElementById("mfaEnrollForm");
  const mfaEnrollSecret = document.getElementById("mfaEnrollSecret");
  const mfaEnrollQr = document.getElementById("mfaEnrollQr");
  const mfaEnrollCode = document.getElementById("mfaEnrollCode");
  const mfaEnrollError = document.getElementById("mfaEnrollError");
  const mfaEnrollRecovery = document.getElementById("mfaEnrollRecovery");
  const mfaEnrollRecoveryList = document.getElementById("mfaEnrollRecoveryList");

  async function showMfaEnroll() {
    clearFieldErrors();
    show("mfaEnroll");
    mfaEnrollError.hidden = true;
    mfaEnrollRecovery.hidden = true;
    mfaEnrollRecoveryList.replaceChildren();
    mfaEnrollSecret.value = "";
    mfaEnrollQr.hidden = true;
    mfaEnrollQr.replaceChildren();
    try {
      const res = await fetch("/api/v1/auth/mfa/enroll", { method: "POST" });
      const d = await res.json().catch(() => ({}));
      if (!res.ok) {
        mfaEnrollError.textContent = (d && d.message) || t("login.mfaEnrollFailed");
        mfaEnrollError.hidden = false;
        return;
      }
      mfaEnrollSecret.value = (d.data && d.data.secret) || "";
      const uri = (d.data && d.data.otpauthUri) || "";
      mfaEnrollQr.innerHTML = typeof qrSvg === "function" && uri ? qrSvg(uri) : "";
      mfaEnrollQr.hidden = !mfaEnrollQr.innerHTML;
      mfaEnrollCode.value = "";
      mfaEnrollCode.focus();
    } catch (e) {
      mfaEnrollError.textContent = t("login.errNetwork");
      mfaEnrollError.hidden = false;
    }
  }

  document.getElementById("mfaEnrollCopy").addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(mfaEnrollSecret.value);
    } catch (e) {
      mfaEnrollSecret.select();
    }
  });

  mfaEnrollForm.addEventListener("submit", async e => {
    e.preventDefault();
    mfaEnrollError.hidden = true;
    const code = mfaEnrollCode.value.trim();
    if (!code) {
      mfaEnrollError.textContent = t("login.mfaCodeRequired");
      mfaEnrollError.hidden = false;
      return;
    }
    const btn = document.getElementById("mfaEnrollSubmit");
    btn.disabled = true;
    try {
      const res = await fetch("/api/v1/auth/mfa/confirm-enroll", {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ code }),
      });
      const d = await res.json().catch(() => ({}));
      if (!res.ok) {
        mfaEnrollError.textContent = (d && d.message) || t("login.mfaInvalid");
        mfaEnrollError.hidden = false;
        return;
      }
      const codes = (d.data && d.data.recoveryCodes) || [];
      mfaEnrollRecoveryList.replaceChildren(...codes.map(c => {
        const row = document.createElement("div");
        row.className = "token-row";
        const span = document.createElement("span");
        span.className = "token-row__what";
        span.textContent = c;
        row.appendChild(span);
        return row;
      }));
      mfaEnrollRecovery.hidden = false;
      mfaEnrollForm.hidden = true;
    } catch (err) {
      mfaEnrollError.textContent = t("login.errNetwork");
      mfaEnrollError.hidden = false;
    } finally {
      btn.disabled = false;
    }
  });

  document.getElementById("mfaEnrollContinue").addEventListener("click", () => {
    window.location.href = "/";
  });

  // A half-finished sign-in (for example coming back from SSO) lands here with the challenge in its session.
  fetch("/api/v1/auth/mfa/pending").then(r => r.json()).then(d => {
    const data = d && d.data;
    if (!data || !data.pending) return;
    if (data.mode === "enroll") showMfaEnroll(); else showMfa();
  }).catch(() => { });
  const regErr = document.getElementById("regError");
  const regName = document.getElementById("regName");
  const regShort = document.getElementById("regShort");
  function regError(m) { regErr.textContent = m || ""; regErr.hidden = !m; }

  document.getElementById("toRegister").addEventListener("click", e => { e.preventDefault(); show("register"); regName.focus(); });
  document.getElementById("toSignIn").addEventListener("click", e => { e.preventDefault(); show("signIn"); });
  const regFoot = document.getElementById("toRegister").closest(".card__foot");
  regFoot.hidden = true;
  fetch("/api/v1/orgs/registration").then(r => r.json()).then(d => {
    const open = !!(d && d.data && d.data.open);
    regFoot.hidden = !open;
    if (open) {
      if (window.location.hash === "#register") show("register");
    } else if (window.location.hash === "#register") {
      document.getElementById("regClosed").hidden = false;
    }
  }).catch(() => { /* leave it hidden */ });
  regShort.addEventListener("input", () => { regShort.value = regShort.value.toLowerCase(); });

  document.getElementById("registerForm").addEventListener("submit", async e => {
    e.preventDefault();
    regError("");
    const btn = document.getElementById("regSubmit");
    btn.disabled = true;
    try {
      const res = await fetch("/api/v1/orgs", {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ name: regName.value.trim(), englishName: regShort.value.trim() }),
      });
      const d = await res.json().catch(() => ({}));
      if (!res.ok || !d.data) { regError(d.message || t("reg.failed")); return; }
      const r = d.data;
      document.getElementById("doneOrg").textContent = r.org;
      document.getElementById("doneUser").textContent = r.username;
      document.getElementById("donePassword").textContent = r.password;
      views.done.dataset.org = r.org;
      views.done.dataset.user = r.username;
      views.done.dataset.copy = t("login.org") + ": " + r.org + "\n" + t("login.username") + ": " + r.username + "\n"
        + t("login.password") + ": " + r.password;
      show("done");
    } catch (e) {
      regError(t("login.errNetwork"));
    } finally {
      btn.disabled = false;
    }
  });

  document.getElementById("doneCopy").addEventListener("click", async e => {
    try { await navigator.clipboard.writeText(views.done.dataset.copy || ""); e.target.textContent = t("reg.copied"); }
    catch (err) { /* select the text by hand */ }
  });
  document.getElementById("doneSignIn").addEventListener("click", () => {
    pwOrg.value = views.done.dataset.org || "";
    pwUsername.value = views.done.dataset.user || "";
    document.getElementById("donePassword").textContent = ""; // shown once
    show("signIn");
    if (enabledMethods.password) setMethod("password");
    pwPassword.focus();
  });

  function startCountdown(btn) {
    let n = 60;
    btn.disabled = true;
    btn.textContent = n + "s";
    const timer = setInterval(() => {
      n -= 1;
      if (n <= 0) {
        clearInterval(timer);
        btn.disabled = false;
        btn.textContent = t("login.sendCode");
      } else {
        btn.textContent = n + "s";
      }
    }, 1000);
  }
})();
