package com.superagent.agent.log;

import com.superagent.api.agent.AgentLogDto;
import com.superagent.core.agent.AgentLogEntry;
import com.superagent.core.agent.AgentLogStore;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AgentLogServiceTest {

    private static final class Kept implements AgentLogStore {
        final List<AgentLogEntry> rows = new ArrayList<>();
        @Override public void append(AgentLogEntry e) { rows.add(e); }
        @Override public List<AgentLogEntry> list(String agentId, String category, int limit) {
            return rows.stream().filter(e -> e.agentId().equals(agentId)
                    && (category == null || category.equals(e.category()))).toList();
        }
        @Override public void prune(Instant before, int keepPerAgent) { }
        @Override public void deleteAgent(String agentId) { }
    }

    @Test
    void anActionIsKeptUnderTheSuperAgentAndReadBackByCategory() {
        Kept store = new Kept();
        AgentLogService logs = new AgentLogService(null, store, 30, 5000);

        logs.action("sa-1", "ada", "记了待办「回复老板」", "待办 t1；依据 [3f2a]");
        logs.action("sa-1", "ada", "提了计划 #ab12，等人确认", "上线登录改版\n2 名成员，3 个任务");
        logs.action(null, "ada", "no agent", null); // a round with no agent has nowhere to keep it

        assertThat(store.rows).hasSize(2);
        assertThat(store.rows).allSatisfy(e -> {
            assertThat(e.category()).isEqualTo(AgentLogService.ACTION);
            assertThat(e.level()).isEqualTo("info");
            assertThat(e.agentId()).isEqualTo("sa-1");
            assertThat(e.owner()).isEqualTo("ada");
        });
        assertThat(logs.list("sa-1", AgentLogService.ACTION, 10)).extracting(AgentLogDto::summary)
                .containsExactly("记了待办「回复老板」", "提了计划 #ab12，等人确认");
    }
}
