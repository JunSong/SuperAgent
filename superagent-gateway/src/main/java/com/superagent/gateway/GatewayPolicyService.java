package com.superagent.gateway;

import com.superagent.core.gateway.GatewayPolicy;
import com.superagent.core.gateway.GatewayReportMode;
import com.superagent.core.gateway.GatewayReportPolicy;
import com.superagent.core.settings.SystemSettingStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Company-scoped gateway policy on {@link SystemSettingStore}. Missing keys fall back to
 * {@link GatewayPolicy#defaults()}, except {@code managed-clis}: when the company has never saved
 * that key, the process env / yaml default is shown.
 */
@Service
public class GatewayPolicyService implements GatewayReportPolicy {

    static final String REPORT_MODE = "gateway.report.mode";
    static final String MANAGED_CLIS = "gateway.managed-clis";

    /**
     * CLIs that may be marked managed in this build. Only those with a real-binary gateway round-trip
     * (and a protocol the gateway can proxy). Codex stays out until WebSocket {@code /responses} is supported;
     * glm / qwen / grok stay out until they have the same verification.
     */
    static final Set<String> MANAGED_ELIGIBLE_CLIS = java.util.Collections.unmodifiableSet(
            new LinkedHashSet<>(List.of("deepseek", "claude", "kimi")));

    private final SystemSettingStore store;
    private final List<String> envManagedClis;

    @Autowired
    public GatewayPolicyService(SystemSettingStore store,
                                @Value("${superagent.gateway.managed-clis:}") String envManagedClis) {
        this.store = store;
        this.envManagedClis = normalizeClis(splitClis(envManagedClis));
    }

    /** Tests without an env default. */
    public GatewayPolicyService(SystemSettingStore store) {
        this(store, "");
    }

    @Override
    public GatewayReportMode reportMode() {
        return get().reportMode();
    }

    public GatewayPolicy get() {
        Map<String, String> all = store.all();
        // A value saved before the allow-list existed may hold CLIs no longer eligible: drop them.
        List<String> managed = all.containsKey(MANAGED_CLIS)
                ? splitClis(all.get(MANAGED_CLIS)).stream().map(c -> c.toLowerCase(Locale.ROOT))
                        .filter(MANAGED_ELIGIBLE_CLIS::contains).distinct().toList()
                : envManagedClis;
        return new GatewayPolicy(modeVal(all.get(REPORT_MODE)), managed);
    }

    /** True when this company has never saved {@link #MANAGED_CLIS} (still using the deploy default). */
    public boolean managedClisInherited() {
        return !store.all().containsKey(MANAGED_CLIS);
    }

    public List<String> eligibleClis() {
        return List.copyOf(MANAGED_ELIGIBLE_CLIS);
    }

    /**
     * Partial update: only non-null fields are written. Both null → return current policy with no store
     * writes (a never-saved company stays inherited). Empty {@code managedClis} persists and turns the
     * gateway off for this company. Validate every provided field before any write so a bad list cannot
     * leave a half-applied report mode.
     */
    public GatewayPolicy update(GatewayReportMode reportMode, List<String> managedClis) {
        List<String> normalizedClis = managedClis == null ? null : normalizeClis(managedClis);
        if (reportMode == null && normalizedClis == null) {
            return get();
        }
        if (reportMode != null) {
            store.put(REPORT_MODE, reportMode.name());
        }
        if (normalizedClis != null) {
            store.put(MANAGED_CLIS, String.join(",", normalizedClis));
        }
        return get();
    }

    /** Whether {@code cli} is on this company's managed list (empty → not managed). */
    public boolean managed(String cli) {
        if (cli == null || cli.isBlank()) {
            return false;
        }
        String key = cli.strip().toLowerCase(Locale.ROOT);
        return get().managedClis().stream().anyMatch(c -> c.equalsIgnoreCase(key));
    }

    private static List<String> splitClis(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    /** Managed CLIs: only those in {@link #MANAGED_ELIGIBLE_CLIS}; anything else is rejected. */
    static List<String> normalizeClis(List<String> raw) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String c : raw) {
            if (c == null || c.isBlank()) {
                continue;
            }
            String key = c.strip().toLowerCase(Locale.ROOT);
            if (!MANAGED_ELIGIBLE_CLIS.contains(key)) {
                throw new IllegalArgumentException("managed CLI not eligible: " + c
                        + " (managed-eligible: " + String.join(", ", MANAGED_ELIGIBLE_CLIS) + ")");
            }
            out.add(key);
        }
        return new ArrayList<>(out);
    }

    private static GatewayReportMode modeVal(String raw) {
        if (raw == null || raw.isBlank()) {
            return GatewayPolicy.DEFAULT_REPORT_MODE;
        }
        try {
            return GatewayReportMode.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return GatewayPolicy.DEFAULT_REPORT_MODE;
        }
    }
}
