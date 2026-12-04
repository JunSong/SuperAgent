package com.superagent.requirement;

import com.fasterxml.jackson.databind.JsonNode;
import com.superagent.api.requirement.RequirementDtos;
import com.superagent.core.connector.McpServerSpec;
import com.superagent.core.net.EgressGuard;
import com.superagent.core.requirement.RequirementSourceConfig;
import com.superagent.core.requirement.RequirementSourceConfigStore;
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
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Setting up the company's external requirement source: read the connector's tools, let the model propose a mapping,
 * try it on the first few items, and only then confirm it. Until confirm, the company keeps its built-in requirements.
 */
@Service
public class RequirementSourceAdminService {

    private static final Logger log = LoggerFactory.getLogger(RequirementSourceAdminService.class);
    static final int TRIAL_ITEMS = 5;

    private final RequirementSourceConfigStore configs;
    private final ConnectorService connectors;
    private final McpClient mcp;
    private final MappingRunner runner;
    private final RequirementMappingAdvisor advisor;
    private EgressGuard egress = EgressGuard.PUBLIC_ONLY; // tests point it at a local fake

    public RequirementSourceAdminService(RequirementSourceConfigStore configs, ConnectorService connectors,
                                         McpClient mcp, MappingRunner runner, RequirementMappingAdvisor advisor) {
        this.configs = configs;
        this.connectors = connectors;
        this.mcp = mcp;
        this.runner = runner;
        this.advisor = advisor;
    }

    @Autowired(required = false)
    void setEgress(EgressGuard egress) {
        this.egress = egress;
    }

    public RequirementDtos.AdminSource view() {
        RequirementSourceConfig c = configs.find().orElse(null);
        if (c == null || RequirementSourceConfig.BUILTIN.equals(c.sourceKey())) {
            return new RequirementDtos.AdminSource(RequirementSourceConfig.BUILTIN, null, null, "builtin", null,
                    null, null, c == null ? null : c.updatedAt());
        }
        String name = c.connectorId() == null ? null : connectors.connectorName(c.connectorId()).orElse(null);
        return new RequirementDtos.AdminSource(c.sourceKey(), c.connectorId(), name,
                c.state().name().toLowerCase(java.util.Locale.ROOT), c.mappingJson(), c.confirmedBy(),
                c.confirmedAt(), c.updatedAt());
    }

    /** Saves the administrator's work in progress. It does not take effect (the source stays off) until confirmed. */
    public RequirementDtos.AdminSource save(RequirementDtos.SourceDraft draft) {
        String connectorId = blank(draft == null ? null : draft.connectorId());
        if (connectorId == null) {
            throw new MappingException("先选一个连接器");
        }
        if (connectors.authMethod(connectorId).isEmpty()) {
            throw new MappingException("这个连接器不在了，请重新选择");
        }
        String mappingJson = blank(draft.mappingJson());
        if (mappingJson != null) {
            ToolMapping.read(mappingJson);
        }
        Instant now = Instant.now();
        configs.save(new RequirementSourceConfig(RequirementSourceConfig.MCP, connectorId, mappingJson,
                RequirementSourceConfig.State.DRAFT, null, null, now));
        log.info("requirement source draft saved: connector={} mapping={}", connectorId, mappingJson != null);
        return view();
    }

    /** Reads the connector's tools and asks the model to propose a mapping; nothing is saved. */
    public RequirementDtos.Discovered discover(String connectorId, String admin) {
        McpServerSpec spec = readSpec(connectorId, admin);
        Tools tools;
        try {
            tools = tools(spec);
        } catch (IOException e) {
            throw new MappingException("来源暂时连不上：" + why(e));
        }
        RequirementMappingAdvisor.Proposal proposal = advisor.propose(tools.all());
        log.info("requirement source discovered: connector={} tools={} excluded={} by={}", connectorId,
                tools.usable().size(), proposal.excluded().size(), admin);
        return new RequirementDtos.Discovered(proposal.mapping().write(), proposal.excluded(), proposal.warnings(),
                tools.usable().size());
    }

