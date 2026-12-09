// SuperAgent UI — Shared state, element refs, the REST client, markdown rendering and small helpers.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

const L = (k, v) => window.I18N.t(k, v);

const api = {
  listSessions: () => fetch("/api/v1/sessions").then(r => r.json()),
  createSession: () =>
    fetch("/api/v1/sessions", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ agentType: "claude" }),
    }).then(r => r.json()),
  getSession: id => fetch("/api/v1/sessions/" + id).then(r => r.json()),
  stop: id => fetch("/api/v1/sessions/" + id + "/stop", { method: "POST" }),
  rename: (id, title) =>
    fetch("/api/v1/sessions/" + id + "/title", {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ title }),
    }).then(r => { if (!r.ok) throw new Error("rename failed"); return r.json(); }),
  remove: id => fetch("/api/v1/sessions/" + id, { method: "DELETE" }),
  editMessage: (sid, mid, content) =>
    fetch("/api/v1/sessions/" + sid + "/messages/" + mid, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ content }),
    }).then(r => { if (!r.ok) throw new Error("edit failed"); return r.json(); }),
  listAgents: () => fetch("/api/v1/agents").then(r => r.json()),
  agentHistory: id => fetch("/api/v1/agents/" + id + "/history").then(r => r.json()),
  chatModels: () => fetch("/api/v1/chat-models").then(r => r.json()),
  agentModel: id => fetch("/api/v1/agents/" + id + "/model").then(r => r.json()),
  superState: () => fetch("/api/v1/superagent").then(r => r.json()),
  superBackground: () => fetch("/api/v1/superagent/background?limit=300").then(kbJson),
  superWork: (status, memberId, limit) => fetch("/api/v1/superagent/work?status=" + encodeURIComponent(status)
    + (memberId ? "&memberId=" + encodeURIComponent(memberId) : "") + "&limit=" + limit).then(r => r.json()),
  superWorkEvents: taskId => fetch("/api/v1/superagent/work/" + encodeURIComponent(taskId) + "/events")
    .then(r => r.json()),
  superApprove: planId => fetch("/api/v1/superagent/plans/" + encodeURIComponent(planId) + "/approve",
    { method: "POST" }).then(r => r.json()),
  createAgent: body =>
    fetch("/api/v1/agents", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    }).then(r => r.json()),
  agentAvatars: () => fetch("/api/v1/agents/avatars").then(r => r.json()),
  agentCharacters: () => fetch("/api/v1/agents/characters").then(r => r.json()),
  updateAgent: (id, body) =>
    fetch("/api/v1/agents/" + id, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    }).then(r => { if (!r.ok) throw new Error("update failed"); return r.json(); }),
  reorderAgents: ids =>
    fetch("/api/v1/agents/order", {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ agentIds: ids }),
    }).then(r => { if (!r.ok) throw new Error("reorder failed"); return r.json(); }),
  deleteAgent: id => fetch("/api/v1/agents/" + id, { method: "DELETE" }),
};

const el = {
  threadList: document.getElementById("threadList"),
  messages: document.getElementById("messages"),
  emptyState: document.getElementById("emptyState"),
  composer: document.getElementById("composer"),
  input: document.getElementById("composerInput"),
  newChatBtn: document.getElementById("newChatBtn"),
  sendBtn: document.getElementById("sendBtn"),
};

let agents = [];
let activeAgentId = null;
let activeAgent = null;
let editingAgentId = null;
let editingAgentModel = null;  // legacy per-agent override; the form no longer edits it, so carry it through
let systemSettings = {};       // SystemSettingsDto from /settings
let activeSessionId = null;
let streaming = false;

// ---------- helpers ----------
function clearEmptyState() { if (el.emptyState) el.emptyState.hidden = true; }
function scrollToBottom() { el.messages.scrollTop = el.messages.scrollHeight; }

/** Whether the conversation is at its bottom (within a few lines): the reader follows it, or has scrolled up. */
function atMessageBottom(slack = 120) {
  const box = el.messages;
  return box.scrollHeight - box.scrollTop - box.clientHeight <= slack;
}

/** To the bottom once the browser has laid the new content out (markdown, images and cost lines change height). */
function scrollToBottomSoon() {
  if (typeof requestAnimationFrame !== "function") { scrollToBottom(); return; }
  requestAnimationFrame(() => requestAnimationFrame(scrollToBottom));
}

if (window.marked && window.marked.setOptions) window.marked.setOptions({ gfm: true, breaks: true });

