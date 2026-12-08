package com.superagent.plugin.coding;

import com.superagent.api.task.HarnessDto;

import java.util.LinkedHashMap;
import java.util.Map;

/** A coding task's own record as its page shows it (the per-file diffs are fetched one at a time). */
final class CodingViews {

    private CodingViews() {
    }

    static Map<String, Object> view(CodingState s) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (s.repo != null) {
            out.put("workspace", new HarnessDto.Workspace(s.mode, "local".equals(s.mode) && s.repoRoot != null ? s.repoRoot : s.repo,
                    s.baseBranch, s.baseSha, s.branch, onItsMachine(s.dir), s.delivery,
                    s.machine == null ? null : s.machineName != null ? s.machineName : s.machine));
        }
        out.put("spec", s.spec);
        out.put("specApproved", s.specApproved);
        out.put("verifyCommands", s.verifyCommands);
        out.put("files", s.files.stream().map(f -> new HarnessDto.ChangedFile(f.path(), f.added(), f.removed())).toList());
        out.put("rounds", s.rounds.stream().map(r -> new HarnessDto.VerifyRound(r.round(), r.at(), r.passed(),
                r.checks().stream().map(c -> new HarnessDto.Check(c.command(), c.exitCode(), c.millis(), c.logTail())).toList(),
                r.fix())).toList());
        if (s.deliveryNote != null || s.deliveryResult != null) {
            out.put("delivery", new HarnessDto.Delivery(s.delivery, s.deliveryResult, s.deliveryNote));
        }
        out.put("conflicts", s.conflicts.stream().map(c -> new HarnessDto.ConflictRound(c.round(), c.at(), c.model(), c.commit(),
                c.files(), c.summary(), c.checks().stream().map(p -> new HarnessDto.PlatformCheck(p.name(), p.passed(), p.detail(),
                p.warning())).toList(), c.verdict(), c.passed(), c.reason())).toList());
        return out;
    }

    /** A place as a path on its own machine: the page names the machine apart (its text also names a Worker by id). */
    private static String onItsMachine(String place) {
        com.superagent.core.workspace.WorkspaceRef ref = place == null ? null : com.superagent.core.workspace.WorkspaceRef.of(place);
        return ref == null ? place : ref.root();
    }

    /** One changed file's diff, for the page (empty when there is none). */
    static String diff(CodingState s, String path) {
        return s.patches.getOrDefault(path, "");
    }
}
