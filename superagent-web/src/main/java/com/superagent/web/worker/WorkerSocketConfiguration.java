package com.superagent.web.worker;

import com.superagent.api.ApiPaths;
import com.superagent.worker.hub.WorkerConnection;
import com.superagent.worker.hub.WorkerRegistry;
import com.superagent.worker.hub.WorkerService;
import com.superagent.worker.protocol.Channel;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

import java.io.IOException;
import java.util.Map;

/**
 * Where Workers connect: a WebSocket a Worker opens with its credential, or the first time with the platform's
 * registration token ({@code Authorization: Bearer}), checked before the upgrade, so an unknown or revoked one gets a 401
 * and no socket. The protocol itself is the hub's; this only carries it.
 */
@Configuration
@EnableWebSocket
public class WorkerSocketConfiguration implements WebSocketConfigurer {

    private static final Logger log = LoggerFactory.getLogger(WorkerSocketConfiguration.class);
    private static final String OWNER = "superagent.worker";
    /** A staged file or a workspace file travels in one message (base64): room for that. */
    private static final int MAX_MESSAGE = 64 * 1024 * 1024;

    private final WorkerService workers;
    private final WorkerRegistry registry;
    private final com.superagent.worker.hub.WorkerUpdates updates;

    /** {@code updates}: absent where Workers aren't kept on this server's program (no offers). */
    public WorkerSocketConfiguration(WorkerService workers, WorkerRegistry registry,
                                     org.springframework.beans.factory.ObjectProvider<com.superagent.worker.hub.WorkerUpdates> updates) {
        this.workers = workers;
        this.registry = registry;
        this.updates = updates.getIfAvailable();
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry handlers) {
        // No origin check needed: a browser can't set the Authorization header on a WebSocket, so only a Worker gets in.
        handlers.addHandler(new Handler(), ApiPaths.WORKER_CONNECT).addInterceptors(new TokenCheck()).setAllowedOrigins("*");
    }

    @Bean
    ServletServerContainerFactoryBean workerSocketLimits() {
        ServletServerContainerFactoryBean c = new ServletServerContainerFactoryBean();
        c.setMaxTextMessageBufferSize(MAX_MESSAGE);
        return c;
    }

    private final class TokenCheck implements HandshakeInterceptor {
        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
                                       Map<String, Object> attributes) {
            String auth = request.getHeaders().getFirst("Authorization");
            var caller = auth != null && auth.startsWith("Bearer ") ? workers.authenticate(auth.substring(7).strip())
                    : java.util.Optional.<WorkerService.Caller>empty();
            if (caller.isEmpty()) {
                response.setStatusCode(HttpStatus.UNAUTHORIZED);
                return false;
            }
            attributes.put(OWNER, caller.get());
            return true;
        }

        @Override
        public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
                                   Exception exception) {
        }
    }

    private final class Handler extends TextWebSocketHandler {
        private static final String CONNECTION = "superagent.worker.connection";

        @Override
        public void afterConnectionEstablished(WebSocketSession raw) {
            raw.setTextMessageSizeLimit(MAX_MESSAGE);
            WebSocketSession session = new ConcurrentWebSocketSessionDecorator(raw, 60_000, MAX_MESSAGE);
            WorkerConnection connection = new WorkerConnection((WorkerService.Caller) raw.getAttributes().get(OWNER), workers, registry, updates);
            connection.attach(new Channel() {
                @Override
                public void send(Message m) {
                    try {
                        session.sendMessage(new TextMessage(Wire.encode(m)));
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }

                @Override
                public void close() {
                    try {
                        session.close(CloseStatus.NORMAL);
                    } catch (IOException e) {
                        log.debug("closing a Worker's socket: {}", e.getMessage());
                    }
                }
            });
            raw.getAttributes().put(CONNECTION, connection);
        }

        @Override
        protected void handleTextMessage(WebSocketSession session, TextMessage message) {
            Message m = Wire.decode(message.getPayload());
            if (m != null) {
                ((WorkerConnection) session.getAttributes().get(CONNECTION)).receive(m);
            }
        }

        @Override
        public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
            WorkerConnection c = (WorkerConnection) session.getAttributes().get(CONNECTION);
            if (c != null) {
                c.closed();
            }
        }
    }
}
