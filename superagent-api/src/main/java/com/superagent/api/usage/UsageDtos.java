package com.superagent.api.usage;

import java.time.Instant;
import java.util.List;

/**
 * Token usage, the raw cost of everything run on a model. Every count is separate and they add up to {@code total}:
 * {@code input} at full price, {@code cacheRead} served from the cache, {@code cacheWrite} written to it, {@code output}
 * (reasoning included; {@code reasoning} is the part of it). Costs are estimates from list prices, in USD; null when
 * no price is known for a model, and a total with {@code costPartial} leaves such models out.
 * <p>
 * {@code displayCurrency} (USD / CNY) is the company's choice for showing money; {@code displayAmount} is
 * {@code costUsd} in it, and {@code displayRate} what any other {@code …Usd} of a response is multiplied by to show it.
 * Null on a response put together without the company's choice: show the USD as they are.
 */
public final class UsageDtos {

    private UsageDtos() {
    }

    /**
     * One model's tokens in one run, and how the run went: {@code step} a task's step, {@code requests} API requests
     * (0 = not reported), {@code toolCalls}, {@code durationMs}, {@code contextTokens} the largest single request,
     * {@code outcome} ok / error / stopped (null on records from before these were kept).
     */
    public record Row(Instant at, String source, String user, String agentId, String agentName, String cli, String model,
                      long input, long cacheRead, long cacheWrite, long output, long reasoning, long total,
                      Double costUsd, Double cliCostUsd, String taskId, String messageId, String projectId, String step,
                      int requests, int toolCalls, long durationMs, long contextTokens, String outcome) {
    }

    /**
     * Tokens added up under {@code key} (a model, a day, a source, a person, a task…); {@code label} is how to show it.
     * {@code models}: the models used, most tokens first; {@code lastAt}: the latest run.
     */
    public record Total(String key, String label, long input, long cacheRead, long cacheWrite, long output,
                        long reasoning, long total, Double costUsd, boolean costPartial, int runs, List<String> models,
                        Instant lastAt, String displayCurrency, Double displayAmount) {

        public Total(String key, String label, long input, long cacheRead, long cacheWrite, long output, long reasoning,
                     long total, Double costUsd, boolean costPartial, int runs, List<String> models, Instant lastAt) {
            this(key, label, input, cacheRead, cacheWrite, output, reasoning, total, costUsd, costPartial, runs, models,
                    lastAt, null, null);
        }

        public Total withDisplay(String currency, Double amount) {
            return new Total(key, label, input, cacheRead, cacheWrite, output, reasoning, total, costUsd, costPartial,
                    runs, models, lastAt, currency, amount);
        }
    }

    /**
     * What one chat reply cost, for the line under it: its runs added up (a retry or another model included).
     * {@code contextTokens} the largest context a single request read; {@code requests} API requests (0 = not reported);
     * {@code outcome} how its last run ended (ok / error / stopped).
     */
    public record Turn(String messageId, Double costUsd, boolean costPartial, long total, long contextTokens, int requests,
                       int toolCalls, long durationMs, String outcome, List<String> models, Parts parts,
                       String displayCurrency, Double displayAmount) {

        public Turn(String messageId, Double costUsd, boolean costPartial, long total, long contextTokens, int requests,
                    int toolCalls, long durationMs, String outcome, List<String> models) {
            this(messageId, costUsd, costPartial, total, contextTokens, requests, toolCalls, durationMs, outcome, models,
                    null, null, null);
        }
    }

    /**
     * Where a reply's cost went, by kind of token: fresh input, writing the prompt cache (a new or changed context),
     * reading it back (every request of the turn re-reads the whole conversation) and output. USD null when unpriced.
     */
    public record Parts(long input, long cacheWrite, long cacheRead, long output, Double inputUsd, Double cacheWriteUsd,
                        Double cacheReadUsd, Double outputUsd) {
    }

    /** A task's usage: every run, oldest first, then totals. */
    /** {@code byTask}: for a complex task, its own runs and each subtask's (empty for any other task). */
    /** {@code byStep}: per task step (develop, review…; key "" for runs outside the steps). */
    public record Task(List<Row> rows, List<Total> byModel, Total total, List<Total> byTask, List<Total> byStep,
                       String displayCurrency, Double displayRate) {
    }

