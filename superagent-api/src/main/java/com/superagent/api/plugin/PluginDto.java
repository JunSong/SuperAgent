package com.superagent.api.plugin;

import java.util.List;

/**
 * A kind of task a plugin brings: its name, the script that draws its part of the task page (null: the common view
 * does), and for admins its settings with the company's values.
 */
public record PluginDto(String kind, String label, String script, List<Setting> settings,
                        /** Whether the kind splits its work into subtasks (offered when carrying a task on). */
                        boolean splits) {

    /** {@code type}: integer | decimal | boolean | text | paths; {@code value}: the company's, or the default. */
    public record Setting(String key, String label, String help, String type, String defaultValue, Double min, Double max,
                          String value) {
    }
}
