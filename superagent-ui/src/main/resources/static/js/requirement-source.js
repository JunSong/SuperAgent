// SuperAgent UI — System settings → Requirement source (admin): discover, try, confirm.
"use strict";

Object.assign(api, {
  adminRequirementSource: () => fetch("/api/v1/admin/requirement-source").then(kbJson),
  adminRequirementSourceSave: body => fetch("/api/v1/admin/requirement-source", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  adminRequirementSourceDiscover: body => kbPost("/api/v1/admin/requirement-source/discover", body),
  adminRequirementSourceTrial: body => kbPost("/api/v1/admin/requirement-source/trial", body),
  adminRequirementSourceConfirm: body => kbPost("/api/v1/admin/requirement-source/confirm", body),
  projectRequirementSource: id => fetch("/api/v1/projects/" + encodeURIComponent(id) + "/requirement-source").then(kbJson),
  setProjectRequirementSource: (id, body) => fetch("/api/v1/projects/" + encodeURIComponent(id) + "/requirement-source", {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  projectExternalProjects: id => fetch("/api/v1/projects/" + encodeURIComponent(id) + "/requirement-source/external-projects").then(kbJson),
});

const rqsrcel = {
  state: document.getElementById("rqsrcState"),
  connector: document.getElementById("rqsrcConnector"),
  discover: document.getElementById("rqsrcDiscover"),
  trial: document.getElementById("rqsrcTrial"),
  confirm: document.getElementById("rqsrcConfirm"),
  error: document.getElementById("rqsrcError"),
  notes: document.getElementById("rqsrcNotes"),
  mapping: document.getElementById("rqsrcMapping"),
  trialBox: document.getElementById("rqsrcTrialBox"),
  trialRows: document.getElementById("rqsrcTrialRows"),
  trialEmpty: document.getElementById("rqsrcTrialEmpty"),
};

let rqsrcBusy = false;

function rqsrcFail(message) {
  rqsrcel.error.hidden = false;
  rqsrcel.error.textContent = message;
  showToast(message, true);
}

function rqsrcClear() {
  rqsrcel.error.hidden = true;
  rqsrcel.error.textContent = "";
  rqsrcel.notes.replaceChildren();
}

function rqsrcNote(text, tone) {
  const p = document.createElement("p");
  p.className = "field-hint" + (tone ? " is-" + tone : "");
  p.textContent = text;
  rqsrcel.notes.appendChild(p);
}

function rqsrcShowState(config) {
  rqsrcel.state.textContent = L("rqsrc.state." + (config.state || "builtin"));
  rqsrcel.state.className = "rqsrc-state rqsrc-state--" + (config.state || "builtin");
  if (config.confirmedAt) {
    rqsrcNote(L("rqsrc.confirmedBy", { name: config.confirmedBy || "", at: new Date(config.confirmedAt).toLocaleString() }));
  }
}

async function renderRequirementSourcePanel() {
  rqsrcClear();
  rqsrcel.trialBox.hidden = true;
  try {
    const [config, connectors] = await Promise.all([
      api.adminRequirementSource(),
      api.listConnectors().catch(() => []),
    ]);
    rqsrcShowState(config);
    const mcp = (connectors || []).filter(c => c.kind === "mcp" && c.enabled);
    const selected = config.connectorId;
    rqsrcel.connector.replaceChildren(...mcp.map(c => new Option(c.name, c.id)));
    if (selected && !mcp.some(c => c.id === selected)) {
      rqsrcel.connector.appendChild(new Option(config.connectorName || selected, selected));
    }
    if (selected) rqsrcel.connector.value = selected;
    rqsrcel.mapping.value = config.mappingJson || "";
    rqsrcel.discover.disabled = !rqsrcel.connector.value;
  } catch (e) {
    rqsrcFail(e.message);
  }
}

async function rqsrcRun(action) {
  if (rqsrcBusy) return;
  const connectorId = rqsrcel.connector.value;
  if (!connectorId) return rqsrcFail(L("rqsrc.pickConnector"));
  rqsrcBusy = true;
  [rqsrcel.discover, rqsrcel.trial, rqsrcel.confirm].forEach(b => { b.disabled = true; });
  rqsrcClear();
  try {
    if (action === "discover") {
      const found = await api.adminRequirementSourceDiscover({ connectorId });
      rqsrcel.mapping.value = found.mappingJson || "";
      rqsrcel.trialBox.hidden = true;
      rqsrcNote(L("rqsrc.tools", { n: found.tools }));
      if (found.excluded && found.excluded.length) rqsrcNote(L("rqsrc.excluded", { tools: found.excluded.join("、") }));
      (found.warnings || []).forEach(w => rqsrcNote(w, "warn"));
      rqsrcel.confirm.disabled = false;
      rqsrcel.trial.disabled = false;
    } else if (action === "trial") {
      const result = await api.adminRequirementSourceTrial({
        connectorId, mappingJson: rqsrcel.mapping.value, externalProject: null,
      });
      rqsrcel.trialRows.replaceChildren(...(result.items || []).map(item => {
        const tr = document.createElement("tr");
        const cells = [item.key, item.title, L("rq.status." + item.status), item.priority ? L("rq.priority." + item.priority) : ""];
        cells.forEach(v => { const td = document.createElement("td"); td.textContent = v || "—"; tr.appendChild(td); });
        tr.title = item.externalStatus || "";
        return tr;
      }));
      rqsrcel.trialEmpty.hidden = (result.items || []).length > 0;
      rqsrcel.trialBox.hidden = false;
      (result.warnings || []).forEach(w => rqsrcNote(w, "warn"));
    } else if (action === "confirm") {
      if (!window.confirm(L("rqsrc.confirmAsk"))) return;
      const saved = await api.adminRequirementSourceConfirm({
        connectorId, mappingJson: rqsrcel.mapping.value, externalProject: null,
      });
      rqsrcShowState(saved);
      showToast(L("rqsrc.confirmed"), false);
    }
  } catch (e) {
    rqsrcFail(e.message);
  } finally {
    rqsrcBusy = false;
    rqsrcel.discover.disabled = !rqsrcel.connector.value;
    rqsrcel.trial.disabled = rqsrcel.trialBox.hidden;
    rqsrcel.confirm.disabled = false;
  }
}

rqsrcel.discover.addEventListener("click", () => rqsrcRun("discover"));
rqsrcel.trial.addEventListener("click", () => rqsrcRun("trial"));
rqsrcel.confirm.addEventListener("click", () => rqsrcRun("confirm"));
rqsrcel.connector.addEventListener("change", () => {
  rqsrcel.discover.disabled = !rqsrcel.connector.value;
  rqsrcel.trialBox.hidden = true;
  rqsrcel.trial.disabled = true;
});
