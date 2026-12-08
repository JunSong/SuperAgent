package com.superagent.worker.hub;

import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.RunCredential;
import com.superagent.core.worker.Worker;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PersonalRunsTest {

    private final InMemoryWorkerStore workers = new InMemoryWorkerStore();
    private final PersonalRuns runs = new PersonalRuns(workers);

    private void add(String id, Worker.Kind kind, String owner) {
        workers.create(new Worker(id, kind, id, "none", 2, Worker.State.ONLINE, "dev", "{}", Instant.now(),
                Instant.now(), owner == null ? null : "acme", owner), "h-" + id);
    }

    private static AgentRunRequest on(String workspace) {
        return new AgentRunRequest("s", null, workspace, "hi", "claude-opus-company", List.of("Read"), true, "{}", "sys",
                List.of(), null, new RunCredential("k1", "https://gateway.example", "company-key", true), "low");
    }

    @Test
    void onSomeonesOwnComputerTheRunTakesNoneOfTheCompanysKeysOrModels() {
        add("wc", Worker.Kind.PERSONAL, "ada");
        AgentRunRequest theirs = runs.onTheirAccount(on("worker:wc:/home/ada/work"));

        assertThat(runs.ownerOf("worker:wc:/home/ada/work")).contains("ada");
        assertThat(theirs.credential()).isNull();
        assertThat(theirs.localAccount()).isTrue(); // not "no key configured": their login is the key
        assertThat(theirs.model()).isNull(); // the CLI's own default, on their sign-in
        assertThat(theirs.prompt()).isEqualTo("hi");
        assertThat(theirs.allowedTools()).containsExactly("Read");
        assertThat(theirs.effort()).isEqualTo("low");
        assertThat(runs.note("ada")).contains("ada 的电脑上执行").contains("算公司的");
        PersonalWorkerSettings employeesOwn = org.mockito.Mockito.mock(PersonalWorkerSettings.class);
        runs.setSettings(employeesOwn); // the company says those accounts are the employees' own
        assertThat(runs.note("ada")).contains("不计入公司额度");

        // A CLI that reads the platform's tools only from its own config would need the company's key there: refused.
        com.superagent.core.chat.AgentRunner kimi = org.mockito.Mockito.mock(com.superagent.core.chat.AgentRunner.class);
        org.mockito.Mockito.when(kimi.type()).thenReturn(com.superagent.core.chat.AgentType.KIMI);
        assertThat(PersonalRuns.refusal(kimi)).contains("kimi").contains("还不能在员工自己的电脑上");
        org.mockito.Mockito.when(kimi.runsOnOwnSignIn()).thenReturn(true);
        assertThat(PersonalRuns.refusal(kimi)).isNull();
    }

    @Test
    void elsewhereTheRunIsLeftAsItIs() {
        add("shared", Worker.Kind.SHARED, null);
        for (String workspace : new String[] {"/srv/ws/a", "worker:shared:/ws/a", "worker:gone:/ws/a", null}) {
            AgentRunRequest request = on(workspace);
            assertThat(runs.ownerOf(workspace)).isEmpty();
            assertThat(runs.onTheirAccount(request)).isSameAs(request);
        }
    }
}
