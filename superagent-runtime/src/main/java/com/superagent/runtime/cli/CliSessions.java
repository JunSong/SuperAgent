package com.superagent.runtime.cli;

import com.superagent.core.chat.CliSessionStore;
import com.superagent.core.tenant.TenantContext;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where the runners keep a CLI's own session id (v0.4 §6: the control plane says which to resume, the workspace holds
 * none): the database once the server is up ({@link #use}); until then, and in tests, this process's memory. A run
 * for no company (the platform's own) has nothing to resume.
 */
public final class CliSessions {

    private static final CliSessionStore MEMORY = new CliSessionStore() {
        private final Map<String, String> ids = new ConcurrentHashMap<>();

        @Override
        public Optional<String> find(String sessionId, String cli) {
            return Optional.ofNullable(ids.get(TenantContext.require() + "/" + sessionId + "/" + cli));
        }

        @Override
        public void save(String sessionId, String cli, String cliSessionId) {
            ids.put(TenantContext.require() + "/" + sessionId + "/" + cli, cliSessionId);
        }
    };
    private static volatile CliSessionStore store = MEMORY;

    private CliSessions() {
    }

    public static void use(CliSessionStore kept) {
        store = kept == null ? MEMORY : kept;
    }

    static Optional<String> find(String sessionId, String cli) {
        return TenantContext.current().isEmpty() ? Optional.empty() : store.find(sessionId, cli);
    }

    static void save(String sessionId, String cli, String cliSessionId) {
        if (TenantContext.current().isPresent() && cliSessionId != null && !cliSessionId.isBlank()) {
            store.save(sessionId, cli, cliSessionId);
        }
    }

    /** Installs the database's store once there is one. */
    @org.springframework.stereotype.Component
    static class Installer {
        Installer(org.springframework.beans.factory.ObjectProvider<CliSessionStore> kept) {
            use(kept.getIfAvailable());
        }
    }
}