// Render assistant/agent markdown to sanitized HTML. Raw HTML in the source is
// passed through by marked, so DOMPurify is the XSS boundary (no script/on*/javascript:).
function renderMarkdown(content) {
  const raw = content == null ? "" : String(content);
  if (!window.marked || !window.DOMPurify) {
    const d = document.createElement("div");
    d.textContent = raw;
    return d.innerHTML;
  }
  return tidyTables(window.DOMPurify.sanitize(window.marked.parse(raw)));
}

/**
 * Tables in replies: each in a scroll box (a wide one scrolls instead of squeezing), and short cells kept on one line
 * so labels like "任务标题" or "✅ 已确定" don't break into a column of single characters.
 */
function tidyTables(html) {
  if (html.indexOf("<table") < 0) return html;
  const box = document.createElement("div");
  box.innerHTML = html;
  box.querySelectorAll("table").forEach(t => {
    const wrap = document.createElement("div");
    wrap.className = "md-table";
    t.parentNode.insertBefore(wrap, t);
    wrap.appendChild(t);
    t.querySelectorAll("th, td").forEach(c => { if (c.textContent.trim().length <= 10) c.classList.add("is-short"); });
  });
  return box.innerHTML;
}

const isUserRole = role => role === "user";

// Fill a bubble with a message body, keeping the raw markdown in dataset.md so
// inline edit can recover the source. User text stays plain; agent text is markdown.
function setBubbleContent(bubble, role, content) {
  bubble.dataset.md = content == null ? "" : String(content);
  if (isUserRole(role)) { bubble.textContent = content; return; }
  let raw = content == null ? "" : String(content);
  // A reply cut short ends with ChatService.STOPPED_MARK: show it as a note, not as part of the reply.
  const stopped = raw.trimEnd().endsWith(REPLY_STOPPED_MARK);
  if (stopped) raw = raw.trimEnd().slice(0, -REPLY_STOPPED_MARK.length).trimEnd();
  if (stopped) bubble.dataset.md = raw; // copy and edit take the reply, not the note
  // A failed turn keeps its error after the reply (ChatService.ERROR_MARK): show it as an error, not as Markdown.
  const at = raw.indexOf(REPLY_ERROR_MARK);
  if (at < 0) {
    bubble.innerHTML = renderMarkdown(raw);
  } else {
    bubble.innerHTML = at > 0 ? renderMarkdown(raw.slice(0, at)) : "";
    const err = document.createElement("div");
    err.className = "bubble__error";
    err.textContent = L("chat.errored", { msg: raw.slice(at + REPLY_ERROR_MARK.length).trim() || L("chat.errGeneric") });
    bubble.appendChild(err);
  }
  if (stopped) bubble.appendChild(stoppedNote(!raw));
}

/** Under a reply that was cut short; {@code empty}: nothing had been written yet. */
function stoppedNote(empty) {
  const note = document.createElement("div");
  note.className = "bubble__stopped";
  note.textContent = L(empty ? "chat.stoppedEmpty" : "chat.stoppedPartial");
  return note;
}
const REPLY_ERROR_MARK = "⚠️ 出错了：";
const REPLY_STOPPED_MARK = "⏸ 回复被中断";

// ---------- shared request helpers and the small dialog ----------
// Server errors come back as {code, message}; surface the message.
async function kbJson(r) {
  const body = await r.json().catch(() => null);
  if (!r.ok) throw new Error((body && body.message) || ("HTTP " + r.status));
  return body ? body.data : null;
}
function kbPost(url, body) {
  return fetch(url, { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) }).then(kbJson);
}
function kbFormatSize(n) {
  if (n < 1024) return n + " B";
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + " KB";
  return (n / 1024 / 1024).toFixed(1) + " MB";
}

// One small dialog for a name, a confirmation or a choice; action() does the request and may throw.
const kel = {
  modal: document.getElementById("kbModal"),
  form: document.getElementById("kbForm"),
  modalTitle: document.getElementById("kbModalTitle"),
  modalMsg: document.getElementById("kbModalMsg"),
  nameField: document.getElementById("kbNameField"),
  nameInput: document.getElementById("kbNameInput"),
  targetField: document.getElementById("kbTargetField"),
  targetSelect: document.getElementById("kbTargetSelect"),
  modalError: document.getElementById("kbModalError"),
  modalSubmit: document.getElementById("kbModalSubmit"),
};
let kbModalAction = null;

