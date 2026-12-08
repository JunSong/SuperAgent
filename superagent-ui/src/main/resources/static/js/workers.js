// SuperAgent UI — Admin: the platform's Workers (the machines agents run on) and where the company's new workspaces go.
// Classic script sharing one global scope with the others; index.html loads them in order.
"use strict";

// The registration token is shown once, inside the command that starts a Worker; the server keeps only its hash.
// Only the platform operator's admins manage Workers (others get a 403 for the list and see a note instead).
// Everything a Worker reported about itself is shown as text (textContent), never as markup.
Object.assign(api, {
  wkList: () => fetch("/api/v1/workers"),
  wkNewToken: () => kbPost("/api/v1/workers/registration-token", {}),
  wkToken: () => fetch("/api/v1/workers/registration-token"),
  wkDrain: id => kbPost("/api/v1/workers/" + encodeURIComponent(id) + "/drain", {}),
  wkResume: id => kbPost("/api/v1/workers/" + encodeURIComponent(id) + "/resume", {}),
  wkRevoke: id => kbPost("/api/v1/workers/" + encodeURIComponent(id) + "/revoke", {}),
});

const wkEl = {
  add: document.getElementById("wkAdd"),
  operatorOnly: document.getElementById("wkOperatorOnly"),
  manage: document.getElementById("wkManage"),
  created: document.getElementById("wkCreated"),
  cmd: document.getElementById("wkCmd"),
  copy: document.getElementById("wkCopy"),
  done: document.getElementById("wkCreatedDone"),
  rows: document.getElementById("wkRows"),
  token: document.getElementById("wkToken"),
  empty: document.getElementById("wkEmpty"),
};

async function loadWorkers() {
  try {
    const res = await api.wkList();
    const manages = res.status !== 403;
    wkEl.add.hidden = !manages;
    wkEl.manage.hidden = !manages;
    wkEl.operatorOnly.hidden = manages;
    if (manages) {
      renderWorkers(await kbJson(res));
      const token = await kbJson(await api.wkToken());
      wkEl.token.textContent = token && token.createdAt
        ? L("wk.tokenAt", { time: new Date(token.createdAt).toLocaleString() }) : L("wk.tokenNone");
    }
  } catch (e) {
    showToast(e.message, true);
  }
}

function renderWorkers(workers) {
  wkEl.empty.hidden = workers.length > 0;
  wkEl.rows.replaceChildren(...workers.map(wkRow));
}

function wkRow(w) {
  const tr = document.createElement("tr");
  const name = document.createElement("td");
  const b = document.createElement("b");
  b.textContent = w.name;
  name.appendChild(b);
  const about = document.createElement("div");
  about.className = "wk-labels";
  about.textContent = [L("wk.kind." + w.kind), w.owner ? L("wk.owner", { owner: w.owner }) : "",
    w.version ? "v" + w.version : ""].filter(Boolean).join(" · ");
  name.appendChild(about);
  const status = document.createElement("td");
  const dot = document.createElement("span");
  dot.className = "wk-dot" + (w.online ? " is-on" : "");
  status.append(dot, document.createTextNode(L(w.online ? "wk.online" : "wk.offline")));
  if (w.state === "DRAINING" || w.state === "REVOKED") {
    const s = document.createElement("div");
    s.className = "wk-labels";
    s.textContent = L("wk.status." + w.state);
    status.appendChild(s);
  }
  const refused = wkInfo(w).refused;
  if (!w.online && refused) {
    const why = document.createElement("div");
    why.className = "wk-labels wk-refused";
    why.textContent = String(refused);
    status.appendChild(why);
  }
  if (w.online) {
    const load = document.createElement("div");
    load.className = "wk-labels";
    load.textContent = w.capacity > 0 ? L("wk.loadOf", { running: w.running, capacity: w.capacity })
      : L("wk.load", { running: w.running });
    status.appendChild(load);
    const machine = wkLoad(w.load);
    if (machine) {
      const m = document.createElement("div");
      m.className = "wk-labels";
      m.textContent = machine;
      status.appendChild(m);
    }
  }
  const machine = document.createElement("td");
  machine.textContent = wkMachine(w);
  const seen = document.createElement("td");
  seen.textContent = w.lastSeenAt ? relativeTime(w.lastSeenAt) : L("wk.never");
  const actions = document.createElement("td");
  actions.className = "ctable__actions-col";
  if (w.state !== "DRAINING" && w.state !== "REVOKED") actions.appendChild(wkButton("wk.drain", () => wkDrain(w)));
  if (w.state === "DRAINING") actions.appendChild(wkButton("wk.resume", async () => { await api.wkResume(w.id); loadWorkers(); }));
  if (w.state !== "REVOKED") actions.appendChild(wkButton("wk.revoke", () => wkRevoke(w), true));
  tr.append(name, status, machine, seen, actions);
  return tr;
}

