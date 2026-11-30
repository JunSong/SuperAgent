package com.superagent.worktypes;

import com.superagent.api.skill.SkillDto;
import com.superagent.api.skill.SkillRequest;
import com.superagent.api.worktype.WorkTypeDto;
import com.superagent.skills.SkillService;
import com.superagent.skills.WorkTypeSeeds;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Work types for people and runs: the ones a user can see (their own and the company's), the one a task runs by, the
 * standards its steps name, and saving one made or changed in a chat. Stored as skills (layers, built-ins and
 * permissions are the skills' own), told apart by their text.
 */
@Service
public class WorkTypeService {

    private final SkillService skills;

    public WorkTypeService(SkillService skills) {
        this.skills = skills;
    }

    /** Every work type {@code user} can see, built-in first, then the company's, then their own. */
    public List<WorkTypeDto> list(String user) {
        return skills.list(user).stream().filter(s -> WorkTypes.isWorkType(s.content()))
                .sorted(Comparator.comparing((SkillDto s) -> !s.builtIn()).thenComparing(s -> !"company".equals(s.space()))
                        .thenComparing(SkillDto::name))
                .map(WorkTypeService::dto).toList();
    }

    /**
     * The enabled work type called {@code name} that {@code user} can see, their own before the company's; empty when
     * there is none. A mistake in its text throws.
     */
    public Optional<WorkType> find(String name, String user) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String want = name.strip();
        return skills.list(user).stream()
                .filter(s -> s.enabled() && s.name().strip().equalsIgnoreCase(want) && WorkTypes.isWorkType(s.content()))
                .min(Comparator.comparing(s -> !"personal".equals(s.space())))
                .map(WorkTypeService::parse);
    }

    /** The text (without any opening block) of each named standard {@code user} can see and has on; missing ones are left out. */
    public Map<String, String> standards(List<String> names, String user) {
        Map<String, String> out = new LinkedHashMap<>();
        if (names == null || names.isEmpty()) {
            return out;
        }
        List<SkillDto> all = skills.list(user);
        for (String n : names) {
            all.stream().filter(s -> s.enabled() && s.name().strip().equalsIgnoreCase(n.strip()) && !WorkTypes.isWorkType(s.content()))
                    .min(Comparator.comparing(s -> !"personal".equals(s.space())))
                    .ifPresent(s -> out.put(s.name(), WorkTypes.body(s.content())));
        }
        return out;
    }

    /**
     * Saves a work type made or changed in a chat: checks its text first, then creates it or updates the one of that
     * name in that layer. {@code space}: personal (default) or company (administrators). Built-in ones can be changed,
     * not renamed (the skills' rules apply).
     */
    public WorkTypeDto save(String name, String description, String content, String space, String user) {
        String n = name == null ? "" : name.strip();
        if (n.isEmpty()) {
            throw new IllegalArgumentException("工作类型要有名字");
        }
        String layer = "company".equals(space) ? "company" : "personal";
        parse(new SkillDto(null, n, description, WorkTypeSeeds.CATEGORY, content, true, layer, true, List.of(), user, user,
                null, null)); // a mistake is reported before anything is written
        Optional<SkillDto> existing = skills.list(user).stream()
                .filter(s -> s.name().strip().equalsIgnoreCase(n) && layer.equals(s.space()) && WorkTypes.isWorkType(s.content()))
                .findFirst();
        SkillDto saved = existing.isPresent()
                ? skills.update(existing.get().id(), new SkillRequest(null, description, WorkTypeSeeds.CATEGORY, content, true, null), user)
                : skills.create(new SkillRequest(n, description, WorkTypeSeeds.CATEGORY, content, true, layer), user);
        return dto(saved);
    }

    static WorkType parse(SkillDto s) {
        return WorkTypes.parse(s.id(), s.name(), s.description(), s.space(), s.builtIn(), s.enabled(), s.canWrite(), s.content());
    }

    static WorkTypeDto dto(SkillDto s) {
        try {
            WorkType w = parse(s);
            List<WorkTypeDto.Step> steps = new ArrayList<>();
            for (WorkType.Step st : w.steps()) {
                steps.add(new WorkTypeDto.Step(st.key(), st.name(), st.action().name().toLowerCase(), st.done(), st.standards(),
                        st.sections().stream().map(alt -> String.join(" / ", alt)).toList(), w.guideFor(st), st.checks(),
                        st.evidence(), st.reviewers()));
            }
            return new WorkTypeDto(s.id(), s.name(), s.description(), s.space(), s.builtIn(), s.enabled(), s.canWrite(),
                    w.overview(), w.deliverable(), w.acceptance(), steps, null, s.content(), w.repo().name().toLowerCase());
        } catch (IllegalArgumentException e) {
            return new WorkTypeDto(s.id(), s.name(), s.description(), s.space(), s.builtIn(), s.enabled(), s.canWrite(),
                    null, null, List.of(), List.of(), e.getMessage(), s.content(), "none");
        }
    }
}
