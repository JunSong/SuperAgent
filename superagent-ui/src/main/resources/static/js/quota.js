// SuperAgent UI — Monthly quota: my progress at the top right (and on My usage), and the admin's per-person limits in
// Users. Amounts are USD estimated from list prices. Used up: no new chats or tasks until the 1st; what's running finishes.
// Classic script sharing one global scope; loaded after usage.js and auth.js (it fills their parts).
"use strict";

Object.assign(api, {
  myQuota: () => fetch("/api/v1/me/quota").then(kbJson),
  allQuotas: () => fetch("/api/v1/admin/quotas").then(kbJson),
  setQuota: (userId, body) => fetch("/api/v1/admin/quotas/" + encodeURIComponent(userId), {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  }).then(kbJson),
});

const qUsd = v => "$" + (v >= 100 ? Math.round(v).toLocaleString() : Number(v || 0).toFixed(2));
/** Blue under 80%, amber from 80%, red when used up. */
const qLevel = q => q.limitUsd == null ? "" : q.exhausted ? "is-full" : q.percent >= 80 ? "is-high" : "";
/** Any spend at all reads as 1%: 0% next to a spent amount looks like nothing is being used. */
const qPct = q => q.usedUsd > 0 ? Math.max(1, q.percent) : q.percent;
let myQuota = null;

// ---------- my progress, top right ----------
async function refreshQuota() {
  try { myQuota = await api.myQuota(); } catch (e) { return; }
  const q = myQuota;
  const limited = q.limitUsd != null;
  const width = limited ? Math.min(100, qPct(q)) + "%" : "0";
  const tip = !limited ? L("quota.tipUnlimited", { used: qUsd(q.usedUsd), day: q.resetsOn })
    : L(q.exhausted ? "quota.tipFull" : "quota.tip", { used: qUsd(q.usedUsd), limit: qUsd(q.limitUsd),
      left: qUsd(Math.max(0, q.limitUsd - q.usedUsd)), day: q.resetsOn });
  // A thin line under my name (none without a limit), the figures in the account menu.
  const meter = document.getElementById("quotaMeter");
  meter.hidden = !limited;
  meter.className = "user__quota " + qLevel(q);
  document.getElementById("quotaMeterFill").style.width = width;
  document.getElementById("quotaMeterFill").style.minWidth = q.usedUsd > 0 ? "2px" : "0";
  document.getElementById("quotaMeterPct").textContent = limited ? qPct(q) + "%" : "";
  // Hover: what I used of what I have.
  document.getElementById("userMenuBtn").title = tip;
  const card = document.getElementById("quotaCard");
  card.hidden = false;
  card.className = "user-card__quota " + qLevel(q) + (limited ? "" : " is-unlimited");
  document.getElementById("quotaMeterText").textContent = limited
    ? qUsd(q.usedUsd) + " / " + qUsd(q.limitUsd) : L("quota.meterUnlimited", { used: qUsd(q.usedUsd) });
  document.getElementById("quotaCardPct").textContent = limited ? qPct(q) + "%" : "";
  document.getElementById("quotaCardFill").style.width = width;
  document.getElementById("quotaCardFill").style.minWidth = q.usedUsd > 0 ? "2px" : "0";
  // One short line under the bar: what is left (or that it is used up), plus when it resets in the hover title.
  const sub = document.getElementById("quotaCardSub");
  sub.textContent = !limited ? L("quota.cardNoLimit")
    : q.exhausted ? L("quota.cardUsedUp")
    : L("quota.cardLeft", { left: qUsd(Math.max(0, q.limitUsd - q.usedUsd)), day: q.resetsOn });
  card.title = !limited ? L("quota.usageUnlimited", { day: q.resetsOn })
    : q.exhausted ? L("quota.cardFull", { day: q.resetsOn })
    : L("quota.cardLeft", { left: qUsd(Math.max(0, q.limitUsd - q.usedUsd)), day: q.resetsOn });
  if (typeof usRenderQuota === "function" && usScope === "me") usRenderQuota();
}
document.getElementById("quotaCard").addEventListener("click", e => {
  e.preventDefault();
  document.getElementById("userMenu").classList.remove("is-open");
  document.activeElement.blur(); // the menu stays open while it holds focus
  setView("usage");
});
// Spend moves with every reply and task step: read again every minute, and when the page comes back into view.
setInterval(() => { if (!document.hidden && currentUserId) refreshQuota(); }, 60000);
document.addEventListener("visibilitychange", () => { if (!document.hidden && currentUserId) refreshQuota(); });

