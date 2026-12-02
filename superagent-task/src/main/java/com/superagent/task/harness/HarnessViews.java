package com.superagent.task.harness;

import com.superagent.api.task.HarnessDto;
import com.superagent.plugin.api.HarnessState;

/** The harness state as the task page shows it (without the per-file diffs: those are fetched one at a time). */
public final class HarnessViews {


    private HarnessViews() {
    }

    /**
     * {@code extra}: the flow's own record, as its plugin shows it; {@code checklist}: it is shown as a checklist plus
     * check rounds (a general task, a work type's run, a split task's conclusion).
     */
    public static HarnessDto dto(HarnessState s, java.util.Map<String, Object> extra, boolean checklist) {
        return new HarnessDto(s.harness,
                s.steps.stream().map(st -> new HarnessDto.Step(st.key, st.name, st.status.name().toLowerCase(),
                        st.startedAt, st.finishedAt, st.note)).toList(),
                s.criteria.stream().map(c -> new HarnessDto.Criterion(c.text(), c.met(), c.evidence(), c.agentAdded())).toList(),
                s.findings.stream().map(HarnessViews::finding).toList(),
                s.deliveryNote == null && s.deliveryResult == null ? null : new HarnessDto.Delivery(null, s.deliveryResult, s.deliveryNote),
                s.reviews.stream().map(r -> new HarnessDto.ReviewRound(r.round(), r.kind(), r.at(), r.model(), r.verdict(),
                        r.passed(), r.blocking(), r.findings().stream().map(HarnessViews::finding).toList(),
                        r.criteria().stream().map(c -> new HarnessDto.Criterion(c.text(), c.met(), c.evidence(), false)).toList(),
                        r.rebuttals().stream().map(b -> new HarnessDto.Rebuttal(b.id(), b.reason(), b.ruling(), b.rulingReason()))
                                .toList(), r.reverted())).toList(),
                s.stopReason,
                !checklist ? null : new HarnessDto.General(s.round, s.roundLimit,
                        s.deliverables.stream().map(d -> new HarnessDto.Deliverable(d.name(), d.type())).toList(),
                        s.checks.stream().map(c -> new HarnessDto.CheckRound(c.round(), c.at(), c.passed(),
                                c.platform().stream().map(p -> new HarnessDto.PlatformCheck(p.name(), p.passed(), p.detail(), p.warning())).toList(),
                                c.verdict(), c.checker(), c.issues())).toList(), s.reply),
                extra == null || extra.isEmpty() ? null : extra);
    }

    private static HarnessDto.Finding finding(HarnessState.Finding f) {
        return new HarnessDto.Finding(f.severity(), f.text(), f.where(), f.state(), f.id());
    }
}