function kbOpenModal({ title, submit, danger, message, name, nameLabel, targets, action }) {
  kbModalAction = action;
  kel.modalTitle.textContent = title;
  kel.modalSubmit.textContent = submit;
  kel.modalSubmit.classList.toggle("btn--danger", !!danger);
  kel.modalMsg.hidden = !message;
  kel.modalMsg.textContent = message || "";
  kel.nameField.hidden = name === undefined;
  kel.nameField.querySelector("span").textContent = nameLabel || L("common.name");
  kel.nameInput.value = name || "";
  kel.targetField.hidden = !targets;
  kel.targetSelect.innerHTML = "";
  (targets || []).forEach(t => {
    const o = document.createElement("option");
    o.value = t;
    o.textContent = t;
    kel.targetSelect.appendChild(o);
  });
  kel.modalError.hidden = true;
  kel.modal.hidden = false;
  if (name !== undefined) { kel.nameInput.focus(); kel.nameInput.select(); }
}
const kbCloseModal = () => { kel.modal.hidden = true; kbModalAction = null; };
kel.modal.querySelectorAll("[data-close]").forEach(x => x.addEventListener("click", kbCloseModal));
kel.form.addEventListener("submit", async e => {
  e.preventDefault();
  if (!kbModalAction) return;
  kel.modalSubmit.disabled = true;
  try {
    await kbModalAction();
    kbCloseModal();
  } catch (err) {
    kel.modalError.textContent = err.message;
    kel.modalError.hidden = false;
  } finally {
    kel.modalSubmit.disabled = false;
  }
});

/**
 * A yes/no in the app's own style, in place of window.confirm. Resolves true on confirm, false on cancel, Esc or a
 * click outside. {@code tone} is "danger" (the default, red) or "warn"; {@code name} names the thing being acted on
 * and {@code label} is its kind; {@code note} explains what happens (newlines are kept).
 */
function uiConfirm({ tone, title, name, label, note, confirmText, confirmKey }) {
  return new Promise(resolve => {
    const wrap = document.createElement("div");
    wrap.className = "modal rq-confirm rq-confirm--" + (tone || "danger");
    wrap.setAttribute("role", "dialog");
    wrap.setAttribute("aria-modal", "true");
    wrap.setAttribute("aria-label", title);
    const backdrop = document.createElement("div");
    backdrop.className = "modal__backdrop";
    const card = document.createElement("div");
    card.className = "modal__card rq-confirm__card";

    const head = document.createElement("div");
    head.className = "rq-confirm__head";
    const mark = document.createElement("span");
    mark.className = "rq-confirm__mark";
    mark.innerHTML = tone === "warn"
      ? '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" '
        + 'stroke-linejoin="round" aria-hidden="true"><path d="M12 9v4M12 17h.01"/><path d="M10.3 3.9 2.4 18a2 2 0 0 0 1.7 3h15.8a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0Z"/></svg>'
      : '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" '
        + 'stroke-linejoin="round" aria-hidden="true"><path d="M3 6h18M8 6V4h8v2M19 6l-1 14H6L5 6"/><path d="M10 11v6M14 11v6"/></svg>';
    const h = document.createElement("h3");
    h.className = "rq-confirm__title";
    h.textContent = title;
    head.append(mark, h);

    const body = document.createElement("div");
    body.className = "rq-confirm__body";
    if (name) {
      const line = document.createElement("p");
      line.className = "rq-confirm__name";
      if (label) {
        const chip = document.createElement("span");
        chip.className = "rq-confirm__label";
        chip.textContent = label;
        line.appendChild(chip);
      }
      line.appendChild(document.createTextNode(name));
      body.appendChild(line);
    }
    if (note) {
      const p = document.createElement("p");
      p.className = "rq-confirm__note";
      p.textContent = note;
      body.appendChild(p);
    }

    const actions = document.createElement("div");
    actions.className = "modal__actions";
    const cancel = document.createElement("button");
    cancel.type = "button";
    cancel.className = "btn";
    cancel.textContent = L("common.cancel");
    const ok = document.createElement("button");
    ok.type = "button";
    ok.className = "btn " + (tone === "danger" ? "btn--danger" : "btn--primary");
    ok.textContent = confirmText || L(confirmKey || "common.delete");
    actions.append(cancel, ok);
    card.append(head, body, actions);
    wrap.append(backdrop, card);

    let done = false;
    const close = answer => {
      if (done) return;
      done = true;
      document.removeEventListener("keydown", onKey, true);
      wrap.remove();
      resolve(answer);
    };
    const onKey = e => {
      if (e.key === "Escape") { e.preventDefault(); close(false); }
      if (e.key === "Enter" && document.activeElement !== ok && document.activeElement !== cancel) {
        e.preventDefault(); close(true);
      }
    };
    cancel.addEventListener("click", () => close(false));
    ok.addEventListener("click", () => close(true));
    backdrop.addEventListener("click", () => close(false));
    document.addEventListener("keydown", onKey, true);
    document.body.appendChild(wrap);
    cancel.focus(); // the safe choice holds the focus
  });
}


