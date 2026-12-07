package com.superagent.worker.gateway;

import com.superagent.core.provider.ProviderCatalog;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** The control plane's side of a Worker's gateway, for tests: run tokens per CLI and model, the company's keys per CLI. */
final class FakeKeys implements Keys {

    record Lease(String token, String gatewayBaseUrl) {
    }

    private record Grant(String cli, String model) {
    }

    private final Map<String, Grant> grants = new ConcurrentHashMap<>();
    private final Set<String> revoked = ConcurrentHashMap.newKeySet();
    private final Map<String, List<Key>> pools = new ConcurrentHashMap<>();
    final List<String> used = new CopyOnWriteArrayList<>();
    final List<String> failures = new CopyOnWriteArrayList<>();

    /** The company's keys for {@code cli}, in the order they're tried: id, vendor address, secret. */
    void pool(String cli, String... idBaseSecret) {
        List<Key> keys = new ArrayList<>();
        for (int i = 0; i + 2 < idBaseSecret.length; i += 3) {
            keys.add(new Key(idBaseSecret[i], cli, protocol(cli), null, idBaseSecret[i + 1], idBaseSecret[i + 2], false));
        }
        pools.put(cli, keys);
    }

    Lease issue(String cli, String model, String gatewayBase) {
        String token = UUID.randomUUID().toString().replace("-", "");
        grants.put(token, new Grant(cli, model));
        return new Lease(token, gatewayBase + "/model/" + protocol(cli));
    }

    void revoke(String token) {
        revoked.add(token);
    }

    static String protocol(String cli) {
        return ProviderCatalog.find(cli).map(e -> e.access().protocol())
                .filter(p -> p != null && !p.isBlank() && !"other".equals(p)).orElse(UpstreamProxy.PROTOCOL_OPENAI);
    }

    @Override
    public Optional<Key> key(String token, Key failed, String reason) {
        Grant g = grants.get(token);
        if (g == null || revoked.contains(token)) {
            throw new Refused(401, "invalid or revoked run token");
        }
        List<Key> pool = pools.getOrDefault(g.cli(), List.of());
        int next = 0;
        if (failed != null) {
            failures.add(failed.id() + " " + reason);
            next = pool.stream().map(Key::id).toList().indexOf(failed.id()) + 1;
        }
        if (next >= pool.size()) {
            return Optional.empty();
        }
        Key k = pool.get(next);
        return Optional.of(new Key(k.id(), k.cli(), k.protocol(), g.model(), k.baseUrl(), k.apiKey(), k.bearer()));
    }

    @Override
    public void used(String token, String model, long input, long output) {
        used.add(model + " " + input + "/" + output);
    }
}
