package com.superagent.core.worker;

import java.util.Optional;

/**
 * Where runs go besides the platform's Workers (v0.4 §5, §7): each employee's choice per agent, and each task's own,
 * fixed when it is made. Only {@link WorkerPreferenceStore#MY_COMPUTER} is kept; nothing kept means the cloud. Scoped
 * to the current company.
 */
public interface RunLocationStore {

    Optional<String> ofAgent(String userId, String agentId);

    /** {@code runOn} null or cloud: back to the default. */
    void setForAgent(String userId, String agentId, String runOn);

    Optional<String> ofTask(String taskId);

    void setForTask(String taskId, String runOn);
}