/** What it reported: its system, its CLIs and their versions, other programs, how its runs are kept apart. */
function wkMachine(w) {
  const r = wkInfo(w);
  const parts = [];
  if (r.os) parts.push(String(r.os));
  if (Array.isArray(r.clis) && r.clis.length) {
    const versions = r.cliVersions && typeof r.cliVersions === "object" ? r.cliVersions : {};
    parts.push(r.clis.map(c => versions[c] ? c + " " + versions[c] : c).join(", "));
  }
  if (Array.isArray(r.programs) && r.programs.length) parts.push(r.programs.join(", "));
  if (w.isolation) parts.push(w.isolation === "none" ? L("wk.isolation.none") : String(w.isolation));
  return parts.join(" · ") || "—";
}

/** Its machine's load in its last heartbeat: CPU, memory in use, disk left where its workspaces are. */
function wkLoad(load) {
  if (!load) return "";
  const gb = n => (n / 1073741824).toFixed(n >= 10 * 1073741824 ? 0 : 1);
  const parts = [];
  if (typeof load.cpu === "number") parts.push(L("wk.cpu", { pct: Math.round(load.cpu * 100) }));
  if (load.memoryTotal) parts.push(L("wk.memory", { used: gb(load.memoryTotal - (load.memoryFree || 0)), total: gb(load.memoryTotal) }));
  if (load.diskTotal) parts.push(L("wk.disk", { free: gb(load.diskFree || 0) }));
  return parts.join(" · ");
}

/** What the Worker reported about itself (its info JSON); {} when there's none or it doesn't parse. */
function wkInfo(w) {
  try { return (w.info && JSON.parse(w.info)) || {}; } catch (e) { return {}; }
}

function wkButton(key, onClick, danger) {
  const btn = document.createElement("button");
  btn.type = "button";
  btn.className = "btn btn--sm" + (danger ? " btn--danger" : "");
  btn.textContent = L(key);
  btn.addEventListener("click", onClick);
  return btn;
}

function wkDrain(w) {
  kbOpenModal({
    title: L("wk.drainTitle", { name: w.name }), submit: L("wk.drain"), message: L("wk.drainMsg"),
    action: async () => { await api.wkDrain(w.id); loadWorkers(); },
  });
}

function wkRevoke(w) {
  kbOpenModal({
    title: L("wk.revokeTitle", { name: w.name }), submit: L("wk.revoke"), danger: true, message: L("wk.revokeMsg"),
    action: async () => { await api.wkRevoke(w.id); loadWorkers(); },
  });
}

wkEl.add.addEventListener("click", () => {
  kbOpenModal({
    title: L("wk.addTitle"), submit: L("wk.create"), message: L("wk.addMsg"),
    action: async () => {
      const made = await api.wkNewToken();
      wkShowCommand(made.token);
    },
  });
});

/** The one time the token is seen: in the lines that go into a Worker's config/worker.env. */
function wkShowCommand(token) {
  wkEl.cmd.textContent = "# " + L("wk.cmdEnv") + "\n"
    + "SUPERAGENT_CONTROL_URL=" + location.origin + "\n"
    + "SUPERAGENT_WORKER_TOKEN=" + token + "\n"
    + "# " + L("wk.cmdStart");
  wkEl.created.hidden = false;
  loadWorkers();
}

