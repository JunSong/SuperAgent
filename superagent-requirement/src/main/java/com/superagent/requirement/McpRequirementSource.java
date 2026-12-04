package com.superagent.requirement;

import com.fasterxml.jackson.databind.JsonNode;
import com.superagent.core.connector.McpServerSpec;
import com.superagent.core.notice.NoticeEvents;
import com.superagent.core.net.EgressGuard;
import com.superagent.core.requirement.Requirement;
import com.superagent.core.requirement.RequirementOrigin;
import com.superagent.core.requirement.RequirementPriority;
import com.superagent.core.requirement.RequirementSource;
import com.superagent.core.requirement.RequirementSourceConfig;
import com.superagent.core.requirement.RequirementSourceConfigStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.connector.ConnectorService;
import com.superagent.requirement.mapping.MappingException;
import com.superagent.requirement.mapping.MappingRunner;
import com.superagent.requirement.mapping.RequirementMappingAdvisor;
import com.superagent.requirement.mapping.ToolMapping;
import com.superagent.runtime.mcp.McpClient;
import com.superagent.runtime.mcp.McpToolException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Requirements that live in an external tool (Jira, and whatever else a company connects) reached over MCP. The
 * administrator's mapping says which tool each operation calls; this class only reads and writes through it.
 *
 * <p>Reads use the viewer's own authorization first and the company's as fallback; writes only ever use the viewer's
 * own, so the far side records who really acted. A board read is cached briefly (30s per company, project and
 * credential) and survives a timeout by showing the last answer, marked as such. Only the tools the mapping names are
 * ever called; a changing tool shape puts the source in {@code NEEDS_REVIEW} and tells the administrators once.
 */
@Component
public class McpRequirementSource implements RequirementSource {

    private static final Logger log = LoggerFactory.getLogger(McpRequirementSource.class);
    static final Duration TIMEOUT = Duration.ofSeconds(15);
    static final Duration CACHE_TTL = Duration.ofSeconds(30);

    private final RequirementSourceConfigStore configs;
    private final ConnectorService connectors;
    private final MappingRunner runner;
    private final McpClient mcp;
    private ApplicationEventPublisher events; // null in tests: no to-do items
    private EgressGuard egress = EgressGuard.PUBLIC_ONLY; // tests point it at a local fake

    private final Map<String, Snapshot> boards = new ConcurrentHashMap<>();
    private final Map<String, ToolsAt> tools = new ConcurrentHashMap<>();

    public McpRequirementSource(RequirementSourceConfigStore configs, ConnectorService connectors, MappingRunner runner,
                                McpClient mcp) {
        this.configs = configs;
        this.connectors = connectors;
        this.runner = runner;
        this.mcp = mcp;
    }

    @Autowired(required = false)
    void setEvents(ApplicationEventPublisher events) {
        this.events = events;
    }

    @Autowired(required = false)
    void setEgress(EgressGuard egress) {
        this.egress = egress;
    }

    @Override
    public String key() {
        return RequirementSourceConfig.MCP;
    }

    @Override
    public String label() {
        return "外部需求系统";
    }

    @Override
    public Capabilities capabilities() {
        RequirementSourceConfig config = configs.find().orElse(null);
        if (config == null || !config.configured()) {
            return new Capabilities(false, false, false, false);
        }
        ToolMapping mapping = ToolMapping.read(config.mappingJson());
        boolean writable = config.active();
        return new Capabilities(writable && mapping.has(ToolMapping.CREATE), writable && mapping.has(ToolMapping.UPDATE),
                false, false);
    }

    // --- reading ---

