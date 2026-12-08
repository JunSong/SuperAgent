package com.superagent.worker.hub;

import com.superagent.core.error.ForbiddenException;
import com.superagent.core.gateway.WorkerGateway;
import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;
import com.superagent.worker.protocol.Message;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 12-06: what a Worker's gateway is answered; an employee's own computer never gets a company key. */
class GatewayAsksTest {

    private final WorkerGateway gateway = mock(WorkerGateway.class);
    private final WorkerStore workers = mock(WorkerStore.class);
    private final GatewayAsks asks = new GatewayAsks(gateway, workers);

    @Test
    void theKeyGoesToAPlatformWorkerAndEachRefusalSaysWhy() {
        when(workers.find("w1")).thenReturn(Optional.of(worker("w1", Worker.Kind.SHARED)));
        when(workers.find("pc")).thenReturn(Optional.of(worker("pc", Worker.Kind.PERSONAL)));
        when(gateway.key("w1", "t1", null, null)).thenReturn(Optional.of(
                new WorkerGateway.Key("k1", "claude", "anthropic", "opus", "https://api.anthropic.com", "sk-1", false)));
        when(gateway.key("w1", "t1", "k1", "HTTP 429")).thenReturn(Optional.empty());
        when(gateway.key("w1", "gone", null, null)).thenThrow(new WorkerGateway.BadToken("运行令牌已结束"));
        when(gateway.key("w1", "nokey", null, null)).thenThrow(new ForbiddenException("本公司还没有配置 claude 的 API Key"));

        Message.GatewayKey given = (Message.GatewayKey) asks.answer("w1", new Message.GatewayKeyAsk("a1", "t1", null, null));
        assertThat(given).extracting(Message.GatewayKey::id, Message.GatewayKey::key, Message.GatewayKey::apiKey)
                .containsExactly("a1", "k1", "sk-1");
        assertThat(code(asks.answer("w1", new Message.GatewayKeyAsk("a2", "t1", "k1", "HTTP 429"))))
                .isEqualTo(Message.ErrorCode.not_found);
        assertThat(code(asks.answer("w1", new Message.GatewayKeyAsk("a3", "gone", null, null))))
                .isEqualTo(Message.ErrorCode.revoked);
        assertThat(code(asks.answer("w1", new Message.GatewayKeyAsk("a4", "nokey", null, null))))
                .isEqualTo(Message.ErrorCode.invalid);
        assertThat(code(asks.answer("pc", new Message.GatewayKeyAsk("a5", "t1", null, null))))
                .isEqualTo(Message.ErrorCode.invalid);
        verify(gateway, never()).key(eq("pc"), any(), any(), any()); // not even asked: no company key goes there
    }

    private static Message.ErrorCode code(Message m) {
        return ((Message.GatewayKey) m).error().code();
    }

    private static Worker worker(String id, Worker.Kind kind) {
        return new Worker(id, kind, id, "bwrap", 4, Worker.State.ONLINE, "1", "{}", Instant.now(), Instant.now(),
                kind == Worker.Kind.PERSONAL ? "acme" : null, kind == Worker.Kind.PERSONAL ? "alice" : null);
    }
}