wkEl.copy.addEventListener("click", async () => {
  try {
    await navigator.clipboard.writeText(wkEl.cmd.textContent);
    showToast(L("wk.copied"));
  } catch (e) {
    showToast(L("wk.copyFailed"), true);
  }
});

wkEl.done.addEventListener("click", () => {
  wkEl.cmd.textContent = ""; // gone from the page as well
  wkEl.created.hidden = true;
});

// ---------- My computer: the employee's own computers as personal Workers (v0.4 §7) ----------

Object.assign(api, {
  mcList: () => fetch("/api/v1/my-computers"),
  mcNewCode: () => kbPost("/api/v1/my-computers/binding-code", {}),
  mcRemove: id => fetch("/api/v1/my-computers/" + encodeURIComponent(id), { method: "DELETE" }),
});

const mcEl = {
  add: document.getElementById("mcAdd"),
  off: document.getElementById("mcOff"),
  created: document.getElementById("mcCreated"),
  expires: document.getElementById("mcExpires"),
  cmd: document.getElementById("mcCmd"),
  download: document.getElementById("mcDownload"),
  noProgram: document.getElementById("mcNoProgram"),
  dirs: document.getElementById("mcDirs"),
  os: document.getElementById("mcOs"),
  auto: document.getElementById("mcAuto"),
  autoRow: document.getElementById("mcAutoRow"),
  copy: document.getElementById("mcCopy"),
  done: document.getElementById("mcDone"),
  table: document.getElementById("mcTable"),
  rows: document.getElementById("mcRows"),
  empty: document.getElementById("mcEmpty"),
};

async function loadMyComputers() {
  try {
    const d = await kbJson(await api.mcList());
    mcEl.add.hidden = !d.allowed;
    mcEl.off.hidden = d.allowed;
    const mine = d.computers || [];
    mcEl.table.hidden = mine.length === 0;
    mcEl.empty.hidden = mine.length > 0 || !d.allowed;
    mcOptions = d.options || {};
    mcWanted = d.clis || [];
    mcDownloadable = !!d.downloadable;
    mcControlUrl = d.controlUrl || location.origin;
    mcEl.rows.replaceChildren(...mine.map(mcCard));
    showMcWait(d);
  } catch (e) {
    showToast(e.message, true);
  }
}

let mcOptions = {};
let mcWanted = [];
let mcDownloadable = false;
let mcControlUrl = location.origin;
let mcCode = null;

/** What the computer lacks of what runs need (the company's CLIs, git), each with how to install it. */
function mcMissing(w) {
  let r = {};
  try { r = JSON.parse(w.info || "{}") || {}; } catch (e) { r = {}; }
  if (!Array.isArray(r.clis)) return null; // not reported yet
  const lacks = mcWanted.filter(c => !r.clis.includes(c.cli));
  const box = document.createElement("div");
  box.className = "mc-missing";
  if (!lacks.length) {
    box.textContent = L("mc.allClis");
    return box;
  }
  const head = document.createElement("div");
  head.textContent = L("mc.lacks", { list: lacks.map(c => c.name).join("、") });
  box.appendChild(head);
  lacks.forEach(c => {
    const line = document.createElement("code");
    line.textContent = c.install || L("mc.installGit");
    box.appendChild(line);
  });
  return box;
}

