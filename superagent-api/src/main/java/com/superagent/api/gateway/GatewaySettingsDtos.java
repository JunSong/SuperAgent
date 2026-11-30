package com.superagent.api.gateway;

import java.util.List;

/** Company gateway policy exposed on the admin settings API. */
public final class GatewaySettingsDtos {

    private GatewaySettingsDtos() {
    }

    /**
     * @param managedClis CLIs that talk to the gateway with a run token (empty = gateway off for this company)
     * @param inherited   true when the company has never saved {@code gateway.managed-clis} (value comes from deploy default)
     * @param eligibleClis CLIs that may be marked managed in this build
     */
    public record View(List<String> managedClis, boolean inherited, List<String> eligibleClis) {
    }

    /**
     * Partial update: {@code managedClis == null} keeps the current policy; non-null (including empty) replaces.
     * Empty list turns the gateway off for this company while leaving the deploy default for companies that never saved.
     */
    public record Update(List<String> managedClis) {
    }
}
