// SuperAgent login — phone verification code (default tab) and username/password.
(function () {
  "use strict";

  const t = (k, v) => window.I18N.t(k, v);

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

  const fieldErrors = {
    phNumber: { input: phNumber, el: document.getElementById("phNumberError") },
    phCode: { input: phCode, el: document.getElementById("phCodeError") },
    pwOrg: { input: pwOrg, el: document.getElementById("pwOrgError") },
    pwUsername: { input: pwUsername, el: document.getElementById("pwUsernameError") },
    pwPassword: { input: pwPassword, el: document.getElementById("pwPasswordError") },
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
    tabs.hidden = none;
    allDisabledHint.hidden = !none;
    if (none) {
      panels.forEach(p => { p.hidden = true; });
      return;
    }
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

  // --- registering an organization ---
  const views = { signIn: document.getElementById("signInView"), register: document.getElementById("registerView"),
    done: document.getElementById("registeredView") };
  const show = name => Object.entries(views).forEach(([k, v]) => { v.hidden = k !== name; });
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
    if (open && window.location.hash === "#register") show("register");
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