// ---------- My usage: this month's quota above the rest ----------
function usRenderQuota() {
  const box = document.getElementById("usQuota");
  const q = myQuota;
  if (!box) return;
  box.hidden = !q || usScope !== "me";
  if (box.hidden) return;
  box.className = "us-quota " + qLevel(q);
  const head = document.createElement("div");
  head.className = "us-quota__head";
  const title = document.createElement("span");
  title.className = "us-quota__title";
  title.textContent = L("quota.usageTitle");
  const fig = document.createElement("span");
  fig.className = "us-quota__fig";
  fig.textContent = q.limitUsd == null ? L("quota.meterUnlimited", { used: qUsd(q.usedUsd) })
    : qUsd(q.usedUsd) + " / " + qUsd(q.limitUsd) + " · " + qPct(q) + "%";
  head.append(title, fig);
  const parts = [head];
  if (q.limitUsd != null) {
    const bar = document.createElement("div");
    bar.className = "us-quota__bar";
    const fill = document.createElement("i");
    fill.style.width = Math.min(100, qPct(q)) + "%";
    bar.appendChild(fill);
    parts.push(bar);
  }
  const sub = document.createElement("p");
  sub.className = "us-quota__sub";
  sub.textContent = q.limitUsd == null ? L("quota.usageUnlimited", { day: q.resetsOn })
    : L(q.exhausted ? "quota.usageFull" : "quota.usageLeft", { left: qUsd(Math.max(0, q.limitUsd - q.usedUsd)),
      day: q.resetsOn, kind: L(q.own ? "quota.kindOwn" : "quota.kindDefault") });
  parts.push(sub);
  box.replaceChildren(...parts);
}

// ---------- the admin's Users page: a column, and setting one person's quota ----------
let userQuotas = {};

async function loadUserQuotas() {
  userQuotas = {};
  try { ((await api.allQuotas()) || []).forEach(q => { userQuotas[q.user] = q; }); } catch (e) { /* the column shows defaults */ }
}

function quotaCell(u) {
  const td = document.createElement("td");
  const q = userQuotas[u.id];
  const def = systemSettings.userMonthlyQuotaUsd || 0;
  const used = q ? q.usedUsd : 0;
  const limit = q ? q.limitUsd : def > 0 ? def : null;
  const b = document.createElement("button");
  b.type = "button";
  b.className = "quota-cell " + (q ? qLevel(q) : "");
  const text = document.createElement("span");
  text.textContent = limit == null ? L("quota.cellUnlimited", { used: qUsd(used) }) : qUsd(used) + " / " + qUsd(limit);
  b.appendChild(text);
  if (q && q.own) {
    const tag = document.createElement("small");
    tag.textContent = L("quota.ownTag");
    b.appendChild(tag);
  }
  const pen = document.createElement("span");
  pen.className = "quota-cell__edit";
  pen.textContent = L("quota.adjust");
  b.appendChild(pen);
  b.title = L("quota.cellEdit");
  b.addEventListener("click", () => openQuotaModal(u));
  td.appendChild(b);
  return td;
}

const qel = {
  modal: document.getElementById("quotaModal"),
  form: document.getElementById("quotaForm"),
  title: document.getElementById("quotaModalTitle"),
  used: document.getElementById("quotaModalUsed"),
  defaultLabel: document.getElementById("quotaModeDefault"),
  usd: document.getElementById("quotaUsd"),
  error: document.getElementById("quotaError"),
};
let quotaEditing = null;

function openQuotaModal(u) {
  quotaEditing = u;
  const q = userQuotas[u.id];
  const def = systemSettings.userMonthlyQuotaUsd || 0;
  qel.title.textContent = L("quota.modalTitle", { name: userLabel(u) });
  qel.used.textContent = L("quota.modalUsed", { used: qUsd(q ? q.usedUsd : 0) });
  qel.defaultLabel.textContent = L("quota.modeDefault", { limit: def > 0 ? qUsd(def) : L("quota.unlimitedWord") });
  const mode = !q || !q.own ? "default" : q.limitUsd == null ? "unlimited" : "own";
  qel.form.querySelectorAll('input[name="quotaMode"]').forEach(r => { r.checked = r.value === mode; });
  qel.usd.value = mode === "own" ? q.limitUsd : def > 0 ? def : "";
  qel.usd.placeholder = L("quota.usdPh");
  qel.error.hidden = true;
  qel.modal.hidden = false;
}
// The amount is always editable: typing one means "set apart" (no need to pick the option first).
const pickQuotaMode = v => qel.form.querySelectorAll('input[name="quotaMode"]').forEach(r => { r.checked = r.value === v; });
qel.form.addEventListener("change", e => {
  if (e.target.name === "quotaMode" && e.target.value === "own") qel.usd.focus();
});
qel.usd.addEventListener("input", () => pickQuotaMode("own"));
qel.usd.addEventListener("focus", () => pickQuotaMode("own"));
qel.form.addEventListener("submit", async e => {
  e.preventDefault();
  const mode = (qel.form.querySelector('input[name="quotaMode"]:checked') || {}).value;
  const body = mode === "unlimited" ? { unlimited: true } : mode === "own" ? { usd: Number(qel.usd.value) } : {};
  if (mode === "own" && !(Number(qel.usd.value) > 0)) {
    qel.error.textContent = L("quota.needAmount");
    qel.error.hidden = false;
    return;
  }
  try { await api.setQuota(quotaEditing.id, body); }
  catch (err) { qel.error.textContent = err.message; qel.error.hidden = false; return; }
  qel.modal.hidden = true;
  if (quotaEditing.id === currentUserId) refreshQuota();
  loadUsers();
});
qel.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", () => { qel.modal.hidden = true; }));
