package com.superagent.worker.egress;

import com.superagent.core.provider.ProviderCatalog;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Where a run may go through the egress proxy. Anywhere, until this Worker's operator lists hosts
 * ({@code SUPERAGENT_EGRESS_ALLOW}: hosts, {@code *.domain} for a domain and its subdomains): then only those, plus what
 * every run needs — the model vendors (their sign-in too), the package registries, GitHub, the control plane. Open by
 * default because a run's work reaches hosts no one listed in advance (the company's git server, its intranet, a
 * connector's API), and a closed list that breaks them is worse than one the operator chose to close.
 */
public final class EgressPolicy {

    private static final List<String> DEFAULTS = List.of(
            "*.anthropic.com", "claude.ai", "*.claude.ai", "*.claude.com",
            "*.openai.com", "chatgpt.com", "*.chatgpt.com",
            "*.deepseek.com", "*.bigmodel.cn", "*.z.ai", "*.moonshot.cn", "*.kimi.com", "*.x.ai",
            "registry.npmjs.org", "registry.npmmirror.com", "pypi.org", "files.pythonhosted.org",
            "repo.maven.apache.org", "repo1.maven.org", "maven.aliyun.com",
            "github.com", "*.github.com", "*.githubusercontent.com");

    private final Set<String> allowed;

    private EgressPolicy(Set<String> allowed) {
        this.allowed = Set.copyOf(allowed);
    }

    /**
     * {@code extra} (comma or space separated) with the defaults, the vendors' own API hosts and the control plane's
     * host; no {@code extra}: anywhere.
     */
    public static EgressPolicy of(String extra, String controlUrl) {
        if (extra == null || extra.isBlank()) {
            return new EgressPolicy(Set.of("*"));
        }
        Set<String> all = new LinkedHashSet<>(DEFAULTS);
        ProviderCatalog.all().stream().map(ProviderCatalog.Entry::access).filter(a -> a != null && a.defaultBaseUrl() != null)
                .map(a -> host(a.defaultBaseUrl())).filter(h -> h != null).forEach(all::add);
        String control = controlUrl == null ? null : host(controlUrl);
        if (control != null) {
            all.add(control);
        }
        if (extra != null) {
            for (String e : extra.split("[,\\s]+")) {
                if (!e.isBlank()) {
                    all.add(e.strip().toLowerCase(Locale.ROOT));
                }
            }
        }
        return new EgressPolicy(all);
    }

    /** Whether it lets runs anywhere (only recording where they go). */
    public boolean open() {
        return allowed.contains("*");
    }

    public boolean allows(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String h = host.strip().toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        for (String p : allowed) {
            if (p.equals("*") || p.equals(h) || p.startsWith("*.") && (h.equals(p.substring(2)) || h.endsWith(p.substring(1)))) {
                return true;
            }
        }
        return false;
    }

    List<String> allowed() {
        return new ArrayList<>(allowed);
    }

    private static String host(String url) {
        try {
            String h = URI.create(url.strip()).getHost();
            return h == null ? null : h.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
