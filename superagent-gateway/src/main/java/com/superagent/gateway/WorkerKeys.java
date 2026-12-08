package com.superagent.gateway;

import com.superagent.core.chat.RunCredential;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.gateway.WorkerGateway;
import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.StagedFile;
import com.superagent.core.provider.ProviderCatalog;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.provider.CredentialService;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Optional;

/**
 * The company's key for each model call a Worker's gateway takes (12-06: the gateway is in the Worker). Given only to the
 * Worker the call's run was sent to, for that one call; the next key of the company's pool when one failed.
 */
@Component
public class WorkerKeys implements WorkerGateway {

    private final ModelRunGrants grants;
    private final CredentialService credentials;
    private final GatewayShadowUsage usage;
    private final Clock clock;

    public WorkerKeys(ModelRunGrants grants, CredentialService credentials, GatewayShadowUsage usage, Clock clock) {
        this.grants = grants;
        this.credentials = credentials;
        this.usage = usage;
        this.clock = clock;
    }

    @Override
    public void sentTo(String worker, LaunchSpec spec) {
        String company = spec.company() != null ? spec.company() : TenantContext.current().orElse(null);
        if (worker == null || company == null) {
            return;
        }
        for (String token : grants.unsent(company)) {
            if (carries(spec, token)) {
                grants.bind(token, worker);
            }
        }
    }

    /** Whether the run is given {@code token}: in its argv, env or a staged file (Kimi's key is in its config file). */
    static boolean carries(LaunchSpec spec, String token) {
        return spec.argv().stream().anyMatch(a -> a.contains(token))
                || spec.env().values().stream().anyMatch(v -> v != null && v.contains(token))
                || spec.files().stream().anyMatch(f -> contains(f, token));
    }

    private static boolean contains(StagedFile f, String token) {
        return new String(f.content(), StandardCharsets.UTF_8).contains(token);
    }

    @Override
    public Optional<Key> key(String worker, String token, String failed, String reason) {
        ModelRunGrant grant = grantOn(worker, token);
        if (!grant.usable(clock.instant())) {
            throw new BadToken("运行令牌已结束");
        }
        return TenantContext.call(grant.companyId(), () -> {
            CredentialService.Choice choice;
            if (failed == null) {
                choice = credentials.current(grant.cli());
            } else {
                Optional<CredentialService.Choice> next = credentials.failover(grant.cli(),
                        new CredentialService.Choice(new RunCredential(failed, null, null, false)), reason);
                if (next.isEmpty()) {
                    return Optional.<Key>empty();
                }
                choice = next.get();
            }
            RunCredential c = choice.credential();
            if (c == null || c.apiKey() == null || c.apiKey().isBlank()) {
                throw new ForbiddenException("本公司还没有配置 " + grant.cli() + " 的 API Key");
            }
            return Optional.of(new Key(choice.id(), grant.cli(), ModelRunGrants.protocolFor(grant.cli()), grant.model(),
                    upstream(grant.cli(), c.baseUrl()), c.apiKey(), c.bearer()));
        });
    }

    @Override
    public void used(String worker, String token, String model, long input, long output) {
        ModelRunGrant grant = grantOn(worker, token); // a call may finish just after its run ended: kept all the same
        TenantContext.run(grant.companyId(), () -> usage.record(grant, input, output, model));
    }

    private ModelRunGrant grantOn(String worker, String token) {
        ModelRunGrant grant = grants.find(token).orElseThrow(() -> new BadToken("没有这个运行令牌"));
        if (!grants.boundTo(token).filter(worker::equals).isPresent()) {
            throw new BadToken("这个运行令牌不是派到这台 Worker 的");
        }
        return grant;
    }

    /** The key's own address, else the vendor's default one. */
    static String upstream(String cli, String credentialBaseUrl) {
        String base = credentialBaseUrl != null && !credentialBaseUrl.isBlank() ? credentialBaseUrl
                : ProviderCatalog.find(cli).map(e -> e.access().defaultBaseUrl())
                .orElseThrow(() -> new IllegalStateException("no default base URL for " + cli));
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }
}
