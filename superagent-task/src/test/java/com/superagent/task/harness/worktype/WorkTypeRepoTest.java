package com.superagent.task.harness.worktype;

import com.superagent.core.task.Task;
import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.plugin.api.HarnessHost;
import com.superagent.plugin.api.HarnessRun;
import com.superagent.runtime.workspace.Workspaces;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Sets the process-wide workspace files: alone. */
@Isolated
class WorkTypeRepoTest {

    /**
     * A repository on an employee's computer is looked at there, not on this server's disk (where it isn't), and kept
     * with its machine so the checks that read it reach it there.
     */
    @Test
    void aRepositoryIsLookedAtOnTheMachineThatHoldsIt() throws Exception {
        WorkspaceRef pc = WorkspaceRef.machine("pc-1");
        WorkspaceFiles files = mock(WorkspaceFiles.class);
        when(files.realPath(pc, "/home/cy/code/app")).thenReturn(Optional.of("/home/cy/code/app"));
        when(files.stat(pc, "/home/cy/code/app")).thenReturn(Optional.of(new WorkspaceFiles.Entry(true, 0)));
        when(files.realPath(pc, "/home/cy/code")).thenReturn(Optional.of("/home/cy/code"));
        when(files.realPath(pc, "/home/cy/code/notes.md")).thenReturn(Optional.of("/home/cy/code/notes.md"));
        when(files.stat(pc, "/home/cy/code/notes.md")).thenReturn(Optional.of(new WorkspaceFiles.Entry(false, 10)));
        when(files.realPath(pc, "/etc")).thenReturn(Optional.of("/etc"));
        when(files.stat(pc, "/etc")).thenReturn(Optional.of(new WorkspaceFiles.Entry(true, 0)));
        Workspaces.use(files);
        try {
            assertThat(WorkTypeHarness.repoRoot(run("/home/cy/code/app")))
                    .isEqualTo(Path.of("worker:pc-1:/home/cy/code/app"));
            assertThat(WorkTypeHarness.repoRoot(run("/home/cy/code/notes.md"))).as("not a directory").isNull();
            assertThat(WorkTypeHarness.repoRoot(run("/etc"))).as("outside the code directories").isNull();
            assertThat(WorkTypeHarness.repoRoot(run("/home/cy/gone"))).as("not there").isNull();
        } finally {
            Workspaces.use(Workspaces.local());
        }
    }

    private static HarnessRun run(String repo) {
        Task task = mock(Task.class);
        when(task.repo()).thenReturn(repo);
        HarnessHost host = mock(HarnessHost.class);
        when(host.codeMachine(task, repo)).thenReturn(new HarnessHost.CodeMachine("pc-1", "/home/cy/.superagent-worker/workspaces",
                List.of(Path.of("/home/cy/code"))));
        HarnessRun run = mock(HarnessRun.class);
        when(run.task()).thenReturn(task);
        when(run.host()).thenReturn(host);
        return run;
    }
}
