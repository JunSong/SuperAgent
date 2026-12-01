// SuperAgent UI — One task, many windows: how a conversation's tasks stand, and answering the ones that wait.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

// Every place reads a task's card from the task itself and answers it naming the question it shows, so an answer
// given somewhere else, or to an earlier version of the question, is refused rather than taken for this one.
Object.assign(api, {
  taskCards: ids => fetch("/api/v1/tasks/cards?ids=" + ids.map(encodeURIComponent).join(",")).then(kbJson),
});

const TASK_CARDS_MAX = 100;
const waitsEl = document.getElementById("taskWaits");
const taskCards = { agentId: null, ids: [], byId: new Map(), drawn: null, open: null, sending: new Set(), tick: 0 };

function clearTaskWaits() {
  taskCards.agentId = null;
  taskCards.ids = [];
  taskCards.byId = new Map();
  taskCards.drawn = null;
  waitsEl.hidden = true;
  waitsEl.replaceChildren();
}

/** Shows how {@code ids} (newest first; the ones not over) stand in the open conversation of {@code agentId}. */
async function showTaskCards(agentId, ids) {
  if (taskCards.agentId !== agentId) clearTaskWaits();
  taskCards.agentId = agentId;
  taskCards.ids = ids.slice(0, TASK_CARDS_MAX);
  [...taskCards.byId.keys()].filter(id => !taskCards.ids.includes(id)).forEach(id => taskCards.byId.delete(id));
  await refreshTaskCards(taskCards.ids);
}

// Over: its status is in the list it came from, nothing more to follow.
const taskOver = status => status === "done" || status === "stopped" || status === "deleted";

/** Only the ones that may still move on their own; a full look every few rounds catches the rest. */
async function pollTaskCards() {
  if (!taskCards.ids.length) return;
  const all = taskCards.tick++ % 5 === 0;
  const ids = all ? taskCards.ids : taskCards.ids.filter(id => {
    const c = taskCards.byId.get(id);
    return !c || ACTIVE_TASK.has(c.status) || c.status === "error";
  });
  await refreshTaskCards(ids);
}

async function refreshTaskCards(ids) {
  const agentId = taskCards.agentId;
  if (!ids.length) { drawTaskWaits(); return; }
  let cards;
  try { cards = (await api.taskCards(ids)) || []; } catch (e) { return; } // keep what's shown
  if (taskCards.agentId !== agentId) return;
  ids.forEach(id => taskCards.byId.delete(id)); // gone, or no longer visible
  cards.forEach(c => taskCards.byId.set(c.id, c));
  drawDispatchStates();
  drawTaskWaits();
}

/** "spec · 25%", next to a task's status under the reply that set it off. */
function taskStateText(c) {
  const parts = [];
  if (c.step) parts.push(c.step);
  if (ACTIVE_TASK.has(c.status)) parts.push((c.progress || 0) + "%");
  return parts.join(" · ");
}

function drawDispatchStates() {
  el.messages.querySelectorAll(".sa-dispatch__row[data-task-id]").forEach(drawDispatchState);
  el.messages.querySelectorAll(".msg--task-report").forEach(m => {
    const c = taskCards.byId.get(m.dataset.taskId);
    if (c) m.className = m.className.replace(/\bis-\S*/g, "").trim() + " is-" + c.status;
  });
}

function drawDispatchState(row) {
  const c = taskCards.byId.get(row.dataset.taskId);
  if (!c) return;
  const badge = row.querySelector(".status-badge");
  if (badge) badge.replaceWith(c.retrying ? retryingBadge() : workBadge(c.status));
  let state = row.querySelector(".sa-dispatch__state");
  if (!state) {
    state = document.createElement("span");
    state.className = "sa-dispatch__state";
    row.appendChild(state);
  }
  state.textContent = taskStateText(c);
}

function retryingBadge() {
  const b = workBadge("running");
  b.textContent = L("waits.retrying");
  return b;
}

// ---------- what waits for you, above the composer ----------
const DISMISSED_KEY = "taskWaitsDismissed";

