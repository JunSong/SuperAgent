package com.superagent.core.gateway;

import java.util.List;

/**
 * Per-company model-gateway policy. Each deploying company edits {@code managedClis};
 * empty means the gateway is off for that company (CLI processes still get company keys).
 *
 * @param reportMode  which usage source reports treat as primary (shadow rows are always written)
 * @param managedClis CLI keys whose runs go through the gateway (empty = none)
 */
public record GatewayPolicy(
        GatewayReportMode reportMode,
        List<String> managedClis) {

    public static final GatewayReportMode DEFAULT_REPORT_MODE = GatewayReportMode.LEGACY;

    public GatewayPolicy {
        managedClis = managedClis == null ? List.of() : List.copyOf(managedClis);
    }

    public static GatewayPolicy defaults() {
        return new GatewayPolicy(DEFAULT_REPORT_MODE, List.of());
    }
}