    /**
     * Usage over a period, in its two kinds: {@code tasks} (one row per task, the choice of its model included) and
     * {@code agents} (everything else: chats, the SuperAgent and its background, agents' memory, one row per agent;
     * key "" for what belongs to no agent). {@code byUser} only in the company view.
     * {@code byProject}: people's runs grouped by project (key "" = no project); label is the project name.
     */
    public record Summary(Instant from, Instant to, Total total, Total taskTotal, Total agentTotal, List<Total> byDay,
                          List<Total> tasks, List<Total> agents, List<Total> byModel, List<Total> byUser,
                          List<Total> byProject,
                          /**
                           * The system's own background work (checking models and keys), which belongs to nobody:
                           * {@code systemTotal} and one row per kind and model ({@code key} "kind|model"). Company view only.
                           */
                          Total systemTotal, List<Total> system,
                          /** Where the money went and how to spend less (see {@link Analysis}). */
                          Analysis analysis,
                          /**
                           * Which source this summary used: {@code LEGACY}/{@code SHADOW} = CLI TOKENS;
                           * {@code GATEWAY_PRIMARY} = gateway settlement projections (#34).
                           */
                          String reportMode,
                          String displayCurrency, Double displayRate,
                          /** Of {@code total}, what ran on employees' own computers on their own sign-ins: not counted against quotas. */
                          Total localAccountTotal) {

        /** Callers that don't say which source was used: the CLI tokens ({@code LEGACY}). */
        public Summary(Instant from, Instant to, Total total, Total taskTotal, Total agentTotal, List<Total> byDay,
                       List<Total> tasks, List<Total> agents, List<Total> byModel, List<Total> byUser,
                       List<Total> byProject, Total systemTotal, List<Total> system, Analysis analysis,
                       String displayCurrency, Double displayRate) {
            this(from, to, total, taskTotal, agentTotal, byDay, tasks, agents, byModel, byUser, byProject, systemTotal,
                    system, analysis, "LEGACY", displayCurrency, displayRate, null);
        }
    }

    /**
     * The period read for people: {@code previous} the same length just before it; {@code bySource} chats, tasks,
     * memory…; {@code byProject} (key "" outside projects); {@code top} the dearest replies and task turns, each with
     * why; {@code insights} what to change, dearest first; {@code metrics} the period's efficiency figures.
     */
    public record Analysis(Total previous, List<Total> bySource, List<Total> byProject, List<Spend> top,
                           List<Insight> insights, Metrics metrics,
                           /** Company view only: one row per person, dearest first (empty for one person's view). */
                           List<Person> people) {
    }

    /**
     * One page of every model by what was spent on it ({@code total} models in all), dearest first; models on the
     * company's list that nobody used come last.
     */
    public record ModelsPage(List<Total> items, int total, int page, int size, Double costUsd,
                             String displayCurrency, Double displayRate) {
    }

    /** One page of every person in the company by what they spent ({@code total} people in all), dearest first. */
    public record PeoplePage(List<Person> items, int total, int page, int size, Double costUsd,
                             String displayCurrency, Double displayRate) {
    }

    /**
     * One person in the company view: what they spent ({@code previousUsd} the period before), {@code replies} chat
     * replies and {@code tasks} tasks with their averages, {@code topAgent} where most of it went, {@code heavy}
     * replies or turns with 40+ calls or a 200K+ context, {@code advancedShare} of their cost on advanced models.
     */
    public record Person(String user, String name, Double costUsd, Double previousUsd, long total, int replies,
                         Double costPerReply, int tasks, Double costPerTask, String topAgent, double topAgentShare,
                         int heavy, double advancedShare, java.time.Instant lastAt) {
    }

    /**
     * One reply or task turn and what it cost. {@code kind}: reply / task; {@code reasons}: codes for why it cost that
     * much (calls, context, pricey, stopped).
     */
    public record Spend(String key, String kind, Instant at, String user, String userName, String agentId, String agentName,
                        String taskId, String taskTitle, String messageId, String step, Double costUsd, long total,
                        int requests, int toolCalls, long contextTokens, List<String> models, List<String> reasons) {
    }

    /**
     * Something to change: {@code code} names the pattern (many_calls, big_context, pricey_simple, cache_churn,
     * stopped, costly_tasks, system); {@code count} how many replies, turns or tasks; {@code costUsd} what they cost,
     * {@code share} of the period's cost; {@code savingUsd} what the change would have saved, when it can be worked out;
     * {@code detail} a name to show with it (the model to use instead, the dearest task…).
     */
    public record Insight(String code, int count, Double costUsd, double share, Double savingUsd, String detail) {
    }

    /**
     * {@code replies} chat replies and their average cost; {@code tasks} tasks and theirs; {@code cacheHitRate} the
     * share of input read from the cache; {@code advancedShare} the share of cost on advanced-tier models.
     */
    public record Metrics(int replies, Double costPerReply, int tasks, Double costPerTask, double cacheHitRate,
                          double advancedShare) {
    }
}
