package com.superagent.api.settings;

import java.util.List;

/**
 * The company's inbox settings: how long a conversation must stay quiet before its messages are handled, when
 * the daily digest goes out, which deterministic signals raise a message's floor, what is filtered out, whether
 * a message that asks for work becomes a task proposal, and whether a model may decide the open cases.
 * Null on a save keeps the saved value; blank digest time restores the default.
 */
public record InboxSettingsDto(Integer quietMinutes, String digestTime, Boolean digestPush, Boolean upgradeNotify,
                               Boolean upgradeTodo, List<String> blockedKeywords, List<String> blockedSources,
                               Boolean autoTask, Boolean autoTaskCreate, List<String> autoTaskKeywords,
                               Integer autoTaskMax, Integer clusterRetentionDays, Integer notificationRetentionDays,
                               List<String> importantPeople, List<String> urgentWords, String dndStart, String dndEnd,
                               Double actionThreshold, Integer notifyPerHour, Boolean modelDecide,
                               Integer modelDecideMax, String modelDecideModel, Boolean semanticMerge,
                               Integer mergeWindowDays, Integer autoTaskProjectMax, Integer retentionDays) {

    /** The shape before the message retention, so older callers and tests keep compiling. */
    public InboxSettingsDto(Integer quietMinutes, String digestTime, Boolean digestPush, Boolean upgradeNotify,
                            Boolean upgradeTodo, List<String> blockedKeywords, List<String> blockedSources,
                            Boolean autoTask, Boolean autoTaskCreate, List<String> autoTaskKeywords,
                            Integer autoTaskMax, Integer clusterRetentionDays, Integer notificationRetentionDays,
                            List<String> importantPeople, List<String> urgentWords, String dndStart, String dndEnd,
                            Double actionThreshold, Integer notifyPerHour, Boolean modelDecide,
                            Integer modelDecideMax, String modelDecideModel, Boolean semanticMerge,
                            Integer mergeWindowDays, Integer autoTaskProjectMax) {
        this(quietMinutes, digestTime, digestPush, upgradeNotify, upgradeTodo, blockedKeywords, blockedSources,
                autoTask, autoTaskCreate, autoTaskKeywords, autoTaskMax, clusterRetentionDays,
                notificationRetentionDays, importantPeople, urgentWords, dndStart, dndEnd, actionThreshold,
                notifyPerHour, modelDecide, modelDecideMax, modelDecideModel, semanticMerge, mergeWindowDays,
                autoTaskProjectMax, null);
    }

    /** The shape before the per-project quota, so older callers and tests keep compiling. */
    public InboxSettingsDto(Integer quietMinutes, String digestTime, Boolean digestPush, Boolean upgradeNotify,
                            Boolean upgradeTodo, List<String> blockedKeywords, List<String> blockedSources,
                            Boolean autoTask, Boolean autoTaskCreate, List<String> autoTaskKeywords,
                            Integer autoTaskMax, Integer clusterRetentionDays, Integer notificationRetentionDays,
                            List<String> importantPeople, List<String> urgentWords, String dndStart, String dndEnd,
                            Double actionThreshold, Integer notifyPerHour, Boolean modelDecide,
                            Integer modelDecideMax, String modelDecideModel, Boolean semanticMerge,
                            Integer mergeWindowDays) {
        this(quietMinutes, digestTime, digestPush, upgradeNotify, upgradeTodo, blockedKeywords, blockedSources,
                autoTask, autoTaskCreate, autoTaskKeywords, autoTaskMax, clusterRetentionDays,
                notificationRetentionDays, importantPeople, urgentWords, dndStart, dndEnd, actionThreshold,
                notifyPerHour, modelDecide, modelDecideMax, modelDecideModel, semanticMerge, mergeWindowDays, null,
                null);
    }

    /** The shape before the semantic-merge fields, so older callers and tests keep compiling. */
    public InboxSettingsDto(Integer quietMinutes, String digestTime, Boolean digestPush, Boolean upgradeNotify,
                            Boolean upgradeTodo, List<String> blockedKeywords, List<String> blockedSources,
                            Boolean autoTask, Boolean autoTaskCreate, List<String> autoTaskKeywords,
                            Integer autoTaskMax, Integer clusterRetentionDays, Integer notificationRetentionDays,
                            List<String> importantPeople, List<String> urgentWords, String dndStart, String dndEnd,
                            Double actionThreshold, Integer notifyPerHour, Boolean modelDecide,
                            Integer modelDecideMax, String modelDecideModel) {
        this(quietMinutes, digestTime, digestPush, upgradeNotify, upgradeTodo, blockedKeywords, blockedSources,
                autoTask, autoTaskCreate, autoTaskKeywords, autoTaskMax, clusterRetentionDays,
                notificationRetentionDays, importantPeople, urgentWords, dndStart, dndEnd, actionThreshold,
                notifyPerHour, modelDecide, modelDecideMax, modelDecideModel, null, null, null);
    }

    /** The shape before the rule fields, so older callers and tests keep compiling. */
    public InboxSettingsDto(Integer quietMinutes, String digestTime, Boolean digestPush, Boolean upgradeNotify,
                            Boolean upgradeTodo, List<String> blockedKeywords, List<String> blockedSources,
                            Boolean autoTask, Boolean autoTaskCreate, List<String> autoTaskKeywords,
                            Integer autoTaskMax, Integer clusterRetentionDays, Integer notificationRetentionDays) {
        this(quietMinutes, digestTime, digestPush, upgradeNotify, upgradeTodo, blockedKeywords, blockedSources,
                autoTask, autoTaskCreate, autoTaskKeywords, autoTaskMax, clusterRetentionDays,
                notificationRetentionDays, null, null, null, null, null, null, null, null, null);
    }

    /** The pre-retention shape, so older callers and tests keep compiling. */
    public InboxSettingsDto(Integer quietMinutes, String digestTime, Boolean digestPush, Boolean upgradeNotify,
                            Boolean upgradeTodo, List<String> blockedKeywords, List<String> blockedSources,
                            Boolean autoTask, Boolean autoTaskCreate, List<String> autoTaskKeywords,
                            Integer autoTaskMax) {
        this(quietMinutes, digestTime, digestPush, upgradeNotify, upgradeTodo, blockedKeywords, blockedSources,
                autoTask, autoTaskCreate, autoTaskKeywords, autoTaskMax, null, null);
    }

    /** The pre-digest-push shape, so older callers and tests keep compiling. */
    public InboxSettingsDto(Integer quietMinutes, String digestTime, Boolean upgradeNotify, Boolean upgradeTodo,
                            List<String> blockedKeywords, List<String> blockedSources, Boolean autoTask,
                            Boolean autoTaskCreate, List<String> autoTaskKeywords, Integer autoTaskMax) {
        this(quietMinutes, digestTime, null, upgradeNotify, upgradeTodo, blockedKeywords, blockedSources, autoTask,
                autoTaskCreate, autoTaskKeywords, autoTaskMax, null, null);
    }
}
