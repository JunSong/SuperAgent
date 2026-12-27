package com.superagent.requirement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.api.requirement.RequirementDtos;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.requirement.Requirement;
import com.superagent.core.requirement.RequirementOrigin;
import com.superagent.platform.settings.RequirementSettingsService;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import com.superagent.runtime.mcp.McpToolProvider;
import com.superagent.runtime.mcp.McpToolResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static com.superagent.runtime.mcp.McpTools.opt;
import static com.superagent.runtime.mcp.McpTools.props;
import static com.superagent.runtime.mcp.McpTools.req;
import static com.superagent.runtime.mcp.McpTools.require;
import static com.superagent.runtime.mcp.McpTools.requireOwner;
import static com.superagent.runtime.mcp.McpTools.strOrNull;
import static com.superagent.runtime.mcp.McpTools.tool;

/**
 * Agents keep the requirement space: list and read requirements, write new ones (a proposal waits for a person),
 * fill them in, move them along, and ask a person when stuck. Tools act as the person who set the run off.
 */
@Component
public class RequirementMcpTools implements McpToolProvider {

    private static final String PROJECT = "所属项目：项目名或 id。省略时使用公司需求池";

    private final RequirementService requirements;
    private ProjectAccess projects; // null in tests
    private RequirementSettingsService requirementSettings; // null in tests: built-in requirements

    public RequirementMcpTools(RequirementService requirements) {
        this.requirements = requirements;
    }

    @Autowired(required = false)
    void setProjects(ProjectAccess projects) {
        this.projects = projects;
    }

    @Autowired(required = false)
    void setRequirementSettings(RequirementSettingsService requirementSettings) {
        this.requirementSettings = requirementSettings;
    }

    @Override
    public Set<McpGrants.Kind> kinds() {
        return Set.of(McpGrants.Kind.CHAT, McpGrants.Kind.TASK, McpGrants.Kind.SUPER);
    }

    /**
     * Every agent chat and the SuperAgent may use these tools; a task run only when the task belongs to a project.
     * The requirement service checks per call what the run's user may touch (membership, creator or admin; the
     * company pool is readable by all, writable only by the creator or an administrator).
     */
    @Override
    public boolean offeredTo(McpGrants.Grant grant) {
        if (requirementSettings != null && requirementSettings.external()) {
            return false; // the company manages requirements in an external platform: its connector's tools do the work
        }
        if (grant.kind() == McpGrants.Kind.SUPER || grant.kind() == McpGrants.Kind.CHAT || projects == null) {
            return true;
        }
        return grant.taskId() != null && projects.projectOfTask(grant.taskId()).isPresent();
    }

    @Override
    public List<ObjectNode> tools() {
        return List.of(
                tool("requirement_list", "列出公司需求池或指定项目的需求，每条一行：编号、标题、状态、"
                                + "优先级、标签、是否需要人、正在做什么；末尾附标签词表。",
                        props(opt("project", "string", PROJECT),
                                opt("status", "string", "只看某个状态：todo / doing / done / parked"),
                                opt("tag", "string", "只看带这个标签的")), (String[]) null),
                tool("requirement_get", "读一条需求的全部：说明、标签、为它做的任务、推进记录。",
                        props(opt("project", "string", PROJECT), req("key", "string", "需求编号，如 #12")), "key"),
                tool("requirement_create", "新建一条需求。只建用户让你记的需求：你自己想到、用户没说要做的，先在对话里问一句要不要记成需求，"
                                + "他同意后再建（你提议的带 proposed=true）。标题一句话说做什么。说明必须按六节写，缺一节会被拒绝：## 目标 / ## 使用角色 / "
                                + "## 页面与交互 / ## 数据与接口 / ## 边界 / ## 验收。有界面改动时，页面与交互写清入口菜单、布局、"
                                + "功能、状态与空态，并引用静态样式稿；无界面写「无界面改动」但不省略。标签 1–3 个短词，先用项目里已有的。",
                        props(opt("project", "string", PROJECT), req("title", "string", "做什么，一句话"),
                                opt("description", "string", "按六节模板写的说明（Markdown），缺节不建"),
                                opt("page_prd", "string", "有界面时的一段 HTML 样式稿，需求详情里渲染成预览；上限 64KB"),
                                opt("priority", "string", "high / normal / low，默认 normal"),
                                opt("tags", "string", "标签，用逗号分隔"),
                                opt("proposed", "boolean", "是你提议的（等用户批准）")), "title"),
                tool("requirement_update", "修改需求的标题、说明、优先级，或给它加标签。只改你传的字段。",
                        props(opt("project", "string", PROJECT), req("key", "string", "需求编号"),
                                opt("title", "string", "新标题"), opt("description", "string", "新说明（整段替换）"),
                                opt("page_prd", "string", "新页面 PRD（HTML，整段替换；传空串清空）；上限 64KB"),
                                opt("priority", "string", "high / normal / low"),
                                opt("tags", "string", "要加的标签，逗号分隔（不会删掉人加的标签）")), "key"),
                tool("requirement_transition", "改需求状态：todo / doing / parked / done。置为 done 必须先对照说明核对，"
                                + "并在 summary 里写清说明里的每一点做到了什么；没做到的不要置 done。",
                        props(opt("project", "string", PROJECT), req("key", "string", "需求编号"),
                                req("status", "string", "todo / doing / done / parked"),
                                opt("summary", "string", "置 done 时必填：核对结论；其他状态可写原因")), "key", "status"),
                tool("requirement_ask", "需求需要人来定的时候用：卡住了（stuck），或请人确认是否做完（confirm_done）。"
                                + "写一句原因，人会在看板和待办首页看到。",
                        props(opt("project", "string", PROJECT), req("key", "string", "需求编号"),
                                req("kind", "string", "stuck / confirm_done"), req("note", "string", "一句话原因")),
                        "key", "kind", "note"),
                tool("requirement_note", "往需求的推进记录里记一行：做了什么、为什么。",
                        props(opt("project", "string", PROJECT), req("key", "string", "需求编号"),
                                opt("action", "string", "做了什么，几个字"), req("text", "string", "为什么、结论")),
                        "key", "text"));
    }