function dismissedWaits() {
  try { return new Set(JSON.parse(localStorage.getItem(DISMISSED_KEY)) || []); } catch (e) { return new Set(); }
}

function dismissWait(questionId) {
  const ids = [...dismissedWaits(), questionId].slice(-200);
  try { localStorage.setItem(DISMISSED_KEY, JSON.stringify(ids)); } catch (e) { /* only for this view then */ }
}

function waitingCards() {
  const dismissed = dismissedWaits();
  return taskCards.ids.map(id => taskCards.byId.get(id))
    .filter(c => c && c.mine && c.question && !dismissed.has(c.question.id) && !taskCards.sending.has(c.question.id))
    .reverse(); // the longest wait first
}

function drawTaskWaits() {
  const cards = waitingCards();
  const drawn = cards.map(c => c.question.id).join("|");
  if (drawn === taskCards.drawn) return; // never redrawn under the user's hand for nothing
  taskCards.drawn = drawn;
  waitsEl.hidden = !cards.length;
  waitsEl.replaceChildren();
  if (!cards.length) return;
  if (!cards.some(c => c.id === taskCards.open)) taskCards.open = cards[0].id;
  const head = document.createElement("div");
  head.className = "task-waits__head";
  head.textContent = L("waits.title", { n: cards.length });
  waitsEl.append(head, ...cards.map(waitItem));
}

function waitItem(c) {
  const item = document.createElement("details");
  item.className = "task-wait" + (c.status === "error" ? " is-error" : "");
  item.open = c.id === taskCards.open;
  item.addEventListener("toggle", () => { if (item.open) taskCards.open = c.id; });
  const sum = document.createElement("summary");
  const title = document.createElement("span");
  title.className = "task-wait__title";
  title.textContent = c.title;
  const step = document.createElement("span");
  step.className = "task-wait__step";
  step.textContent = c.status === "error" ? L("waits.failed") : c.step || "";
  sum.append(title, step);
  const text = document.createElement("div");
  text.className = "task-wait__text md";
  text.innerHTML = renderMarkdown(c.question.text.replace(/^\s*👉?\s*下一步[：:].*$/gm, "").trim());
  item.append(sum, text, waitActions(c));
  return item;
}

function waitActions(c) {
  const row = document.createElement("div");
  row.className = "task-wait__actions";
  const replies = nextReplies(c.question.text);
  (replies.length ? replies : [L("tasks.confirmReply")])
    .forEach(reply => row.appendChild(quickReplyButton(reply, () => answerTask(c, reply))));
  const hint = document.createElement("span");
  hint.className = "task-wait__hint";
  hint.textContent = L("waits.hint");
  const open = document.createElement("button");
  open.type = "button";
  open.className = "task-wait__link";
  open.textContent = L("waits.open");
  open.addEventListener("click", () => { setView("tasks"); openTask(c.id); });
  row.append(hint, open);
  if (c.status === "error") {
    const skip = document.createElement("button");
    skip.type = "button";
    skip.className = "task-wait__link";
    skip.textContent = L("waits.dismiss");
    skip.addEventListener("click", () => { dismissWait(c.question.id); drawTaskWaits(); });
    row.appendChild(skip);
  }
  return row;
}

/** Straight to the task, in the user's words; gone from the list at once, back if it couldn't be sent. */
async function answerTask(c, reply) {
  taskCards.sending.add(c.question.id);
  drawTaskWaits();
  try {
    await kbJson(await api.taskMessage(c.id, reply, [], [], c.question.id));
  } catch (e) {
    taskCards.sending.delete(c.question.id);
    showToast(e.message || L("tasks.steerFailed"), true);
  }
  await refreshTaskCards([c.id]);
  // Stopped on the very same question again (nothing changed): it's asked again, so show it again.
  setTimeout(() => { taskCards.sending.delete(c.question.id); drawTaskWaits(); }, 8000);
}

setInterval(() => {
  if (!document.hidden && el.messages.offsetParent !== null) pollTaskCards();
}, 4000);