    /** Runs the mapping's list over the first few items, so the administrator sees real data before confirming. */
    public RequirementDtos.TrialResult trial(RequirementDtos.Trial body, String admin) {
        String connectorId = blank(body == null ? null : body.connectorId());
        ToolMapping mapping = ToolMapping.read(body == null ? null : body.mappingJson());
        mapping.checkRequired();
        McpServerSpec spec = readSpec(connectorId, admin);
        Tools tools;
        try {
            tools = tools(spec);
        } catch (IOException e) {
            throw new MappingException("来源暂时连不上：" + why(e));
        }
        fitted(mapping, tools);
        List<MappingRunner.ExternalRequirement> found;
        try {
            found = runner.trial(spec, mapping, tools.schemas(), blank(body.externalProject()), TRIAL_ITEMS,
                    McpRequirementSource.TIMEOUT);
        } catch (McpToolException e) {
            throw new MappingException("对方的工具返回错误：" + why(e));
        } catch (IOException e) {
            throw new MappingException("来源暂时连不上：" + why(e));
        }
        List<RequirementDtos.TrialItem> items = new ArrayList<>();
        Set<String> unknown = new LinkedHashSet<>();
        for (MappingRunner.ExternalRequirement er : found) {
            items.add(new RequirementDtos.TrialItem(er.key(), er.title(), er.status().name().toLowerCase(java.util.Locale.ROOT),
                    er.priority() == null ? null : er.priority().name().toLowerCase(java.util.Locale.ROOT), er.statusExternal()));
            if (er.statusExternal() != null && !mapping.statusMap().containsKey(er.statusExternal())) {
                unknown.add(er.statusExternal());
            }
        }
        List<String> warnings = new ArrayList<>();
        for (String s : unknown) {
            warnings.add("对方状态「" + s + "」没在对照表里，先按「待办」显示");
        }
        return new RequirementDtos.TrialResult(items, warnings);
    }

    /** Verifies the mapping against the tools as they are now, saves it, and switches the company over to it. */
    public RequirementDtos.AdminSource confirm(RequirementDtos.Trial body, String admin) {
        String connectorId = blank(body == null ? null : body.connectorId());
        ToolMapping mapping = ToolMapping.read(body == null ? null : body.mappingJson());
        mapping.checkRequired();
        McpServerSpec spec = readSpec(connectorId, admin);
        Tools tools;
        try {
            tools = tools(spec);
        } catch (IOException e) {
            throw new MappingException("来源暂时连不上：" + why(e));
        }
        fitted(mapping, tools);
        ToolMapping confirmed = new ToolMapping(RequirementMappingAdvisor.toolsHash(tools.usable()), mapping.ops(),
                mapping.statusMap(), mapping.statusBack(), mapping.priorityMap());
        Instant now = Instant.now();
        configs.save(new RequirementSourceConfig(RequirementSourceConfig.MCP, connectorId, confirmed.write(),
                RequirementSourceConfig.State.ACTIVE, admin, now, now));
        log.info("requirement source confirmed: connector={} by={}", connectorId, admin);
        return view();
    }

    // --- helpers ---

    private record Tools(List<JsonNode> all, List<JsonNode> usable, Map<String, JsonNode> schemas) {
    }

    private Tools tools(McpServerSpec spec) throws IOException {
        if (spec.url() != null) {
            egress.check(spec.url());
        }
        List<JsonNode> listed = mcp.listTools(spec, McpRequirementSource.TIMEOUT);
        List<JsonNode> usable = new ArrayList<>();
        Map<String, JsonNode> schemas = new HashMap<>();
        for (JsonNode tool : listed) {
            if (!RequirementMappingAdvisor.destructive(tool)) {
                usable.add(tool);
                schemas.put(tool.path("name").asText(), tool.path("inputSchema"));
            }
        }
        return new Tools(List.copyOf(listed), usable, schemas);
    }

    /** Every tool the mapping calls must exist now, and none of them may be one that deletes. */
    private void fitted(ToolMapping mapping, Tools tools) {
        Set<String> names = new LinkedHashSet<>();
        tools.usable().forEach(t -> names.add(t.path("name").asText()));
        for (Map.Entry<String, ToolMapping.MappingOp> e : mapping.ops().entrySet()) {
            String tool = e.getValue().tool();
            if (tool == null || tool.isBlank()) {
                continue;
            }
            if (!names.contains(tool)) {
                throw new MappingException("对照表要用的工具 " + tool + " 不在对方的工具清单里");
            }
        }
    }

    private McpServerSpec readSpec(String connectorId, String admin) {
        if (blank(connectorId) == null) {
            throw new MappingException("先选一个连接器");
        }
        return connectors.specForRead(connectorId, admin).orElseThrow(() ->
                new com.superagent.core.error.ForbiddenException("请先给 " + connectorName(connectorId) + " 配置凭据，再试"));
    }

    private String connectorName(String connectorId) {
        return connectors.connectorName(connectorId).orElse("这个连接器");
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String why(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