    @Override
    public McpToolResult call(McpGrants.Grant grant, String name, JsonNode args) {
        String user = requireOwner(grant, "需求");
        String actor = grant.agentId() != null ? "agent:" + grant.agentId() : user;
        try {
            String projectId = project(user, strOrNull(args, "project"));
            return McpToolResult.ok(switch (name) {
                case "requirement_list" -> requirements.summary(projectId, user, strOrNull(args, "status"), strOrNull(args, "tag"));
                case "requirement_get" -> requirements.describe(projectId, require(args, "key"), user);
                case "requirement_create" -> {
                    boolean proposed = args.path("proposed").asBoolean(false);
                    Requirement r = requirements.create(projectId, user, actor, new RequirementDtos.Create(require(args, "title"),
                            checkedDescription(strOrNull(args, "description")), strOrNull(args, "page_prd"),
                            strOrNull(args, "priority"), tags(args)),
                            proposed ? RequirementOrigin.PROPOSAL : RequirementOrigin.MANUAL, proposed);
                    // The tail names the requirement for the chat's link card (see chat-stream.js), like a saved file's id.
                    yield "已新建需求 " + r.label() + "「" + r.title() + "」" + (proposed ? "，等用户批准。" : "。")
                            + "（project: " + (r.projectId() == null ? "" : r.projectId()) + ", key: " + r.key()
                            + ", status: " + r.status().name().toLowerCase(java.util.Locale.ROOT)
                            + (r.needsYou() == null ? "" : ", needs: " + r.needsYou().name().toLowerCase(java.util.Locale.ROOT))
                            + "）";
                }
                case "requirement_update" -> {
                    Requirement r = requirements.update(projectId, require(args, "key"), user, actor, new RequirementDtos.Update(
                            strOrNull(args, "title"), strOrNull(args, "description"),
                            args.has("page_prd") ? args.path("page_prd").asText("") : null,
                            strOrNull(args, "priority"),
                            args.has("tags") ? tags(args) : null));
                    yield "已更新需求 " + r.label() + "。";
                }
                case "requirement_transition" -> {
                    Requirement r = requirements.transitionAsAgent(projectId, require(args, "key"), user, actor,
                            require(args, "status"), strOrNull(args, "summary"));
                    yield "需求 " + r.label() + " 现在是「" + RequirementService.statusName(r.status().name().toLowerCase()) + "」。";
                }
                case "requirement_ask" -> {
                    Requirement r = requirements.ask(projectId, require(args, "key"), user, actor, require(args, "kind"),
                            require(args, "note"));
                    yield "已告诉用户：需求 " + r.label() + " 需要他来定。";
                }
                case "requirement_note" -> {
                    requirements.note(projectId, require(args, "key"), user, actor, strOrNull(args, "action"), require(args, "text"));
                    yield "已记进推进记录。";
                }
                default -> throw new McpToolException("Unknown tool: " + name);
            });
        } catch (IllegalArgumentException | com.superagent.core.error.NotFoundException
                 | com.superagent.core.error.ForbiddenException e) {
            throw new McpToolException(e.getMessage());
        }
    }

    private String project(String user, String named) {
        if (named == null || named.isBlank()) {
            return null;
        }
        if (projects == null) {
            return named;
        }
        List<Project> mine = projects.projectsOf(user);
        return mine.stream().filter(p -> p.id().equals(named.strip()) || p.name().equalsIgnoreCase(named.strip()))
                .map(Project::id).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("用户不在叫「" + named + "」的项目里；他的项目："
                        + String.join("、", mine.stream().map(Project::name).toList())));
    }

    private static final List<String> TEMPLATE_SECTIONS =
            List.of("目标", "使用角色", "页面与交互", "数据与接口", "边界", "验收");

    /** A requirement's description follows the six-section template; an agent that skips a section is told which. */
    private static String checkedDescription(String description) {
        if (description == null || description.isBlank()) {
            return null; // title alone is enough to start; the lead Agent fills in the rest
        }
        String text = description;
        List<String> missing = TEMPLATE_SECTIONS.stream().filter(s -> !text.contains("## " + s)).toList();
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("需求说明缺少小节：" + String.join("、", missing)
                    + "。按六节模板写全：## 目标 / ## 使用角色 / ## 页面与交互 / ## 数据与接口 / ## 边界 / ## 验收；"
                    + "无界面改动的需求在「页面与交互」写「无界面改动」。");
        }
        return description;
    }

    private static List<String> tags(JsonNode args) {
        String raw = strOrNull(args, "tags");
        return raw == null ? List.of() : Arrays.stream(raw.split("[,，、]")).map(String::strip).filter(s -> !s.isEmpty()).toList();
    }
}
