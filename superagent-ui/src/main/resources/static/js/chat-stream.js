// SuperAgent UI — Sending a chat message and consuming the SSE stream; stop.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

// ---------- send / stream / stop ----------
// The reply being streamed to this page. Switching to another agent only stops listening: the server keeps working on
// the reply and stores it, and coming back reattaches to it (pollLive) or shows it finished.
let sending = null; // { abort, detached }

/** Stop listening to the reply in progress (it carries on on the server) so another agent can be opened. */
function detachStream() {
  if (!sending) return;
  sending.detached = true;
  sending.abort.abort();
  sending = null;
  setStreaming(false);
}

async function sendMessage(text, images, imageUrls, fileIds, fileNames) {
  if (!activeSessionId) { openAgentModal(); return; }
  const userMsg = addUserBubble(text, imageUrls, fileNames);
  const handles = addAssistantBubble();
  const me = { abort: new AbortController(), detached: false };
  sending = me;
  let requestAccepted = false;
  let showLocalError = false;
  setStreaming(true);
  markReplying(activeAgentId);
  try {
    const resp = await fetch("/api/v1/sessions/" + activeSessionId + "/messages", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ content: text, images: images || [], fileIds: fileIds || [], model: pickedChatModel(), effort: pickedChatEffort() }),
      signal: me.abort.signal,
    });
    if (resp.status === 403) {
      // Refused before anything ran (this month's quota is used up, say): give the text back and say why.
      const err = await resp.json().catch(() => null);
      el.input.value = text;
      showLocalError = true;
      handles.text.textContent = (err && err.message) || "HTTP 403";
      handles.text.classList.add("is-error");
      if (typeof refreshQuota === "function") refreshQuota();
      return;
    }
    if (resp.status === 409) {
      // Another member's turn is running: nothing was sent, so give the text back.
      const err = await resp.json().catch(() => null);
      el.input.value = text;
      showLocalError = true;
      handles.text.textContent = (err && err.message) || L("co.busy");
      handles.text.classList.add("is-error");
      if (err && err.code === "my_computer_offline") { offerCloud(err.message); return; }
      return;
    }
    if (!resp.ok) {
      const err = await resp.json().catch(() => null);
      throw new Error((err && err.message) || "HTTP " + resp.status);
    }
    requestAccepted = true;
    await consumeSse(resp, handles);
  } catch (e) {
    if (me.detached) return; // the user opened another agent: the reply carries on without this page
    handles.text.classList.remove("is-streaming");
    handles.text.textContent = L("chat.connFailed", { msg: e.message });
    handles.text.classList.add("is-error");
    showLocalError = true;
    if (!requestAccepted) el.input.value = text;
  } finally {
    if (me.detached) { loadAgents(); return; } // the sidebar shows it's still at work
    if (sending === me) sending = null;
    handles.text.classList.remove("is-streaming");
    setStreaming(false);
    if (handles.interrupted || showLocalError) { loadAgents(); scrollToBottomSoon(); return; }
    const pinned = atMessageBottom(240); // a reader who scrolled up stays where they were
    await selectSession(activeSessionId); // refresh with ids so messages become editable
    if (pinned) scrollToBottomSoon();
    loadAgents();
    if (activeAgent) renderAgentWork(activeAgent); // a turn may have set off a task
  }
}

async function stopGeneration() {
  if (!activeSessionId) return;
  try { await api.stop(activeSessionId); } catch (e) { /* ignore */ }
}

async function consumeSse(resp, handles) {
  const reader = resp.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  while (true) {
    const { value, done } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let idx;
    while ((idx = buffer.indexOf("\n\n")) >= 0) {
      handleFrame(buffer.slice(0, idx), handles);
      buffer = buffer.slice(idx + 2);
    }
  }
}

// Streamed text arrives incrementally; accumulate the full source in dataset.md
// and re-render the whole bubble each tick so markdown stays well-formed (and we
// avoid per-token flicker from re-parsing partial tokens into throwaway nodes).
function renderStreamText(textEl, fullRaw) {
  textEl.dataset.md = fullRaw;
  textEl.innerHTML = renderMarkdown(fullRaw);
}

