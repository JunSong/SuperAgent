package com.superagent.api.settings;

/**
 * Platform-wide defaults that apply to every user; read by everyone, written by admins. On a save every field follows
 * the same rule: null (left out) keeps the saved value; for a text field blank clears it.
 *
 * @param agentDefaultModel the model every conversation runs on (the SuperAgent and its background too), and that
 *                          judges which model each task needs; null means the CLI's own default
 * @param companyName       the company's full name, shown in the account menu
 * @param companyShortName  its short name, for tight spots
 * @param publicUrl         how people reach this server from outside (e.g. https://ai.company.com), for addresses
 *                          handed to other systems such as OAuth callbacks; null = follow the browser's address.
 *                          On a save, null keeps it and blank clears it
 * @param codebuddyInternetEnvironment CodeBuddy region: {@code internal} (default, China), {@code public}
 *                          (international), {@code ioa}, {@code cloudhosted}, {@code selfhosted}. Null on a save keeps it
 */
public record SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName, String publicUrl,
                                /**
                                 * Models conversations move to, in this order, when the default model can't run; null
                                 * on a save keeps them. Without any, the strongest other model that can run.
                                 */
                                java.util.List<String> backupModels,
                                /**
                                 * Tasks run only on {@link #taskFixedModels}, cheapest first, instead of a model
                                 * picked per task (null on a save keeps it).
                                 */
                                Boolean taskFixedModelsOn,
                                /** The models tasks are held to while that's on (null on a save keeps them). */
                                java.util.List<String> taskFixedModels,
                                String codebuddyInternetEnvironment,
                                /** Document standard in every system prompt and file check (null on a save keeps it; default on). */
                                Boolean docStyleOn,
                                /** The company document standard and limits; blank uses the default standard (null on a save keeps it). */
                                String docStyleText,
                                /**
                                 * One chat reply stops after this many tool calls and suggests a task instead: every call
                                 * re-reads the whole conversation (0 = no limit; null on a save keeps it).
                                 */
                                Integer chatTurnMaxToolCalls,
                                /** Each person's monthly limit in USD unless set apart for them (0 = no limit; null on a save keeps it). */
                                Double userMonthlyQuotaUsd,
                                /**
                                 * The currency usage amounts are shown in: {@code USD} (default) or {@code CNY}.
                                 * Amounts are kept in USD; this only changes how they read. Null on a save keeps it.
                                 */
                                String displayCurrency,
                                /** CNY per USD, used while {@link #displayCurrency} is CNY (default 7.2; null on a save keeps it). */
                                java.math.BigDecimal cnyExchangeRate,
                                /**
                                 * What one Qoder CN credit costs the company, in CNY: Qoder bills in credits, not
                                 * tokens. Null = not set (its runs record credits, no amount); on a save null keeps
                                 * it and 0 clears it.
                                 */
                                java.math.BigDecimal qoderCreditPriceCny,
                                /**
                                 * One reply of an agent's chat stops after this many minutes and suggests a task: while
                                 * it runs, the agent's other members wait (0 = no limit; null on a save keeps it).
                                 */
                                Integer chatTurnMaxMinutes,
                                /**
                                 * The IANA time zone days are cut in for reports ("Asia/Shanghai"); blank follows the
                                 * viewer's browser. Null on a save keeps it.
                                 */
                                String companyTimezone,
                                /**
                                 * How many days security records (audit, agent actions, company MCP calls, agent run
                                 * logs) are kept, 30–730 (default 180; null on a save keeps it).
                                 */
                                Integer securityRetentionDays,
                                /** A person's or agent's day counts as anomalous at this multiple of their 30-day daily average (default 3). */
                                Double spendAnomalyFactor,
                                /** …and only once the day's spend reaches this many USD (default 20). */
                                Double spendAnomalyMinUsd,
                                /**
                                 * How many children of one parent requirement may be in progress at once in the
                                 * advance scheduler (1-5, default 2; null on a save keeps it).
                                 */
                                Integer requirementChildConcurrencyLimit,
                                /** One task step stops after this much spend in USD (0 = no limit; null on a save keeps it). */
                                Double stepBudgetUsd,
                                /** …or after this many minutes (0 = no limit; null on a save keeps it). */
                                Integer stepBudgetMinutes,
                                /** …or after this many tool calls (0 = no limit; null on a save keeps it). */
                                Integer stepBudgetToolCalls) {

    /** The shape before the step budgets. */
    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName, String publicUrl,
                             java.util.List<String> backupModels, Boolean taskFixedModelsOn,
                             java.util.List<String> taskFixedModels, String codebuddyInternetEnvironment,
                             Boolean docStyleOn, String docStyleText, Integer chatTurnMaxToolCalls,
                             Double userMonthlyQuotaUsd, String displayCurrency, java.math.BigDecimal cnyExchangeRate,
                             java.math.BigDecimal qoderCreditPriceCny, Integer chatTurnMaxMinutes,
                             String companyTimezone, Integer securityRetentionDays, Double spendAnomalyFactor,
                             Double spendAnomalyMinUsd, Integer requirementChildConcurrencyLimit) {
        this(agentDefaultModel, companyName, companyShortName, publicUrl, backupModels, taskFixedModelsOn,
                taskFixedModels, codebuddyInternetEnvironment, docStyleOn, docStyleText, chatTurnMaxToolCalls,
                userMonthlyQuotaUsd, displayCurrency, cnyExchangeRate, qoderCreditPriceCny, chatTurnMaxMinutes,
                companyTimezone, securityRetentionDays, spendAnomalyFactor, spendAnomalyMinUsd,
                requirementChildConcurrencyLimit, null, null, null);
    }

    /** The previous shape of the record, without the reporting, security or requirement settings. */
    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName, String publicUrl,
                             java.util.List<String> backupModels, Boolean taskFixedModelsOn,
                             java.util.List<String> taskFixedModels, String codebuddyInternetEnvironment,
                             Boolean docStyleOn, String docStyleText, Integer chatTurnMaxToolCalls,
                             Double userMonthlyQuotaUsd, String displayCurrency, java.math.BigDecimal cnyExchangeRate,
                             java.math.BigDecimal qoderCreditPriceCny, Integer chatTurnMaxMinutes) {
        this(agentDefaultModel, companyName, companyShortName, publicUrl, backupModels, taskFixedModelsOn,
                taskFixedModels, codebuddyInternetEnvironment, docStyleOn, docStyleText, chatTurnMaxToolCalls,
                userMonthlyQuotaUsd, displayCurrency, cnyExchangeRate, qoderCreditPriceCny, chatTurnMaxMinutes,
                null, null, null, null, null);
    }

    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName, String publicUrl,
                             java.util.List<String> backupModels, Boolean taskFixedModelsOn,
                             java.util.List<String> taskFixedModels, String codebuddyInternetEnvironment,
                             Boolean docStyleOn, String docStyleText, Integer chatTurnMaxToolCalls,
                             Double userMonthlyQuotaUsd, String displayCurrency, java.math.BigDecimal cnyExchangeRate,
                             java.math.BigDecimal qoderCreditPriceCny) {
        this(agentDefaultModel, companyName, companyShortName, publicUrl, backupModels, taskFixedModelsOn,
                taskFixedModels, codebuddyInternetEnvironment, docStyleOn, docStyleText, chatTurnMaxToolCalls,
                userMonthlyQuotaUsd, displayCurrency, cnyExchangeRate, qoderCreditPriceCny, null);
    }

    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName, String publicUrl,
                             java.util.List<String> backupModels, Boolean taskFixedModelsOn,
                             java.util.List<String> taskFixedModels, String codebuddyInternetEnvironment,
                             Boolean docStyleOn, String docStyleText, Integer chatTurnMaxToolCalls,
                             Double userMonthlyQuotaUsd, String displayCurrency, java.math.BigDecimal cnyExchangeRate) {
        this(agentDefaultModel, companyName, companyShortName, publicUrl, backupModels, taskFixedModelsOn,
                taskFixedModels, codebuddyInternetEnvironment, docStyleOn, docStyleText, chatTurnMaxToolCalls,
                userMonthlyQuotaUsd, displayCurrency, cnyExchangeRate, null, null);
    }

    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName, String publicUrl,
                             java.util.List<String> backupModels, Boolean taskFixedModelsOn,
                             java.util.List<String> taskFixedModels, String codebuddyInternetEnvironment,
                             Boolean docStyleOn, String docStyleText, Integer chatTurnMaxToolCalls,
                             Double userMonthlyQuotaUsd) {
        this(agentDefaultModel, companyName, companyShortName, publicUrl, backupModels, taskFixedModelsOn,
                taskFixedModels, codebuddyInternetEnvironment, docStyleOn, docStyleText, chatTurnMaxToolCalls,
                userMonthlyQuotaUsd, null, null);
    }

    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName) {
        this(agentDefaultModel, companyName, companyShortName, null, null);
    }

    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName, String publicUrl) {
        this(agentDefaultModel, companyName, companyShortName, publicUrl, null);
    }

    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName, String publicUrl,
                             java.util.List<String> backupModels) {
        this(agentDefaultModel, companyName, companyShortName, publicUrl, backupModels, null, null, null, null, null, null, null);
    }
}
