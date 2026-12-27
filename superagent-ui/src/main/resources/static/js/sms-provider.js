// SuperAgent UI — System Settings → SMS provider (admin): which SMS service sends sign-in verification codes.
// The same company login settings the Login configuration page edits; this page saves only the SMS fields.
"use strict";

const smsEl = {
  form: document.getElementById("smsProviderForm"),
  provider: document.getElementById("smsProviderSelect"),
  signName: document.getElementById("smsSignName"),
  templateCode: document.getElementById("smsTemplateCode"),
  credFields: document.getElementById("smsCredFields"),
  credHint: document.getElementById("smsCredHint"),
  verifyState: document.getElementById("smsVerifyState"),
  testPhone: document.getElementById("smsTestPhone"),
  testBtn: document.getElementById("smsTestBtn"),
  testMsg: document.getElementById("smsTestMsg"),
  error: document.getElementById("smsError"),
  saveBtn: document.getElementById("smsSaveBtn"),
  status: document.getElementById("smsStatus"),
};

// Schema from the last loaded GET response (fields keyed by provider id).
let smsProviderFields = {};
let smsCredentialsSet = false;
let smsLoadedProvider = "";

function smsRenderCredFields(fields) {
  if (!smsEl.credFields) return;
  smsEl.credFields.replaceChildren();
  if (!fields || fields.length === 0) return;
  fields.forEach(f => {
    const label = document.createElement("label");
    label.className = "field";
    const span = document.createElement("span");
    span.textContent = f.label;
    const input = document.createElement("input");
    input.type = f.secret ? "password" : "text";
    input.id = "smsCred_" + f.id;
    input.name = f.id;
    input.maxLength = 256;
    input.placeholder = f.placeholder || L("lc.accessKeyPh");
    if (f.secret) input.autocomplete = "new-password";
    label.appendChild(span);
    label.appendChild(input);
    smsEl.credFields.appendChild(label);
    if (f.required) {
      const err = document.createElement("span");
      err.id = "smsCredErr_" + f.id;
      err.className = "field-error";
      err.style.cssText = "color:var(--danger,#c0392b);font-size:11px;display:block;margin-top:2px;min-height:14px";
      smsEl.credFields.appendChild(err);
    }
  });
  applyI18n(smsEl.credFields);
}

function smsPopulateProviderDropdown(options, currentProvider) {
  if (!smsEl.provider || !options) return;
  smsEl.provider.replaceChildren();
  options.forEach(opt => {
    const el = document.createElement("option");
    el.value = opt.id;
    el.textContent = opt.label;
    smsEl.provider.appendChild(el);
  });
  smsEl.provider.value = currentProvider || (options.length ? options[0].id : "");
}

function renderSmsProvider(data) {
  if (!data || !smsEl.form) return;
  smsEl.signName.value = data.signName || "";
  smsEl.templateCode.value = data.loginTemplateCode || "";
  smsEl.credHint.textContent = L(data.smsCredentialsSet ? "lc.credSet" : "lc.credNotSet");
  smsCredentialsSet = data.smsCredentialsSet === true;
  if (smsEl.verifyState) {
    const verified = data.smsVerified === true;
    smsEl.verifyState.textContent = L(verified ? "sms.verified" : "sms.notVerified");
    smsEl.verifyState.classList.toggle("sms-verify-state--ok", verified);
    smsEl.verifyState.classList.toggle("sms-verify-state--warn", !verified);
  }
  smsLoadedProvider = data.smsProvider || "aliyun";

  if (data.smsProviderOptions && data.smsProviderOptions.length) {
    smsPopulateProviderDropdown(data.smsProviderOptions, data.smsProvider || "aliyun");
  } else if (!smsEl.provider.options.length) {
    const opt = document.createElement("option");
    opt.value = "aliyun";
    opt.textContent = L("lc.providerAliyun");
    smsEl.provider.appendChild(opt);
  }

  smsProviderFields = {};
  if (data.smsProviderOptions) {
    data.smsProviderOptions.forEach(opt => {
      smsProviderFields[opt.id] = opt.fields || [];
    });
  } else {
    smsProviderFields["aliyun"] = [
      { id: "accessKeyId", label: L("lc.accessKeyId"), placeholder: L("lc.accessKeyPh"), secret: false, required: true },
      { id: "accessKeySecret", label: L("lc.accessKeySecret"), placeholder: L("lc.accessKeyPh"), secret: true, required: true },
    ];
  }

  smsRenderCredFields(smsProviderFields[smsEl.provider.value] || []);
}

