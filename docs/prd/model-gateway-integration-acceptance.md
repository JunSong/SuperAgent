# Model gateway · integration acceptance

| Field | Value |
| --- | --- |
| Branch | `feat/model-gateway` |
| Scope | Gateway core + shadow metering (no employee quota ledger) |

## In this PR

- Per-run opaque tokens; CLI gets gateway URL + token; company keys stay on the control plane.
- Pass-through Anthropic Messages / OpenAI Chat Completions / OpenAI Responses.
- Managed allow-list (default on): `deepseek`, `claude`, `glm`, `codex`, `kimi`, `qwen`, `grok`.
- Configurable `superagent.gateway.self-url`; `ModelRunLeaseService` is the token port (in-memory default).
- Shadow usage rows (`SOURCE_GATEWAY`) with `runId` for reconciliation against CLI `token_usage`.
- Key failover on 401/403/429 inside the gateway.

## Out of scope (follow-up PR)

Employee quota ledger (freeze / settle / float / recon pool), budget admin API/UI, vendor `count/` estimators, three report-mode product switches beyond shadow dual-write.

## How to verify

```bash
mvn -T 1C -pl superagent-gateway,superagent-runtime,superagent-cost,superagent-web,superagent-platform -am test \
  -Dtest=GatewayPolicyServiceTest,ModelRunGrantsTest,UpstreamProxy*,GatewayManagedEntriesAcceptanceTest,ManagedCliNoRealKeyTest,TokenUsageServiceTest,ManagedRunFactoryTest
```

Company rollback: clear `gateway.managed-clis` (or set env `SUPERAGENT_GATEWAY_MANAGED_CLIS=` empty after a saved empty list).