    @Override
    public Listing list(SourceBinding binding) {
        RequirementSourceConfig config = config();
        ToolMapping mapping = ToolMapping.read(config.mappingJson());
        String key = cacheKey(binding);
        Snapshot cached = boards.get(key);
        if (cached != null && !cached.stale() && cached.usable()) {
            return cached.listing();
        }
        try {
            McpServerSpec spec = readSpec(config, binding.viewer());
            Tools tools = tools(config, mapping, spec, binding.viewer());
            List<MappingRunner.ExternalRequirement> found = runner.list(spec, mapping, tools.schemas(),
                    binding.externalProject(), TIMEOUT);
            List<Requirement> out = new ArrayList<>();
            for (MappingRunner.ExternalRequirement er : found) {
                out.add(from(binding, er));
            }
            boolean truncated = out.size() >= MappingRunner.MAX_ITEMS;
            Snapshot snap = new Snapshot(System.nanoTime(), out, truncated, false, null);
            boards.put(key, snap);
            return snap.listing();
        } catch (MappingException e) {
            return fallback(key, e, true);
        } catch (McpToolException e) {
            return fallback(key, e, true);
        } catch (IOException e) {
            return fallback(key, e, false);
        }
    }

    @Override
    public Optional<Requirement> get(SourceBinding binding, String key) {
        RequirementSourceConfig config = config();
        ToolMapping mapping = ToolMapping.read(config.mappingJson());
        try {
            McpServerSpec spec = readSpec(config, binding.viewer());
            Tools tools = tools(config, mapping, spec, binding.viewer());
            return Optional.of(from(binding, runner.get(spec, mapping, tools.schemas(), key, TIMEOUT)));
        } catch (MappingException e) {
            review(config, e.getMessage());
            throw new MappingException("需求来源需要重新确认：" + e.getMessage());
        } catch (McpToolException e) {
            review(config, e.getMessage());
            throw new MappingException("需求来源需要重新确认：" + e.getMessage());
        } catch (IOException e) {
            throw new MappingException("来源暂时连不上：" + why(e));
        }
    }

    /** The other side's projects, for a project owner to choose from. Empty when the mapping has no such tool. */
    public List<MappingRunner.ExternalProject> externalProjects(String viewer) {
        RequirementSourceConfig config = config();
        ToolMapping mapping = ToolMapping.read(config.mappingJson());
        if (!mapping.has(ToolMapping.PROJECTS)) {
            return List.of();
        }
        try {
            McpServerSpec spec = readSpec(config, viewer);
            Tools tools = tools(config, mapping, spec, viewer);
            return runner.projects(spec, mapping, tools.schemas(), TIMEOUT);
        } catch (McpToolException e) {
            review(config, e.getMessage());
            throw new MappingException("需求来源需要重新确认：" + e.getMessage());
        } catch (IOException e) {
            throw new MappingException("来源暂时连不上：" + why(e));
        }
    }

    // --- writing (only with the viewer's own authorization) ---

    @Override
    public Requirement create(SourceBinding binding, Draft draft) {
        RequirementSourceConfig config = writableConfig();
        ToolMapping mapping = ToolMapping.read(config.mappingJson());
        if (!mapping.has(ToolMapping.CREATE)) {
            throw new MappingException("这个外部需求来源没有配置「新建」操作");
        }
        McpServerSpec spec = writeSpec(config, binding.viewer());
        try {
            Tools tools = tools(config, mapping, spec, binding.viewer());
            String key = runner.create(spec, mapping, tools.schemas(), binding.externalProject(), draft.title(),
                    draft.description(), mapping.priorityExternal(draft.priority()), TIMEOUT);
            invalidate(binding.projectId());
            return from(binding, runner.get(spec, mapping, tools.schemas(), key, TIMEOUT));
        } catch (MappingException e) {
            review(config, e.getMessage());
            throw e;
        } catch (McpToolException e) {
            review(config, e.getMessage());
            throw new MappingException("需求来源需要重新确认：" + e.getMessage());
        } catch (IOException e) {
            throw new MappingException("来源暂时连不上：" + why(e));
        }
    }

