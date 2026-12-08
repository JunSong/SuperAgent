package com.superagent.plugin.coding;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.superagent.plugin.api.HarnessState;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A coding task's record besides what every flow keeps: the repository and branch, the spec, each check and review round. */
@JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY, getterVisibility = JsonAutoDetect.Visibility.NONE,
        isGetterVisibility = JsonAutoDetect.Visibility.NONE)
@JsonIgnoreProperties(ignoreUnknown = true)
public class CodingState extends HarnessState {

    public record ChangedFile(String path, int added, int removed) {
    }

    public record Check(String command, int exitCode, long millis, String logTail) {
    }

    public record Round(int round, Instant at, boolean passed, List<Check> checks, String fix) {
    }

    /**
     * One go at a conflicted rebase: the developer resolved {@code commit}'s conflicts in {@code files} (or fixed what the
     * checks found after), and the platform judged it: no markers, the rebase went on, the verify commands, a review of
     * just the resolution. {@code reason}: why it didn't pass.
     */
    public record ConflictRound(int round, Instant at, String model, String commit, List<String> files, String summary,
                                List<PlatformCheck> checks, String verdict, boolean passed, String reason) {
    }

    /** A small change: one or two files; the spec step is skipped, the plan is written inside the develop step. */
    public boolean small;
    public String mode;          // local | remote
    public String repo;          // the path or URL as given
    public String machine;       // the Worker it's done on (its repository, worktree, git); null: this server
    public String machineName;   // that Worker's name, for the page; null: this server, or recorded before names were
    public String workRoot;      // where its worktree goes on that machine (text naming it); null: not placed yet
    public List<String> codeRoots = new ArrayList<>(); // the code directories allowed on that machine
    public String baseBranch;
    public String baseSha;
    public String branch;        // agent/<task>
    public boolean pushed;       // a remote one's branch is on the remote: another machine can carry on from it
    public String delivery;      // merge | pr
    /** The branch this delivery merges into; null: baseBranch. The user may name another one at the delivery stop. */
    public String deliveryTarget;

    /** Where delivery lands: the branch the user named at the stop, else the one the task started on. */
    public String deliveryBranch() {
        return deliveryTarget == null || deliveryTarget.isBlank() ? baseBranch : deliveryTarget;
    }
    public String spec;
    public boolean specApproved;
    public List<String> verifyCommands = new ArrayList<>();
    public List<ChangedFile> files = new ArrayList<>();
    /**
     * What the verify commands left in the worktree that git doesn't ignore (build output, caches such as
     * {@code __pycache__/}): not the task's work, so never committed. A directory ends with {@code /}.
     */
    public List<String> generated = new ArrayList<>();
    /** Uncommitted files in the user's checkout when the task started: what a merge may collide with. */
    public List<String> dirtyAtStart = new ArrayList<>();
    /** Each file's diff: too big for the state JSON, kept beside it and fetched when a file is opened. */
    public transient Map<String, String> patches = new LinkedHashMap<>();
    public List<Round> rounds = new ArrayList<>();
    public int fixBudget = 3;
    /** Times the spec step was entered without a usable spec; past the cap the platform stops rewriting it. */
    public int specEntries;
    public int reviewRounds;
    /** HEAD when the last review sent work back: the next review only looks at what changed since (null: the whole change). */
    public String reviewedSha;
    public int loopRound;
    /** Where the stop rules start counting (a reply from the user after a stop starts them over). */
    public int loopBase;
    public double spendBase;
    public int nextFindingId = 1;
    public List<String> waived = new ArrayList<>();
    /** The developer's case against issues of the last round, for the next review to rule on. */
    public List<Rebuttal> pendingRebuttals = new ArrayList<>();
    /** The developer's hand-over note, as the reviewer reads it. */
    public String handoff;
    /** Resolving a conflicted rebase before delivery: the commit it is rebasing onto while under way, each go at it. */
    public String rebaseOnto;
    /** The task's branch and base before the resolve step rebased it, to go back to if it gives up (null otherwise). */
    public String preRebaseHead;
    public String preRebaseBase;
    /** How often delivery went back to resolving since the user last said go on. */
    public int resolveTimes;
    public List<ConflictRound> conflicts = new ArrayList<>();
    /** What the user said about the conflicts ("以 main 为准"…), for every go at resolving them until delivery. */
    public String conflictHint;
    /** A platform step that failed after the model's turn was done (the commit): a retry redoes only that. */
    public String platformPending;
    /** The conflict commit the last resolve prompt was about: a later round on it gets a short prompt. */
    public String resolveCommit;
    /** The review round that was asked again after an answer with no verdict (0: none). */
    public int reviewRetry;
    /** The verification that passed, by the tree it ran on: the same content is not verified twice. */
    public String verifiedTree;
    public Round verifiedRound;
    /**
     * Where verification failures are fixed: a conversation of its own, not the developer's. That one carries the whole
     * develop step (well over 100k tokens), and every request of a fix round would read it all again.
     */
    public String fixConversation;
    public boolean fixConversationStarted;
    /** The review that passed, by the tree it looked at. */
    public String reviewedTree;
    public String reviewedVerdict;

    public static CodingState fromJson(String json) {
        return HarnessState.fromJson(json, CodingState.class);
    }
}
