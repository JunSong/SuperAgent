package com.superagent.core.verification;

import java.util.List;

/** Per-company audit log of changes to login configuration. */
public interface LoginConfigLogStore {

    void append(LoginConfigLog entry);

    List<LoginConfigLog> listRecent(int limit);
}