    @Override
    public Requirement save(SourceBinding binding, Requirement next) {
        RequirementSourceConfig config = writableConfig();
        ToolMapping mapping = ToolMapping.read(config.mappingJson());
        McpServerSpec spec = writeSpec(config, binding.viewer());
        try {
            Tools tools = tools(config, mapping, spec, binding.viewer());
            MappingRunner.ExternalRequirement before =
                    runner.get(spec, mapping, tools.schemas(), next.key(), TIMEOUT);
            if (before.status() != next.status()) {
                String statusExternal = mapping.statusExternal(next.status());
                if (statusExternal == null || !mapping.has(ToolMapping.TRANSITION)) {
                    throw new MappingException("对照表没有把 «" + next.status().name().toLowerCase() + "» 映射到对方状态，"
                            + "不能改状态");
                }
                runner.transition(spec, mapping, tools.schemas(), next.key(), statusExternal, TIMEOUT);
            }
            if (!Objects.equals(before.title(), next.title())
                    || !Objects.equals(before.description(), next.description())
                    || before.priority() != next.priority()) {
                if (!mapping.has(ToolMapping.UPDATE)) {
                    throw new MappingException("对照表没有配置「修改」操作，不能改内容");
                }
                runner.update(spec, mapping, tools.schemas(), next.key(), next.title(), next.description(),
                        mapping.priorityExternal(next.priority()), TIMEOUT);
            }
            invalidate(binding.projectId());
            return from(binding, runner.get(spec, mapping, tools.schemas(), next.key(), TIMEOUT));
        } catch (MappingException e) {
            review(config, e.getMessage());
            throw e;
        } catch (McpToolException e) {
            review(config, e.getMessage());
            throw new MappingException("需求来源需要重新确认：" + e.getMessage());
        } catch (IOException e) {
            throw new MappingException("来源暂时连不上：" + why(e));
        }
    }

    @Override
    public void delete(SourceBinding binding, String key) {
        // Deletion tools are never mapped on purpose (an external delete is the other system's decision).
        throw new MappingException("外部需求要在对方系统里删除");
    }

    // --- tools and their shape ---

    private record Tools(Map<String, JsonNode> schemas) {
    }

    private record ToolsAt(long at, Tools tools) {
    }

    private Tools tools(RequirementSourceConfig config, ToolMapping mapping, McpServerSpec spec, String viewer)
            throws IOException {
        String key = TenantContext.require() + "|" + config.connectorId() + "|" + (viewer == null ? "" : viewer);
        ToolsAt cached = tools.get(key);
        if (cached != null && System.nanoTime() - cached.at() < CACHE_TTL.toNanos()) {
            return cached.tools();
        }
        checkEgress(spec);
        List<JsonNode> listed = mcp.listTools(spec, TIMEOUT);
        Map<String, JsonNode> schemas = new HashMap<>();
        List<JsonNode> usable = new ArrayList<>();
        for (JsonNode tool : listed) {
            if (!RequirementMappingAdvisor.destructive(tool)) {
                usable.add(tool);
                schemas.put(tool.path("name").asText(), tool.path("inputSchema"));
            }
        }
        verify(config, mapping, usable);
        Tools fresh = new Tools(schemas);
        tools.put(key, new ToolsAt(System.nanoTime(), fresh));
        return fresh;
    }

    /** The tools the mapping relies on must still be there, unchanged (a deletion tool can never be relied on). */
    private void verify(RequirementSourceConfig config, ToolMapping mapping, List<JsonNode> usable) {
        for (Map.Entry<String, ToolMapping.MappingOp> e : mapping.ops().entrySet()) {
            String tool = e.getValue().tool();
            boolean present = usable.stream().anyMatch(t -> tool.equals(t.path("name").asText()));
            if (!present) {
                throw new MappingException("对照表要用的工具 " + tool + " 不在对方的工具清单里了");
            }
        }
        String stored = mapping.toolsHash();
        if (stored != null && !stored.isBlank()) {
            String now = RequirementMappingAdvisor.toolsHash(usable);
            if (!stored.equals(now)) {
                throw new MappingException("对方的工具定义变了，需求来源需要重新确认");
            }
        }
    }

    // --- helpers ---

    private RequirementSourceConfig config() {
        return configs.find().orElseThrow(() -> new MappingException("公司还没配置外部需求来源"));
    }

    private RequirementSourceConfig writableConfig() {
        RequirementSourceConfig config = config();
        if (!config.active()) {
            throw new MappingException("需求来源需要重新确认，暂时不能写");
        }
        return config;
    }