/** The one line that starts the Worker on the employee's computer, for its system. */
function mcCommand() {
  const dirs = mcEl.dirs.value.trim();
  if (mcEl.os.value === "windows") {
    return "cd $HOME\\Downloads; "
      + (mcCode ? "$env:SUPERAGENT_WORKER_TOKEN=\"" + mcCode + "\"; " : "")
      + (dirs ? "$env:SUPERAGENT_ALLOWED_DIRS=\"" + dirs.replace(/"/g, "") + "\"; " : "")
      + "$env:SUPERAGENT_CONTROL_URL=\"" + mcControlUrl + "\"; "
      + "java -jar superagent-worker.jar --data-dir \"$HOME\\.superagent-worker\""
      // Kept in the data directory and started by Windows at sign-in with javaw: no window, back after a reboot.
      + (mcEl.auto.checked ? " --autostart on" : "");
  }
  const q = s => "'" + s.replace(/'/g, "'\\''") + "'";
  return "cd ~/Downloads && "
    + (mcCode ? "SUPERAGENT_WORKER_TOKEN=" + mcCode + " " : "")
    + (dirs ? "SUPERAGENT_ALLOWED_DIRS=" + q(dirs) + " " : "")
    + "SUPERAGENT_CONTROL_URL=" + q(mcControlUrl) + " "
    + "java -jar superagent-worker.jar --data-dir ~/.superagent-worker";
}

function mcShowCommand() {
  mcEl.autoRow.hidden = mcEl.os.value !== "windows";
  mcEl.cmd.textContent = mcCommand();
}
mcEl.auto.addEventListener("change", mcShowCommand);
mcEl.dirs.addEventListener("input", mcShowCommand);
mcEl.os.addEventListener("change", mcShowCommand);

/** One of my computers as a card: who and how it is up top, what it has and my settings for it below. */
function mcCard(w) {
  const info = wkInfo(w);
  const card = mcNode("article", "mc-card");
  const head = mcNode("header", "mc-card__head");
  const dot = mcNode("span", "wk-dot" + (w.online ? " is-on" : ""));
  const title = mcNode("div", "mc-card__title");
  title.append(mcNode("b", "", w.name), mcNode("span", "mc-card__meta", [L("wk.kind." + w.kind), w.version ? "v" + w.version : "",
    info.os ? String(info.os) : "", w.isolation ? (w.isolation === "none" ? L("wk.isolation.none") : String(w.isolation)) : ""]
    .filter(Boolean).join(" · ")));
  const status = mcNode("div", "mc-card__status");
  const now = [L(w.online ? "wk.online" : "wk.offline")];
  if (w.online) now.push(w.capacity > 0 ? L("wk.loadOf", { running: w.running, capacity: w.capacity }) : L("wk.load", { running: w.running }));
  now.push(w.lastSeenAt ? relativeTime(w.lastSeenAt) : L("wk.never"));
  status.appendChild(mcNode("div", "", now.join(" · ")));
  const more = [];
  if (w.state === "DRAINING" || w.state === "REVOKED") more.push(L("wk.status." + w.state));
  if (w.online && wkLoad(w.load)) more.push(wkLoad(w.load));
  if (w.online && w.load && w.load.idle != null) more.push(L(w.load.idle ? "mc.idleNow" : "mc.inUseNow"));
  if (more.length) status.appendChild(mcNode("div", "mc-card__sub", more.join(" · ")));
  if (!w.online && info.refused) status.appendChild(mcNode("div", "mc-card__sub wk-refused", String(info.refused)));
  head.append(dot, title, status, wkButton("mc.remove", () => kbOpenModal({
    title: L("mc.removeTitle", { name: w.name }), submit: L("mc.remove"), danger: true, message: L("mc.removeMsg"),
    action: async () => {
      const res = await api.mcRemove(w.id);
      if (!res.ok) throw new Error((await res.json().catch(() => ({}))).message || res.statusText);
      loadMyComputers();
    },
  }), true));
  const body = mcNode("div", "mc-card__body");
  body.append(mcTools(w, info), mcChoices(w, mcOptions[w.id] || { idleOnly: false, maxRuns: null }));
  card.append(head, body);
  return card;
}

function mcNode(tag, cls, text) {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = text;
  return n;
}

/** Its CLIs (with versions) and other programs as chips, then what it still lacks and how to install it. */
function mcTools(w, info) {
  const sec = mcNode("section", "mc-sec");
  sec.appendChild(mcNode("h4", "mc-sec__title", L("mc.secTools")));
  const chips = mcNode("div", "mc-chips");
  const versions = info.cliVersions && typeof info.cliVersions === "object" ? info.cliVersions : {};
  (Array.isArray(info.clis) ? info.clis : []).forEach(c => {
    const chip = mcNode("span", "mc-chip", c);
    if (versions[c]) chip.appendChild(mcNode("small", "", versions[c]));
    chips.appendChild(chip);
  });
  (Array.isArray(info.programs) ? info.programs : []).forEach(p => chips.appendChild(mcNode("span", "mc-chip mc-chip--plain", p)));
  if (!chips.childElementCount) chips.appendChild(mcNode("span", "mc-card__sub", "—"));
  sec.appendChild(chips);
  const missing = mcMissing(w);
  if (missing) sec.appendChild(missing);
  return sec;
}

mcEl.add.addEventListener("click", async () => {
  try {
    const made = await api.mcNewCode();
    mcCode = made.code;
    mcEl.os.value = /win/i.test(navigator.platform || navigator.userAgent) ? "windows" : "unix";
    mcEl.download.hidden = !mcDownloadable;
    mcEl.noProgram.hidden = mcDownloadable;
    mcShowCommand();
    mcEl.expires.textContent = L("mc.expires", { time: new Date(made.expiresAt).toLocaleTimeString() });
    mcEl.created.hidden = false;
  } catch (e) {
    showToast(e.message, true);
  }
});

mcEl.copy.addEventListener("click", async () => {
  try {
    await navigator.clipboard.writeText(mcEl.cmd.textContent);
    showToast(L("wk.copied"));
  } catch (e) {
    showToast(L("wk.copyFailed"), true);
  }
});

mcEl.done.addEventListener("click", () => {
  mcCode = null;
  mcEl.cmd.textContent = ""; // gone from the page as well
  mcEl.created.hidden = true;
  loadMyComputers();
});

// ---------- Where I run an agent: the cloud or my own computer (v0.4 §7) ----------

const runOnEl = { btn: document.getElementById("runOnBtn"), label: document.getElementById("runOnLabel") };
let runOnAgent = null;
let runOnNow = "cloud";

function showRunOn(d) {
  runOnNow = d.runOn;
  runOnEl.btn.hidden = !d.allowed;
  runOnEl.label.textContent = L(d.runOn === "my_computer" ? "runon.mine" : "runon.cloud");
}

async function loadRunOn(agentId) {
  runOnAgent = agentId;
  runOnEl.btn.hidden = true;
  try {
    const d = await kbJson(await fetch("/api/v1/agents/" + encodeURIComponent(agentId) + "/run-location"));
    if (runOnAgent === agentId) showRunOn(d);
  } catch (e) { /* stays hidden: the cloud */ }
}

runOnEl.btn.addEventListener("click", async () => {
  if (!runOnAgent) return;
  const next = runOnNow === "my_computer" ? "cloud" : "my_computer";
  try {
    const d = await kbJson(await fetch("/api/v1/agents/" + encodeURIComponent(runOnAgent) + "/run-location", {
      method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ runOn: next }),
    }));
    showRunOn(d);
    showToast(L(d.runOn === "my_computer" ? "runon.toMine" : "runon.toCloud"));
  } catch (e) {
    showToast(e.message, true);
  }
});