function handleFrame(frame, handles) {
  const dataLine = frame.split("\n").find(l => l.startsWith("data:"));
  if (!dataLine) return;
  let ev;
  try { ev = JSON.parse(dataLine.slice(5).trim()); } catch (e) { return; }
  switch (ev.type) {
    case "thinking":
      handles.thinking.hidden = false;
      handles.thinking.open = true;
      handles.thinkingBody.textContent += ev.payload;
      break;
    case "text":
      renderStreamText(handles.text, (handles.text.dataset.md || "") + (ev.payload || ""));
      break;
    case "tool_use": {
      handles.tools.hidden = false;
      // One chip per tool, with how many times it ran: a busy reply would otherwise be a wall of "Bash".
      const name = ev.payload || "";
      let chip = [...handles.tools.children].find(c => c.dataset.tool === name);
      if (!chip) {
        chip = document.createElement("span");
        chip.className = "tool-chip";
        chip.dataset.tool = name;
        chip.dataset.count = "0";
        chip.textContent = "⚙ " + toolChipName(name);
        chip.title = name;
        const n = document.createElement("span");
        n.className = "tool-chip__count";
        chip.appendChild(n);
        handles.tools.appendChild(chip);
      }
      const count = Number(chip.dataset.count) + 1;
      chip.dataset.count = String(count);
      chip.querySelector(".tool-chip__count").textContent = count > 1 ? "×" + count : "";
      break;
    }
    case "tool_result": {
      const created = parseCreatedTask(ev.payload);
      if (created) appendTaskLink(handles, created);
      const saved = parseSavedFile(ev.payload);
      if (saved) fileCardsBox(handles.text.closest(".msg")).appendChild(fileCard(saved));
      break;
    }
    case "result":
      if (ev.payload) renderStreamText(handles.text, ev.payload);
      break;
    case "compacted": {
      const msg = handles.text.closest(".msg");
      if (msg && !msg.previousElementSibling?.classList.contains("compact-note")) msg.before(compactNote(ev.payload));
      break;
    }
    case "stopped": {
      handles.text.classList.remove("is-streaming");
      handles.text.after(stoppedNote(!handles.text.textContent.trim()));
      break;
    }
    case "interrupted": {
      // The server is restarting: the reply stops here and the page shouldn't reload from it.
      handles.interrupted = true;
      handles.text.classList.remove("is-streaming");
      const note = document.createElement("div");
      note.className = "is-error";
      note.textContent = L("chat.interrupted");
      handles.text.after(note);
      break;
    }
    case "error":
      handles.text.classList.add("is-error");
      handles.text.textContent = L("chat.errored", { msg: ev.payload || L("chat.errGeneric") });
      break;
    case "done":
      handles.thinking.open = false;
      if (typeof refreshQuota === "function") setTimeout(refreshQuota, 1500); // the reply's cost moved my month
      break;
    default:
      break;
  }
  if (atMessageBottom()) scrollToBottomSoon();
}

/** "mcp__superagent__list_tasks" reads as "list_tasks": the server prefix is noise to a person (full name on hover). */
function toolChipName(name) {
  const m = /^mcp__[^_]+(?:_[^_]+)*?__(.+)$/.exec(name);
  return m ? m[1] : name;
}

// Only create_task results carry this prefix, so other tool results stay out of the bubble.
function parseCreatedTask(payload) {
  if (!payload) return null;
  const m = /已创建任务\s+([0-9a-fA-F-]{36})（([^）]+)）/.exec(payload);
  return m ? { id: m[1], title: m[2] } : null;
}

// Inline, clickable task card appended to the assistant bubble — jumps straight to
// the task detail view; no polling, shown the moment creation succeeds.
function appendTaskLink(handles, created) {
  const card = document.createElement("button");
  card.type = "button";
  card.className = "task-link";
  card.title = L("chat.openTask");
  const icon = document.createElement("span");
  icon.className = "task-link__icon";
  icon.textContent = "📋";
  const title = document.createElement("span");
  title.className = "task-link__title";
  title.textContent = created.title || created.id; // textContent → no XSS from task title
  card.append(icon, title);
  card.addEventListener("click", () => { setView("tasks"); openTask(created.id); });
  handles.text.parentNode.appendChild(card);
}

function setStreaming(on) {
  streaming = on;
  el.input.disabled = on;
  chatImages.setDisabled(on);
  setSendButtonStop(on);
}

/** The send button doubles as Stop while a reply is coming in: one we sent, or a running turn we re-attached to. */
function setSendButtonStop(on) {
  el.sendBtn.classList.toggle("is-stop", on);
  el.sendBtn.textContent = on ? "■" : "↑";
  el.sendBtn.title = on ? L("msg.stop") : L("msg.send");
  el.sendBtn.disabled = on ? false : noChatModel;
}