    /** Reading: the viewer's own authorization, the company's as fallback; empty when neither is in place. */
    private McpServerSpec readSpec(RequirementSourceConfig config, String viewer) {
        checkConnector(config);
        return connectors.specForRead(config.connectorId(), viewer).orElseThrow(() ->
                new RequirementForbiddenException("请先授权 " + connectorName(config)));
    }

    /** Writing: only the viewer's own authorization. */
    private McpServerSpec writeSpec(RequirementSourceConfig config, String viewer) {
        checkConnector(config);
        return connectors.specForWrite(config.connectorId(), viewer).orElseThrow(() ->
                new RequirementForbiddenException("请先授权 " + connectorName(config) + "，授权后就能继续"));
    }

    private void checkConnector(RequirementSourceConfig config) {
        if (connectors.authMethod(config.connectorId()).isEmpty()) {
            throw new MappingException("需求来源的连接器不在了，请管理员重新配置");
        }
    }

    private String connectorName(RequirementSourceConfig config) {
        return connectors.connectorName(config.connectorId()).orElse("外部需求系统");
    }

    /** HTTP endpoints are checked against the egress rules before we reach out; stdio ones are already local. */
    private void checkEgress(McpServerSpec spec) {
        if (spec.url() != null) {
            egress.check(spec.url());
        }
    }

    private Listing fallback(String cacheKey, Exception e, boolean review) {
        RequirementSourceConfig config = configs.find().orElse(null);
        if (review && config != null) {
            review(config, e.getMessage());
        }
        Snapshot cached = boards.get(cacheKey);
        if (cached != null) {
            String note = review ? "需求来源需要重新确认，先显示上次读到的" : "来源暂时连不上，先显示上次读到的";
            Snapshot stale = new Snapshot(cached.at(), cached.requirements(), cached.truncated(), true, note);
            boards.put(cacheKey, stale);
            return stale.listing();
        }
        throw new MappingException((review ? "需求来源需要重新确认：" : "来源暂时连不上：") + why(e));
    }

    private void review(RequirementSourceConfig config, String reason) {
        try {
            RequirementSourceConfig now = configs.find().orElse(config);
            if (now.state() == RequirementSourceConfig.State.NEEDS_REVIEW) {
                return;
            }
            configs.save(now.withState(RequirementSourceConfig.State.NEEDS_REVIEW));
            if (events != null) {
                events.publishEvent(new NoticeEvents.RequirementSourceNeedsReview(reason));
            }
            log.warn("requirement source needs review: {}", reason);
        } catch (RuntimeException ex) {
            log.warn("could not flag the requirement source: {}", ex.getMessage());
        }
    }

    private String cacheKey(SourceBinding binding) {
        return cachePrefix(binding.projectId()) + (binding.viewer() == null ? "" : binding.viewer());
    }

    private String cachePrefix(String projectId) {
        return TenantContext.require() + "|" + projectId + "|";
    }

    /** A write makes every viewer's cached board for that project out of date. */
    private void invalidate(String projectId) {
        String prefix = cachePrefix(projectId);
        boards.keySet().removeIf(key -> key.startsWith(prefix));
    }

    private Requirement from(SourceBinding binding, MappingRunner.ExternalRequirement er) {
        return new Requirement(null, binding.projectId(), RequirementSourceConfig.MCP, er.key(), er.title(),
                er.description(), er.status(), null, null, er.priority() == null ? RequirementPriority.NORMAL : er.priority(),
                true, RequirementOrigin.EXTERNAL, null, null, null, List.of(), null, null);
    }

    private static String why(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private record Snapshot(long at, List<Requirement> requirements, boolean truncated, boolean stale, String note) {

        boolean usable() {
            return System.nanoTime() - at < CACHE_TTL.toNanos();
        }

        RequirementSource.Listing listing() {
            RequirementSource.Listing out = truncated
                    ? RequirementSource.Listing.truncated(requirements) : RequirementSource.Listing.of(requirements);
            return stale ? new RequirementSource.Listing(out.requirements(), true, out.truncated(), note) : out;
        }
    }
}
