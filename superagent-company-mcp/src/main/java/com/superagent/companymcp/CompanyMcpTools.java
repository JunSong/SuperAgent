package com.superagent.companymcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolProvider;
import com.superagent.runtime.mcp.McpToolResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * The company's built-in MCP as one tool source on the platform's MCP endpoint (docs/superagent-company-mcp.html):
 * each run is offered the enabled tools its initiator is allowed to invoke, and every call is decided again.
 */
@Component
public class CompanyMcpTools implements McpToolProvider {

    private final CompanyMcpInvoker invoker;

    public CompanyMcpTools(CompanyMcpInvoker invoker) {
        this.invoker = invoker;
    }

    @Override
    public Set<McpGrants.Kind> kinds() {
        return Set.of(McpGrants.Kind.CHAT, McpGrants.Kind.TASK, McpGrants.Kind.SUPER);
    }

    @Override
    public List<ObjectNode> tools() {
        return invoker.allTools(); // the admin capability view; a run gets its own set in tools(grant)
    }

    @Override
    public List<ObjectNode> tools(McpGrants.Grant grant) {
        return invoker.toolsFor(grant);
    }

    @Override
    public boolean offeredTo(McpGrants.Grant grant) {
        return !invoker.toolsFor(grant).isEmpty();
    }

    @Override
    public boolean handles(String name) {
        return invoker.hasTool(name);
    }

    @Override
    public McpToolResult call(McpGrants.Grant grant, String name, JsonNode args) {
        return invoker.call(grant, name, args);
    }
}
