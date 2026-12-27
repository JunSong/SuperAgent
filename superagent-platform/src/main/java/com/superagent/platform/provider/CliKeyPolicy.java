package com.superagent.platform.provider;

import com.superagent.core.chat.RunCredential;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.provider.ProviderCatalog;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Whether a CLI process may be given the company's API Key directly. A CLI whose protocol the model gateway proxies
 * gets a short-lived run token instead — the Key stays on the control plane. Any other CLI would carry the Key in its
 * own environment, where the gateway's limits and metering don't reach it, so it is refused.
 */
@Component
public class CliKeyPolicy {

    /** Throws when {@code credential} would hand the company Key to a CLI the gateway doesn't proxy. */
    public void check(String cli, RunCredential credential) {
        if (credential == null || credential.apiKey() == null || credential.apiKey().isBlank()) {
            return;
        }
        if (gatewayProxied(cli)) {
            return;
        }
        throw new ForbiddenException("这个 CLI（" + cli + "）的模型请求不经过模型网关，运行它会把公司 API Key 直接放进进程。"
                + "请换用走网关的模型。");
    }

    /** Whether the gateway proxies this CLI's protocol: its runs get a run token, never the Key. */
    public static boolean gatewayProxied(String cli) {
        return cli != null && ProviderCatalog.find(cli.strip().toLowerCase(Locale.ROOT))
                .map(e -> e.access().protocol())
                .filter(ProviderCatalog.GATEWAY_PROTOCOLS::contains)
                .isPresent();
    }
}
