package com.superagent.core.settings;

import java.util.List;

/** Per-company log of admin configuration changes; {@code area} null lists every area, newest first. */
public interface SettingsChangeLogStore {

    void append(SettingsChangeLog entry);

    List<SettingsChangeLog> listRecent(String area, int limit);
}
