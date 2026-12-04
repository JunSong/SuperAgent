package com.superagent.core.notify;

import java.util.List;

/** Where notification attempts are kept: one row per channel per notice, updated as it is sent or fails. */
public interface NotificationLogStore {

    void save(NotificationLog entry);

    /** The owner's latest attempts, newest first. */
    List<NotificationLog> recent(String owner, int limit);
}
