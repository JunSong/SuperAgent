// SuperAgent UI — "Confirm for me": the user's rules (global in personal settings, per project in project settings),
// and taking a confirmation back from the to-do item while its task hasn't started. What was confirmed is in the
// SuperAgent run log. Classic script sharing one global scope; loaded after todo.js.
"use strict";

Object.assign(api, {
  proxyRule: projectId => fetch("/api/v1/proxy-confirm/rule" + (projectId ? "?projectId=" + encodeURIComponent(projectId) : "")).then(kbJson),
  proxyRuleSave: (projectId, body) => fetch("/api/v1/proxy-confirm/rule" + (projectId ? "?projectId=" + encodeURIComponent(projectId) : ""), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
  proxyRuleInherit: projectId => fetch("/api/v1/proxy-confirm/rule?projectId=" + encodeURIComponent(projectId), { method: "DELETE" }).then(kbJson),
  proxyRevoke: id => kbPost("/api/v1/proxy-confirm/records/" + id + "/revoke", {}),
});

/** Fills {@code box} with the rule for {@code projectId} (empty: the user's own global rule). */
async function renderProxyConfirmPanel(box, projectId) {
  box.replaceChildren();
  let rule;
  try { rule = await api.proxyRule(projectId); } catch (e) { box.textContent = e.message; return; }
  const save = async () => {
    // The switch carries the ticks as shown (tier 1 starts ticked); the ticks are kept while it is off.
    const types = [...box.querySelectorAll("input[data-type]:checked")].map(i => i.dataset.type);
    try {
      await api.proxyRuleSave(projectId, { enabled: master.checked, types });
      await renderProxyConfirmPanel(box, projectId);
    } catch (e) { showToast(e.message, true); }
  };
  const master = document.createElement("input");
  master.type = "checkbox";
  master.checked = rule.enabled;
  master.addEventListener("change", save);
  const head = document.createElement("label");
  head.className = "pc-row pc-row--master";
  const title = document.createElement("span");
  title.textContent = L(projectId ? "pc.projectOn" : "pc.on");
  head.append(master, title);
  box.append(head);
  if (projectId) {
    const note = document.createElement("p");
    note.className = "settings-form__hint";
    note.textContent = rule.inherited ? L("pc.inherited") : L("pc.own");
    box.append(note);
    if (!rule.inherited) {
      const back = document.createElement("button");
      back.type = "button";
      back.className = "link-btn";
      back.textContent = L("pc.inherit");
      back.addEventListener("click", async () => {
        try { await api.proxyRuleInherit(projectId); await renderProxyConfirmPanel(box, projectId); } catch (e) { showToast(e.message, true); }
      });
      box.append(back);
    }
  }
  [1, 2, 3].forEach(tier => {
    const group = document.createElement("div");
    group.className = "proxy-tier proxy-tier--" + tier;
    const h = document.createElement("h4");
    h.textContent = L("pc.tier" + tier);
    group.append(h);
    rule.types.filter(t => t.tier === tier).forEach(t => {
      const row = document.createElement("label");
      row.className = "pc-row" + (tier === 3 ? " is-locked" : "");
      const cb = document.createElement("input");
      cb.type = "checkbox";
      cb.dataset.type = t.type;
      cb.checked = t.enabled;
      cb.disabled = tier === 3;
      cb.addEventListener("change", save);
      const text = document.createElement("span");
      text.textContent = L("pc.type." + t.type) + (tier === 2 ? " · " + L(t.revocable ? "pc.revocable" : "pc.irrevocable") : "");
      row.append(cb, text);
      group.append(row);
    });
    if (tier === 3) {
      const why = document.createElement("p");
      why.className = "settings-form__hint";
      why.textContent = L("pc.tier3Why");
      group.append(why);
    }
    box.append(group);
  });
}

