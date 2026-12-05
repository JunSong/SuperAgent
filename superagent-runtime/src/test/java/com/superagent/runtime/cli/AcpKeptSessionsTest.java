package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventType;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.Cancellation;
import com.superagent.core.chat.RunCredential;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives the kept-session pool against a fake {@code kimi} that speaks ACP on stdio: the first turn starts the CLI,
 * the second answers on the very same process, and a CLI that can't speak ACP leaves the turn to the ordinary run.
 */
class AcpKeptSessionsTest {

    @Test
    void theSecondTurnIsAnsweredByTheVerySameProcess(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("stdin.log");
        Path fake = dir.resolve("kimi");
        Files.writeString(fake, fakeAgentScript(log));
        fake.toFile().setExecutable(true);
        KimiCliAgentRunner runner = new KimiCliAgentRunner(fake.toString(), 20);
        AcpKeptSessions pool = new AcpKeptSessions(new KimiCliAgentRunner.KimiProfile(runner), null, Duration.ofMinutes(1), 4);

        List<AgentEvent> first = new ArrayList<>();
        assertThat(pool.run(request(dir, "s1", null, "hi"), first::add, new Cancellation())).isTrue();
        assertThat(first).extracting(AgentEvent::type).contains(AgentEventType.SYSTEM, AgentEventType.TEXT, AgentEventType.RESULT);
        assertThat(first.stream().filter(e -> e.type() == AgentEventType.RESULT).map(AgentEvent::payload))
                .containsExactly("hello there");

        List<AgentEvent> second = new ArrayList<>();
        assertThat(pool.run(request(dir, "s1", null, "again"), second::add, new Cancellation())).isTrue();
        assertThat(second.stream().filter(e -> e.type() == AgentEventType.RESULT).map(AgentEvent::payload))
                .containsExactly("hello there");

        String stdin = Files.readString(log);
        assertThat(count(stdin, "\"method\":\"initialize\"")).isEqualTo(1); // started once, kept between turns
        assertThat(count(stdin, "\"method\":\"session/prompt\"")).isEqualTo(2);
        assertThat(pool.idleCount()).isEqualTo(1);
        pool.closeAll();
        assertThat(pool.idleCount()).isZero();
    }

    @Test
    void aCliWithoutAcpLeavesTheTurnToTheOrdinaryRun(@TempDir Path dir) throws Exception {
        Path fake = dir.resolve("kimi");
        Files.writeString(fake, "#!/usr/bin/env node\nprocess.exit(1);\n");
        fake.toFile().setExecutable(true);
        KimiCliAgentRunner runner = new KimiCliAgentRunner(fake.toString(), 5);
        AcpKeptSessions pool = new AcpKeptSessions(new KimiCliAgentRunner.KimiProfile(runner), null, Duration.ofMinutes(1), 4);

        assertThat(pool.run(request(dir, "s1", null, "hi"), events -> { }, new Cancellation())).isFalse();
    }

    private static AgentRunRequest request(Path dir, String session, String agentSession, String prompt) {
        return new AgentRunRequest(session, agentSession, dir.toString(), prompt, "kimi-k3", List.of(), false, null, null)
                .withCredential(new RunCredential("c1", "https://api.moonshot.cn/v1", "sk-test", false));
    }

    private static int count(String haystack, String needle) {
        int n = 0, at = 0;
        while ((at = haystack.indexOf(needle, at)) >= 0) {
            n++;
            at += needle.length();
        }
        return n;
    }

    /** A stand-in {@code kimi} speaking ACP on stdio, recording every stdin line. */
    private static String fakeAgentScript(Path log) {
        return """
                #!/usr/bin/env node
                const fs = require('fs');
                const readline = require('readline');
                const logPath = %s;
                const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
                function send(obj) { process.stdout.write(JSON.stringify(obj) + '\\n'); }
                rl.on('line', (line) => {
                  if (!line.trim()) return;
                  fs.appendFileSync(logPath, line + '\\n');
                  let msg; try { msg = JSON.parse(line); } catch { return; }
                  if (msg.method === 'initialize') {
                    send({ jsonrpc: '2.0', id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
                  } else if (msg.method === 'session/new') {
                    send({ jsonrpc: '2.0', id: msg.id, result: { sessionId: 'sess-kimi-1' } });
                  } else if (msg.method === 'session/prompt') {
                    send({ jsonrpc: '2.0', method: 'session/update', params: {
                      update: { sessionUpdate: 'agent_message_chunk',
                        content: { type: 'text', text: 'hello there' } } } });
                    send({ jsonrpc: '2.0', id: msg.id, result: { stopReason: 'end_turn' } });
                  }
                });
                """.formatted("'" + log.toString().replace("\\", "\\\\").replace("'", "\\'") + "'");
    }
}
