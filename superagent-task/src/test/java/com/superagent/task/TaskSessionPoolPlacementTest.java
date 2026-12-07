package com.superagent.task;

import com.superagent.core.chat.AgentType;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/** New workspaces go where the placer says; an idle one whose machine can't take runs now isn't reused. */
class TaskSessionPoolPlacementTest {

    @TempDir
    Path tmp;

    @Test
    void anIdleSessionOnAMachineThatsGoneIsPassedOverForANewWorkspace() throws Exception {
        Set<String> gone = ConcurrentHashMap.newKeySet();
        TaskSessionPool pool = new TaskSessionPool(4, tmp.resolve("here"));
        pool.placeWith(new TaskSessionPool.Placer() {
            @Override public String place(String sessionId, AgentType cli, String owner, String runOn) { return tmp.resolve("here/acme/placed-" + sessionId).toString(); }
            @Override public boolean usable(String workspace) { return !gone.contains(workspace); }
        });
        TenantContext.callChecked("acme", () -> {
            TaskSessionPool.Session first = pool.acquire("u1", AgentType.CLAUDE, "t1", null).session();
            assertThat(first.workspaceDir).contains("placed-");
            pool.release(first);
            assertThat(pool.acquire("u1", AgentType.CLAUDE, "t2", null).session().workspaceDir).as("reused")
                    .isEqualTo(first.workspaceDir);

            TaskSessionPool.Session second = pool.sessionForTask("t2");
            pool.release(second);
            gone.add(second.workspaceDir);
            assertThat(pool.acquire("u1", AgentType.CLAUDE, "t3", null).session().workspaceDir)
                    .isNotEqualTo(second.workspaceDir);
            return null;
        });
    }

    /** v0.4 §7: a task set to run on its owner's computer never takes a cloud workspace, and the other way round. */
    @Test
    void aTaskOnMyComputerOnlyTakesAWorkspaceThere() throws Exception {
        TaskSessionPool pool = new TaskSessionPool(4, tmp.resolve("here"));
        pool.placeWith(new TaskSessionPool.Placer() {
            @Override public String place(String sessionId, AgentType cli, String owner, String runOn) {
                return tmp.resolve("here/acme/" + runOn + "-" + sessionId).toString();
            }
            @Override public boolean usable(String workspace) { return true; }
            @Override public String runOn(String taskId) { return taskId.startsWith("mine") ? "my_computer" : "cloud"; }
            @Override public boolean fits(String workspace, String runOn, String owner) { return workspace.contains("/" + runOn + "-"); }
        });
        TenantContext.callChecked("acme", () -> {
            TaskSessionPool.Session cloud = pool.acquire("u1", AgentType.CLAUDE, "t1", null).session();
            pool.release(cloud);
            TaskSessionPool.Session mine = pool.acquire("u1", AgentType.CLAUDE, "mine1", null).session();
            assertThat(mine.workspaceDir).contains("/my_computer-").isNotEqualTo(cloud.workspaceDir);
            pool.release(mine);
            assertThat(pool.acquire("u1", AgentType.CLAUDE, "t2", null).session().workspaceDir).isEqualTo(cloud.workspaceDir);
            assertThat(pool.acquire("u1", AgentType.CLAUDE, "mine2", null).session().workspaceDir).isEqualTo(mine.workspaceDir);
            return null;
        });
    }
}
