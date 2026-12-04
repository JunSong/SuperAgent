package com.superagent.gateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.usage.TokenUsage;
import com.superagent.core.usage.UsageContext;
import com.superagent.core.usage.UsageRecorder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Shadow metering: what the gateway saw on the wire for one managed run, kept as a
 * {@link UsageContext#SOURCE_GATEWAY} usage row carrying the run id. Reports keep reading the CLI's own TOKENS
 * (these rows are filtered out in LEGACY / SHADOW), so they only serve to cross-check the CLI's numbers; there is no
 * quota or freeze behind them. Recording never fails the model call.
 */
@Component
public class GatewayShadowUsage {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ObjectProvider<UsageRecorder> recorder;

    @Autowired
    public GatewayShadowUsage(ObjectProvider<UsageRecorder> recorder) {
        this.recorder = recorder;
    }

    /** Must run inside the grant's tenant (the proxy does). Tokens are the vendor's final usage for one call. */
    public void record(ModelRunGrant grant, long inputTokens, long outputTokens, String requestModel) {
        UsageRecorder usage = recorder == null ? null : recorder.getIfAvailable();
        if (usage == null || grant == null || inputTokens + outputTokens <= 0) {
            return;
        }
        String model = grant.model() != null && !grant.model().isBlank() ? grant.model()
                : requestModel != null && !requestModel.isBlank() ? requestModel : grant.cli();
        TokenUsage tokens = new TokenUsage(model, Math.max(0, inputTokens), 0, 0, 0, Math.max(0, outputTokens), 0, null);
        usage.record(new UsageContext(grant.payerUserId(), UsageContext.SOURCE_GATEWAY, null, null, null,
                        grant.cli() == null ? null : grant.cli().toLowerCase(Locale.ROOT), grant.runId()),
                json(tokens));
    }

    private static String json(TokenUsage tokens) {
        try {
            return JSON.writeValueAsString(java.util.List.of(tokens));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
