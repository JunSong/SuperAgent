// SuperAgent — the coding plugin's part of a task page: where the task works (the bar above the steps), and its spec,
// changes, checks, review and conflicts tabs. Loaded by the app at start (loadPluginScripts); draws only coding tasks.
"use strict";

(() => {
const CD_TABS = [["hspec", "hn.tabSpec"], ["hdiff", "hn.tabDiff"], ["hverify", "hn.tabVerify"], ["hreview", "hn.tabReview"],
  ["haccept", "hn.tabAccept"], ["hresolve", "hn.tabResolve"]];
const made = Object.fromEntries(CD_TABS.map(([key, label]) => [key, hnAddTab(key, L(label))]));
made.hspec.body.className = "hn-spec";
const cdEl = {
  spec: made.hspec.body, diff: made.hdiff.body, verify: made.hverify.body, review: made.hreview.body,
  accept: made.haccept.body, resolve: made.hresolve.body,
  tabs: Object.fromEntries(CD_TABS.map(([key]) => [key, made[key].tab])),
};

function renderHarnessEnv(h) {
  const w = h.workspace;
  hnEl.env.replaceChildren();
  if (!w) return;
  // {@code shown}: a short form for a long value; {@code full}: what the tooltip shows and a click copies.
  const kv = (label, shown, mono, full) => {
    const d = hnEl2("div", "hn-kv" + (full ? " is-copy" : ""));
    d.append(hnEl2("span", null, label));
    const b = hnEl2("b");
    if (mono) b.append(hnEl2("code", null, shown || "—")); else b.textContent = shown || "—";
    d.dataset.tip = (full || shown || "—") + (full ? "\n— " + L("hn.clickCopy") : "");
    // Near the right edge the tip opens leftwards, so it stays on screen.
    d.addEventListener("mouseenter", () => {
      d.classList.toggle("tip-left", d.getBoundingClientRect().left > window.innerWidth / 2);
    });
    if (full) {
      b.addEventListener("click", () => navigator.clipboard.writeText(full).then(() => showToast(L("hn.copied"))).catch(() => {}));
    }
    d.appendChild(b);
    hnEl.env.appendChild(d);
  };
  const cmds = h.verifyCommands || [];
  kv(L(w.mode === "local" ? "hn.repoLocal" : "hn.repoRemote"), w.repo, true, w.repo);
  kv(L("hn.base"), w.baseBranch ? w.baseBranch + (w.baseSha ? " @ " + hnShort(w.baseSha) : "") : "", true);
  kv(L("hn.branch"), w.branch, true, w.branch);
  // The task's own copy lives deep under the server's data directory: what tells it apart is its last folder.
  kv(L("hn.dir"), w.dir ? "…/" + w.dir.split("/").filter(Boolean).slice(-2).join("/") : "", true, w.dir);
  kv(L("hn.machine"), w.machine ? L("hn.onWorker", { name: w.machine }) : L("hn.thisServer"));
  kv(L("hn.delivery"), L(w.delivery === "pr" ? "hn.deliveryPr" : "hn.deliveryMerge", { base: w.baseBranch || "" }));
  kv(L("hn.verifyCmds"), cmds.length ? L("hn.cmdCount", { n: cmds.length }) + " · " + cmds[0] : L("hn.fromSpec"),
    cmds.length > 0, cmds.length ? cmds.join("\n") : null);
}

function renderHarnessSpec(h) {
  cdEl.spec.replaceChildren();
  if (!h.spec) {
    cdEl.spec.append(hnEl2("p", "kb-empty", L("hn.noSpec")));
    return;
  }
  cdEl.spec.append(hnEl2("p", h.specApproved ? "hn-approved" : "hn-pending",
    L(h.specApproved ? "hn.specApproved" : "hn.specWaiting")));
  if (h.criteria.length) {
    const sec = hnEl2("section", "hn-section");
    const met = h.criteria.filter(c => c.met).length;
    const head = hnEl2("div", "hn-section__head");
    head.append(hnEl2("h3", null, L("hn.criteria")), hnEl2("span", "hn-section__sum", L("hn.criteriaMet", { met, n: h.criteria.length })));
    const ul = hnEl2("ul", "hn-list");
    h.criteria.forEach(c => {
      const li = hnEl2("li", "hn-ac");
      li.append(hnEl2("span", "hn-ac__mark " + (c.met ? "is-ok" : "is-wait"), c.met ? "✓" : "…"));
      const txt = hnEl2("div", "hn-ac__text", c.text);
      if (c.evidence) txt.append(hnEl2("span", "hn-ac__evidence", c.evidence));
      li.appendChild(txt);
      ul.appendChild(li);
    });
    sec.append(head, ul);
    cdEl.spec.appendChild(sec);
  }
  const body = hnEl2("div", "markdown hn-spec__body");
  body.innerHTML = renderMarkdown(h.spec);
  cdEl.spec.appendChild(body);
}

function renderHarnessDiff(h, t) {
  cdEl.diff.replaceChildren();
  if (!h.files.length) {
    cdEl.diff.append(hnEl2("p", "kb-empty", L("hn.noFiles")));
    return;
  }
  const add = h.files.reduce((n, f) => n + f.added, 0), del = h.files.reduce((n, f) => n + f.removed, 0);
  const head = hnEl2("div", "hn-section__head");
  const sum = hnEl2("span", "hn-delta");
  sum.append(hnEl2("span", "a", "+" + add), hnEl2("span", "d", "−" + del));
  head.append(hnEl2("h3", null, L("hn.filesN", { n: h.files.length })), sum);
  const ul = hnEl2("ul", "hn-list");
  h.files.forEach(f => {
    const li = hnEl2("li");
    const btn = hnEl2("button", "hn-file");
    btn.type = "button";
    const slash = f.path.lastIndexOf("/");
    const path = hnEl2("span", "hn-path");
    if (slash >= 0) path.append(hnEl2("span", "hn-dir", f.path.slice(0, slash + 1)));
    path.append(f.path.slice(slash + 1));
    const d = hnEl2("span", "hn-delta");
    d.append(hnEl2("span", "a", "+" + f.added), hnEl2("span", "d", "−" + f.removed));
    btn.append(hnEl2("span", "hn-chev", "›"), path, d);
    const pre = hnEl2("pre", "hn-diff");
    pre.hidden = true;
    const open = async () => {
      btn.setAttribute("aria-expanded", "true");
      pre.hidden = false;
      if (!pre.dataset.loaded) {
        pre.textContent = L("hn.loading");
        const text = await api.taskPart(t.id, "diff", f.path).catch(() => "");
        paintDiff(pre, text || L("hn.noDiff"));
        pre.dataset.loaded = "1";
      }
    };
    btn.addEventListener("click", () => {
      if (pre.hidden) { hnOpenFiles.add(f.path); open(); }
      else { hnOpenFiles.delete(f.path); pre.hidden = true; btn.setAttribute("aria-expanded", "false"); }
    });
    if (hnOpenFiles.has(f.path)) open();
    li.append(btn, pre);
    ul.appendChild(li);
  });
  cdEl.diff.append(head, ul);
}

function paintDiff(pre, text) {
  pre.replaceChildren(...text.split("\n").map(line => {
    const cls = line.startsWith("@@") ? "h" : line.startsWith("+") && !line.startsWith("+++") ? "p"
      : line.startsWith("-") && !line.startsWith("---") ? "m" : "";
    return hnEl2("span", cls, line || " ");
  }));
}

/** Exit codes that mean the shell never ran the command: 2 syntax, 126 not runnable, 127 not found. */
const HN_NOT_RUN = [2, 126, 127];

function renderHarnessVerify(h) {
  cdEl.verify.replaceChildren();
  const head = hnEl2("div", "hn-section__head");
  head.append(hnEl2("h3", null, L("hn.tabVerify")), hnEl2("span", "hn-section__sum", L("hn.verifyHint")));
  cdEl.verify.appendChild(head);
  if (!h.rounds.length) {
    cdEl.verify.append(hnEl2("p", "kb-empty", L("hn.noRounds")));
    return;
  }
  const box = hnEl2("div", "hn-box");
  [...h.rounds].reverse().forEach(r => {
    const round = hnEl2("div", "hn-round");
    const failed = r.checks.filter(c => c.exitCode !== 0);
    // A command the shell couldn't start (2 / 126 / 127) is not a failing test: say so, in its own colour.
    const broken = failed.length > 0 && failed.every(c => HN_NOT_RUN.includes(c.exitCode));
    round.append(hnEl2("div", "hn-round__head " + (r.passed ? "is-ok" : broken ? "is-broken" : "is-bad"),
      L(r.passed ? "hn.roundPassed" : broken ? "hn.roundBroken" : "hn.roundFailed",
        { n: r.round, time: formatDateTime(r.at).slice(11, 16), failed: failed.length })));
    r.checks.forEach(c => {
      const row = hnEl2("div", "hn-check");
      const cmd = hnEl2("code", null, c.command);
      const notRun = c.exitCode !== 0 && HN_NOT_RUN.includes(c.exitCode);
      const exit = hnEl2("span", "hn-exit " + (c.exitCode === 0 ? "is-ok" : notRun ? "is-broken" : "is-bad"),
        L(c.exitCode === 0 ? "hn.passed" : notRun ? "hn.exitNotRun" : "hn.exitFailed", { code: c.exitCode }));
      row.append(cmd, exit, hnEl2("span", "hn-check__time", tmDuration(c.millis)));
      round.appendChild(row);
      if (c.exitCode !== 0 && c.logTail) round.appendChild(hnEl2("pre", "hn-log", c.logTail));
    });
    if (r.fix) round.appendChild(hnEl2("div", "hn-fix", L("hn.fixed", { what: r.fix })));
    box.appendChild(round);
  });
  cdEl.verify.appendChild(box);
}

function renderHarnessReview(h) {
  cdEl.review.replaceChildren();
  const reviews = h.reviews || [];
  const head = hnEl2("div", "hn-section__head");
  head.append(hnEl2("h3", null, L("hn.tabReview")), hnEl2("span", "hn-section__sum", L(reviews.length ? "hn.reviewHintLoop" : "hn.reviewHint")));
  cdEl.review.appendChild(head);
  if (reviews.length) {
    cdEl.review.appendChild(hnRounds(reviews, "review"));
  } else if (!h.findings.length) {
    const reviewed = h.steps.some(s => s.key === "review" && s.status === "done");
    cdEl.review.append(hnEl2("p", "kb-empty", L(reviewed ? "hn.reviewClean" : "hn.noReview")));
  } else {
    cdEl.review.appendChild(hnFindings(h.findings)); // a task from before the review loop
  }
  if (h.delivery) {
    const d = hnEl2("div", "hn-deliver");
    d.append(hnEl2("h3", null, L("hn.delivered")), hnEl2("p", null, h.delivery.note || ""));
    if (h.delivery.result && /^https?:/.test(h.delivery.result)) {
      const a = hnEl2("a", "link-btn", h.delivery.result);
      a.href = h.delivery.result;
      a.target = "_blank";
      a.rel = "noopener";
      d.appendChild(a);
    }
    cdEl.review.appendChild(d);
  }
}

function renderHarnessAccept(h) {
  cdEl.accept.replaceChildren();
  const head = hnEl2("div", "hn-section__head");
  head.append(hnEl2("h3", null, L("hn.tabAccept")), hnEl2("span", "hn-section__sum", L("hn.acceptHint")));
  cdEl.accept.appendChild(head);
  const reviews = h.reviews || [];
  if (!reviews.some(r => r.kind === "accept")) {
    cdEl.accept.append(hnEl2("p", "kb-empty", L("hn.noAccept")));
    return;
  }
  cdEl.accept.appendChild(hnRounds(reviews, "accept"));
}

const HN_RESOLVE_CHECKS = { "冲突标记": "markers", "继续变基": "continue", "验证命令": "verify", "审查": "review" };

/**
 * The goes at resolving the conflicts of the rebase before delivery, newest first: which commit, which files, what the
 * developer said it did, and the platform's checks of it (markers, the rebase going on, the verify commands, the review).
 */
function renderHarnessResolve(h) {
  cdEl.resolve.replaceChildren();
  const head = hnEl2("div", "hn-section__head");
  head.append(hnEl2("h3", null, L("hn.tabResolve")), hnEl2("span", "hn-section__sum", L("hn.resolveHint")));
  cdEl.resolve.appendChild(head);
  const rounds = h.conflicts || [];
  if (!rounds.length) {
    cdEl.resolve.append(hnEl2("p", "kb-empty", L("hn.noResolve")));
    return;
  }
  const box = hnEl2("div", "hn-box");
  [...rounds].reverse().forEach(r => {
    const round = hnEl2("div", "hn-round hn-look");
    const top = hnEl2("div", "hn-round__head hn-look__head " + (r.passed ? "is-ok" : "is-bad"));
    top.append(hnEl2("span", null, L("hn.roundN", { n: r.round }) + " · " + formatDateTime(r.at).slice(11, 16) + " · "
      + L(r.passed ? "hn.lookPassed" : "hn.resolveFailed")));
    if (r.model) top.append(hnEl2("span", "hn-model", r.model));
    if (r.verdict) top.append(hnEl2("span", "hn-verdict is-" + (r.verdict === "PASS" ? "ok" : "bad"), "VERDICT: " + r.verdict));
    round.appendChild(top);
    const meta = hnEl2("div", "hn-check");
    meta.append(hnEl2("b", null, L(r.commit ? "hn.resolveCommit" : "hn.resolveAfter")),
      hnEl2("span", "hn-check__time", (r.commit ? r.commit + " · " : "") + L("hn.resolveFiles", { files: (r.files || []).join("、") })));
    round.appendChild(meta);
    if (r.summary) round.appendChild(hnEl2("div", "hn-fix", L("hn.resolveSummary", { what: r.summary })));
    (r.checks || []).forEach(c => {
      const row = hnEl2("div", "hn-check");
      const key = HN_RESOLVE_CHECKS[c.name];
      row.append(hnEl2("span", "hn-exit " + (c.passed ? "is-ok" : "is-bad"), c.passed ? "✅" : "❌"),
        hnEl2("b", null, key ? L("hn.resolveCheck." + key) : c.name), hnEl2("span", "hn-check__time", c.detail || ""));
      round.appendChild(row);
    });
    if (!r.passed && r.reason) round.appendChild(hnEl2("pre", "hn-log", r.reason));
    box.appendChild(round);
  });
  cdEl.resolve.appendChild(box);
}


registerTaskView("coding", {
  render(h, t) {
    Object.values(cdEl.tabs).forEach(b => { b.hidden = false; });
    const reviews = h.reviews || [];
    // Tasks from before acceptance had no such step.
    cdEl.tabs.haccept.hidden = !h.steps.some(s => s.key === "accept");
    // Only a delivery that met conflicts has this step.
    const conflicts = h.conflicts || [];
    cdEl.tabs.hresolve.hidden = !h.steps.some(s => s.key === "resolve") && !conflicts.length;
    renderHarnessEnv(h);
    cdEl.tabs.hspec.textContent = L("hn.tabSpec") + (h.specApproved ? " ✓" : "");
    cdEl.tabs.hdiff.innerHTML = "";
    cdEl.tabs.hdiff.append(L("hn.tabDiff"), hnCount(h.files.length));
    cdEl.tabs.hverify.innerHTML = "";
    cdEl.tabs.hverify.append(L("hn.tabVerify"), hnCount(h.rounds.length || ""));
    cdEl.tabs.hverify.title = h.rounds.length ? L("hn.rounds", { n: h.rounds.length }) : "";
    cdEl.tabs.hreview.innerHTML = "";
    const looks = kind => reviews.filter(r => r.kind === kind);
    cdEl.tabs.hreview.append(L("hn.tabReview"), hnCount(reviews.length ? looks("review").length : (h.findings.length || "")));
    cdEl.tabs.haccept.innerHTML = "";
    cdEl.tabs.haccept.append(L("hn.tabAccept"), hnCount(looks("accept").length || ""));
    cdEl.tabs.hresolve.innerHTML = "";
    cdEl.tabs.hresolve.append(L("hn.tabResolve"), hnCount(conflicts.length || ""));
    renderHarnessSpec(h);
    renderHarnessDiff(h, t);
    renderHarnessVerify(h);
    renderHarnessReview(h);
    renderHarnessAccept(h);
    renderHarnessResolve(h);
  },
  hide() {
    Object.values(cdEl.tabs).forEach(b => { b.hidden = true; });
  },
});
})();
