package com.superagent.requirement.advance;

import com.superagent.core.advancement.AdvanceCandidate;
import com.superagent.core.advancement.WaitKind;
import com.superagent.core.advancement.WorkItemAdvancer;
import com.superagent.core.advancement.WorkItemType;
import com.superagent.core.notice.Notice;
import com.superagent.core.notice.NoticeStore;
import com.superagent.core.requirement.NeedsYou;
import com.superagent.core.requirement.Requirement;
import com.superagent.core.requirement.RequirementStore;
import com.superagent.platform.settings.RequirementSettingsService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A requirement waiting on a person — approve a proposed one, confirm a finished one, or say how a stuck one goes on —
 * gets one nudge a day on that person's to-do page. Changing its status or scope stays with the person.
 */
@Component
public class RequirementAdvancer implements WorkItemAdvancer {

    private static final int LIMIT = 50;

    private final RequirementStore requirements;
    private final NoticeStore notices;
    private RequirementSettingsService requirementSettings; // null in tests: built-in requirements

    public RequirementAdvancer(RequirementStore requirements, NoticeStore notices) {
        this.requirements = requirements;
        this.notices = notices;
    }

    @Autowired(required = false)
    void setRequirementSettings(RequirementSettingsService requirementSettings) {
        this.requirementSettings = requirementSettings;
    }

    @Override
    public WorkItemType type() {
        return WorkItemType.REQUIREMENT;
    }

    @Override
    public List<AdvanceCandidate> waiting() {
        if (requirementSettings != null && requirementSettings.external()) {
            return List.of();
        }
        String day = String.valueOf(Instant.now().getEpochSecond() / 86_400);
        List<Requirement> needing = requirements.needingYou(LIMIT).stream()
                .filter(r -> r.owner() != null && !r.owner().isBlank() && r.needsYou() != null).toList();
        Map<String, List<Requirement>> byScope = new LinkedHashMap<>();
        for (Requirement r : needing) {
            byScope.computeIfAbsent(scope(r), k -> new ArrayList<>()).add(r);
        }
        List<AdvanceCandidate> out = new ArrayList<>();
        Set<String> emitted = new HashSet<>();
        for (Map.Entry<String, List<Requirement>> entry : byScope.entrySet()) {
            String scope = entry.getKey();
            List<Requirement> items = entry.getValue();
            List<Requirement> all = new ArrayList<>();
            try {
                List<Requirement> listed = requirements.list(scope);
                if (listed != null) {
                    all.addAll(listed);
                }
            } catch (RuntimeException e) {
                // Without the listing a parent cannot be told from a leaf; remind each item on its own.
            }
            Map<String, List<Requirement>> children = new HashMap<>();
            for (Requirement r : all) {
                if (r.parentRef() != null) {
                    children.computeIfAbsent(r.parentRef(), k -> new ArrayList<>()).add(r);
                }
            }
            Set<String> parentKeys = children.keySet();
            Set<String> listedKeys = all.stream().map(Requirement::key).collect(Collectors.toSet());
            for (Requirement r : items) {
                if (parentKeys.contains(r.key())) {
                    continue; // a parent with children is reminded once, with its children's pending items
                }
                if (r.parentRef() != null && listedKeys.contains(r.parentRef())) {
                    continue; // covered by the parent's aggregated reminder
                }
                out.add(candidate(scope, r, day, why(r)));
                emitted.add(scope + "|" + r.key());
            }
            for (Map.Entry<String, List<Requirement>> c : children.entrySet()) {
                String parentKey = c.getKey();
                List<Requirement> pending = items.stream().filter(x -> parentKey.equals(x.parentRef())).toList();
                if (pending.isEmpty()) {
                    continue;
                }
                Requirement parent = all.stream().filter(x -> parentKey.equals(x.key())).findFirst().orElse(null);
                if (parent == null) {
                    continue;
                }
                String refId = scope + "|" + parent.key();
                if (emitted.contains(refId)) {
                    continue;
                }
                String owner = parent.owner() != null && !parent.owner().isBlank() ? parent.owner() : pending.get(0).owner();
                if (owner == null || owner.isBlank()) {
                    continue;
                }
                WaitKind kind = pending.stream().anyMatch(x -> x.needsYou() == NeedsYou.STUCK)
                        ? WaitKind.BLOCKED : WaitKind.APPROVAL;
                String reason = "需求 " + parent.label() + "「" + parent.title() + "」有 " + pending.size()
                        + " 个子需求需要你：" + pending.stream().map(this::brief).collect(Collectors.joining("；"));
                out.add(new AdvanceCandidate(type(), refId, owner, parent.projectId(),
                        parent.label() + " " + parent.title(), kind,
                        "requirement:" + scope + "|" + parent.key() + ":" + day, reason));
            }
        }
        return out;
    }

    private static String scope(Requirement r) {
        return r.projectId() == null ? "" : r.projectId();
    }

    private AdvanceCandidate candidate(String scope, Requirement r, String day, String reason) {
        return new AdvanceCandidate(type(), scope + "|" + r.key(), r.owner(), r.projectId(),
                r.label() + " " + r.title(),
                r.needsYou() == NeedsYou.STUCK ? WaitKind.BLOCKED : WaitKind.APPROVAL,
                "requirement:" + scope + "|" + r.key() + ":" + day, reason);
    }

    private String brief(Requirement r) {
        String what = switch (r.needsYou()) {
            case APPROVE -> "等你批准";
            case CONFIRM_DONE -> "等你确认是否做完";
            case STUCK -> "任务反复失败，等你决定怎么继续";
            case SCOPE_CHANGE -> "项目 SuperAgent 提议改范围，等你确认是否接受";
        };
        return r.label() + "「" + r.title() + "」" + what
                + (r.needsNote() == null || r.needsNote().isBlank() ? "" : "：" + r.needsNote());
    }

    private String why(Requirement r) {
        return "需求 " + r.label() + "「" + r.title() + "」" + switch (r.needsYou()) {
            case APPROVE -> "等你批准";
            case CONFIRM_DONE -> "等你确认是否做完";
            case STUCK -> "任务反复失败，等你决定怎么继续";
            case SCOPE_CHANGE -> "项目 SuperAgent 提议改范围，等你确认是否接受";
        } + (r.needsNote() == null || r.needsNote().isBlank() ? "" : "：" + r.needsNote());
    }

    @Override
    public boolean remind(AdvanceCandidate item, String reason) {
        String[] parts = item.refId().split("\\|", 2);
        String scope = parts.length > 1 ? parts[0] : "";
        String key = "requirement:" + scope + ":" + (parts.length > 1 ? parts[1] : parts[0]);
        String title = item.title() == null || item.title().isBlank() ? "需求在等你" : item.title();
        Notice existing = notices.findByKey(item.owner(), key).orElse(null);
        if (existing != null) {
            notices.save(existing.with(Notice.Kind.CONFIRM, Notice.State.OPEN, title, reason, existing.actor()));
        } else {
            Instant now = Instant.now();
            notices.save(new Notice(java.util.UUID.randomUUID().toString(), item.owner(), key, Notice.Kind.CONFIRM,
                    Notice.State.OPEN, title, reason, "SuperAgent", "requirement", item.refId(), now, now));
        }
        return true;
    }
}
