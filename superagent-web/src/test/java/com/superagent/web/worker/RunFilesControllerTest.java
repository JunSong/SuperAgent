package com.superagent.web.worker;

import com.superagent.core.tenant.TenantContext;
import com.superagent.files.FileMcpTools;
import com.superagent.files.FileService;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.web.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.InputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** v0.4 §3: a run's files go to and from its Worker's file MCP with the run's own token, in the run's company. */
class RunFilesControllerTest {

    @Test
    void onlyTheRunsTokenOpensItsFilesAndTheyGoInItsCompany() throws Exception {
        McpGrants grants = new McpGrants("http://127.0.0.1:1/mcp");
        McpGrants.Grant grant = TenantContext.call("acme", () -> grants.openChat("bob", "dev", "s1", "m1", "/w"));
        FileMcpTools files = mock(FileMcpTools.class);
        AtomicReference<String> pulledIn = new AtomicReference<>();
        when(files.pull(eq(grant), eq("f1"))).thenAnswer(a -> {
            pulledIn.set(TenantContext.require());
            return new FileService.Content(new ByteArrayResource("需求".getBytes()), "需求 文档.md", "text/markdown");
        });
        AtomicReference<String> pushed = new AtomicReference<>();
        when(files.push(eq(grant), eq("封面.png"), any(InputStream.class), eq(null), eq(List.of("封面", "课程")), eq(null)))
                .thenAnswer(a -> {
                    pushed.set(TenantContext.require() + ":" + new String(((InputStream) a.getArgument(2)).readAllBytes()));
                    return "已交付";
                });
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new RunFilesController(grants, files, mock(com.superagent.files.FileUploads.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(get("/worker-api/runs/r1/files/f1")).andExpect(status().isUnauthorized());
        mvc.perform(get("/worker-api/runs/r1/files/f1").header("Authorization", "Bearer not-a-run")).andExpect(status().isUnauthorized());

        mvc.perform(get("/worker-api/runs/r1/files/f1").header("Authorization", "Bearer " + grant.token()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("UTF-8''")))
                .andExpect(content().bytes("需求".getBytes()));
        assertThat(pulledIn.get()).isEqualTo("acme");

        mvc.perform(post("/worker-api/runs/r1/files").param("name", "封面.png").param("tags", "封面,课程")
                        .header("Authorization", "Bearer " + grant.token()).content("PNG"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("已交付"));
        assertThat(pushed.get()).isEqualTo("acme:PNG");

        grants.close(grant);
        mvc.perform(get("/worker-api/runs/r1/files/f1").header("Authorization", "Bearer " + grant.token()))
                .andExpect(status().isUnauthorized());
    }
}