function relativeTime(iso) {
  const diff = Date.now() - new Date(iso).getTime();
  const m = Math.floor(diff / 60000);
  if (m < 1) return "now";
  if (m < 60) return m + "m";
  const h = Math.floor(m / 60);
  if (h < 24) return h + "h";
  return Math.floor(h / 24) + "d";
}

function autoGrow() {
  el.input.style.height = "auto";
  el.input.style.height = Math.min(el.input.scrollHeight, 180) + "px";
}

// ---------- quick replies: a button for the answer a reply asks for ----------
// When the latest reply asks whether to create a task, or ends a task's parameter table with "下一步：回复「…」",
// a button sends that answer, so the user needn't type it. Only on the last message, and gone once anything is sent.
const QUICK_CREATE = /要创建吗[？?]/;
const QUICK_CONFIRM = /确认创建吗[？?]/; // an agent proposing a new agent
const QUICK_CONFIRM_EDIT = /确认修改吗[？?]/; // an agent proposing to edit an agent
const QUICK_HANDOFF = /确认交给它吗[？?]/; // an agent proposing to hand work to another agent
const QUICK_NEXT = /下一步[：:]\s*回复\s*([^\n]+)/;

/** The answers a "下一步：回复「A」或「B」" line offers, at most three. */
function nextReplies(text) {
  const line = QUICK_NEXT.exec(text || "");
  if (!line) return [];
  return [...line[1].matchAll(/[「“"]([^」”"\n]{1,80})[」”"]/g)].map(m => m[1].trim()).filter(Boolean).slice(0, 3);
}

function quickReplyButton(reply, onClick) {
  const btn = document.createElement("button");
  btn.type = "button";
  btn.className = "quick-reply";
  btn.textContent = reply;
  btn.title = L("chat.quickReplyHint");
  btn.addEventListener("click", onClick);
  return btn;
}

function attachQuickReplies() {
  el.messages.querySelectorAll(".quick-replies").forEach(x => x.remove());
  const all = el.messages.querySelectorAll(".msg");
  const last = all[all.length - 1];
  if (!last || !last.classList.contains("msg--agent") || last.classList.contains("msg--background") || streaming) return;
  const bubble = last.querySelector(".bubble");
  const text = (bubble && (bubble.dataset.md || bubble.textContent)) || "";
  const next = nextReplies(text);
  const replies = next.length ? next : QUICK_CONFIRM_EDIT.test(text) ? [L("chat.quickConfirmEdit")]
    : QUICK_HANDOFF.test(text) ? [L("chat.quickHandoff")]
    : QUICK_CONFIRM.test(text) ? [L("chat.quickConfirm")]
    : QUICK_CREATE.test(text) ? [L("chat.quickCreate")] : [];
  if (!replies.length) return;
  const row = document.createElement("div");
  row.className = "quick-replies";
  replies.forEach(reply => row.appendChild(quickReplyButton(reply, () => {
    if (streaming) return;
    row.remove();
    el.input.value = reply;
    el.composer.requestSubmit();
  })));
  last.appendChild(row);
}
// The model's CLI compacted the conversation to keep going (its own feature): one quiet line above that reply.
function compactNote(payload) {
  let d = {};
  try { d = JSON.parse(payload || "{}"); } catch (e) { /* no details */ }
  const k = n => new Intl.NumberFormat(I18N.getLang() === "zh" ? "zh-CN" : "en", { notation: "compact", maximumFractionDigits: 1 }).format(n);
  const line = document.createElement("div");
  line.className = "compact-note";
  const text = document.createElement("span");
  text.textContent = (d.trigger === "manual" ? L("chat.compactedManual") : L("chat.compacted"))
    + (d.pre && d.post ? L("chat.compactedSize", { pre: k(d.pre), post: k(d.post) })
      : d.post ? L("chat.compactedNow", { post: k(d.post) }) : "");
  line.appendChild(text);
  line.title = L(d.trigger === "inferred" ? "chat.compactedInferred" : "chat.compactedHint");
  return line;
}

Object.assign(api, {
  agentCompactions: id => fetch("/api/v1/agents/" + encodeURIComponent(id) + "/compactions").then(kbJson),
});

/** On a reload: the line above each reply during which the conversation was compacted. */
async function attachCompactions(agentId) {
  const list = await api.agentCompactions(agentId).catch(() => null);
  if (!list || activeAgentId !== agentId) return;
  list.forEach(c => {
    const msg = c.messageId && el.messages.querySelector('.msg[data-mid="' + CSS.escape(c.messageId) + '"]');
    if (!msg || msg.previousElementSibling?.classList.contains("compact-note")) return;
    msg.before(compactNote(c.detail));
  });
}
