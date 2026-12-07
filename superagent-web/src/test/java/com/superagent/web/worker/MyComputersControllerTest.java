package com.superagent.web.worker;

import com.superagent.api.provider.ProviderDto;
import com.superagent.platform.provider.ProviderService;
import com.superagent.platform.settings.SettingsService;
import com.superagent.web.GlobalExceptionHandler;
import com.superagent.worker.hub.PersonalWorkerSettings;
import com.superagent.worker.hub.WorkerProgram;
import com.superagent.worker.hub.WorkerRegistry;
import com.superagent.worker.hub.WorkerService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** v0.4 §7: an employee connects their own computer from the page: the program to download, and what it lacks. */
class MyComputersControllerTest {

    @TempDir
    Path dir;

    @Test
    void theWorkerProgramIsThereToDownloadAndThePageListsTheProgramsRunsNeed() throws Exception {
        Path jar = Files.writeString(dir.resolve("superagent-worker.jar"), "the worker");
        PersonalWorkerSettings personal = mock(PersonalWorkerSettings.class);
        ProviderService providers = mock(ProviderService.class);
        when(providers.list()).thenReturn(List.of(provider("claude"), provider("glm"), provider("codex")));
        SettingsService settings = mock(SettingsService.class);
        when(settings.publicUrl()).thenReturn("https://agents.example.com");
        MockMvc mvc = mvc(personal, new WorkerProgram(jar.toString()), providers, settings);
        var bob = new UsernamePasswordAuthenticationToken("bob", null, List.of());

        mvc.perform(get("/api/v1/my-computers/worker.jar").principal(bob)).andExpect(status().isForbidden());

        when(personal.allowed()).thenReturn(true);
        mvc.perform(get("/api/v1/my-computers/worker.jar").principal(bob))
                .andExpect(status().isOk()).andExpect(content().string("the worker"));
        // GLM runs on Claude Code: one line for it; git last, for coding
        mvc.perform(get("/api/v1/my-computers").principal(bob))
                .andExpect(jsonPath("$.data.downloadable").value(true))
                .andExpect(jsonPath("$.data.controlUrl").value("https://agents.example.com"))
                .andExpect(jsonPath("$.data.clis[*].cli").value(org.hamcrest.Matchers.contains("claude", "codex", "git")))
                .andExpect(jsonPath("$.data.clis[0].install").value(org.hamcrest.Matchers.startsWith("npm install -g @anthropic-ai/claude-code")));

        MockMvc none = mvc(personal, new WorkerProgram(""), providers, settings);
        none.perform(get("/api/v1/my-computers/worker.jar").principal(bob)).andExpect(status().isNotFound());
        none.perform(get("/api/v1/my-computers").principal(bob)).andExpect(jsonPath("$.data.downloadable").value(false));
    }

    private static MockMvc mvc(PersonalWorkerSettings personal, WorkerProgram program, ProviderService providers,
                               SettingsService settings) {
        WorkerService workers = mock(WorkerService.class);
        WorkerRegistry registry = mock(WorkerRegistry.class);
        return MockMvcBuilders.standaloneSetup(new MyComputersController(workers, registry, personal,
                        new WorkerController(workers, registry, null), program, providers, settings))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private static ProviderDto provider(String key) {
        return new ProviderDto(key, key, key, null, true, true, true, false, true, true, null, null, List.of(), null, null,
                null, null, null, null, 0, false);
    }
}
