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
                                /** The skill (id or name) the standard is made from; blank = 去 AI 味写作规范 (null on a save keeps it). */
                                String docStyleSkill,
                                /**
                                 * One chat reply stops after this many tool calls and suggests a task instead: every call
                                 * re-reads the whole conversation (0 = no limit; null on a save keeps it).
                                 */
                                Integer chatTurnMaxToolCalls,
                                /** Each person's monthly limit in USD unless set apart for them (0 = no limit; null on a save keeps it). */
                                Double userMonthlyQuotaUsd,
                                /**
                                 * Directories on this server tasks may work in as a local repository (anywhere under
                                 * one): coding tasks change code there, work types read it. None: remote ones only.
                                 * Null on a save keeps them.
                                 */
                                java.util.List<String> codeRoots,
                                /**
                                 * The currency usage amounts are shown in: {@code USD} (default) or {@code CNY}.
                                 * Amounts are kept in USD; this only changes how they read. Null on a save keeps it.
                                 */
                                String displayCurrency,
                                /** CNY per USD, used while {@link #displayCurrency} is CNY (default 7.2; null on a save keeps it). */
                                java.math.BigDecimal cnyExchangeRate) {

    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName, String publicUrl,
                             java.util.List<String> backupModels, Boolean taskFixedModelsOn,
                             java.util.List<String> taskFixedModels, String codebuddyInternetEnvironment,
                             Boolean docStyleOn, String docStyleSkill, Integer chatTurnMaxToolCalls,
                             Double userMonthlyQuotaUsd, java.util.List<String> codeRoots) {
        this(agentDefaultModel, companyName, companyShortName, publicUrl, backupModels, taskFixedModelsOn,
                taskFixedModels, codebuddyInternetEnvironment, docStyleOn, docStyleSkill, chatTurnMaxToolCalls,
                userMonthlyQuotaUsd, codeRoots, null, null);
    }

    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName) {
        this(agentDefaultModel, companyName, companyShortName, null, null);
    }

    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName, String publicUrl) {
        this(agentDefaultModel, companyName, companyShortName, publicUrl, null);
    }

    public SystemSettingsDto(String agentDefaultModel, String companyName, String companyShortName, String publicUrl,
                             java.util.List<String> backupModels) {
        this(agentDefaultModel, companyName, companyShortName, publicUrl, backupModels, null, null, null, null, null, null, null, null);
    }
}
