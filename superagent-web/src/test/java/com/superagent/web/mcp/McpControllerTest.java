package com.superagent.web.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.runtime.mcp.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class McpControllerTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void taskAndBackgroundToolsKeepTheirOriginalDefinitions() throws Exception {
        for (var kind : List.of(McpGrants.Kind.TASK, McpGrants.Kind.SUPER)) {
            var grants = mock(McpGrants.class);
            var grant = new McpGrants.Grant("task-token", kind, "alice", "task", null, null, null, null);
            when(grants.find("task-token")).thenReturn(java.util.Optional.of(grant));
            when(grants.companyOf(grant)).thenReturn("company-a");
            var provider = mock(McpToolProvider.class);
            when(provider.kinds()).thenReturn(Set.of(kind));
            when(provider.offeredTo(grant)).thenReturn(true);
            var tool = McpTools.tool("file_write", "Write a task output", McpTools.props());
            when(provider.tools()).thenReturn(List.of(tool));
            var controller = new McpController(grants, List.of(provider));
            controller.setCompactChat(true);
            var response = controller.rpc(json.readTree("{\"id\":1,\"method\":\"tools/list\"}"), "Bearer task-token").getBody();
            assertThat(response.path("result").path("tools").get(0)).isEqualTo(tool);
        }
    }

    @Test
    void bearerGrantControlsTenantAndDescribeCannotExposeAnUnlistedOperation() throws Exception {
        var grants = mock(McpGrants.class);
        var a = new McpGrants.Grant("a", McpGrants.Kind.CHAT, "alice", null, "agent-a", "sa", "ma", null, Set.of("read"));
        var b = new McpGrants.Grant("b", McpGrants.Kind.CHAT, "bob", null, "agent-b", "sb", "mb", null, Set.of("read"));
        when(grants.find("a")).thenReturn(java.util.Optional.of(a));
        when(grants.find("b")).thenReturn(java.util.Optional.of(b));
        when(grants.companyOf(a)).thenReturn("company-a");
        when(grants.companyOf(b)).thenReturn("company-b");
        var provider = mock(McpToolProvider.class);
        when(provider.kinds()).thenReturn(Set.of(McpGrants.Kind.CHAT));
        when(provider.offeredTo(any())).thenReturn(true);
        when(provider.handles("read")).thenReturn(true);
        when(provider.tools()).thenReturn(List.of(McpTools.tool("read", "read", McpTools.props())));
        when(provider.call(any(), eq("read"), any())).thenAnswer(i -> new McpToolResult(com.superagent.core.tenant.TenantContext.require(), false));
        var controller = new McpController(grants, List.of(provider));
        controller.setCompactChat(true);
        var request = json.readTree("{\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"internal\",\"arguments\":{\"op\":\"read\",\"args\":{\"company_id\":\"company-b\"}}}}");
        assertThat(controller.rpc(request, "Bearer a").getBody().toString()).contains("company-a");
        assertThat(controller.rpc(request, "Bearer b").getBody().toString()).contains("company-b");
        var describe = json.readTree("{\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"internal\",\"arguments\":{\"op\":\"describe\",\"args\":{\"name\":\"delete\"}}}}");
        assertThat(controller.rpc(describe, "Bearer a").getBody().path("result").path("isError").asBoolean()).isTrue();
        assertThat(controller.rpc(request, null).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void compactEntryKeepsGrantScopeAndReturnsOriginalServiceResults() throws Exception {
        McpGrants grants = mock(McpGrants.class);
        var grant = new McpGrants.Grant("token", McpGrants.Kind.CHAT, "alice", null, "agent", "session", "message", null, Set.of("task_get"));
        when(grants.find("token")).thenReturn(java.util.Optional.of(grant));
        when(grants.companyOf(grant)).thenReturn("company-a");
        McpToolProvider provider = mock(McpToolProvider.class);
        when(provider.kinds()).thenReturn(Set.of(McpGrants.Kind.CHAT));
        when(provider.offeredTo(grant)).thenReturn(true);
        when(provider.tools()).thenReturn(List.of(McpTools.tool("task_get", "查看任务", McpTools.props()), McpTools.tool("task_delete", "删除任务", McpTools.props())));
        when(provider.handles("task_get")).thenReturn(true);
        when(provider.call(eq(grant), eq("task_get"), any())).thenAnswer(invocation -> {
            assertThat(com.superagent.core.tenant.TenantContext.require()).isEqualTo("company-a");
            return new McpToolResult("current state", false);
        });
        var controller = new McpController(grants, List.of(provider));
        controller.setCompactChat(true);
        var listed = controller.rpc(json.readTree("{\"id\":1,\"method\":\"tools/list\"}"), "Bearer token").getBody();
        assertThat(listed.path("result").path("tools").size()).isEqualTo(1);
        assertThat(listed.toString()).contains("internal", "task_get").doesNotContain("task_delete");
        var allowed = controller.rpc(json.readTree("{\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"internal\",\"arguments\":{\"op\":\"task_get\",\"args\":{}}}}"), "Bearer token").getBody();
        assertThat(allowed.toString()).contains("current state");
        var denied = controller.rpc(json.readTree("{\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"internal\",\"arguments\":{\"op\":\"task_delete\",\"args\":{}}}}"), "Bearer token").getBody();
        assertThat(denied.path("result").path("isError").asBoolean()).isTrue();
        verify(provider, never()).call(any(), eq("task_delete"), any());
    }
}
