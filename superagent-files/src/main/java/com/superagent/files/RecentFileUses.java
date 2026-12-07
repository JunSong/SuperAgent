package com.superagent.files;

import com.superagent.core.file.FileUses;
import com.superagent.core.tenant.TenantContext;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link FileUses} in memory, for the most recent tasks. Lost with a restart: a task resumed after one may be asked
 * once more to fetch its materials, which it then does (cheaper than storing every fetch of every run).
 */
@Component
public class RecentFileUses implements FileUses {

    static final int TASKS = 10_000;

    private final Map<String, Set<String>> byTask = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Set<String>> eldest) {
            return size() > TASKS;
        }
    });

    @Override
    public void fetched(String taskId, String fileId) {
        if (taskId != null && fileId != null) {
            byTask.computeIfAbsent(key(taskId), k -> ConcurrentHashMap.newKeySet()).add(fileId);
        }
    }

    @Override
    public Set<String> fetched(String taskId) {
        Set<String> ids = byTask.get(key(taskId));
        return ids == null ? Set.of() : Set.copyOf(ids);
    }

    private static String key(String taskId) {
        return TenantContext.require() + "/" + taskId;
    }
}
