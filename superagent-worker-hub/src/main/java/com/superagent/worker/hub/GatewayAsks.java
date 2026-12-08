package com.superagent.worker.hub;

import com.superagent.core.error.ForbiddenException;
import com.superagent.core.gateway.WorkerGateway;
import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.remote.WorkerLink;

import java.util.Optional;

/**
 * A Worker's model gateway asking for each call's key and telling what it used (12-06: the gateway is in the Worker).
 * An employee's own computer gets no company key at all: its runs use its own sign-ins (v0.4 §7).
 */
final class GatewayAsks implements WorkerLink.Asks {

    private final WorkerGateway gateway;
    private final WorkerStore workers;

    GatewayAsks(WorkerGateway gateway, WorkerStore workers) {
        this.gateway = gateway;
        this.workers = workers;
    }

    @Override
    public Message answer(String worker, Message ask) {
        return switch (ask) {
            case Message.GatewayKeyAsk a -> key(worker, a);
            case Message.GatewayUsed u -> {
                gateway.used(worker, u.token(), u.model(), u.input(), u.output());
                yield null;
            }
            default -> null;
        };
    }

    private Message key(String worker, Message.GatewayKeyAsk a) {
        try {
            if (workers != null && workers.find(worker).filter(Worker::personal).isPresent()) {
                return refused(a, Message.ErrorCode.invalid, "员工自己的电脑不用公司的 Key");
            }
            Optional<WorkerGateway.Key> k = gateway.key(worker, a.token(), a.failed(), a.reason());
            if (k.isEmpty()) {
                return refused(a, Message.ErrorCode.not_found, "没有别的 Key 可以换了");
            }
            WorkerGateway.Key key = k.get();
            return new Message.GatewayKey(a.id(), null, key.id(), key.cli(), key.protocol(), key.model(), key.baseUrl(),
                    key.apiKey(), key.bearer());
        } catch (WorkerGateway.BadToken e) {
            return refused(a, Message.ErrorCode.revoked, e.getMessage());
        } catch (ForbiddenException e) {
            return refused(a, Message.ErrorCode.invalid, e.getMessage());
        }
    }

    private static Message refused(Message.GatewayKeyAsk a, Message.ErrorCode code, String message) {
        return new Message.GatewayKey(a.id(), new Message.ErrorBody(code, message, false), null, null, null, null, null,
                null, null);
    }
}
