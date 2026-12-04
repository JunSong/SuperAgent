package com.superagent.plugin.api;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything a harness knows about one task, saved after every step so a restart (or a reply from the user) picks the
 * run up exactly where it stopped. The step list is the flow's own; the rest is what the coding flow records (other
 * flows leave it empty and keep their own artifacts in {@link #data}).
 */
@JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY, getterVisibility = JsonAutoDetect.Visibility.NONE,
        isGetterVisibility = JsonAutoDetect.Visibility.NONE)
@JsonIgnoreProperties(ignoreUnknown = true)
public class HarnessState {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public enum Status { PENDING, RUNNING, DONE, FAILED, WAITING }

    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Step {
        public String key;
        public String name;
        public Status status = Status.PENDING;
        public Instant startedAt;
        public Instant finishedAt;
        public String note;
        /** The reason the last failure gave, and how many times in a row the step failed with that very reason. */
        public String failedNote;
        public int failedRetries;

        Step() {
        }

        public Step(String key, String name) {
            this.key = key;
            this.name = name;
        }
    }

    /** {@code agentAdded}: the brief was too vague, so the agent spelled this one out itself. */
    public record Criterion(String text, boolean met, String evidence, boolean agentAdded, String kind) {
        /** Why an unmet criterion failed: the hand-over note lacks it, rather than the code. */
        public static final String NOTE = "note";

        public Criterion(String text, boolean met, String evidence) {
            this(text, met, evidence, false, null);
        }

        public Criterion(String text, boolean met, String evidence, boolean agentAdded) {
            this(text, met, evidence, agentAdded, null);
        }

        public Criterion judged(boolean met, String evidence) {
            return new Criterion(text, met, evidence, agentAdded, kind);
        }

        public boolean noteOnly() {
            return NOTE.equals(kind);
        }
    }

    /** What the task is to hand over; {@code type} is a file extension (srt, md…) or {@code reply} for an answer. */
    public record Deliverable(String name, String type) {
    }

    /** One of the platform's own checks on the work (no model involved). */
    /** {@code warning}: passed, but with something to look at (a warning never fails the check). Absent in older records. */
    public record PlatformCheck(String name, boolean passed, String detail, boolean warning) {
        public PlatformCheck(String name, boolean passed, String detail) {
            this(name, passed, detail, false);
        }
    }

    /**
     * One check of a general task's work: the platform's checks, then (only when those passed) the independent
     * checker's verdict ({@code PASS}/{@code FAIL}, null when it didn't run) and the model it ran on.
     */
    public record CheckRound(int round, Instant at, boolean passed, List<PlatformCheck> platform, String verdict,
                             String checker, List<String> issues) {
    }

    /**
     * {@code severity}: high | medium (bug-level: sent back for a fix) | low (a suggestion, never blocks);
     * {@code state}: open | fixed | ignored | waived (the reviewer accepted the developer's case against it);
     * {@code id}: what the same issue is called from one round to the next ({@code 3}, or {@code AC2} for criterion 2).
     */
    public record Finding(String severity, String text, String where, String state, String id) {
        public Finding(String severity, String text, String where, String state) {
            this(severity, text, where, state, null);
        }

        public Finding withState(String s) {
            return new Finding(severity, text, where, s, id);
        }

        public Finding withId(String i) {
            return new Finding(severity, text, where, state, i);
        }

        /** A bug-level issue still standing: it sends the work back. */
        public boolean blocking() {
            return !"low".equals(severity) && "open".equals(state);
        }
    }

    /** The developer's case against an issue, and the reviewer's ruling on it ({@code accepted} | {@code rejected}). */
    public record Rebuttal(String id, String reason, String ruling, String rulingReason) {
    }

    /**
     * One look by the reviewing model: {@code kind} review (the code) or accept (the spec's criteria, one by one).
     * {@code verdict} PASS | FAIL as it wrote it (FAIL when it wrote none); {@code blocking} the bug-level issues left;
     * {@code reverted}: it changed files, and the platform undid that.
     */
    public record ReviewRound(int round, String kind, Instant at, String model, String verdict, boolean passed,
                              int blocking, List<Finding> findings, List<Criterion> criteria, List<Rebuttal> rebuttals,
                              boolean reverted) {
    }

    public String harness;
    public List<Step> steps = new ArrayList<>();
    /** The step a reply from the user answers, while the task waits on one. */
    public String waitingOn;
    /** The step and question the user was last asked about: asking the same again doesn't notify them again. */
    public String askedKey;
    /** The step that already got a fresh conversation after an API client error (a second one asks the user). */
    public String rerunStep;
    /** The last step to fail and why, so a retry can tell the model what went wrong instead of it having to guess. */
    public String lastFailure;
    /** Why it waits on the user now ({@link com.superagent.core.advancement.WaitKind}'s name); null: not said, a blocker. */
    public String waitKind;
    /** What to reply at this stop for another round of the same step ("继续"…); null where none is meant to be given. */
    public String retryReply;
    /** A reply given while the task was off running (another round on a stronger model): the next drive starts with it. */
    public String pendingReply;

    // --- what any flow with a conversation, a review and a delivery keeps ---
    /** Where the agent works (a worktree, a clone, the task's own directory). */
    public String dir;
    /** A local repository the work reads, its top directory (null: none). */
    public String repoRoot;
    /** The doer's conversation (a reviewer always starts a new one). */
    public String conversation;
    public boolean conversationStarted;
    public List<Criterion> criteria = new ArrayList<>();
    public List<Finding> findings = new ArrayList<>();
    /** Each look by another model: its verdict, findings and the criteria as it checked them. */
    public List<ReviewRound> reviews = new ArrayList<>();
    public String reviewerModel;
    public String reviewerCli;
    /** Why the run stopped for the user (null while it runs, or once it passed). */
    public String stopReason;
    public String deliveryResult;
    public String deliveryNote;

    // --- the general flow's record ---
    /** The execute → check round under way; a failed check sends the work back for the next one. */
    public int round = 1;
    /** The last round that may run before the task stops for the user. */
    public int roundLimit = 3;
    public List<Deliverable> deliverables = new ArrayList<>();
    public List<CheckRound> checks = new ArrayList<>();
    /** The agent's final reply of its last execute turn: what is checked when there are no files. */
    public String reply;
    /** What the user said for the next execute round (a reply to a stop, or a follow-up after delivery). */
    public String hint;

    /** Anything another flow wants to keep. */
    public Map<String, String> data = new LinkedHashMap<>();

    public Step step(String key) {
        return steps.stream().filter(s -> s.key.equals(key)).findFirst()
                .orElseThrow(() -> new IllegalStateException("No step " + key + " in " + harness));
    }

    /** The first step not done yet; null once every step is. */
    public Step current() {
        return steps.stream().filter(s -> s.status != Status.DONE).findFirst().orElse(null);
    }

    public boolean finished() {
        return current() == null;
    }

    public int indexOf(Step s) {
        return steps.indexOf(s);
    }

    public String toJson() {
        try {
            return JSON.writeValueAsString(this);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static HarnessState fromJson(String json) {
        return fromJson(json, HarnessState.class);
    }

    /** As the flow's own state class ({@link TaskHarness#stateType()}). */
    public static <T extends HarnessState> T fromJson(String json, Class<T> type) {
        try {
            return JSON.readValue(json, type);
        } catch (IOException e) {
            throw new IllegalStateException("Unreadable harness state: " + e.getMessage(), e);
        }
    }

    /** Whether stored phase JSON is a harness state (the coding flow before harnesses kept a plain list). */
    public static boolean isState(String json) {
        return json != null && json.stripLeading().startsWith("{");
    }
}
