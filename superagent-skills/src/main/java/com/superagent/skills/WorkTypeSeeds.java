package com.superagent.skills;

import com.superagent.api.skill.SkillRequest;

import java.util.List;
import java.util.Set;

/**
 * The built-in work types: a way of doing one kind of work (its steps, the standards each step follows, how each counts
 * as done), kept as a company skill whose text opens with a {@code worktype:} block. Built in like the writing
 * standards: they can be changed and switched off, not deleted or renamed. Their text lives in resources/worktypes.
 */
public final class WorkTypeSeeds {

    public static final String CATEGORY = "工作类型";
    public static final String TECH_DESIGN = "写技术方案", TECH_RESEARCH = "写技术调研", WECHAT = "写公众号文章", LONG_FORM = "写长文";

    public static final List<SkillRequest> ALL = List.of(
            seed(TECH_DESIGN, "写一份技术方案：确定目标 → 理清现状 → 业界调研 → 写技术方案 → Review → 交付。适合要给团队评审、据此开工的设计文档。",
                    "tech-design"),
            seed(TECH_RESEARCH, "做一次技术调研：确定问题 → 摸清情况 → 对比候选方案 → 写调研报告 → Review → 交付。适合选型、可行性分析。",
                    "tech-research"),
            seed(WECHAT, "写一篇公众号文章：确定读者和要点 → 收集资料 → 列提纲 → 写文章 → Review → 交付。",
                    "wechat-article"),
            seed(LONG_FORM, "写一篇长文（报告、讲义、说明文）：确定目标 → 收集资料 → 列提纲 → 写正文 → Review → 交付。没有更合适的写作类工作类型时用它。",
                    "long-form"));

    public static final Set<String> NAMES = Set.of(TECH_DESIGN, TECH_RESEARCH, WECHAT, LONG_FORM);

    /**
     * Which work type a writing task's genre (its pack's name) now is: writing tasks are made as work types, the genre
     * packs live on as the standards their writing step follows. Null: no genre given.
     */
    public static String forGenre(String genre) {
        if (genre == null || genre.isBlank()) {
            return null;
        }
        return switch (genre.strip()) {
            case GenreSeeds.DESIGN, "tech-design" -> TECH_DESIGN;
            case GenreSeeds.RESEARCH, "tech-research" -> TECH_RESEARCH;
            case GenreSeeds.WECHAT, "wechat" -> WECHAT;
            case GenreSeeds.GENERAL, "general" -> LONG_FORM;
            default -> null;
        };
    }

    private static SkillRequest seed(String name, String description, String file) {
        return new SkillRequest(name, description, CATEGORY, GenreSeeds.text("/worktypes/" + file + ".md"), true, "company");
    }

    private WorkTypeSeeds() {
    }
}