// ---------- plugins ----------
// A kind of task a plugin brings may draw its own part of the task page: its script (served from the plugin's jar)
// calls registerTaskView(kind, view) when it loads. Loaded once at start, before any task page is drawn.
const taskViews = {};
/** The kinds of task the installed plugins bring: {kind, label, script, splits}. */
let pluginKinds = [];

function registerTaskView(kind, view) {
  taskViews[kind] = view;
}

async function loadPluginScripts() {
  let list = [];
  try { list = (await fetch("/api/v1/plugins").then(kbJson)) || []; } catch (e) { return; }
  pluginKinds = list;
  await Promise.all(list.filter(p => p.script).map(p => new Promise(resolve => {
    const s = document.createElement("script");
    s.src = "/" + p.script;
    s.onload = resolve;
    s.onerror = resolve; // a broken plugin script leaves its tasks on the common view
    document.head.appendChild(s);
  })));
}

// A tip inside a scrolling panel is cut off at the panel's edge. While one shows, its bubble is placed against the
// viewport instead, clamped to the window, with its arrow still pointing at the icon.
function placeTip(host) {
  const bubble = host.querySelector(".tip__bubble, .cred-tip__body");
  if (!bubble) return;
  const r = host.getBoundingClientRect();
  bubble.style.position = "fixed";
  bubble.style.transform = "none";
  bubble.style.display = "block"; // cred-tip shows on :hover itself; measure (and keep) it either way
  const w = bubble.offsetWidth || 280;
  const h = bubble.offsetHeight || 0;
  const left = Math.max(8, Math.min(r.left + r.width / 2 - w / 2, window.innerWidth - w - 8));
  // Below the icon when it fits, above it when not: never half off the screen.
  const below = r.bottom + 8;
  const top = below + h <= window.innerHeight - 8 ? below : Math.max(8, r.top - h - 8);
  bubble.style.left = left + "px";
  bubble.style.top = top + "px";
  bubble.style.setProperty("--tip-arrow", Math.round(r.left + r.width / 2 - left) + "px");
}
function clearTip(host) {
  const bubble = host.querySelector(".tip__bubble, .cred-tip__body");
  if (!bubble) return;
  bubble.style.position = "";
  bubble.style.transform = "";
  bubble.style.display = "";
  bubble.style.left = "";
  bubble.style.top = "";
  bubble.style.removeProperty("--tip-arrow");
}
const tipOf = e => e.target && e.target.closest ? e.target.closest(".tip, .cred-tip") : null;
document.addEventListener("mouseover", e => { const t = tipOf(e); if (t) placeTip(t); });
document.addEventListener("mouseout", e => { const t = tipOf(e); if (t && !t.contains(e.relatedTarget)) clearTip(t); });
document.addEventListener("focusin", e => { const t = tipOf(e); if (t) placeTip(t); });
document.addEventListener("focusout", e => { const t = tipOf(e); if (t) clearTip(t); });

// What a page was looking at (a filter, a tab) is a convenience of this browser: remember it, and never let a
// storage that is blocked or full break the page.
function remembered(key, fallback) {
  try {
    const v = localStorage.getItem(key);
    return v == null ? fallback : v;
  } catch (e) {
    return fallback;
  }
}
function remember(key, value) {
  try {
    localStorage.setItem(key, String(value));
  } catch (e) {
    /* not remembered */
  }
}

// One toast for the whole app: bottom centre, one shape, an error tone that only changes the colour. Toasts stack
// instead of covering each other, and the oldest goes first.
function showToast(message, isError) {
  let stack = document.getElementById("toastStack");
  if (!stack) {
    stack = document.createElement("div");
    stack.id = "toastStack";
    stack.className = "toast-stack";
    document.body.appendChild(stack);
  }
  const t = document.createElement("div");
  t.className = "toast" + (isError ? " toast--error" : "");
  t.setAttribute("role", isError ? "alert" : "status");
  const icon = document.createElement("span");
  icon.className = "toast__icon";
  icon.textContent = isError ? "!" : "✓";
  const text = document.createElement("span");
  text.className = "toast__text";
  text.textContent = message;
  t.append(icon, text);
  while (stack.children.length >= 3) stack.firstElementChild.remove(); // three at most, or they fill the screen
  stack.appendChild(t);
  requestAnimationFrame(() => t.classList.add("is-show"));
  setTimeout(() => {
    t.classList.remove("is-show");
    setTimeout(() => {
      t.remove();
      if (!stack.children.length) stack.remove();
    }, 300);
  }, 4000);
}