/** The person's computer is offline for this agent: offer to run it in the cloud and send the message again. */
function offerCloud(message) {
  kbOpenModal({
    title: L("runon.offlineTitle"), submit: L("runon.toCloudAndSend"), message: message,
    action: async () => {
      const d = await kbJson(await fetch("/api/v1/agents/" + encodeURIComponent(runOnAgent) + "/run-location", {
        method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ runOn: "cloud" }),
      }));
      showRunOn(d);
      setTimeout(() => document.getElementById("composer").requestSubmit(), 0); // the text was given back to the box
    },
  });
}

// How long my tasks wait for my computer before running in the cloud: mine, or the company's.
const mcWait = { input: document.getElementById("mcWait"), save: document.getElementById("mcWaitSave"),
  row: document.getElementById("mcWaitRow") };

function showMcWait(d) {
  mcWait.row.hidden = !d.allowed;
  mcWait.input.value = d.offlineWaitMinutes == null ? "" : d.offlineWaitMinutes;
  mcWait.input.placeholder = L("mc.waitCompany", { minutes: d.companyOfflineWaitMinutes });
}

mcWait.save.addEventListener("click", async () => {
  const v = mcWait.input.value.trim();
  try {
    const d = await kbJson(await fetch("/api/v1/my-computers/offline-wait", {
      method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ minutes: v === "" ? null : Number(v) }),
    }));
    showMcWait(d);
    showToast(L("settings.saved"));
  } catch (e) {
    showToast(e.message, true);
  }
});

