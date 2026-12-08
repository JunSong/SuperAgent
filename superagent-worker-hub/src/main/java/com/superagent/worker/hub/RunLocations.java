package com.superagent.worker.hub;

import com.superagent.core.error.ForbiddenException;
import com.superagent.core.worker.RunLocationStore;
import com.superagent.core.worker.WorkerPreferenceStore;
import org.springframework.stereotype.Service;

/**
 * Where an employee's runs go (v0.4 §5, §7): the cloud, or their own computer. Each employee picks per agent; a task
 * keeps where it was set to run when it was made. Their own computer only while the company allows personal Workers:
 * turned off, everything runs in the cloud again.
 */
@Service
public class RunLocations {

    public static final String CLOUD = WorkerPreferenceStore.CLOUD;
    public static final String MY_COMPUTER = WorkerPreferenceStore.MY_COMPUTER;

    private final RunLocationStore store;
    private final PersonalWorkerSettings personal;

    public RunLocations(RunLocationStore store, PersonalWorkerSettings personal) {
        this.store = store;
        this.personal = personal;
    }

    public boolean allowed() {
        return personal.allowed();
    }

    /** Where {@code user}'s runs of agent {@code agentId} go (null: none in particular): their choice, else the company's. */
    public String forAgent(String user, String agentId) {
        if (user == null || !allowed()) {
            return CLOUD;
        }
        return (agentId == null ? java.util.Optional.<String>empty() : store.ofAgent(user, agentId))
                .orElseGet(personal::defaultRunOn);
    }

    /** {@code user}'s own choice for agent {@code agentId}. */
    public String setForAgent(String user, String agentId, String runOn) {
        String where = checked(runOn);
        store.setForAgent(user, agentId, where);
        return where;
    }

    /** Where task {@code taskId} runs. */
    public String forTask(String taskId) {
        return !allowed() ? CLOUD : store.ofTask(taskId).orElse(CLOUD);
    }

    /**
     * Fixes where a new task runs: as asked ({@code requested}), else where the task it comes from runs ({@code from}:
     * its parent, or the one it carries on, whose files are there), else where its owner runs that agent (also for
     * work no one set off by hand: SuperAgent, automations), else the cloud.
     */
    public String decideForTask(String taskId, String requested, String owner, String agentId, String from) {
        String where = where(requested, owner, agentId, from);
        store.setForTask(taskId, where);
        return where;
    }

    /** Where a task would run, as {@link #decideForTask} decides, without keeping it. */
    public String where(String requested, String owner, String agentId, String from) {
        return requested != null && !requested.isBlank() ? checked(requested.strip())
                : from != null ? forTask(from)
                : forAgent(owner, agentId);
    }

    /** How long {@code user}'s tasks wait for their computer to come online; zero: for good. */
    public java.time.Duration offlineWait(String user) {
        return personal.offlineWait(user);
    }

    /** Task {@code taskId} runs in the cloud from now on (its owner's computer stayed offline too long). */
    public void moveTaskToCloud(String taskId) {
        store.setForTask(taskId, CLOUD);
    }

    private String checked(String runOn) {
        String where = runOn == null || runOn.isBlank() ? CLOUD : runOn.strip();
        if (!CLOUD.equals(where) && !MY_COMPUTER.equals(where)) {
            throw new IllegalArgumentException("执行位置只能是 cloud 或 my_computer：" + where);
        }
        if (MY_COMPUTER.equals(where) && !allowed()) {
            throw new ForbiddenException("公司还没有允许员工接入自己的电脑（管理员在 系统设置 → 公司 里开启）");
        }
        return where;
    }
}