async function loadSmsProviderPage() {
  if (!smsEl.form) return;
  smsEl.error.hidden = true;
  smsEl.status.textContent = "";
  try {
    const res = await api.getLoginSettings();
    renderSmsProvider(res && res.data);
  } catch (e) {
    smsEl.error.textContent = e.message || L("common.loadFailed");
    smsEl.error.hidden = false;
  }
}

// Re-render credential fields when the provider changes.
if (smsEl.provider) {
  smsEl.provider.addEventListener("change", () => {
    smsRenderCredFields(smsProviderFields[smsEl.provider.value] || []);
  });
}

if (smsEl.form) {
  smsEl.form.addEventListener("submit", async e => {
    e.preventDefault();
    smsEl.error.hidden = true;
    smsEl.status.textContent = "";
    // Validate required credential fields (when no credentials stored yet, or the provider changed).
    const providerSwitched = smsEl.provider.value !== smsLoadedProvider;
    if (!smsCredentialsSet || providerSwitched) {
      const selectedFields = smsProviderFields[smsEl.provider.value] || [];
      let missingRequired = false;
      selectedFields.forEach(f => {
        const errEl = document.getElementById("smsCredErr_" + f.id);
        if (!f.required) return;
        const input = document.getElementById("smsCred_" + f.id);
        if (input && input.value.trim() === "") {
          if (errEl) errEl.textContent = L("lc.errRequiredCred");
          missingRequired = true;
        } else {
          if (errEl) errEl.textContent = "";
        }
      });
      if (missingRequired) return;
    }
    smsEl.saveBtn.disabled = true;
    try {
      const body = {
        smsProvider: smsEl.provider.value,
        signName: smsEl.signName.value.trim(),
        loginTemplateCode: smsEl.templateCode.value.trim(),
      };
      const smsCredentials = {};
      if (smsEl.credFields) {
        smsEl.credFields.querySelectorAll("input").forEach(input => {
          if (input.value.trim()) smsCredentials[input.name] = input.value.trim();
        });
      }
      if (Object.keys(smsCredentials).length) body.smsCredentials = smsCredentials;
      const res = await api.updateLoginSettings(body);
      renderSmsProvider(res && res.data);
      smsEl.status.textContent = L("settings.saved");
    } catch (err) {
      smsEl.error.textContent = err.message;
      smsEl.error.hidden = false;
    } finally {
      smsEl.saveBtn.disabled = false;
    }
  });
}

/** Sends one test message through the saved settings; once it goes through, phone sign-in may be turned on. */
if (smsEl.testBtn) {
  smsEl.testBtn.addEventListener("click", async () => {
    smsEl.testMsg.textContent = "";
    smsEl.testMsg.classList.remove("is-error");
    smsEl.error.hidden = true;
    const phone = smsEl.testPhone.value.trim();
    if (!phone) {
      smsEl.testMsg.textContent = L("sms.testPhoneRequired");
      smsEl.testMsg.classList.add("is-error");
      return;
    }
    smsEl.testBtn.disabled = true;
    try {
      const res = await api.verifyLoginSms({ phone });
      smsEl.testMsg.textContent = L("sms.testSent");
      renderSmsProvider(res && res.data);
    } catch (err) {
      smsEl.testMsg.textContent = err.message;
      smsEl.testMsg.classList.add("is-error");
    } finally {
      smsEl.testBtn.disabled = false;
    }
  });
}
