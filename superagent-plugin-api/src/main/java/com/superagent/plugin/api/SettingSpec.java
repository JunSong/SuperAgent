package com.superagent.plugin.api;

/**
 * One setting a plugin offers the company's admins: shown in System settings → Tasks under the plugin's name, kept per
 * company. {@code min}/{@code max} bound a number; a {@link Type#PATHS} value is absolute directories, one per line.
 */
public record SettingSpec(String key, String label, String help, Type type, String defaultValue, Double min, Double max) {

    public enum Type { INTEGER, DECIMAL, BOOLEAN, TEXT, PATHS }

    public static SettingSpec integer(String key, String label, String help, int defaultValue, int min, int max) {
        return new SettingSpec(key, label, help, Type.INTEGER, String.valueOf(defaultValue), (double) min, (double) max);
    }

    public static SettingSpec decimal(String key, String label, String help, double defaultValue, double min, double max) {
        return new SettingSpec(key, label, help, Type.DECIMAL, String.valueOf(defaultValue), min, max);
    }

    public static SettingSpec paths(String key, String label, String help) {
        return new SettingSpec(key, label, help, Type.PATHS, "", null, null);
    }
}
