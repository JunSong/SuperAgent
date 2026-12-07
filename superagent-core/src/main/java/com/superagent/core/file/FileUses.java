package com.superagent.core.file;

import java.util.Set;

/**
 * Which files of Files a task's runs fetched or read (file_pull, file_read), as the control plane served them:
 * how the platform knows a task got at its materials without looking into its workspace (v0.4 §3). Per company.
 */
public interface FileUses {

    void fetched(String taskId, String fileId);

    Set<String> fetched(String taskId);
}
