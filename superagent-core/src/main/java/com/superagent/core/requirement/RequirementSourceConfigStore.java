package com.superagent.core.requirement;

import java.util.Optional;

/** One company's requirement source configuration. Every call is scoped to {@code TenantContext.require()}. */
public interface RequirementSourceConfigStore {

    /** The company's configuration; empty until an administrator saves one. */
    Optional<RequirementSourceConfig> find();

    /** Saves it as given (insert or overwrite the company's one row). */
    void save(RequirementSourceConfig config);
}
