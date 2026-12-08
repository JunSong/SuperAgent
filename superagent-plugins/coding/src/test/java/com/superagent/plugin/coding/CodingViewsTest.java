package com.superagent.plugin.coding;

import com.superagent.api.task.HarnessDto;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The task page says where a coding task works: its worktree, and the machine that holds it. */
class CodingViewsTest {

    private static HarnessDto.Workspace workspace(CodingState s) {
        return (HarnessDto.Workspace) CodingViews.view(s).get("workspace");
    }

    @Test
    void theWorktreeIsShownWithTheMachineItIsOn() {
        CodingState s = new CodingState();
        s.mode = "local";
        s.repo = "/srv/code/calc";
        s.dir = "/data/workspaces/acme/code/t1";
        assertThat(workspace(s).dir()).isEqualTo("/data/workspaces/acme/code/t1");
        assertThat(workspace(s).machine()).as("this server").isNull();

        s.machine = "w-1";
        s.dir = new com.superagent.core.workspace.WorkspaceRef("w-1", "/w/workspaces/acme/code/t1").text();
        assertThat(workspace(s).dir()).as("the path there, not the reference").isEqualTo("/w/workspaces/acme/code/t1");
        assertThat(workspace(s).machine()).as("recorded before names were: its id").isEqualTo("w-1");
        s.machineName = "build-01";
        assertThat(workspace(s).machine()).isEqualTo("build-01");
    }
}