/** My settings for it, saved on change: only while idle, at most how many at once, the review model; its folders. */
function mcChoices(w, o) {
  const info = wkInfo(w);
  const sec = mcNode("section", "mc-sec");
  sec.appendChild(mcNode("h4", "mc-sec__title", L("mc.secSettings")));
  const form = mcNode("div", "mc-form");
  const row = (label, control, hint) => {
    const l = mcNode("div", "mc-form__label", label.replace(/[:：]\s*$/, ""));
    const c = mcNode("div", "mc-form__control");
    c.appendChild(control);
    if (hint) c.appendChild(mcNode("div", "mc-card__sub", hint));
    form.append(l, c);
    return [l, c];
  };
  const idleOn = document.createElement("input");
  idleOn.type = "checkbox";
  idleOn.checked = !!o.idleOnly;
  idleOn.disabled = info.idleKnown === false && !o.idleOnly;
  const idle = mcNode("label", "check-field");
  idle.append(idleOn, mcNode("span", "", L("mc.idleOnlyShort")));
  row(L("mc.idleLabel"), idle, info.idleKnown === false ? L("mc.idleUnknown").replace(/^[\s（(]+|[）)]\s*$/g, "") : null);
  const maxIn = document.createElement("input");
  maxIn.type = "number";
  maxIn.min = "1";
  maxIn.max = "64";
  maxIn.className = "mc-input mc-input--num";
  maxIn.value = o.maxRuns == null ? "" : o.maxRuns;
  maxIn.placeholder = L("mc.maxAuto");
  row(L("mc.maxRuns"), maxIn);
  // A review there switches to another model its account lists: automatically, or the one chosen here.
  const models = Array.isArray(o.models) ? o.models : [];
  const reviewIn = document.createElement("select");
  reviewIn.className = "mc-input";
  reviewIn.appendChild(new Option(L("mc.reviewAuto"), ""));
  models.forEach(m => reviewIn.appendChild(new Option(m, m)));
  reviewIn.value = o.reviewModel && models.includes(o.reviewModel) ? o.reviewModel : "";
  if (models.length) row(L("mc.reviewModel"), reviewIn);
  const allowed = Array.isArray(info.allowedDirs) ? info.allowedDirs : [];
  const dirs = mcNode("div", "mc-dirs");
  (allowed.length ? allowed : ["—"]).forEach(d => {
    // Long paths break after a separator, never inside a folder's name.
    const code = mcNode("code");
    d.split(/(?<=[\\/])/).forEach((part, i) => {
      if (i) code.appendChild(document.createElement("wbr"));
      code.appendChild(document.createTextNode(part));
    });
    code.title = d;
    dirs.appendChild(code);
  });
  row(L("mc.dirsLabel"), dirs, L("mc.allowedDirsHint"));
  const save = async () => {
    try {
      await kbJson(await fetch("/api/v1/my-computers/" + encodeURIComponent(w.id) + "/options", {
        method: "PUT", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ idleOnly: idleOn.checked, maxRuns: maxIn.value === "" ? null : Number(maxIn.value),
          reviewModel: reviewIn.value }),
      }));
      showToast(L("settings.saved"));
      loadMyComputers();
    } catch (e) {
      showToast(e.message, true);
    }
  };
  idleOn.addEventListener("change", save);
  maxIn.addEventListener("change", save);
  reviewIn.addEventListener("change", save);
  sec.appendChild(form);
  return sec;
}
